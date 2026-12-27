package dev.takt.app.protocol.xiaomi

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Self-contained Xiaomi Cloud (Mi Fitness / MiOT) auth-key fetcher directly inside ТАКТ.
 * Eliminates manual 32-hex key extraction scripts (huami-token / PC tools):
 *  1. Authenticates once against account.xiaomi.com (sid = "miothealth" / fallback "xiaomiio")
 *  2. Signs & encrypts MiOT device list queries using SHA-256 signed_nonce + RC4-drop1024
 *  3. Extracts wearable Bluetooth auth_key / encrypt_key for the user's Redmi Watch 6 Lite
 *  4. Password is never persisted — only the extracted 32-hex watch key is stored in Android Keystore.
 */
object XiaomiCloudAuthClient {

    enum class Region(val code: String, val labelRu: String, val hlthHost: String, val miotHost: String) {
        AUTO("auto", "Автопоиск", "", ""),
        RU("ru", "Россия", "ru.hlth.io.mi.com", "ru.api.io.mi.com"),
        DE("de", "Европа", "de.hlth.io.mi.com", "de.api.io.mi.com"),
        SG("sg", "Сингапур", "sg.hlth.io.mi.com", "sg.api.io.mi.com"),
        US("us", "США", "us.hlth.io.mi.com", "us.api.io.mi.com"),
        CN("cn", "Китай", "hlth.io.mi.com", "api.io.mi.com")
    }

    data class CloudWatchKey(
        val name: String,
        val mac: String,
        val model: String,
        val authKeyHex: String,
        val region: String,
        val isScale: Boolean = false,
        val loginTokenHex: String = ""
    )

    sealed class FetchResult {
        data class Success(val watches: List<CloudWatchKey>) : FetchResult()
        data class Needs2faCode(val channelRu: String, val messageRu: String) : FetchResult()
        data class NeedsVerification(val verificationUrl: String, val messageRu: String) : FetchResult()
        data class Error(val messageRu: String) : FetchResult()
    }

    private const val TAG = "TaktXiaomiCloud"
    private val json = Json { ignoreUnknownKeys = true }

