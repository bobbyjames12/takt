package dev.takt.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dev.takt.app.BuildConfig
import dev.takt.app.ai.AiProvider
import dev.takt.app.ai.AiProviderConfig
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.strain.CalibrationSource
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.WhoopWearSite
import java.io.File
import kotlin.math.roundToInt

/**
 * Split local preferences & encrypted credential store:
 *  - [plainPrefs] (`takt_prefs`): fast unencrypted SharedPreferences for non-secret UI flags,
 *    calibration parameters, device MACs/names, weather city/cache, watch toggles, sync cursors,
 *    deleted-epoch sets, and bundled-import flags (zero Keystore IPC on startup/notifications).
 *  - [secretPrefs] (`takt_secure_prefs`, lazy): Android Keystore-backed EncryptedSharedPreferences
 *    for real secrets only (AI API keys, Redmi authKey, Scale S400 bindKey/loginToken, Omron unlockKey).
 *
 * Includes a one-time idempotent upgrade migration (`migrated_plain_v1`) from legacy single-file
 * `takt_secure_prefs` so existing users lose zero settings, MAC bindings, or deleted-epoch records.
 */
class SecureStore(context: Context) {

    private val appContext: Context = context.applicationContext ?: context

    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var secretStoreEncrypted: Boolean = false

