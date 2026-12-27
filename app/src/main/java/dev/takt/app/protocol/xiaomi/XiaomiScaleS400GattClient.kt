package dev.takt.app.protocol.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import dev.takt.app.protocol.BleDiagLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Native Mi Home v2 BLE GATT client for Xiaomi Body Composition Scale S400 (MJTZC01YM).
 *
 * Implements the complete reverse-engineered protocol (`watchingdogs/xiaomi-s400-re`):
 *  - Connects to GATT Service `0xFE95` (`0010` UPNP, `0019` AVDTP, `001A` VEND1A, `001B` CMTP)
 *  - Executes 6-step HKDF-SHA256 + HMAC-SHA256 authentication using the 12-byte Xiaomi login token
 *  - Requests all stored offline weigh-ins (`siid=9, aiid=1, piid=4=0`), receiving up to ~160
 *    complete 33-field records (exact timestamp, weight, HR, 50/250 kHz impedance, body fat,
 *    muscle, water, bone, visceral fat, BMR, BMI) — even when weighed while the phone was away!
 *  - Never sends `end-of-reception` so records remain safely backed up on the scale.
 */
@SuppressLint("MissingPermission")
class XiaomiScaleS400GattClient(
    private val context: Context,
    private val onRtcOffsetMeasured: (Long) -> Unit = {},
    private val onOfflineRecords: suspend (List<OfflineRecord>) -> Int
) {
    data class SessionKeys(
        val devKey: ByteArray,
        val appKey: ByteArray,
        val devIv: ByteArray,
        val appIv: ByteArray
    )

    data class MiotMessage(
        val tid: Int,
        val op: Int,
        val code: Int? = null,
        val siid: Int? = null,
        val eiid: Int? = null,
        val intValues: Map<Int, Long> = emptyMap(),
        val stringValues: Map<Int, String> = emptyMap()
    )

    data class OfflineRecord(
        val index: Int,
        val profileSlot: Int,
        val userType: Int,
        val weightKg: Double,
        val heartRateBpm: Int?,
        val epochSec: Long,
        val bodyFatPct: Double?,
        val muscleMassKg: Double?,
        val waterPct: Double?,
        val boneMassKg: Double?,
        val visceralFat: Int?,
        val bmi: Double?,
        val bmrKcal: Int?,
        val impedance50kOhm: Double?,
        val impedance250kOhm: Double?
    )

    companion object {
        private const val TAG = "TaktScaleGatt"
        val SERVICE_FE95: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val CHAR_UPNP_0010: UUID = UUID.fromString("00000010-0000-1000-8000-00805f9b34fb")
        val CHAR_AVDTP_0019: UUID = UUID.fromString("00000019-0000-1000-8000-00805f9b34fb")
        val CHAR_VEND1A_001A: UUID = UUID.fromString("0000001a-0000-1000-8000-00805f9b34fb")
        val CHAR_CMTP_001B: UUID = UUID.fromString("0000001b-0000-1000-8000-00805f9b34fb")
        val CHAR_AVCTP_0017: UUID = UUID.fromString("00000017-0000-1000-8000-00805f9b34fb")
        val CHAR_VEND1C_001C: UUID = UUID.fromString("0000001c-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val CMD_LOGIN = byteArrayOf(0x24, 0x00, 0x00, 0x00)
        private val CFM_LOGIN_OK = byteArrayOf(0x21, 0x00, 0x00, 0x00)
        private val RCV_RDY = byteArrayOf(0x00, 0x00, 0x01, 0x01)
        private val RCV_OK = byteArrayOf(0x00, 0x00, 0x01, 0x00)

        const val OP_SET_PROPERTIES = 0x03
        const val OP_ACTION = 0x05
        const val OP_ACTION_REPLY = 0x06
        const val OP_EVENT = 0x07
        const val T_UINT8 = 0x1
        const val T_UINT32 = 0x5
        const val T_STRING = 0xA

        const val SIID_SCALE = 2
        const val PIID_CURRENT_TIME = 3
        const val SIID_ONLINE = 8
        const val SIID_OFFLINE = 9
        const val AIID_REQUEST_OFFLINE = 1
        const val PIID_ONLY_UPLOAD_COUNT = 4

        private const val FRAME_PAYLOAD = 18

        // ── Pure Cryptographic & Protocol Primitives (Unit-Tested!) ──

        fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        /** RFC 5869 HKDF-SHA256 matching Python cryptography's HKDF(SHA256, 64, salt, b"mible-login-info") */
        fun deriveLoginKeys(token12: ByteArray, appRand16: ByteArray, devRand16: ByteArray): SessionKeys {
            val salt = appRand16 + devRand16
            val prk = hmacSha256(salt, token12)
            val info = "mible-login-info".toByteArray(Charsets.US_ASCII)
            val okm = ByteArrayOutputStream(64)
            var t = ByteArray(0)
            var counter = 1
            while (okm.size() < 64) {
                val input = ByteArray(t.size + info.size + 1)
                System.arraycopy(t, 0, input, 0, t.size)
                System.arraycopy(info, 0, input, t.size, info.size)
                input[input.size - 1] = counter.toByte()
                t = hmacSha256(prk, input)
                okm.write(t)
                counter++
            }
            val d = okm.toByteArray()
            return SessionKeys(
                devKey = d.copyOfRange(0, 16),
                appKey = d.copyOfRange(16, 32),
                devIv = d.copyOfRange(32, 36),
                appIv = d.copyOfRange(36, 40)
            )
        }

        fun encryptForDevice(keys: SessionKeys, counter: Int, plaintext: ByteArray): ByteArray {
            val itLo = (counter and 0xFF).toByte()
            val itHi = ((counter ushr 8) and 0xFF).toByte()
            val nonce = ByteArray(12)
            System.arraycopy(keys.appIv, 0, nonce, 0, 4)
            nonce[8] = itLo
            nonce[9] = itHi
            val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
            ccm.init(true, AEADParameters(KeyParameter(keys.appKey), 32, nonce, null))
            val out = ByteArray(ccm.getOutputSize(plaintext.size))
            val len = ccm.processBytes(plaintext, 0, plaintext.size, out, 0)
            val fin = ccm.doFinal(out, len)
            val ct = out.copyOf(len + fin)
            return byteArrayOf(itLo, itHi) + ct
        }

        fun decryptFromDevice(keys: SessionKeys, raw: ByteArray): ByteArray? {
            if (raw.size < 6) return null
            return runCatching {
                val nonce = ByteArray(12)
                System.arraycopy(keys.devIv, 0, nonce, 0, 4)
                nonce[8] = raw[0]
                nonce[9] = raw[1]
                val ct = raw.copyOfRange(2, raw.size)
                val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
                ccm.init(false, AEADParameters(KeyParameter(keys.devKey), 32, nonce, null))
                val out = ByteArray(ccm.getOutputSize(ct.size))
                val len = ccm.processBytes(ct, 0, ct.size, out, 0)
                val fin = ccm.doFinal(out, len)
                out.copyOf(len + fin)
            }.getOrNull()
        }

        /** Build MIoT Set-Properties frame for a uint32 property (e.g. `siid=2, piid=3` S400 RTC `current-time`). */
        fun buildMiotSetPropertyUint32(tid: Int, siid: Int, piid: Int, value: Long): ByteArray {
            val body = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(OP_SET_PROPERTIES.toByte())
                put((siid and 0xFF).toByte())
                put(1.toByte()) // count = 1
                putShort((piid and 0xFFFF).toShort())
                putShort(((T_UINT32 shl 12) or 4).toShort())
                putInt((value and 0xFFFFFFFFL).toInt())
            }.array()
            val headerWord = 0x2000 or (4 + body.size)
            return ByteBuffer.allocate(4 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(headerWord.toShort())
                putShort((tid and 0xFFFF).toShort())
                put(body)
            }.array()
        }

        /** Build MIoT Action frame (`0e 20 01 00 05 09 01 00 01 04 00 01 10 00` for offline-data request) */
        fun buildMiotAction(tid: Int, siid: Int, aiid: Int, uint8Args: List<Pair<Int, Int>>): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(OP_ACTION)
            body.write(siid and 0xFF)
            body.write(aiid and 0xFF)
            body.write((aiid ushr 8) and 0xFF)
            body.write(uint8Args.size and 0xFF)
            for ((piid, value) in uint8Args) {
                body.write(piid and 0xFF)
                body.write((piid ushr 8) and 0xFF)
                val tl = (T_UINT8 shl 12) or 1
                body.write(tl and 0xFF)
                body.write((tl ushr 8) and 0xFF)
                body.write(value and 0xFF)
            }
            val b = body.toByteArray()
            val headerWord = 0x2000 or (4 + b.size)
            val out = ByteBuffer.allocate(4 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            out.putShort(headerWord.toShort())
            out.putShort(tid.toShort())
            out.put(b)
            return out.array()
        }

        /** Build MIoT Action frame with ASCII string args (e.g. `end-of-reception` siid=9/aiid=2/piid=2) */
        fun buildMiotActionStrings(tid: Int, siid: Int, aiid: Int, stringArgs: List<Pair<Int, String>>): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(OP_ACTION)
            body.write(siid and 0xFF)
            body.write(aiid and 0xFF)
            body.write((aiid ushr 8) and 0xFF)
            body.write(stringArgs.size and 0xFF)
            for ((piid, value) in stringArgs) {
                val raw = value.toByteArray(Charsets.US_ASCII)
                body.write(piid and 0xFF)
                body.write((piid ushr 8) and 0xFF)
                val tl = (T_STRING shl 12) or (raw.size and 0x0FFF)
                body.write(tl and 0xFF)
                body.write((tl ushr 8) and 0xFF)
                body.write(raw)
            }
            val b = body.toByteArray()
            val headerWord = 0x2000 or (4 + b.size)
            val out = ByteBuffer.allocate(4 + b.size).order(ByteOrder.LITTLE_ENDIAN)
            out.putShort(headerWord.toShort())
            out.putShort(tid.toShort())
            out.put(b)
            return out.array()
        }

        fun parseMiotMessage(data: ByteArray): MiotMessage? {
            if (data.size < 5 || ((data[1].toInt() and 0xFF) ushr 4) != 0x2) return null
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val tid = bb.getShort(2).toInt() and 0xFFFF
            val op = data[4].toInt() and 0xFF
            return when (op) {
                OP_ACTION_REPLY -> {
                    val code = if (data.size >= 7) bb.getShort(5).toInt() else 0
                    MiotMessage(tid = tid, op = op, code = code)
                }
                OP_EVENT -> {
                    if (data.size < 9) return null
                    val siid = data[5].toInt() and 0xFF
                    val eiid = bb.getShort(6).toInt() and 0xFFFF
                    val argc = data[8].toInt() and 0xFF
                    var pos = 9
                    val ints = mutableMapOf<Int, Long>()
                    val strs = mutableMapOf<Int, String>()
                    repeat(argc) {
                        if (pos + 4 > data.size) return@repeat
                        val piid = bb.getShort(pos).toInt() and 0xFFFF
                        val tl = bb.getShort(pos + 2).toInt() and 0xFFFF
                        pos += 4
                        val ln = tl and 0x0FFF
                        val typ = tl ushr 12
                        if (pos + ln > data.size) return@repeat
                        val slice = data.copyOfRange(pos, pos + ln)
                        pos += ln
                        if (typ == T_STRING) {
                            strs[piid] = String(slice, Charsets.US_ASCII)
                        } else {
                            var v = 0L
                            for (i in slice.indices.take(8)) {
                                v = v or ((slice[i].toLong() and 0xFF) shl (8 * i))
                            }
                            ints[piid] = v
                        }
                    }
                    MiotMessage(tid = tid, op = op, siid = siid, eiid = eiid, intValues = ints, stringValues = strs)
                }
                else -> null
            }
        }

        /** Parse `_`-separated 33-field S400 offline CSV records string into structured measurements (preserving column indices) */
        fun parseOfflineRecords(text: String): List<OfflineRecord> {
            val out = mutableListOf<OfflineRecord>()
            for (chunk in text.split("_")) {
                val trimmed = chunk.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split(",").map { it.trim().toLongOrNull() }
                if (parts.size < 33) continue
                val weightRaw = parts[4] ?: continue
                val weightKg = weightRaw / 10.0
                if (weightKg !in 5.0..250.0) continue
                val hr = parts[5]?.toInt()?.takeIf { it in 30..220 }
                val ts = parts[7] ?: continue
                val fatPct = parts[8]?.let { it / 10.0 }?.takeIf { it in 3.0..65.0 }
                val muscleKg = parts[9]?.let { it / 10.0 }?.takeIf { it in 10.0..120.0 }
                val waterPct = parts[10]?.let { it / 10.0 }?.takeIf { it in 20.0..85.0 }
                val boneKg = parts[11]?.let { it / 10.0 }?.takeIf { it in 0.5..8.0 }
                val visceral = parts[12]?.toInt()?.takeIf { it in 1..59 }
                val bmi = parts[15]?.let { it / 10.0 }?.takeIf { it in 10.0..70.0 }
                val bmr = parts[21]?.toInt()?.takeIf { it in 500..5000 }
                val z50 = parts[31]?.let { it / 10.0 }?.takeIf { it in 100.0..1600.0 }
                val z250 = parts[32]?.let { it / 10.0 }?.takeIf { it in 100.0..1600.0 }

                out.add(
                    OfflineRecord(
                        index = parts[0]?.toInt() ?: 0,
                        profileSlot = parts[2]?.toInt() ?: 1,
                        userType = parts[3]?.toInt() ?: 1,
                        weightKg = weightKg,
                        heartRateBpm = hr,
                        epochSec = ts,
                        bodyFatPct = fatPct,
                        muscleMassKg = muscleKg,
                        waterPct = waterPct,
                        boneMassKg = boneKg,
                        visceralFat = visceral,
                        bmi = bmi,
                        bmrKcal = bmr,
                        impedance50kOhm = z50,
                        impedance250kOhm = z250
                    )
                )
            }
            return out
        }

        /**
         * Parse a live `siid=8` (`online-data`) final 32-field CSV payload pushed in real time the
         * instant a weigh-in completes while GATT is already connected (`xiaomi-s400-live`).
         * Layout mirrors the 33-field offline record shifted by -1 (no leading offline index).
         */
        fun parseOnlineFinalRecord(text: String): OfflineRecord? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(",").map { it.trim().toLongOrNull() }
            if (parts.size < 8) return null
            // Only delegate to offline parser when layout strictly matches 33-field offline header (weight at [4], unix ts at [7])
            if (parts.size >= 33 && (parts[4] ?: 0L) in 50L..2500L && (parts[7] ?: 0L) > 1_600_000_000L) {
                return parseOfflineRecords(trimmed).firstOrNull()
            }

            val weightRaw = parts[3] ?: return null
            val weightKg = weightRaw / 10.0
            if (weightKg !in 5.0..250.0) return null
            val hr = parts.getOrNull(4)?.toInt()?.takeIf { it in 30..220 }
            // Live siid=8 events happen in real time RIGHT NOW — prefer phone's exact wall-clock
            // if the scale's internal RTC has drifted >10 minutes (e.g. after uninstalling Mi Home).
            val nowSec = System.currentTimeMillis() / 1000L
            val scaleTs = parts.getOrNull(6) ?: 0L
            val ts = if (scaleTs > 1_600_000_000L && kotlin.math.abs(nowSec - scaleTs) <= 600L) scaleTs else nowSec
            val fatPct = parts.getOrNull(7)?.let { it / 10.0 }?.takeIf { it in 3.0..65.0 }
            val muscleKg = parts.getOrNull(8)?.let { it / 10.0 }?.takeIf { it in 10.0..120.0 }
            val waterPct = parts.getOrNull(9)?.let { it / 10.0 }?.takeIf { it in 20.0..85.0 }
            val boneKg = parts.getOrNull(10)?.let { it / 10.0 }?.takeIf { it in 0.5..8.0 }
            val visceral = parts.getOrNull(11)?.toInt()?.takeIf { it in 1..59 }
            val bmi = parts.getOrNull(14)?.let { it / 10.0 }?.takeIf { it in 10.0..70.0 }
            val bmr = parts.getOrNull(20)?.toInt()?.takeIf { it in 500..5000 }
            val z50 = if (parts.size >= 32) parts.getOrNull(30)?.let { it / 10.0 }?.takeIf { it in 100.0..1600.0 } else null
            val z250 = if (parts.size >= 32) parts.getOrNull(31)?.let { it / 10.0 }?.takeIf { it in 100.0..1600.0 } else null

            return OfflineRecord(
                index = 0,
                profileSlot = parts.getOrNull(1)?.toInt()?.takeIf { it > 0 } ?: 1,
                userType = parts.getOrNull(2)?.toInt()?.takeIf { it > 0 } ?: 1,
                weightKg = weightKg,
                heartRateBpm = hr,
                epochSec = ts,
                bodyFatPct = fatPct,
                muscleMassKg = muscleKg,
                waterPct = waterPct,
                boneMassKg = boneKg,
                visceralFat = visceral,
                bmi = bmi,
                bmrKcal = bmr,
                impedance50kOhm = z50,
                impedance250kOhm = z250
            )
        }

        /** Parse live `siid=8 / eiid=1` 2-field weight stream (`"925,0"` or `"925,4"`) */
        fun parseOnlineLiveWeight(text: String): Pair<Double, Boolean>? {
            val parts = text.trim().split(",")
            if (parts.size != 2) return null
            val rawW = parts[0].trim().toIntOrNull() ?: return null
            val wKg = rawW / 10.0
            if (wKg !in 5.0..250.0) return null
            val flag = parts[1].trim().toIntOrNull() ?: 0
            return wKg to (flag == 1 || flag == 4)
        }

        fun parseHexBytes(hex: String): ByteArray? {
            val clean = hex.trim().replace(":", "").replace(" ", "")
            if (clean.isEmpty() || clean.length % 2 != 0) return null
            return runCatching {
                ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }.getOrNull()
        }
    }

    data class SyncStatus(
        val syncing: Boolean = false,
        val lastSyncedCount: Int = 0,
        val lastMessage: String? = null,
        val lastError: String? = null
    )

    private class ScaleGattBridge {
        val connectedSignal = CompletableDeferred<Boolean>()
        val servicesSignal = CompletableDeferred<Boolean>()
        val discoveryTriggered = AtomicBoolean(false)
        val linkDisconnected = AtomicBoolean(false)
        @Volatile var descriptorSignal: CompletableDeferred<Boolean>? = null
        @Volatile var writeSignal: CompletableDeferred<Boolean>? = null
        private val queues = mutableMapOf<UUID, Channel<ByteArray>>()

        fun queueFor(u: UUID): Channel<ByteArray> = synchronized(queues) {
            queues.getOrPut(u) { Channel(capacity = Channel.UNLIMITED) }
        }

        fun abortAllOnDisconnect() {
            linkDisconnected.set(true)
            if (!connectedSignal.isCompleted) connectedSignal.complete(false)
            if (!servicesSignal.isCompleted) servicesSignal.complete(false)
            descriptorSignal?.let { if (!it.isCompleted) it.complete(false) }
            writeSignal?.let { if (!it.isCompleted) it.complete(false) }
            synchronized(queues) {
                queues.values.forEach { ch -> runCatching { ch.close() } }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    @Volatile
    private var lastAttemptMs: Long = 0L
    @Volatile
    private var lastSuccessfulSyncMs: Long = 0L
    @Volatile
    private var pendingUrgentFollowUp: Boolean = false
    @Volatile
    private var pendingFollowUpOnSucceeded: (() -> Unit)? = null
    @Volatile
    private var activeSyncJob: Job? = null

    /** Allow BroadcastReceiver goAsync() to keep process awake until GATT finishes (or up to timeoutMs). */
    suspend fun awaitActiveSync(timeoutMs: Long = 8_000L) {
        val job = activeSyncJob ?: return
        withTimeoutOrNull(timeoutMs) { job.join() }
    }

    /** Trigger a background GATT sync if not already running and cooldown elapsed */
    fun triggerSyncIfReady(
        adapter: BluetoothAdapter,
        macAddress: String,
        loginTokenHex: String,
        force: Boolean = false,
        urgentWake: Boolean = false,
        onSyncSucceeded: () -> Unit = {}
    ) {
        val cleanMac = macAddress.trim().uppercase()
        val cleanTok = loginTokenHex.trim()
        if (cleanMac.isBlank() || cleanTok.length != 24) return
        val now = System.currentTimeMillis()
        if (syncMutex.isLocked) {
            if (urgentWake || force) {
                pendingUrgentFollowUp = true
                pendingFollowUpOnSucceeded = onSyncSucceeded
            }
            return
        }
        val successGuardMs = if (urgentWake || force) 6_000L else 15_000L
        if (!force && now - lastSuccessfulSyncMs < successGuardMs) return
        val minGapMs = when {
            force -> 0L
            urgentWake -> 6_000L
            lastSuccessfulSyncMs == 0L -> 30_000L
            else -> 15 * 60_000L // Idle unchanged beacons rarely poll (saves AAA batteries); frameCounter jump wakes instantly!
        }
        if (now - lastAttemptMs < minGapMs) return
        lastAttemptMs = now
        activeSyncJob = scope.launch {
            val firstSaved = syncStoredWeighIns(adapter, cleanMac, cleanTok, listenForLiveWeighIn = urgentWake)
            if (firstSaved >= 0) {
                onSyncSucceeded()
            }
            if (firstSaved > 0) {
                // Already captured the new weigh-in — drop any queued duplicate wake from the same step-on!
                pendingUrgentFollowUp = false
                pendingFollowUpOnSucceeded = null
            } else if (pendingUrgentFollowUp) {
                pendingUrgentFollowUp = false
                val followUpCb = pendingFollowUpOnSucceeded ?: onSyncSucceeded
                pendingFollowUpOnSucceeded = null
                delay(2_000L)
                lastAttemptMs = System.currentTimeMillis()
                val secondSaved = syncStoredWeighIns(adapter, cleanMac, cleanTok, listenForLiveWeighIn = true)
                if (secondSaved >= 0) followUpCb()
            }
        }
    }

    /**
     * Connect over GATT (`CONNECTION_PRIORITY_HIGH`), authenticate with 12-byte token, pull all
     * stored S400 weigh-ins, and—when woken by a step-on (`listenForLiveWeighIn = true`) while the
     * user is still standing on the scale—stay connected briefly to capture the live `siid=8` final
     * body-composition push (<0.2s after step-off!) with an automatic `siid=9` re-check fallback.
     */
    suspend fun syncStoredWeighIns(
        adapter: BluetoothAdapter,
        macAddress: String,
        loginTokenHex: String,
        listenForLiveWeighIn: Boolean = false
    ): Int = syncMutex.withLock {
        val tokenBytes = parseHexBytes(loginTokenHex)?.takeIf { it.size == 12 } ?: run {
            _status.value = _status.value.copy(syncing = false, lastError = "Login Token весов должен быть 24 hex-символа (12 байт)")
            return@withLock -1
        }
        val device = runCatching { adapter.getRemoteDevice(macAddress) }.getOrNull() ?: return@withLock -1

        val syncStartMs = System.currentTimeMillis()
        _status.value = _status.value.copy(syncing = true, lastError = null, lastMessage = "Подключение к весам S400…")
        appendDiag("GATT sync start mac=$macAddress")

        val wakeLock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "takt:scale_s400_gatt")?.apply {
                setReferenceCounted(false)
                acquire(35_000L)
            }
        }.getOrNull()

        val bridge = ScaleGattBridge()

        var gatt: BluetoothGatt? = null
        try {
            val cb = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        // Switch immediately to 11.25ms HIGH-priority BLE interval (3-4x faster handshake + transfer!)
                        runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                        bridge.connectedSignal.complete(true)
                        if (bridge.discoveryTriggered.compareAndSet(false, true)) {
                            g.discoverServices()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                        bridge.abortAllOnDisconnect()
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (!bridge.servicesSignal.isCompleted) {
                        bridge.servicesSignal.complete(status == BluetoothGatt.GATT_SUCCESS)
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                    bridge.descriptorSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }

                override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                    bridge.writeSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }

                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                    bridge.queueFor(c.uuid).trySend(value.copyOf())
                }

                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        c.value?.let { bridge.queueFor(c.uuid).trySend(it.copyOf()) }
                    }
                }
            }

            gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
            if (withTimeoutOrNull(10_000L) { bridge.connectedSignal.await() } != true) {
                throw IllegalStateException("Весы не ответили на GATT (встаньте на весы, чтобы разбудить их)")
            }
            if (withTimeoutOrNull(8_000L) { bridge.servicesSignal.await() } != true) {
                throw IllegalStateException("Не удалось получить GATT-сервисы весов")
            }

            val svc = gatt.getService(SERVICE_FE95)
                ?: throw IllegalStateException("Сервис 0xFE95 не найден на весах")
            val chUpnp = svc.getCharacteristic(CHAR_UPNP_0010)
                ?: throw IllegalStateException("Характеристика 0010 не найдена")
            val chAvdtp = svc.getCharacteristic(CHAR_AVDTP_0019)
                ?: throw IllegalStateException("Характеристика 0019 не найдена")
            val chVend1a = svc.getCharacteristic(CHAR_VEND1A_001A)
                ?: throw IllegalStateException("Характеристика 001A не найдена")
            val chCmtp = svc.getCharacteristic(CHAR_CMTP_001B)
                ?: throw IllegalStateException("Характеристика 001B не найдена")

            val gattWriteMutex = Mutex()

            suspend fun enableNotify(ch: BluetoothGattCharacteristic?): Boolean = gattWriteMutex.withLock {
                if (ch == null || bridge.linkDisconnected.get()) return@withLock false
                gatt.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD) ?: return@withLock true
                repeat(3) { attempt ->
                    if (bridge.linkDisconnected.get()) return@withLock false
                    val sig = CompletableDeferred<Boolean>()
                    bridge.descriptorSignal = sig
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                    if (accepted) {
                        return@withLock withTimeoutOrNull(4_000L) { sig.await() } == true
                    }
                    if (attempt < 2) delay(60L)
                }
                false
            }

            suspend fun writeChar(ch: BluetoothGattCharacteristic, data: ByteArray): Boolean = gattWriteMutex.withLock {
                if (bridge.linkDisconnected.get()) return@withLock false
                val noResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                val writeType = if (noResp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                repeat(3) { attempt ->
                    if (bridge.linkDisconnected.get()) return@withLock false
                    val sig = CompletableDeferred<Boolean>()
                    bridge.writeSignal = sig
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(ch, data, writeType) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = data
                        @Suppress("DEPRECATION")
                        ch.writeType = writeType
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(ch)
                    }
                    if (accepted) {
                        return@withLock withTimeoutOrNull(3_000L) { sig.await() } == true
                    }
                    if (attempt < 2) delay(60L)
                }
                false
            }

            suspend fun sendParcel(
                ch: BluetoothGattCharacteristic,
                typeByte: Int,
                payload: ByteArray,
                strictReadyAck: Boolean = true
            ) {
                if (bridge.linkDisconnected.get()) throw IllegalStateException("Весы отключились")
                val frameCount = (payload.size + FRAME_PAYLOAD - 1) / FRAME_PAYLOAD
                val header = byteArrayOf(
                    0x00, 0x00, 0x00, typeByte.toByte(),
                    (frameCount and 0xFF).toByte(),
                    ((frameCount ushr 8) and 0xFF).toByte()
                )
                if (!writeChar(ch, header)) throw IllegalStateException("Ошибка записи заголовка parcel")
                val rdy = withTimeoutOrNull(if (strictReadyAck) 5_000L else 1_200L) {
                    bridge.queueFor(ch.uuid).receiveCatching().getOrNull()
                }
                if (strictReadyAck && (rdy == null || !rdy.contentEquals(RCV_RDY))) {
                    throw IllegalStateException("Весы отклонили заголовок пакета type=0x${typeByte.toString(16)} (${rdy?.joinToString("") { "%02x".format(it) }})")
                }
                var idx = 1
                var off = 0
                while (off < payload.size) {
                    val end = minOf(off + FRAME_PAYLOAD, payload.size)
                    val frame = ByteArray(2 + (end - off))
                    frame[0] = (idx and 0xFF).toByte()
                    frame[1] = ((idx ushr 8) and 0xFF).toByte()
                    System.arraycopy(payload, off, frame, 2, end - off)
                    if (!writeChar(ch, frame)) throw IllegalStateException("Ошибка записи кадра parcel #$idx")
                    if (end < payload.size) delay(15L)
                    idx++
                    off = end
                }
                val ok = withTimeoutOrNull(if (strictReadyAck) 5_000L else 2_000L) {
                    bridge.queueFor(ch.uuid).receiveCatching().getOrNull()
                }
                if (!strictReadyAck) {
                    appendDiag("sendParcel type=0x${typeByte.toString(16)} frames=$frameCount rdy=${rdy?.joinToString("") { "%02x".format(it) }} ok=${ok?.joinToString("") { "%02x".format(it) }}")
                }
                if (strictReadyAck && (ok == null || !ok.contentEquals(RCV_OK))) {
                    throw IllegalStateException("Весы не подтвердили приём пакета type=0x${typeByte.toString(16)}")
                }
            }

            suspend fun recvParcel(ch: BluetoothGattCharacteristic, timeoutMs: Long = 5_000L): ByteArray? {
                val first = withTimeoutOrNull(timeoutMs) { bridge.queueFor(ch.uuid).receiveCatching().getOrNull() } ?: return null
                if (first.size < 6 || first[0] != 0.toByte() || first[1] != 0.toByte() || first[2] != 0.toByte()) {
                    return null
                }
                val count = (first[4].toInt() and 0xFF) or ((first[5].toInt() and 0xFF) shl 8)
                writeChar(ch, RCV_RDY)
                val buf = ByteArrayOutputStream()
                repeat(count) {
                    val f = withTimeoutOrNull(timeoutMs) { bridge.queueFor(ch.uuid).receiveCatching().getOrNull() }
                        ?: throw IllegalStateException("Таймаут кадра parcel")
                    if (f.size > 2) buf.write(f, 2, f.size - 2)
                }
                writeChar(ch, RCV_OK)
                return buf.toByteArray()
            }

            // Subscribe ONLY to the 4 characteristics we actively use (skipping unused 0017/001C saves 2 round-trips)
            enableNotify(chUpnp)
            enableNotify(chAvdtp)
            enableNotify(chCmtp)
            enableNotify(chVend1a)

            // 6-step Mi Home v2 BLE login handshake
            val appRand = ByteArray(16).also { SecureRandom().nextBytes(it) }
            if (!writeChar(chUpnp, CMD_LOGIN)) throw IllegalStateException("Не удалось отправить CMD_LOGIN")
            sendParcel(chAvdtp, 0x0B, appRand, strictReadyAck = true)

            val devRand = recvParcel(chAvdtp) ?: throw IllegalStateException("Нет dev_rand от весов")
            val remoteInfo = recvParcel(chAvdtp) ?: throw IllegalStateException("Нет HMAC от весов")
            if (devRand.size != 16) throw IllegalStateException("Некорректный размер dev_rand (${devRand.size})")

            val keys = deriveLoginKeys(tokenBytes, appRand, devRand)
            val expectedRemote = hmacSha256(keys.devKey, devRand + appRand)
            if (!remoteInfo.contentEquals(expectedRemote)) {
                throw IllegalStateException("Неверный 24-hex Login Token (HMAC не совпал)")
            }

            val localInfo = hmacSha256(keys.appKey, appRand + devRand)
            sendParcel(chAvdtp, 0x0A, localInfo, strictReadyAck = true)

            val loginRes = withTimeoutOrNull(5_000L) { bridge.queueFor(CHAR_UPNP_0010).receiveCatching().getOrNull() }
            if (loginRes == null || !loginRes.contentEquals(CFM_LOGIN_OK)) {
                throw IllegalStateException("Ошибка авторизации на весах (${loginRes?.joinToString("") { "%02x".format(it) }})")
            }
            appendDiag("GATT login OK! Starting CMTP receiver & requesting offline records…")

            // Run concurrent 001B (CMTP) parcel receiver for the entire connection lifetime:
            // never dies on an 18s idle timeout or stray <6B frame, and closes miotEvents immediately on disconnect!
            val miotEvents = Channel<MiotMessage>(capacity = Channel.UNLIMITED)
            val cmtpJob = scope.launch {
                try {
                    val cmtpCh = bridge.queueFor(chCmtp.uuid)
                    while (!bridge.linkDisconnected.get()) {
                        val first = cmtpCh.receiveCatching().getOrNull() ?: break
                        if (first.size < 6 || first[0] != 0.toByte() || first[1] != 0.toByte() || first[2] != 0.toByte()) {
                            continue
                        }
                        val count = (first[4].toInt() and 0xFF) or ((first[5].toInt() and 0xFF) shl 8)
                        if (count <= 0 || count > 512) continue
                        if (!writeChar(chCmtp, RCV_RDY)) break
                        val buf = ByteArrayOutputStream()
                        var parcelOk = true
                        for (i in 0 until count) {
                            val f = withTimeoutOrNull(5_000L) { cmtpCh.receiveCatching().getOrNull() }
                            if (f == null) {
                                parcelOk = false
                                break
                            }
                            if (f.size > 2) buf.write(f, 2, f.size - 2)
                        }
                        if (!parcelOk) {
                            if (bridge.linkDisconnected.get()) break else continue
                        }
                        writeChar(chCmtp, RCV_OK)
                        val rawParcel = buf.toByteArray()
                        val devCtr = if (rawParcel.size >= 2) (rawParcel[0].toInt() and 0xFF) or ((rawParcel[1].toInt() and 0xFF) shl 8) else -1
                        val plain = decryptFromDevice(keys, rawParcel)
                        if (plain == null) {
                            appendDiag("GATT CMTP decrypt FAILED devCtr=$devCtr rawLen=${rawParcel.size}")
                            continue
                        }
                        val msg = parseMiotMessage(plain)
                        if (msg == null) {
                            appendDiag("GATT CMTP raw devCtr=$devCtr len=${plain.size} hex=${plain.joinToString("") { "%02x".format(it) }}")
                            continue
                        }
                        val anyStrLen = msg.stringValues.values.maxOfOrNull { it.length } ?: 0
                        appendDiag("GATT MIoT devCtr=$devCtr tid=${msg.tid} op=${msg.op} code=${msg.code} siid=${msg.siid} eiid=${msg.eiid} ints=${msg.intValues} strLen=$anyStrLen")
                        miotEvents.trySend(msg)
                    }
                } finally {
                    miotEvents.close()
                }
            }

            try {
                delay(30L)
                var nextTid = 1
                var nextCounter = 1
                var liveFinalRecord: OfflineRecord? = null
                var sawLiveLoad = false

                fun measureRtcOffsetFromOnlineStr(str: String) {
                    val parts = str.trim().split(",").map { it.trim().toLongOrNull() }
                    val scaleTs = when {
                        parts.size >= 33 && (parts[7] ?: 0L) > 1_600_000_000L -> parts[7]
                        parts.size >= 8 && (parts.getOrNull(6) ?: 0L) > 1_600_000_000L -> parts[6]
                        else -> null
                    } ?: return
                    val driftSec = (System.currentTimeMillis() / 1000L) - scaleTs
                    if (kotlin.math.abs(driftSec) <= 5L * 365L * 86_400L) {
                        onRtcOffsetMeasured(driftSec)
                    }
                }

                suspend fun pullOfflineBatch(): List<OfflineRecord> {
                    if (bridge.linkDisconnected.get()) {
                        throw IllegalStateException("Весы отключились до запроса памяти")
                    }
                    val reqTid = nextTid++
                    val reqCtr = nextCounter++
                    val actionPlain = buildMiotAction(
                        tid = reqTid,
                        siid = SIID_OFFLINE,
                        aiid = AIID_REQUEST_OFFLINE,
                        uint8Args = listOf(PIID_ONLY_UPLOAD_COUNT to 0)
                    )
                    val actionEnc = encryptForDevice(keys, counter = reqCtr, plaintext = actionPlain)
                    sendParcel(chVend1a, 0x00, actionEnc, strictReadyAck = false)

                    val batch = mutableListOf<OfflineRecord>()
                    var expectedTotal: Int? = null
                    var gotProtocolReply = false
                    val deadlineMs = System.currentTimeMillis() + 12_000L
                    while (System.currentTimeMillis() < deadlineMs && !bridge.linkDisconnected.get()) {
                        val waitMs = if (batch.isEmpty()) 3_500L else 2_000L
                        val msg = withTimeoutOrNull(waitMs) { miotEvents.receiveCatching().getOrNull() } ?: break
                        if (msg.tid >= nextTid) nextTid = msg.tid + 1
                        if (msg.op == OP_ACTION_REPLY && msg.tid == reqTid) {
                            gotProtocolReply = true
                        }

                        // Catch live online-data events (`siid=8`) even if they arrive during offline pull!
                        if (msg.siid == SIID_ONLINE) {
                            gotProtocolReply = true
                            val str = msg.stringValues[1] ?: msg.stringValues[2] ?: msg.stringValues.values.firstOrNull().orEmpty()
                            parseOnlineLiveWeight(str)?.let { (wKg, _) ->
                                sawLiveLoad = true
                                _status.value = _status.value.copy(lastMessage = "Взвешивание: %.1f кг…".format(wKg))
                            }
                            val rec = parseOnlineFinalRecord(str)
                            if (rec != null) {
                                measureRtcOffsetFromOnlineStr(str)
                                liveFinalRecord = rec
                                appendDiag("GATT LIVE siid=8 FINAL! weight=${rec.weightKg} hr=${rec.heartRateBpm} z50=${rec.impedance50kOhm} z250=${rec.impedance250kOhm} raw=${str.take(90)}")
                                // Stop immediately — we already have the brand-new live weigh-in (<0.2s)!
                                break
                            }
                        }

                        if (msg.siid == SIID_OFFLINE && msg.eiid == 2) {
                            gotProtocolReply = true
                            val cnt = msg.intValues[3]?.toInt()
                            if (cnt != null) {
                                expectedTotal = cnt
                                if (cnt == 0) break
                            }
                        }
                        if (msg.siid == SIID_OFFLINE && msg.eiid == 1) {
                            gotProtocolReply = true
                            val csv = msg.stringValues[1].orEmpty()
                            if (csv.isNotBlank()) {
                                batch.addAll(parseOfflineRecords(csv))
                                if (expectedTotal != null && batch.size >= expectedTotal!!) {
                                    break
                                }
                            }
                        }
                    }
                    if (!gotProtocolReply && batch.isEmpty() && liveFinalRecord == null) {
                        throw IllegalStateException("Весы не прислали ответ MIoT на запрос памяти")
                    }
                    return batch
                }

                val initialOffline = pullOfflineBatch()
                // Never calibrate RTC drift from initialOffline.maxByOrNull { it.index }: on step-on wake,
                // GATT often connects before today's weigh-in is flushed to flash, so the highest-index
                // offline record is days old and would shift the entire weight history into the future!
                // Calibrate RTC offset strictly from real-time `siid=8` live final events (`measureRtcOffsetFromOnlineStr`).
                var totalSaved = 0
                if (initialOffline.isNotEmpty()) {
                    totalSaved += onOfflineRecords(initialOffline)
                }
                liveFinalRecord?.let { rec ->
                    totalSaved += onOfflineRecords(listOf(rec))
                }

                // If woken by step-on (`listenForLiveWeighIn`) and we connected SO FAST that the user
                // is still standing on the scale (`totalSaved == 0`), stay connected up to 14s to grab
                // the instant `siid=8` live final push (<0.2s after step-off!), then re-check `siid=9`
                // on the SAME open link if no live final arrived!
                if (listenForLiveWeighIn && totalSaved == 0 && liveFinalRecord == null && !bridge.linkDisconnected.get()) {
                    appendDiag("Woken mid-weigh-in (savedNew=0) — staying connected for live siid=8 final…")
                    val liveDeadline = System.currentTimeMillis() + 14_000L
                    var lastLiveEventMs = System.currentTimeMillis()
                    while (System.currentTimeMillis() < liveDeadline && liveFinalRecord == null && !bridge.linkDisconnected.get()) {
                        val remaining = (liveDeadline - System.currentTimeMillis()).coerceAtMost(2_500L)
                        if (remaining <= 0L) break
                        val msg = withTimeoutOrNull(remaining) { miotEvents.receiveCatching().getOrNull() }
                        if (msg == null) {
                            if (bridge.linkDisconnected.get()) break
                            // If we already saw live load settle and silence for 2.5s, jump straight to siid=9 check
                            if (sawLiveLoad && System.currentTimeMillis() - lastLiveEventMs >= 2_400L) break
                            continue
                        }
                        lastLiveEventMs = System.currentTimeMillis()
                        if (msg.tid >= nextTid) nextTid = msg.tid + 1
                        if (msg.siid == SIID_ONLINE) {
                            val str = msg.stringValues[1] ?: msg.stringValues[2] ?: msg.stringValues.values.firstOrNull().orEmpty()
                            appendDiag("GATT LIVE siid=8 eiid=${msg.eiid} payload='$str'")
                            parseOnlineLiveWeight(str)?.let { (wKg, _) ->
                                sawLiveLoad = true
                                _status.value = _status.value.copy(lastMessage = "Взвешивание: %.1f кг…".format(wKg))
                            }
                            parseOnlineFinalRecord(str)?.let { rec ->
                                measureRtcOffsetFromOnlineStr(str)
                                liveFinalRecord = rec
                                totalSaved += onOfflineRecords(listOf(rec))
                                appendDiag("GATT LIVE siid=8 FINAL saved! weight=${rec.weightKg} hr=${rec.heartRateBpm} z50=${rec.impedance50kOhm} z250=${rec.impedance250kOhm}")
                            }
                        }
                    }

                    // Fallback on the same already-authenticated link if scale stored to flash instead of siid=8
                    if (liveFinalRecord == null && !bridge.linkDisconnected.get()) {
                        val followUp = runCatching { pullOfflineBatch() }.getOrDefault(emptyList())
                        if (followUp.isNotEmpty()) {
                            totalSaved += onOfflineRecords(followUp)
                        }
                        liveFinalRecord?.let { rec ->
                            totalSaved += onOfflineRecords(listOf(rec))
                        }
                    }
                }

                val elapsedMs = System.currentTimeMillis() - syncStartMs
                // Sync the scale's internal RTC clock (`siid=2, piid=3, current-time` uint32 epochSec)
                // so future offline weigh-ins are stamped with exact wall-clock time without Mi Home!
                if (!bridge.linkDisconnected.get()) {
                    runCatching {
                        val nowSec = System.currentTimeMillis() / 1000L
                        val setTimePlain = buildMiotSetPropertyUint32(
                            tid = nextTid++,
                            siid = SIID_SCALE,
                            piid = PIID_CURRENT_TIME,
                            value = nowSec
                        )
                        val setTimeEnc = encryptForDevice(keys, counter = nextCounter++, plaintext = setTimePlain)
                        sendParcel(chVend1a, 0x00, setTimeEnc, strictReadyAck = false)
                        // Scale's internal RTC is now aligned to exact phone wall-clock -> clear stale offset!
                        onRtcOffsetMeasured(0L)
                        appendDiag("Synced S400 RTC clock (siid=2/piid=3) to epoch=$nowSec")
                    }.onFailure { err ->
                        appendDiag("S400 RTC clock sync warning: ${err.message}")
                    }
                }
                lastSuccessfulSyncMs = System.currentTimeMillis()
                val syncedCount = if (liveFinalRecord != null) maxOf(initialOffline.size, 1) else initialOffline.size
                appendDiag("GATT sync complete in ${elapsedMs}ms: offline=${initialOffline.size} liveFinal=${liveFinalRecord != null} savedNew=$totalSaved")
                _status.value = SyncStatus(
                    syncing = false,
                    lastSyncedCount = syncedCount,
                    lastMessage = when {
                        totalSaved > 0 -> "Новый замер сохранён"
                        syncedCount > 0 -> "Синхронизировано замеров: $syncedCount"
                        else -> "Новых замеров на весах нет"
                    },
                    lastError = null
                )
                totalSaved
            } finally {
                cmtpJob.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "S400 GATT sync failed: ${e.message}")
            appendDiag("GATT error: ${e.message}")
            _status.value = _status.value.copy(syncing = false, lastError = e.message)
            -1
        } finally {
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private fun appendDiag(line: String) {
        Log.i(TAG, line)
        BleDiagLogger.append(context, "scale_diag.log", "[GATT] $line")
    }
}