    /** Validates that server-supplied redirect / verification URLs stay strictly on HTTPS Xiaomi / Mi domains. */
    fun isTrustedXiaomiUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps) return false
        val host = parsed.host.lowercase(Locale.US)
        return host == "xiaomi.com" || host.endsWith(".xiaomi.com") ||
            host == "mi.com" || host.endsWith(".mi.com")
    }

    private class MemoryCookieJar : CookieJar {
        private val store = LinkedHashMap<String, Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                store["${c.name}|${c.domain}|${c.path}"] = c
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return store.values.filter { it.matches(url) }
        }

        @Synchronized
        fun get(name: String): String =
            store.values.lastOrNull { it.name == name }?.value.orEmpty()
    }

    private data class Pending2faSession(
        val cookieJar: MemoryCookieJar,
        val clientNoRedirect: OkHttpClient,
        val clientRedirect: OkHttpClient,
        val ua: String,
        val sid: String,
        val context: String,
        val isPhone: Boolean,
        val region: Region,
        val initialUserId: String
    )

    @Volatile
    private var pending2fa: Pending2faSession? = null

    private fun buildClients(jar: MemoryCookieJar): Pair<OkHttpClient, OkHttpClient> {
        val base = OkHttpClient.Builder()
            .cookieJar(jar)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
        return base.followRedirects(false).build() to base.followRedirects(true).build()
    }

    suspend fun fetchWearableKeys(
        username: String,
        password: String,
        region: Region = Region.AUTO
    ): FetchResult = withContext(Dispatchers.IO) {
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            return@withContext FetchResult.Error("Введите логин (email/телефон/ID) и пароль аккаунта Xiaomi")
        }

        pending2fa = null
        val collected = LinkedHashMap<String, CloudWatchKey>()
        var lastError: String? = null

        // Prioritize Mi Fitness (`miothealth`) first so Redmi Watch 6 Lite gets extracted in 1 login!
        for (sid in listOf("miothealth", "xiaomiio")) {
            val jar = MemoryCookieJar()
            val (clientNoRedir, clientRedir) = buildClients(jar)
            when (val login = loginXiaomiPassport(cleanUser, password, sid, jar, clientNoRedir, clientRedir, region)) {
                is LoginOutcome.Needs2faCode -> {
                    return@withContext FetchResult.Needs2faCode(
                        channelRu = login.channelRu,
                        messageRu = login.messageRu
                    )
                }
                is LoginOutcome.NeedsVerification -> {
                    return@withContext FetchResult.NeedsVerification(
                        verificationUrl = login.url,
                        messageRu = "Xiaomi запросил подтверждение входа. Откройте ссылку и попробуйте снова."
                    )
                }
                is LoginOutcome.Error -> {
                    lastError = login.messageRu
                    if (login.isCredentialError) {
                        return@withContext FetchResult.Error(login.messageRu)
                    }
                    continue
                }
                is LoginOutcome.Ok -> {
                    queryDevicesForSession(
                        client = clientNoRedir,
                        sid = sid,
                        region = region,
                        userId = login.userId,
                        ssecurity = login.ssecurity,
                        serviceToken = login.serviceToken,
                        collected = collected
                    )
                    // If Mi Fitness already returned non-scale watch keys, don't force a second login
                    if (sid == "miothealth" && collected.values.any { !it.isScale }) break
                }
            }
        }

        if (collected.isNotEmpty()) {
            FetchResult.Success(collected.values.toList())
        } else {
            val alternatives = Region.entries
                .filter { it != Region.AUTO && it != region }
                .joinToString(" / ") { it.labelRu }
            val fallbackMsg = if (region == Region.AUTO) {
                "Вход выполнен, но устройства не найдены ни в одном регионе."
            } else {
                "Вход выполнен, но устройства не найдены в регионе «${region.labelRu}». Попробуйте: $alternatives."
            }
            FetchResult.Error(lastError ?: fallbackMsg)
        }
    }

    /** Complete in-app 6-digit Xiaomi 2FA verification (email/SMS) without leaving ТАКТ! */
    suspend fun complete2faAndFetchKeys(code: String): FetchResult = withContext(Dispatchers.IO) {
        val cleanCode = code.trim().replace(" ", "")
        if (cleanCode.length < 4) {
            return@withContext FetchResult.Error("Введите 6-значный код из письма или SMS Xiaomi")
        }
        val sess = pending2fa ?: return@withContext FetchResult.Error("Сессия подтверждения истекла — нажмите «Получить ключ» ещё раз")

        val verifyPath = if (sess.isPhone) "verifyPhone" else "verifyEmail"
        val flag = if (sess.isPhone) "4" else "8"
        val verifyUrl = "https://account.xiaomi.com/identity/auth/$verifyPath".toHttpUrl().newBuilder()
            .addQueryParameter("_flag", flag)
            .addQueryParameter("_json", "true")
            .addQueryParameter("sid", sess.sid)
            .addQueryParameter("context", sess.context)
            .addQueryParameter("mask", "0")
            .addQueryParameter("_locale", "ru_RU")
            .build()

        val form = FormBody.Builder()
            .add("_flag", flag)
            .add("ticket", cleanCode)
            .add("trust", "true")
            .add("_json", "true")
            .add("ick", sess.cookieJar.get("ick"))
            .build()

        val verifyReq = Request.Builder()
            .url(verifyUrl)
            .header("User-Agent", sess.ua)
            .post(form)
            .build()

        var finishLoc: String? = null
        val verifyOk = runCatching {
            sess.clientNoRedirect.newCall(verifyReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                Log.i(TAG, "2FA $verifyPath status=${resp.code} bodyLen=${body.length}")
                val obj = parseXiaomiJson(body)
                val errCode = obj?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                if (errCode != null && errCode != 0) {
                    val desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    return@withContext FetchResult.Error("Неверный код подтверждения (${desc.ifBlank { "код $errCode" }})")
                }
                finishLoc = obj?.get("location")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: resp.header("Location")?.takeIf { it.isNotBlank() }
                    ?: Regex("""https://account\.xiaomi\.com/identity/result/check\?[^"'\s]+""").find(body)?.value
                resp.isSuccessful || resp.code in 300..399
            }
        }.getOrElse {
            return@withContext FetchResult.Error("Ошибка сети при проверке кода (${it.message})")
        }
        if (!verifyOk) {
            return@withContext FetchResult.Error("Xiaomi отклонил код подтверждения. Проверьте цифры и повторите.")
        }

        // Fallback: hit /identity/result/check directly using our CookieJar session
        if (finishLoc.isNullOrBlank()) {
            val checkUrl = "https://account.xiaomi.com/identity/result/check".toHttpUrl().newBuilder()
                .addQueryParameter("sid", sess.sid)
                .addQueryParameter("context", sess.context)
                .addQueryParameter("_locale", "ru_RU")
                .build()
            runCatching {
                sess.clientNoRedirect.newCall(Request.Builder().url(checkUrl).header("User-Agent", sess.ua).get().build()).execute().use { r0 ->
                    val loc = r0.header("Location")
                    if (!loc.isNullOrBlank()) {
                        finishLoc = if (loc.contains("serviceLoginAuth2/end")) loc else checkUrl.toString()
                    }
                }
            }
        }

        // Hop 1: /identity/result/check -> serviceLoginAuth2/end
        var endUrl = finishLoc?.takeIf { isTrustedXiaomiUrl(it) }
        if (endUrl != null && endUrl.contains("identity/result/check")) {
            endUrl = runCatching {
                sess.clientNoRedirect.newCall(Request.Builder().url(endUrl!!).header("User-Agent", sess.ua).get().build()).execute().use { r1 ->
                    r1.header("Location")?.takeIf { isTrustedXiaomiUrl(it) }
                }
            }.getOrNull()
        }
        if (endUrl.isNullOrBlank()) {
            return@withContext FetchResult.Error("Код принят, но Xiaomi не вернул ссылку завершения. Нажмите «Получить ключ» ещё раз.")
        }

        // Hop 2: GET serviceLoginAuth2/end (no redirect) -> capture extension-pragma (ssecurity) + STS redirect!
        var ssecurity = ""
        var stsUrl: String? = null
        var attempt = 0
        while (attempt < 2 && ssecurity.isBlank()) {
            attempt++
            runCatching {
                sess.clientNoRedirect.newCall(Request.Builder().url(endUrl).header("User-Agent", sess.ua).get().build()).execute().use { r2 ->
                    val body = r2.body?.string().orEmpty()
                    val extPragma = r2.header("extension-pragma")
                    if (!extPragma.isNullOrBlank()) {
                        val epObj = parseXiaomiJson(extPragma)
                        ssecurity = epObj?.get("ssecurity")?.jsonPrimitive?.contentOrNull.orEmpty()
                    }
                    stsUrl = (r2.header("Location")
                        ?: Regex("""https://sts\.[^"'\s]+/sts[^"'\s]*""").find(body)?.value
                        ?: Regex("""https://[^"'\s]*io\.mi\.com/sts[^"'\s]*""").find(body)?.value)
                        ?.takeIf { isTrustedXiaomiUrl(it) }
                    Log.i(TAG, "2FA Auth2/end #$attempt status=${r2.code} hasSsec=${ssecurity.isNotBlank()} hasSts=${!stsUrl.isNullOrBlank()}")
                }
            }
        }

        if (ssecurity.isBlank() || stsUrl.isNullOrBlank()) {
            return@withContext FetchResult.Error("Не удалось получить ssecurity/STS после 2FA. Попробуйте ещё раз.")
        }

        // Hop 3: Visit STS URL to obtain serviceToken + userId cookies
        var serviceToken = ""
        runCatching {
            sess.clientRedirect.newCall(Request.Builder().url(stsUrl!!).header("User-Agent", sess.ua).get().build()).execute().use { r3 ->
                serviceToken = r3.headers("Set-Cookie")
                    .asSequence()
                    .mapNotNull { it.split(";").firstOrNull()?.trim()?.takeIf { c -> c.startsWith("serviceToken=") }?.substringAfter("serviceToken=") }
                    .firstOrNull()
                    ?: sess.cookieJar.get("serviceToken")
                Log.i(TAG, "2FA STS status=${r3.code} hasServiceToken=${serviceToken.isNotBlank()}")
            }
        }
        val userId = sess.initialUserId.ifBlank { sess.cookieJar.get("userId") }.ifBlank { sess.cookieJar.get("cUserId") }
        if (serviceToken.isBlank() || userId.isBlank()) {
            return@withContext FetchResult.Error("Xiaomi не выдал serviceToken после 2FA (userId=${userId.isNotBlank()})")
        }

        pending2fa = null
        val collected = LinkedHashMap<String, CloudWatchKey>()
        queryDevicesForSession(
            client = sess.clientNoRedirect,
            sid = sess.sid,
            region = sess.region,
            userId = userId,
            ssecurity = ssecurity,
            serviceToken = serviceToken,
            collected = collected
        )
        // If a specific region returned empty, transparently scan all remaining regions
        if (collected.isEmpty() && sess.region != Region.AUTO) {
            Log.i(TAG, "2FA region=${sess.region.code} returned empty — scanning remaining regions")
            for (alt in listOf(Region.RU, Region.DE, Region.SG, Region.CN, Region.US)) {
                if (alt == sess.region) continue
                queryDevicesForSession(
                    client = sess.clientNoRedirect,
                    sid = sess.sid,
                    region = alt,
                    userId = userId,
                    ssecurity = ssecurity,
                    serviceToken = serviceToken,
                    collected = collected
                )
                if (collected.isNotEmpty()) break
            }
        }
        Log.i(TAG, "2FA complete! Extracted ${collected.size} devices from sid=${sess.sid}")

        if (collected.isNotEmpty()) {
            FetchResult.Success(collected.values.toList())
        } else {
            val alternatives = Region.entries
                .filter { it != Region.AUTO && it != sess.region }
                .joinToString(" / ") { it.labelRu }
            val msg = if (sess.region == Region.AUTO) {
                "Вход с 2FA выполнен, но устройства не найдены ни в одном регионе."
            } else {
                "Вход с 2FA выполнен, но устройства не найдены (проверены «${sess.region.labelRu}» и остальные регионы). Попробуйте сменить: $alternatives."
            }
            FetchResult.Error(msg)
        }
    }

    private fun queryDevicesForSession(
        client: OkHttpClient,
        sid: String,
        region: Region,
        userId: String,
        ssecurity: String,
        serviceToken: String,
        collected: LinkedHashMap<String, CloudWatchKey>
    ) {
        val regionsToQuery = if (region == Region.AUTO) {
            listOf(Region.RU, Region.DE, Region.SG, Region.CN, Region.US)
        } else {
            listOf(region)
        }
        for (reg in regionsToQuery) {
            val host = if (sid == "miothealth") reg.hlthHost else reg.miotHost
            val paths = if (sid == "miothealth") {
                listOf(
                    "/app/v1/home/device_list" to """{"get_bind_list":true}""",
                    "/app/v1/device/get_device_list" to """{"get_bind_list":true}""",
                    "/app/v1/source/get_source_list" to """{}"""
                )
            } else {
                listOf("/app/home/device_list" to """{"getVirtualModel":false,"getHuamiDevices":1}""")
            }
            for ((path, payload) in paths) {
                val responseJson = runCatching {
                    postEncryptedMiot(
                        client = client,
                        host = host,
                        uri = path,
                        dataJson = payload,
                        userId = userId,
                        ssecurity = ssecurity,
                        serviceToken = serviceToken
                    )
                }.getOrNull() ?: continue

                val found = extractKeysFromJson(responseJson, reg.code)
                Log.i(TAG, "Cloud $host$path -> found ${found.size} keys")
                found.forEach { wk ->
                    val dedupKey = wk.mac.ifBlank { wk.authKeyHex }
                    collected.putIfAbsent(dedupKey, wk)
                }

                // For BLE Mi Home devices (like Xiaomi Scale S400: did = "blt.X.Y"), fetch beaconkey!
                if (sid == "xiaomiio") {
                    extractBleDidsFromJson(responseJson).forEach { ble ->
                        val bkObj = runCatching {
                            postEncryptedMiot(
                                client = client,
                                host = host,
                                uri = "/app/v2/device/blt_get_beaconkey",
                                dataJson = """{"did":"${ble.did}","pdid":1}""",
                                userId = userId,
                                ssecurity = ssecurity,
                                serviceToken = serviceToken
                            )
                        }.getOrNull()
                        val bkHex = bkObj?.get("result")?.let { res ->
                            runCatching { res.jsonObject["beaconkey"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                        }?.trim()?.lowercase(Locale.US)
                        if (bkHex != null && bkHex.length == 32) {
                            val isScale = ble.model.contains("scale", ignoreCase = true) ||
                                ble.name.contains("scale", ignoreCase = true) ||
                                ble.name.contains("s400", ignoreCase = true) ||
                                ble.model.contains("ms103", ignoreCase = true) ||
                                ble.model.contains("ms104", ignoreCase = true) ||
                                ble.model.contains("ms107", ignoreCase = true)
                            val dedupKey = ble.mac.ifBlank { bkHex }
                            collected[dedupKey] = CloudWatchKey(
                                name = ble.name,
                                mac = ble.mac,
                                model = ble.model,
                                authKeyHex = bkHex,
                                region = reg.code,
                                isScale = isScale,
                                loginTokenHex = ble.tokenHex
                            )
                        }
                    }
                }
            }
            if (collected.isNotEmpty() && region == Region.AUTO) break
        }
    }

    private sealed class LoginOutcome {
        data class Ok(val userId: String, val ssecurity: String, val serviceToken: String) : LoginOutcome()
        data class Needs2faCode(val channelRu: String, val messageRu: String) : LoginOutcome()
        data class NeedsVerification(val url: String) : LoginOutcome()
        data class Error(val messageRu: String, val isCredentialError: Boolean = false) : LoginOutcome()
    }

    private fun loginXiaomiPassport(
        username: String,
        password: String,
        sid: String,
        jar: MemoryCookieJar,
        clientNoRedirect: OkHttpClient,
        clientRedirect: OkHttpClient,
        region: Region
    ): LoginOutcome {
        val deviceId = randomDeviceId()
        val ua = "Android-7.1.1-1.0.0-ONEPLUS A3010-136-$deviceId APP/xiaomi.smarthome APPV/62830"

        // Step 1: GET serviceLogin to acquire _sign, qs, callback
        val step1Req = Request.Builder()
            .url("https://account.xiaomi.com/pass/serviceLogin?sid=$sid&_json=true")
            .header("User-Agent", ua)
            .header("Cookie", "sdkVersion=3.8.6; deviceId=$deviceId")
            .get()
            .build()

        val step1Obj = runCatching {
            clientNoRedirect.newCall(step1Req).execute().use { resp ->
                parseXiaomiJson(resp.body?.string().orEmpty())
            }
        }.getOrElse {
            return LoginOutcome.Error("Нет ответа от сервера Xiaomi (${it.message ?: "сеть"})")
        } ?: return LoginOutcome.Error("Некорректный ответ Xiaomi Passport (шаг 1)")

        val sign = step1Obj["_sign"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val qs = step1Obj["qs"]?.jsonPrimitive?.contentOrNull ?: "%3Fsid%3D$sid%26_json%3Dtrue"
        val callback = step1Obj["callback"]?.jsonPrimitive?.contentOrNull.orEmpty()

        // Step 2: POST serviceLoginAuth2 with MD5 uppercase password hash
        val pwdHash = md5HexUpper(password)
        val form = FormBody.Builder()
            .add("qs", qs)
            .add("sid", sid)
            .add("_json", "true")
            .add("callback", callback)
            .add("user", username)
            .add("hash", pwdHash)
            .add("_sign", sign)
            .build()

        val step2Req = Request.Builder()
            .url("https://account.xiaomi.com/pass/serviceLoginAuth2")
            .header("User-Agent", ua)
            .header("Cookie", "sdkVersion=3.8.6; deviceId=$deviceId")
            .post(form)
            .build()

        val step2Obj = runCatching {
            clientNoRedirect.newCall(step2Req).execute().use { resp ->
                parseXiaomiJson(resp.body?.string().orEmpty())
            }
        }.getOrElse {
            return LoginOutcome.Error("Ошибка сети при входе в Xiaomi (${it.message ?: "таймаут"})")
        } ?: return LoginOutcome.Error("Некорректный ответ Xiaomi Passport (шаг 2)")

        val ssecurity = step2Obj["ssecurity"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val userId = step2Obj["userId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val location = step2Obj["location"]?.jsonPrimitive?.contentOrNull.orEmpty()

        // If Xiaomi requests 2FA (notificationUrl), initiate IN-APP email/SMS 2FA ticket right here!
        if (ssecurity.isBlank() || location.isBlank()) {
            val notifUrl = step2Obj["notificationUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (notifUrl.isNotBlank()) {
                val full = if (notifUrl.startsWith("http")) notifUrl else "https://account.xiaomi.com$notifUrl"
                if (isTrustedXiaomiUrl(full)) {
                    return startInApp2fa(
                        notificationUrl = full,
                        sid = sid,
                        initialUserId = userId,
                        ua = ua,
                        jar = jar,
                        clientNoRedirect = clientNoRedirect,
                        clientRedirect = clientRedirect,
                        region = region
                    )
                }
            }
            val captchaUrl = step2Obj["captchaUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (captchaUrl.isNotBlank()) {
                val full = if (captchaUrl.startsWith("http")) captchaUrl else "https://account.xiaomi.com$captchaUrl"
                if (isTrustedXiaomiUrl(full)) {
                    return LoginOutcome.NeedsVerification(full)
                }
            }
        }

        if (ssecurity.isBlank() || userId.isBlank() || location.isBlank() || !isTrustedXiaomiUrl(location)) {
            val desc = step2Obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return LoginOutcome.Error(
                messageRu = if (desc.isNotBlank()) "Неверный логин или пароль Xiaomi ($desc)"
                else "Неверный логин или пароль аккаунта Xiaomi",
                isCredentialError = true
            )
        }

        // Step 3: Follow location URL to collect serviceToken cookie
        val step3Req = Request.Builder()
            .url(location)
            .header("User-Agent", ua)
            .get()
            .build()

        val serviceToken = runCatching {
            clientNoRedirect.newCall(step3Req).execute().use { resp ->
                resp.headers("Set-Cookie")
                    .asSequence()
                    .mapNotNull { cookie ->
                        cookie.split(";").firstOrNull()?.trim()?.takeIf { it.startsWith("serviceToken=") }
                            ?.substringAfter("serviceToken=")
                    }
                    .firstOrNull()
                    ?: jar.get("serviceToken")
            }
        }.getOrNull().orEmpty()

        if (serviceToken.isBlank()) {
            return LoginOutcome.Error("Xiaomi не выдал serviceToken для $sid")
        }
        return LoginOutcome.Ok(userId = userId, ssecurity = ssecurity, serviceToken = serviceToken)
    }

    /**
     * Initiates Xiaomi's official in-app 2FA email/SMS code delivery (exact `token_extractor.py` flow)
     * so cookies (`identity_session`, `ick`) stay inside ТАКТ's CookieJar instead of an external browser!
     */
    private fun startInApp2fa(
        notificationUrl: String,
        sid: String,
        initialUserId: String,
        ua: String,
        jar: MemoryCookieJar,
        clientNoRedirect: OkHttpClient,
        clientRedirect: OkHttpClient,
        region: Region
    ): LoginOutcome {
        val parsed = runCatching { notificationUrl.toHttpUrl() }.getOrNull()
        val context = parsed?.queryParameter("context").orEmpty()
        if (context.isBlank()) {
            return LoginOutcome.NeedsVerification(notificationUrl)
        }

        // 1) Visit notificationUrl to capture identity_session + ick cookies
        runCatching {
            clientRedirect.newCall(Request.Builder().url(notificationUrl).header("User-Agent", ua).get().build()).execute().close()
        }

        // 2) Fetch /identity/list to check whether Email (8) or Phone (4) is enabled
        val listUrl = "https://account.xiaomi.com/identity/list".toHttpUrl().newBuilder()
            .addQueryParameter("sid", sid)
            .addQueryParameter("context", context)
            .addQueryParameter("_locale", "ru_RU")
            .build()
        val listBody = runCatching {
            clientRedirect.newCall(Request.Builder().url(listUrl).header("User-Agent", ua).get().build()).execute().use {
                it.body?.string().orEmpty()
            }
        }.getOrDefault("")
        val hasEmail = listBody.contains("8") || !listBody.contains("4")
        val isPhone = !hasEmail

        // 3) Trigger Xiaomi to send the 6-digit verification code to email (or SMS)
        val ticketEndpoint = if (isPhone) "sendPhoneTicket" else "sendEmailTicket"
        val sendUrl = "https://account.xiaomi.com/identity/auth/$ticketEndpoint".toHttpUrl().newBuilder()
            .addQueryParameter("_dc", System.currentTimeMillis().toString())
            .addQueryParameter("sid", sid)
            .addQueryParameter("context", context)
            .addQueryParameter("mask", "0")
            .addQueryParameter("_locale", "ru_RU")
            .build()
        val sendForm = FormBody.Builder()
            .add("retry", "0")
            .add("icode", "")
            .add("_json", "true")
            .add("ick", jar.get("ick"))
            .build()
        val sendCode = runCatching {
            clientRedirect.newCall(Request.Builder().url(sendUrl).header("User-Agent", ua).post(sendForm).build()).execute().use {
                Log.i(TAG, "2FA $ticketEndpoint status=${it.code}")
                it.code
            }
        }.getOrDefault(0)

        if (sendCode !in 200..299) {
            return LoginOutcome.NeedsVerification(notificationUrl)
        }

        pending2fa = Pending2faSession(
            cookieJar = jar,
            clientNoRedirect = clientNoRedirect,
            clientRedirect = clientRedirect,
            ua = ua,
            sid = sid,
            context = context,
            isPhone = isPhone,
            region = region,
            initialUserId = initialUserId
        )
        val channel = if (isPhone) "SMS" else "почту"
        return LoginOutcome.Needs2faCode(
            channelRu = channel,
            messageRu = "Xiaomi отправил 6-значный код на $channel. Введите его прямо сюда и нажмите «Подтвердить код»."
        )
    }

    private fun postEncryptedMiot(
        client: OkHttpClient,
        host: String,
        uri: String,
        dataJson: String,
        userId: String,
        ssecurity: String,
        serviceToken: String
    ): JsonObject? {
        val nonce = generateNonce()
        val signedNonce = computeSignedNonce(ssecurity, nonce)
        val params = linkedMapOf("data" to dataJson)
        val encParams = encryptMiotParams("POST", uri, signedNonce, nonce, params)

        val formBuilder = FormBody.Builder()
        encParams.forEach { (k, v) -> formBuilder.add(k, v) }

        val url = "https://$host$uri".toHttpUrl()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Android-7.1.1-1.0.0-ONEPLUS A3010-136-TAKT APP/xiaomi.smarthome APPV/62830")
            .header("Accept-Encoding", "identity")
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header("Cookie", "userId=$userId; serviceToken=$serviceToken; locale=ru_RU")
            .post(formBuilder.build())
            .build()

        val rawBody = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        if (rawBody.isBlank()) return null

        val plain = if (rawBody.trimStart().startsWith("{")) {
            rawBody
        } else {
            decryptRc4Base64(signedNonce, rawBody)
        }
        return runCatching { json.parseToJsonElement(plain).jsonObject }.getOrNull()
    }

    // ── Pure Cryptographic & Parsing Primitives (Unit-Tested!) ──

    internal fun parseXiaomiJson(raw: String): JsonObject? {
        val cleaned = raw.removePrefix("&&&START&&&").trim()
        return runCatching { json.parseToJsonElement(cleaned).jsonObject }.getOrNull()
    }

    internal fun generateNonce(epochMillis: Long = System.currentTimeMillis()): String {
        val rnd = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val minutes = (epochMillis / 60_000L).toInt()
        val out = ByteArrayOutputStream(12)
        out.write(rnd)
        out.write((minutes ushr 24) and 0xFF)
        out.write((minutes ushr 16) and 0xFF)
        out.write((minutes ushr 8) and 0xFF)
        out.write(minutes and 0xFF)
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    internal fun computeSignedNonce(ssecurityBase64: String, nonceBase64: String): String {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(Base64.getDecoder().decode(ssecurityBase64))
        sha.update(Base64.getDecoder().decode(nonceBase64))
        return Base64.getEncoder().encodeToString(sha.digest())
    }

    internal fun generateEncSignature(
        method: String,
        uri: String,
        signedNonce: String,
        params: Map<String, String>
    ): String {
        val parts = mutableListOf(method.uppercase(Locale.US), uri.removePrefix("/app"))
        params.keys.sorted().forEach { k -> parts.add("$k=${params[k]}") }
        parts.add(signedNonce)
        val joined = parts.joinToString("&")
        val sha1 = MessageDigest.getInstance("SHA-1").digest(joined.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(sha1)
    }

    internal fun encryptMiotParams(
        method: String,
        uri: String,
        signedNonce: String,
        nonce: String,
        params: Map<String, String>
    ): Map<String, String> {
        val mutable = LinkedHashMap<String, String>(params)
        mutable["rc4_hash__"] = generateEncSignature(method, uri, signedNonce, mutable)
        val encrypted = LinkedHashMap<String, String>()
        for ((k, v) in mutable) {
            encrypted[k] = encryptRc4Base64(signedNonce, v)
        }
        encrypted["signature"] = generateEncSignature(method, uri, signedNonce, encrypted)
        encrypted["ssecurity"] = ""
        encrypted["_nonce"] = nonce
        encrypted.remove("ssecurity")
        return encrypted
    }

    /** MiOT RC4 stream cipher dropping the first 1024 keystream bytes (RC4-drop1024) */
    internal fun rc4Drop1024(key: ByteArray, input: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        var i = 0
        j = 0
        // Discard first 1024 keystream bytes
        repeat(1024) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        val out = ByteArray(input.size)
        for (idx in input.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            val k = s[(s[i] + s[j]) and 0xFF]
            out[idx] = ((input[idx].toInt() and 0xFF) xor k).toByte()
        }
        return out
    }

    internal fun encryptRc4Base64(signedNonceBase64: String, plaintext: String): String {
        val key = Base64.getDecoder().decode(signedNonceBase64)
        val cipherBytes = rc4Drop1024(key, plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(cipherBytes)
    }

    internal fun decryptRc4Base64(signedNonceBase64: String, ciphertextBase64: String): String {
        val key = Base64.getDecoder().decode(signedNonceBase64)
        val bytes = Base64.getDecoder().decode(ciphertextBase64.trim())
        return String(rc4Drop1024(key, bytes), Charsets.UTF_8)
    }

    /**
     * Recursively extracts all wearable entries carrying a valid 32-hex auth_key / encrypt_key / token
     * across both Mi Fitness (`hlth.io.mi.com`) and MiOT (`api.io.mi.com`) response shapes.
     */
    internal fun extractKeysFromJson(root: JsonElement, regionCode: String): List<CloudWatchKey> {
        val results = mutableListOf<CloudWatchKey>()
        val hex32 = Regex("^[0-9a-fA-F]{32}$")

        fun visit(node: JsonElement) {
            when (node) {
                is JsonArray -> node.forEach(::visit)
                is JsonObject -> {
                    // Mi Fitness sometimes embeds `detail` as an escaped JSON string inside the device object!
                    val detailObj = (node["detail"] as? JsonObject) ?: run {
                        val rawDetailStr = runCatching { node["detail"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                        if (rawDetailStr != null && rawDetailStr.trimStart().startsWith("{")) {
                            runCatching { json.parseToJsonElement(rawDetailStr).jsonObject }.getOrNull()
                        } else null
                    }
                    val rawKey = sequenceOf(
                        node["encryptKey"],
                        node["encrypt_key"],
                        node["authKey"],
                        node["auth_key"],
                        detailObj?.get("encryptKey"),
                        detailObj?.get("encrypt_key"),
                        detailObj?.get("authKey"),
                        detailObj?.get("auth_key"),
                        node["token"]
                    ).mapNotNull { runCatching { it?.jsonPrimitive?.contentOrNull }.getOrNull() }
                        .firstOrNull { hex32.matches(it.trim()) }

                    if (rawKey != null) {
                        val mac = sequenceOf(
                            node["mac"],
                            detailObj?.get("mac"),
                            node["bt_mac"]
                        ).mapNotNull { runCatching { it?.jsonPrimitive?.contentOrNull }.getOrNull() }
                            .firstOrNull { it.isNotBlank() }
                            ?.uppercase(Locale.US)
                            .orEmpty()
                        val model = sequenceOf(
                            node["model"],
                            detailObj?.get("model")
                        ).mapNotNull { runCatching { it?.jsonPrimitive?.contentOrNull }.getOrNull() }
                            .firstOrNull { it.isNotBlank() }
                            .orEmpty()
                        val name = sequenceOf(
                            node["name"],
                            node["device_name"],
                            detailObj?.get("name")
                        ).mapNotNull { runCatching { it?.jsonPrimitive?.contentOrNull }.getOrNull() }
                            .firstOrNull { it.isNotBlank() }
                            ?: model.ifBlank { "Xiaomi / Redmi Watch" }

                        val isScale = model.contains("scale", ignoreCase = true) ||
                            model.contains("ms103", ignoreCase = true) ||
                            model.contains("ms104", ignoreCase = true) ||
                            model.contains("ms107", ignoreCase = true) ||
                            name.contains("scale", ignoreCase = true) ||
                            name.contains("s400", ignoreCase = true)
                        results.add(
                            CloudWatchKey(
                                name = name,
                                mac = mac,
                                model = model,
                                authKeyHex = rawKey.trim().lowercase(Locale.US),
                                region = regionCode,
                                isScale = isScale
                            )
                        )
                        return
                    }
                    node.values.forEach(::visit)
                }
                else -> Unit
            }
        }
        visit(root)
        return results
            .sortedByDescending { it.mac.isNotBlank() }
            .distinctBy { it.authKeyHex }
    }

    private data class BleDidEntry(
        val did: String,
        val name: String,
        val mac: String,
        val model: String,
        val tokenHex: String
    )

    private fun extractBleDidsFromJson(root: JsonElement): List<BleDidEntry> {
        val list = mutableListOf<BleDidEntry>()
        val hex24 = Regex("^[0-9a-fA-F]{24}$")
        fun visit(node: JsonElement) {
            when (node) {
                is JsonArray -> node.forEach(::visit)
                is JsonObject -> {
                    val did = runCatching { node["did"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
                    if (did.startsWith("blt.")) {
                        val mac = runCatching { node["mac"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty().uppercase(Locale.US)
                        val model = runCatching { node["model"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
                        val name = runCatching { node["name"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                            ?.takeIf { it.isNotBlank() } ?: model.ifBlank { "Xiaomi BLE" }
                        val tok = runCatching { node["token"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty().trim()
                        val validTok = if (hex24.matches(tok)) tok.lowercase(Locale.US) else ""
                        list.add(BleDidEntry(did, name, mac, model, validTok))
                    } else {
                        node.values.forEach(::visit)
                    }
                }
                else -> Unit
            }
        }
        visit(root)
        return list.distinctBy { it.did }
    }

    private fun md5HexUpper(s: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02X".format(it) }
    }

    private fun randomDeviceId(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val r = SecureRandom()
        return (1..16).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }
}