    private val secretPrefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECRET_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also {
                secretStoreEncrypted = true
            }
        }.getOrElse { err ->
            secretStoreEncrypted = false
            Log.e(
                TAG,
                "EncryptedSharedPreferences / Keystore initialization failed; falling back to private store (${err.javaClass.simpleName}: ${err.message})",
                err
            )
            appContext.getSharedPreferences(FALLBACK_SECRET_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    init {
        if (!plainPrefs.getBoolean(KEY_MIGRATED_PLAIN_V1, false)) {
            migrateNonSecretPrefsOnce()
        }
    }

    private fun isSecretKey(key: String): Boolean =
        key == "redmi_auth_key" ||
            key == "scale_bind_key" ||
            key == "scale_login_token" ||
            key == "omron_unlock_key" ||
            key.startsWith("ai_api_key_")

    private fun migrateNonSecretPrefsOnce() {
        val prefsDir = runCatching { File(appContext.dataDir, "shared_prefs") }.getOrNull()
        val secureFileExists = prefsDir?.let { File(it, "$SECRET_PREFS_NAME.xml").exists() } ?: true
        val fallbackFileExists = prefsDir?.let { File(it, "$FALLBACK_SECRET_PREFS_NAME.xml").exists() } ?: false

        // Brand-new install with no legacy encrypted/fallback prefs file: mark migrated without touching Keystore.
        if (!secureFileExists && !fallbackFileExists) {
            plainPrefs.edit().putBoolean(KEY_MIGRATED_PLAIN_V1, true).apply()
            return
        }

        runCatching {
            val legacyAll = secretPrefs.all
            if (secureFileExists && !secretStoreEncrypted && !fallbackFileExists) {
                Log.e(TAG, "Deferring plain_v1 migration because legacy encrypted prefs could not be decrypted")
                return@runCatching
            }
            val plainEditor = plainPrefs.edit()
            val secretCleanupEditor = secretPrefs.edit()
            var copied = 0
            for ((key, value) in legacyAll) {
                if (isSecretKey(key) || value == null) continue
                if (!plainPrefs.contains(key)) {
                    when (value) {
                        is String -> { plainEditor.putString(key, value); copied++ }
                        is Int -> { plainEditor.putInt(key, value); copied++ }
                        is Long -> { plainEditor.putLong(key, value); copied++ }
                        is Float -> { plainEditor.putFloat(key, value); copied++ }
                        is Boolean -> { plainEditor.putBoolean(key, value); copied++ }
                        is Set<*> -> {
                            plainEditor.putStringSet(key, value.filterIsInstance<String>().toSet())
                            copied++
                        }
                    }
                }
                secretCleanupEditor.remove(key)
            }
            plainEditor.putBoolean(KEY_MIGRATED_PLAIN_V1, true)
            if (plainEditor.commit()) {
                secretCleanupEditor.apply()
                Log.i(TAG, "Migrated $copied non-secret preferences to $PLAIN_PREFS_NAME")
            }
        }.onFailure { err ->
            Log.e(TAG, "One-time migration to $PLAIN_PREFS_NAME failed: ${err.message}", err)
        }
    }

    // ── Devices ──
    var whoopMac: String
        get() = plainPrefs.getString("whoop_mac", "") ?: ""
        set(value) = plainPrefs.edit().putString("whoop_mac", value.trim().uppercase()).apply()

    var whoopName: String
        get() = plainPrefs.getString("whoop_name", "") ?: ""
        set(value) = plainPrefs.edit().putString("whoop_name", value.trim()).apply()

    var redmiMac: String
        get() = plainPrefs.getString("redmi_mac", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_REDMI_MAC
        set(value) = plainPrefs.edit().putString("redmi_mac", value.trim().uppercase()).apply()

    var redmiName: String
        get() = plainPrefs.getString("redmi_name", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_REDMI_NAME
        set(value) = plainPrefs.edit().putString("redmi_name", value.trim()).apply()

    var redmiAuthKeyHex: String
        get() = secretPrefs.getString("redmi_auth_key", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_REDMI_AUTH_KEY
        set(value) = secretPrefs.edit().putString("redmi_auth_key", value.trim()).apply()

    var redmiPreferBle: Boolean
        get() = plainPrefs.getBoolean("redmi_prefer_ble", false)
        set(value) = plainPrefs.edit().putBoolean("redmi_prefer_ble", value).apply()

    // ── Xiaomi Scale S400 (pre-provisioned from gitignored local.properties when blank) ──
    var scaleMac: String
        get() = plainPrefs.getString("scale_mac", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SCALE_MAC
        set(value) = plainPrefs.edit().putString("scale_mac", value.trim().uppercase()).apply()

    var scaleName: String
        get() = plainPrefs.getString("scale_name", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SCALE_NAME
        set(value) = plainPrefs.edit().putString("scale_name", value.trim()).apply()

    var scaleBindKeyHex: String
        get() = secretPrefs.getString("scale_bind_key", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SCALE_BIND_KEY
        set(value) = secretPrefs.edit().putString("scale_bind_key", value.trim().lowercase()).apply()

    /** 12-byte (24-hex) Mi Home v2 GATT login token for reliable S400 offline weigh-in sync */
    var scaleLoginTokenHex: String
        get() = secretPrefs.getString("scale_login_token", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SCALE_LOGIN_TOKEN
        set(value) = secretPrefs.edit().putString("scale_login_token", value.trim().lowercase()).apply()

    /** Persisted MiBeacon frame counter byte (0..255) to detect new S400 weigh-ins instantly even on idle beacons */
    var scaleLastFrameCounter: Int
        get() = plainPrefs.getInt("scale_last_fc", -1)
        set(value) = plainPrefs.edit().putInt("scale_last_fc", value).apply()

    /** Remember epochs of user-deleted scale records so future offline GATT syncs never resurrect them */
    fun markScaleEpochDeleted(epochSec: Long) {
        if (epochSec <= 0L) return
        val existing = getDeletedScaleEpochs().toMutableList()
        if (existing.none { kotlin.math.abs(it - epochSec) <= 10L }) {
            existing.add(epochSec)
            val trimmed = if (existing.size > 300) existing.takeLast(300) else existing
            plainPrefs.edit().putString("scale_deleted_epochs", trimmed.joinToString(",")).apply()
        }
    }

    fun isScaleEpochDeleted(epochSec: Long): Boolean {
        if (epochSec <= 0L) return false
        return getDeletedScaleEpochs().any { kotlin.math.abs(it - epochSec) <= 10L }
    }

    private fun getDeletedScaleEpochs(): List<Long> {
        val raw = plainPrefs.getString("scale_deleted_epochs", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }
    }

    // ── Omron M7 Intelli IT Blood Pressure Monitor (pre-provisioned from local.properties) ──
    var omronMac: String
        get() = plainPrefs.getString("omron_mac", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_OMRON_MAC
        set(value) = plainPrefs.edit().putString("omron_mac", value.trim().uppercase()).apply()

    var omronName: String
        get() {
            val raw = plainPrefs.getString("omron_name", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_OMRON_NAME
            return if (raw.contains("M7 Intelli IT(", ignoreCase = true)) "Omron M7 Intelli IT" else raw
        }
        set(value) = plainPrefs.edit().putString("omron_name", value.trim()).apply()

    /** 16-byte (32 hex) unlock key programmed during HEM-7361T pairing mode (`-P-`) */
    var omronUnlockKeyHex: String
        get() = secretPrefs.getString("omron_unlock_key", null)?.takeIf { it.length == 32 }
            ?: BuildConfig.DEFAULT_OMRON_KEY.takeIf { it.length == 32 }
            ?: "deadbeaf12341234deadbeaf12341234"
        set(value) = secretPrefs.edit().putString("omron_unlock_key", value.trim().lowercase()).apply()

    /** 1 = User 1 only (default), 2 = User 2 only, 0 = Both users */
    var omronUserSlot: Int
        get() = plainPrefs.getInt("omron_user_slot", 1)
        set(value) = plainPrefs.edit().putInt("omron_user_slot", value.coerceIn(0, 2)).apply()

    var omronPaired: Boolean
        get() = plainPrefs.getBoolean("omron_paired", BuildConfig.DEFAULT_OMRON_MAC.isNotBlank())
        set(value) = plainPrefs.edit().putBoolean("omron_paired", value).apply()

    fun getOmronLastSlot(userSlot: Int): Int = plainPrefs.getInt("omron_last_slot_u$userSlot", -1)
    fun setOmronLastSlot(userSlot: Int, slot: Int) {
        plainPrefs.edit().putInt("omron_last_slot_u$userSlot", slot).apply()
    }

    /** Measured clock drift (phoneEpochSec - scaleEpochSec) observed from live siid=8 events */
    var scaleRtcOffsetSec: Long
        get() = plainPrefs.getLong("scale_rtc_offset_sec", 0L)
        set(value) = plainPrefs.edit().putLong("scale_rtc_offset_sec", value).apply()

    fun markBpEpochDeleted(epochSec: Long) {
        if (epochSec <= 0L) return
        val existing = getDeletedBpEpochs().toMutableList()
        if (existing.none { kotlin.math.abs(it - epochSec) <= 15L }) {
            existing.add(epochSec)
            val trimmed = if (existing.size > 400) existing.takeLast(400) else existing
            plainPrefs.edit().putString("bp_deleted_epochs", trimmed.joinToString(",")).apply()
        }
    }

    fun isBpEpochDeleted(epochSec: Long): Boolean {
        if (epochSec <= 0L) return false
        return getDeletedBpEpochs().any { kotlin.math.abs(it - epochSec) <= 15L }
    }

    fun unmarkBpEpochDeleted(epochSec: Long) {
        if (epochSec <= 0L) return
        val existing = getDeletedBpEpochs()
        if (existing.isEmpty()) return
        val filtered = existing.filterNot { kotlin.math.abs(it - epochSec) <= 15L }
        if (filtered.size != existing.size) {
            plainPrefs.edit().putString("bp_deleted_epochs", filtered.joinToString(",")).apply()
        }
    }

    private fun getDeletedBpEpochs(): List<Long> {
        val raw = plainPrefs.getString("bp_deleted_epochs", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }
    }

    // ── Body profile (used for Xiaomi Scale S400 BMI/BIA + Strain/BMR/MaxHR calculations) ──
    var userHeightCm: Int
        get() = plainPrefs.getInt("user_height_cm", 187)
        set(value) = plainPrefs.edit().putInt("user_height_cm", value.coerceIn(110, 230)).apply()

    var userAgeYears: Int
        get() = plainPrefs.getInt("user_age_years", 24)
        set(value) = plainPrefs.edit().putInt("user_age_years", value.coerceIn(12, 100)).apply()

    var profileCalibV2Done: Boolean
        get() = plainPrefs.getBoolean("profile_calib_v2_done", false)
        set(value) = plainPrefs.edit().putBoolean("profile_calib_v2_done", value).apply()

    var whoopBundledImportV1Done: Boolean
        get() = plainPrefs.getBoolean("whoop_bundled_import_v1_done", false)
        set(value) = plainPrefs.edit().putBoolean("whoop_bundled_import_v1_done", value).apply()

    var whoopBundledImportV2Done: Boolean
        get() = plainPrefs.getBoolean("whoop_bundled_import_v2_done", false)
        set(value) = plainPrefs.edit().putBoolean("whoop_bundled_import_v2_done", value).apply()

    var whoopBundledImportV3Done: Boolean
        get() = plainPrefs.getBoolean("whoop_bundled_import_v3_done", false)
        set(value) = plainPrefs.edit().putBoolean("whoop_bundled_import_v3_done", value).apply()

    var whoopBundledImportV4Done: Boolean
        get() = plainPrefs.getBoolean("whoop_bundled_import_v4_done", false)
        set(value) = plainPrefs.edit().putBoolean("whoop_bundled_import_v4_done", value).apply()

    var whoopBundledImportV5Done: Boolean
        get() = plainPrefs.getBoolean("whoop_bundled_import_v5_done", false)
        set(value) = plainPrefs.edit().putBoolean("whoop_bundled_import_v5_done", value).apply()

    var demoModeEnabled: Boolean
        get() = plainPrefs.getBoolean("demo_mode_enabled", false)
        set(value) = plainPrefs.edit().putBoolean("demo_mode_enabled", value).apply()

    /** One-time upgrade flag ensuring legacy seeded demo rows are purged cleanly */
    var demoPurgeMigrationDone: Boolean
        get() = plainPrefs.getBoolean("demo_purge_migration_v1", false)
        set(value) = plainPrefs.edit().putBoolean("demo_purge_migration_v1", value).apply()

    // ── Manual "End Sleep" / "Still Sleeping" override (WHOOP-style) ──
    var manualSleepEndDateIso: String
        get() = plainPrefs.getString("manual_sleep_end_date_iso", "") ?: ""
        set(value) = plainPrefs.edit().putString("manual_sleep_end_date_iso", value.trim()).apply()

    var manualSleepEndEpochSec: Long
        get() = plainPrefs.getLong("manual_sleep_end_epoch_sec", 0L)
        set(value) = plainPrefs.edit().putLong("manual_sleep_end_epoch_sec", value).apply()

    fun setManualSleepEnd(dateIso: String, epochSec: Long) {
        plainPrefs.edit()
            .putString("manual_sleep_end_date_iso", dateIso)
            .putLong("manual_sleep_end_epoch_sec", epochSec)
            .apply()
    }

    fun clearManualSleepEnd() {
        plainPrefs.edit()
            .remove("manual_sleep_end_date_iso")
            .remove("manual_sleep_end_epoch_sec")
            .apply()
    }

    // ── Watch Weather (Open-Meteo, VPN-safe city override + cached coordinates) ──
    var weatherCity: String
        get() {
            val defaultCity = BuildConfig.DEFAULT_WEATHER_CITY.trim()
            if (defaultCity.isNotEmpty() && !plainPrefs.getBoolean("weather_default_city_v1", false)) {
                val cur = plainPrefs.getString("weather_city", "") ?: ""
                if (cur.isBlank()) {
                    plainPrefs.edit()
                        .putString("weather_city", defaultCity)
                        .remove("weather_cached_name")
                        .remove("weather_cached_lat")
                        .remove("weather_cached_lon")
                        .putBoolean("weather_default_city_v1", true)
                        .apply()
                } else {
                    plainPrefs.edit().putBoolean("weather_default_city_v1", true).apply()
                }
            }
            return plainPrefs.getString("weather_city", defaultCity) ?: defaultCity
        }
        set(value) = plainPrefs.edit()
            .putString("weather_city", value.trim())
            .putBoolean("weather_default_city_v1", true)
            .apply()

    var weatherCachedName: String
        get() = plainPrefs.getString("weather_cached_name", "") ?: ""
        set(value) = plainPrefs.edit().putString("weather_cached_name", value.trim()).apply()

    var weatherCachedLat: Double?
        get() = plainPrefs.getString("weather_cached_lat", null)?.toDoubleOrNull()
        set(value) {
            val editor = plainPrefs.edit()
            if (value == null) editor.remove("weather_cached_lat") else editor.putString("weather_cached_lat", value.toString())
            editor.apply()
        }

    var weatherCachedLon: Double?
        get() = plainPrefs.getString("weather_cached_lon", null)?.toDoubleOrNull()
        set(value) {
            val editor = plainPrefs.edit()
            if (value == null) editor.remove("weather_cached_lon") else editor.putString("weather_cached_lon", value.toString())
            editor.apply()
        }

    fun clearWeatherLocationCache() {
        plainPrefs.edit()
            .remove("weather_cached_name")
            .remove("weather_cached_lat")
            .remove("weather_cached_lon")
            .apply()
    }

    // ── Redmi Watch 6 Lite Native Companion Settings (#1–#11) ──
    var watchNotificationsEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_notif_enabled", true)
        set(value) = plainPrefs.edit().putBoolean("watch_notif_enabled", value).apply()

    var watchScreenOnOnNotif: Boolean
        get() = plainPrefs.getBoolean("watch_screen_on_notif", true)
        set(value) = plainPrefs.edit().putBoolean("watch_screen_on_notif", value).apply()

    var watchCallsEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_calls_enabled", true)
        set(value) = plainPrefs.edit().putBoolean("watch_calls_enabled", value).apply()

    var watchMusicEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_music_enabled", true)
        set(value) = plainPrefs.edit().putBoolean("watch_music_enabled", value).apply()

    var watchCameraRemoteEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_camera_remote", true)
        set(value) = plainPrefs.edit().putBoolean("watch_camera_remote", value).apply()

    var watchDndSyncEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_dnd_sync", true)
        set(value) = plainPrefs.edit().putBoolean("watch_dnd_sync", value).apply()

    var watchSilentSyncEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_silent_sync", true)
        set(value) = plainPrefs.edit().putBoolean("watch_silent_sync", value).apply()

    var watchCalendarSyncEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_calendar_sync", true)
        set(value) = plainPrefs.edit().putBoolean("watch_calendar_sync", value).apply()

    var watchContactsSyncEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_contacts_sync", true)
        set(value) = plainPrefs.edit().putBoolean("watch_contacts_sync", value).apply()

    var watchGpsAssistEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_gps_assist", true)
        set(value) = plainPrefs.edit().putBoolean("watch_gps_assist", value).apply()

    /** 0 = all day, 1 = scheduled, 2 = off */
    var watchRaiseToWakeMode: Int
        get() = plainPrefs.getInt("watch_raise_mode", 0)
        set(value) = plainPrefs.edit().putInt("watch_raise_mode", value.coerceIn(0, 2)).apply()

    var watchRaiseStartHour: Int
        get() = plainPrefs.getInt("watch_raise_sh", 7)
        set(value) = plainPrefs.edit().putInt("watch_raise_sh", value.coerceIn(0, 23)).apply()

    var watchRaiseStartMin: Int
        get() = plainPrefs.getInt("watch_raise_sm", 0)
        set(value) = plainPrefs.edit().putInt("watch_raise_sm", value.coerceIn(0, 59)).apply()

    var watchRaiseEndHour: Int
        get() = plainPrefs.getInt("watch_raise_eh", 23)
        set(value) = plainPrefs.edit().putInt("watch_raise_eh", value.coerceIn(0, 23)).apply()

    var watchRaiseEndMin: Int
        get() = plainPrefs.getInt("watch_raise_em", 0)
        set(value) = plainPrefs.edit().putInt("watch_raise_em", value.coerceIn(0, 59)).apply()

    var watchSleepModeEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_sleep_mode_enabled", false)
        set(value) = plainPrefs.edit().putBoolean("watch_sleep_mode_enabled", value).apply()

    var watchSleepStartHour: Int
        get() = plainPrefs.getInt("watch_sleep_sh", 23)
        set(value) = plainPrefs.edit().putInt("watch_sleep_sh", value.coerceIn(0, 23)).apply()

    var watchSleepStartMin: Int
        get() = plainPrefs.getInt("watch_sleep_sm", 0)
        set(value) = plainPrefs.edit().putInt("watch_sleep_sm", value.coerceIn(0, 59)).apply()

    var watchSleepEndHour: Int
        get() = plainPrefs.getInt("watch_sleep_eh", 7)
        set(value) = plainPrefs.edit().putInt("watch_sleep_eh", value.coerceIn(0, 23)).apply()

    var watchSleepEndMin: Int
        get() = plainPrefs.getInt("watch_sleep_em", 0)
        set(value) = plainPrefs.edit().putInt("watch_sleep_em", value.coerceIn(0, 59)).apply()

    /** -1 = off, 0 = smart, 1 / 10 / 30 = minutes */
    var watchHrIntervalMin: Int
        get() = plainPrefs.getInt("watch_hr_interval", 0)
        set(value) = plainPrefs.edit().putInt("watch_hr_interval", value).apply()

    var watchHrHighAlert: Int
        get() = plainPrefs.getInt("watch_hr_high_alert", 160)
        set(value) = plainPrefs.edit().putInt("watch_hr_high_alert", value.coerceIn(0, 210)).apply()

    var watchHrLowAlert: Int
        get() = plainPrefs.getInt("watch_hr_low_alert", 45)
        set(value) = plainPrefs.edit().putInt("watch_hr_low_alert", value.coerceIn(0, 80)).apply()

    /** 0 = off, 1 = sleep only, 2 = all day */
    var watchSpo2Mode: Int
        get() = plainPrefs.getInt("watch_spo2_mode", 1)
        set(value) = plainPrefs.edit().putInt("watch_spo2_mode", value.coerceIn(0, 2)).apply()

    var watchStressAllDay: Boolean
        get() = plainPrefs.getBoolean("watch_stress_all_day", false)
        set(value) = plainPrefs.edit().putBoolean("watch_stress_all_day", value).apply()

    var watchStandingEnabled: Boolean
        get() = plainPrefs.getBoolean("watch_standing_enabled", true)
        set(value) = plainPrefs.edit().putBoolean("watch_standing_enabled", value).apply()

    var watchStepGoal: Int
        get() = plainPrefs.getInt("watch_step_goal", 10000)
        set(value) = plainPrefs.edit().putInt("watch_step_goal", value.coerceIn(1000, 50000)).apply()

    var watchCalorieGoal: Int
        get() = plainPrefs.getInt("watch_calorie_goal", 500)
        set(value) = plainPrefs.edit().putInt("watch_calorie_goal", value.coerceIn(100, 5000)).apply()

    var watchStandingGoal: Int
        get() = plainPrefs.getInt("watch_standing_goal", 12)
        set(value) = plainPrefs.edit().putInt("watch_standing_goal", value.coerceIn(1, 24)).apply()

    // ── AI Provider (DeepSeek direct API default, API keys stored encrypted per provider!) ──
    fun getAiConfig(): AiProviderConfig {
        val providerName = plainPrefs.getString("ai_provider", AiProvider.DEEPSEEK.name) ?: AiProvider.DEEPSEEK.name
        val provider = runCatching { AiProvider.valueOf(providerName) }.getOrDefault(AiProvider.DEEPSEEK)
        return getAiConfigFor(provider)
    }

    fun getAiConfigFor(provider: AiProvider): AiProviderConfig {
        val baseUrl = plainPrefs.getString("ai_base_url_${provider.name}", null)
            ?.takeIf { it.isNotBlank() } ?: provider.defaultBaseUrl
        val model = plainPrefs.getString("ai_model_${provider.name}", null)
            ?.takeIf { it.isNotBlank() } ?: provider.defaultModel
        val apiKey = secretPrefs.getString("ai_api_key_${provider.name}", "") ?: ""
        return AiProviderConfig(provider = provider, apiKey = apiKey, baseUrl = baseUrl, model = model)
    }

    fun setActiveAiProvider(provider: AiProvider): AiProviderConfig {
        plainPrefs.edit().putString("ai_provider", provider.name).apply()
        return getAiConfigFor(provider)
    }

    fun saveAiConfig(config: AiProviderConfig) {
        plainPrefs.edit()
            .putString("ai_provider", config.provider.name)
            .putString("ai_base_url_${config.provider.name}", config.baseUrl.trim())
            .putString("ai_model_${config.provider.name}", config.model.trim())
            .apply()
        secretPrefs.edit()
            .putString("ai_api_key_${config.provider.name}", config.apiKey.trim())
            .apply()
    }

    // ── OpenStrap / TAKT Calibrated Algorithm Parameters ──
    fun getAlgorithmParams(): AlgorithmParams = AlgorithmParams(
        maxHrBpm = plainPrefs.getInt("algo_max_hr", 193),
        maxHrAutoMode = plainPrefs.getBoolean("algo_max_hr_auto", true),
        ageYears = userAgeYears,
        heightCm = userHeightCm,
        restingHrFallbackBpm = plainPrefs.getFloat("algo_rhr_fallback", 59f).toDouble(),
        isFemale = plainPrefs.getBoolean("algo_female", false),
        baseSleepNeedMin = plainPrefs.getInt("algo_sleep_need_min", 510),
        weightHrv = plainPrefs.getFloat("algo_w_hrv", 0.42f).toDouble(),
        weightRhr = plainPrefs.getFloat("algo_w_rhr", 0.26f).toDouble(),
        weightSleep = plainPrefs.getFloat("algo_w_sleep", 0.15f).toDouble(),
        weightResp = plainPrefs.getFloat("algo_w_resp", 0.10f).toDouble(),
        weightSkinTemp = plainPrefs.getFloat("algo_w_temp", 0.07f).toDouble(),
        quietHrrFallback = plainPrefs.getFloat("algo_quiet_hrr_fallback", 0.19f).toDouble(),
        strainScaleFactor = plainPrefs.getFloat("algo_strain_scale", 1.0f).toDouble(),
        lightAlarmMotionSensitivity = plainPrefs.getFloat("algo_alarm_sens", 1.0f),
        trainingFrequency = plainPrefs.getString("algo_training_freq", "EVERY_OTHER_DAY") ?: "EVERY_OTHER_DAY",
        primaryGoal = plainPrefs.getString("algo_primary_goal", "FITNESS") ?: "FITNESS",
        usesStimulants = plainPrefs.getBoolean("algo_stimulants", true),
        usesBetaBlockers = plainPrefs.getBoolean("algo_beta_blockers", false),
        wearSite = WhoopWearSite.fromStored(plainPrefs.getString("algo_wear_site", WhoopWearSite.RIGHT_WRIST.name)),
        strainCalibration = getStrainCalibration(),
        learnedSleepNeedMin = plainPrefs.getInt("algo_learned_sleep_need_min", -1).takeIf { it in 360..600 },
        dfaLt1HrBpm = plainPrefs.getInt("algo_dfa_lt1_hr", -1).takeIf { it in 90..200 },
        dfaLt2HrBpm = plainPrefs.getInt("algo_dfa_lt2_hr", -1).takeIf { it in 110..215 },
        dfaConfidence0To1 = plainPrefs.getFloat("algo_dfa_conf", 0f).toDouble().coerceIn(0.0, 1.0)
    )

    fun saveLearnedSleepNeedMin(minutes: Int) {
        plainPrefs.edit().putInt("algo_learned_sleep_need_min", minutes.coerceIn(390, 570)).apply()
    }

    fun saveDfaThresholds(lt1HrBpm: Int, lt2HrBpm: Int, confidence0To1: Double) {
        plainPrefs.edit()
            .putInt("algo_dfa_lt1_hr", lt1HrBpm.coerceIn(90, 200))
            .putInt("algo_dfa_lt2_hr", lt2HrBpm.coerceIn(110, 215))
            .putFloat("algo_dfa_conf", confidence0To1.toFloat().coerceIn(0f, 1f))
            .apply()
    }

    fun getStrainCalibration(): StrainCalibration {
        val maeRaw = plainPrefs.getFloat("algo_strain_cal_mae", -1f)
        val baseKRaw = plainPrefs.getFloat("algo_strain_cal_base_k", -1f)
        return StrainCalibration(
            capacityC = plainPrefs.getFloat("algo_strain_cal_c", StrainCalibration.DEFAULT_CAPACITY_C.toFloat()).toDouble(),
            concavityP = plainPrefs.getFloat("algo_strain_cal_p", StrainCalibration.DEFAULT_CONCAVITY_P.toFloat()).toDouble(),
            intensityK = plainPrefs.getFloat("algo_strain_cal_k", StrainCalibration.DEFAULT_INTENSITY_K.toFloat()).toDouble(),
            source = CalibrationSource.fromStored(plainPrefs.getString("algo_strain_cal_src", CalibrationSource.PHYSIOLOGICAL_PRIOR.name)),
            sampleCount = plainPrefs.getInt("algo_strain_cal_n", 0),
            fitMae = if (maeRaw >= 0f) maeRaw.toDouble() else null,
            updatedEpochSec = plainPrefs.getLong("algo_strain_cal_ts", 0L),
            baseIntensityK = if (baseKRaw > 0f) baseKRaw.toDouble() else null
        ).clamped()
    }

    fun saveStrainCalibration(cal: StrainCalibration) {
        val c = cal.clamped()
        plainPrefs.edit()
            .putFloat("algo_strain_cal_c", c.capacityC.toFloat())
            .putFloat("algo_strain_cal_p", c.concavityP.toFloat())
            .putFloat("algo_strain_cal_k", c.intensityK.toFloat())
            .putFloat("algo_strain_cal_base_k", c.baseIntensityK?.toFloat() ?: -1f)
            .putString("algo_strain_cal_src", c.source.name)
            .putInt("algo_strain_cal_n", c.sampleCount)
            .putFloat("algo_strain_cal_mae", c.fitMae?.toFloat() ?: -1f)
            .putLong("algo_strain_cal_ts", c.updatedEpochSec)
            .apply()
    }

    fun saveAlgorithmParams(p: AlgorithmParams) {
        val cal = p.strainCalibration.clamped()
        plainPrefs.edit()
            .putInt("algo_max_hr", p.maxHrBpm.coerceIn(100, 220))
            .putBoolean("algo_max_hr_auto", p.maxHrAutoMode)
            .putFloat("algo_rhr_fallback", p.restingHrFallbackBpm.toFloat())
            .putBoolean("algo_female", p.isFemale)
            .putInt("algo_sleep_need_min", p.baseSleepNeedMin.coerceIn(360, 600))
            .putFloat("algo_w_hrv", p.weightHrv.toFloat())
            .putFloat("algo_w_rhr", p.weightRhr.toFloat())
            .putFloat("algo_w_sleep", p.weightSleep.toFloat())
            .putFloat("algo_w_resp", p.weightResp.toFloat())
            .putFloat("algo_w_temp", p.weightSkinTemp.toFloat())
            .putFloat("algo_quiet_hrr_fallback", p.quietHrrFallback.toFloat())
            .putFloat("algo_strain_scale", p.strainScaleFactor.toFloat())
            .putFloat("algo_alarm_sens", p.lightAlarmMotionSensitivity)
            .putString("algo_training_freq", p.trainingFrequency)
            .putString("algo_primary_goal", p.primaryGoal)
            .putBoolean("algo_stimulants", p.usesStimulants)
            .putBoolean("algo_beta_blockers", p.usesBetaBlockers)
            .putString("algo_wear_site", p.wearSite.name)
            .putFloat("algo_strain_cal_c", cal.capacityC.toFloat())
            .putFloat("algo_strain_cal_p", cal.concavityP.toFloat())
            .putFloat("algo_strain_cal_k", cal.intensityK.toFloat())
            .putFloat("algo_strain_cal_base_k", cal.baseIntensityK?.toFloat() ?: -1f)
            .putString("algo_strain_cal_src", cal.source.name)
            .putInt("algo_strain_cal_n", cal.sampleCount)
            .putFloat("algo_strain_cal_mae", cal.fitMae?.toFloat() ?: -1f)
            .putLong("algo_strain_cal_ts", cal.updatedEpochSec)
            .putInt("algo_learned_sleep_need_min", p.learnedSleepNeedMin ?: -1)
            .putInt("algo_dfa_lt1_hr", p.dfaLt1HrBpm ?: -1)
            .putInt("algo_dfa_lt2_hr", p.dfaLt2HrBpm ?: -1)
            .putFloat("algo_dfa_conf", p.dfaConfidence0To1.toFloat().coerceIn(0f, 1f))
            .apply()
    }

    /** Rolling confirmed Max HR peak buffer (distinct calendar days, max 24 entries) for self-correcting auto Max HR. */
    fun getMaxHrPeaks(): List<MaxHrPeakEvent> {
        val raw = plainPrefs.getString("algo_max_hr_peaks_json", null) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val dateIso = o.optString("d", "")
                    val bpm = o.optInt("b", 0)
                    if (dateIso.isBlank() || bpm !in 140..225) continue
                    add(
                        MaxHrPeakEvent(
                            dateIso = dateIso,
                            epochSec = o.optLong("t", 0L),
                            sustained20sBpm = bpm,
                            dualSensorConfirmed = o.optBoolean("dual", false),
                            source = MetricSource.fromSourceKind(o.optString("src", "WHOOP_1HZ"))
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveMaxHrPeaks(peaks: List<MaxHrPeakEvent>, resolvedAutoMaxHr: Int? = null) {
        val arr = org.json.JSONArray()
        peaks.forEach { p ->
            arr.put(
                org.json.JSONObject()
                    .put("d", p.dateIso)
                    .put("t", p.epochSec)
                    .put("b", p.sustained20sBpm)
                    .put("dual", p.dualSensorConfirmed)
                    .put("src", p.source.name)
            )
        }
        val ed = plainPrefs.edit().putString("algo_max_hr_peaks_json", arr.toString())
        if (resolvedAutoMaxHr != null) {
            ed.putInt("algo_max_hr_auto_est", resolvedAutoMaxHr.coerceIn(100, 220))
        }
        ed.apply()
    }

    fun getResolvedAutoMaxHrOrNull(): Int? =
        plainPrefs.getInt("algo_max_hr_auto_est", -1).takeIf { it in 100..220 }

    /** Single source of truth for effective Max HR across UI, Watch sync, AI Coach, and Workout fusion. */
    fun getResolvedEffectiveMaxHrBpm(base: AlgorithmParams = getAlgorithmParams()): Int =
        dev.takt.app.compute.extract.MaxHrEstimator.resolve(base, getMaxHrPeaks()).effectiveMaxHrBpm

    /** AlgorithmParams with `maxHrBpm` resolved through `MaxHrEstimator` (identical to StrainEngine). */
    fun getEffectiveAlgorithmParams(): AlgorithmParams {
        val base = getAlgorithmParams()
        return base.copy(maxHrBpm = getResolvedEffectiveMaxHrBpm(base))
    }

    /** Apply user's confirmed calibration profile once (M, 24y, 187cm, 193 HRmax, 8h30m sleep, adaptive ACWR). */
    fun applyCalibratedProfileDefaultsOnce() {
        if (profileCalibV2Done) return
        userHeightCm = 187
        userAgeYears = 24
        saveAlgorithmParams(
            AlgorithmParams(
                maxHrBpm = 193,
                maxHrAutoMode = true,
                ageYears = 24,
                heightCm = 187,
                weightKg = 92.4,
                restingHrFallbackBpm = 59.0,
                isFemale = false,
                baseSleepNeedMin = 510,
                weightHrv = 0.42,
                weightRhr = 0.26,
                weightSleep = 0.15,
                weightResp = 0.10,
                weightSkinTemp = 0.07,
                quietHrrFallback = 0.19,
                strainScaleFactor = 1.0,
                lightAlarmMotionSensitivity = 1.0f,
                trainingFrequency = "EVERY_OTHER_DAY",
                primaryGoal = "FITNESS",
                usesStimulants = true,
                usesBetaBlockers = false
            )
        )
        profileCalibV2Done = true
    }

    companion object {
        private const val TAG = "TaktSecureStore"
        private const val PLAIN_PREFS_NAME = "takt_prefs"
        private const val SECRET_PREFS_NAME = "takt_secure_prefs"
        private const val FALLBACK_SECRET_PREFS_NAME = "takt_fallback_prefs"
        private const val KEY_MIGRATED_PLAIN_V1 = "migrated_plain_v1"

        fun computeEstimatedMaxHr(ageYears: Int, isFemale: Boolean): Int =
            if (isFemale) (206.0 - 0.88 * ageYears).roundToInt().coerceIn(150, 220)
            else (208.0 - 0.7 * ageYears).roundToInt().coerceIn(150, 220)
    }
}
