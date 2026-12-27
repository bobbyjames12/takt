package dev.takt.app.protocol.whoop

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Byte-exact decoders for WHOOP 5.0 MG (Gen5) packets:
 *  - Gen5HelloInfo (GET_HELLO 0x91 response, 104-byte fixed map)
 *  - Gen5HistorySample (historical 0x2F record v18, 112-byte 1Hz biometric record)
 *  - RealtimeHr (0x28 compact live HR + up to 4 RR intervals + wear flag)
 *  - EventInfo (0x30 events: battery, charging, wrist on/off, double-tap, HAPTICS_TERMINATED)
 *  - SyncMeta (0x31 HISTORY_START / HISTORY_END + 8B ACK token / HISTORY_COMPLETE)
 */
object WhoopDecoders {
    const val MIN_RR_MS = 250
    const val MAX_RR_MS = 2500

    const val EVENT_BATTERY_LEVEL = 3
    const val EVENT_CHARGING_ON = 7
    const val EVENT_CHARGING_OFF = 8
    const val EVENT_WRIST_ON = 9
    const val EVENT_WRIST_OFF = 10
    const val EVENT_DOUBLE_TAP = 14
    const val EVENT_STRAP_CONDITION = 29
    const val EVENT_HAPTICS_TERMINATED = 100

    const val HAPTICS_TERM_USER_DOUBLE_TAP = 2

    enum class CoarseSleepState { WAKE, STILL, SLEEP, UP }

    data class Gen5HelloInfo(
        val helloRevision: Int,
        val batteryPct: Double?,
        val charging: Boolean,
        val tsSeconds: Long,
        val serial: String,
        val opticalDiscriminator: Int,
        val firmwareVersion: String,
        val wristOn: Boolean
    ) {
        val isMaverickMg: Boolean get() = helloRevision == 1 && opticalDiscriminator < 38
        val isWhoop5: Boolean get() = opticalDiscriminator in 48..85
        val modelLabel: String get() = when {
            isMaverickMg -> "WHOOP 5.0 MG"
            isWhoop5 -> "WHOOP 5.0"
            else -> "WHOOP Gen5"
        }
    }

    data class Gen5HistorySample(
        val recordIndex: Long,
        val unixSec: Long,
        val heartRate: Int,            // 0 = off-skin/absent; else 25..230
        val rrIntervalsMs: List<Int>,
        val dynamicAccelerationG: Float?,
        val stepMotionCounter: Int,
        val stepCadence: Int,
        val activityClass: Int?,       // 0=unknown, 1=walk, 2=run
        val skinTempC: Float?,         // null when -50.00 C sentinel
        val coarseSleepState: CoarseSleepState,
        val spo2Raw: Int,
        val opticalSaturated: Boolean,
        val signalQualityLogVar: Float?
    ) {
        /** Extract physiological SpO2 percentage only when asleep & plausible */
        val spo2PctOrNull: Int?
            get() {
                if (coarseSleepState != CoarseSleepState.SLEEP || spo2Raw == 0) return null
                val candidate = if (spo2Raw > 128) spo2Raw - 128 else spo2Raw
                return candidate.takeIf { it in 80..100 }
            }
    }

    data class RealtimeHr(
        val tsEpoch: Long,
        val hrBpm: Int,
        val rrMs: List<Int>,
        val wearing: Boolean?
    )

    data class RealtimeImu(
        val tsEpoch: Long,
        val dynamicMotionG: Float
    )

    data class EventInfo(
        val eventId: Int,
        val tsEpoch: Long?,
        val batteryPct: Double? = null,
        val charging: Boolean? = null,
        val onWrist: Boolean? = null,
        val doubleTap: Boolean = false,
        val hapticsDismissedByUser: Boolean = false,
        val pagesBehind: Long? = null
    )

    sealed class SyncMetaEvent {
        data object HistoryStart : SyncMetaEvent()
        data class HistoryEnd(
            val token8: ByteArray,
            val expectedPacketCount: Long? = null,
            val strapClockEpoch: Long? = null
        ) : SyncMetaEvent()
        data object HistoryComplete : SyncMetaEvent()
    }

    data class DataRangeInfo(
        val writtenPage: Long,
        val trimPage: Long,
        val wrapCount: Long,
        val totalPages: Long,
        val usedRecords: Long,
        val freeRecords: Long,
        val oldestEpochSec: Long?,
        val trimEpochSec: Long?,
        val newestEpochSec: Long?
    ) {
        val pagesBehind: Long
            get() = when {
                totalPages <= 0L -> 0L
                writtenPage == trimPage && usedRecords > 0L && freeRecords == 0L -> totalPages
                else -> ((writtenPage - trimPage) % totalPages + totalPages) % totalPages
            }
    }

    /** Extract command-response outer status byte (`0=fail, 1=ok, 2=pending, 3=unsupported`) */
    fun parseCommandResponseStatus(inner: ByteArray): Int? {
        if (inner.size < 5 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_COMMAND_RESPONSE) return null
        return inner[4].toInt() and 0xFF
    }

    /** Parse Gen5 GET_BATTERY_LEVEL (0x1A) response (`inner[5]` = direct percent 0..100 when status == 1) */
    fun parseGen5BatteryResponse(inner: ByteArray): Int? {
        if (inner.size < 6 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_COMMAND_RESPONSE) return null
        if ((inner[2].toInt() and 0xFF) != WhoopCommands.CMD_GET_BATTERY) return null
        if ((inner[4].toInt() and 0xFF) != 1) return null
        val pct = inner[5].toInt() and 0xFF
        return pct.takeIf { it in 0..100 }
    }

    /** Parse Gen5 GET_DATA_RANGE (0x22) response (65-byte body starting at inner[5]) */
    fun parseGen5DataRangeResponse(inner: ByteArray): DataRangeInfo? {
        if (inner.size < 38 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_COMMAND_RESPONSE) return null
        if ((inner[2].toInt() and 0xFF) != WhoopCommands.CMD_GET_DATA_RANGE) return null
        if ((inner[4].toInt() and 0xFF) != 1) return null // status OK
        if ((inner[5].toInt() and 0xFF) != 1) return null // rev 1
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val writtenPage = bb.getInt(14).toLong() and 0xFFFFFFFFL
        val trimPage = bb.getInt(18).toLong() and 0xFFFFFFFFL
        val wrapCount = bb.getInt(22).toLong() and 0xFFFFFFFFL
        val totalPages = bb.getInt(26).toLong() and 0xFFFFFFFFL
        val usedRecords = bb.getInt(30).toLong() and 0xFFFFFFFFL
        val freeRecords = bb.getInt(34).toLong() and 0xFFFFFFFFL
        if (totalPages == 0L || writtenPage > totalPages) return null
        var oldest: Long? = null
        var trimEpoch: Long? = null
        var newest: Long? = null
        if (inner.size >= 66) {
            val o = bb.getInt(38).toLong() and 0xFFFFFFFFL
            val tr = bb.getInt(46).toLong() and 0xFFFFFFFFL
            val n = bb.getInt(62).toLong() and 0xFFFFFFFFL
            if (o in 1_700_000_000L..4_102_444_800L && n in o..4_102_444_800L) {
                oldest = o
                newest = n
            }
            if (tr in 1_700_000_000L..4_102_444_800L) {
                trimEpoch = tr
            }
        }
        return DataRangeInfo(
            writtenPage = writtenPage,
            trimPage = trimPage,
            wrapCount = wrapCount,
            totalPages = totalPages,
            usedRecords = usedRecords,
            freeRecords = freeRecords,
            oldestEpochSec = oldest,
            trimEpochSec = trimEpoch,
            newestEpochSec = newest
        )
    }

    /** Parse Gen5 GET_HELLO (0x91) response from Frame.inner (`[0x24][seq][0x91][reqSeq][status=1][104B body]`) */
    fun parseGen5HelloFromFrame(inner: ByteArray): Gen5HelloInfo? {
        if (inner.size < 5 + 104 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_COMMAND_RESPONSE) return null
        if ((inner[2].toInt() and 0xFF) != WhoopCommands.CMD_GET_HELLO_GEN5) return null
        val status = inner[4].toInt() and 0xFF
        if (status != 1) return null // Only status=1 (OK) populates body; 2=PENDING, 0=FAIL, 3=UNSUPPORTED
        val body = inner.copyOfRange(5, inner.size)
        return parseGen5HelloBody(body)
    }

    fun parseGen5HelloBody(body: ByteArray): Gen5HelloInfo? {
        if (body.size < 104) return null
        val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val rev = body[0].toInt() and 0xFF
        val battRaw = bb.getInt(1).toLong() and 0xFFFFFFFFL
        val battPct = if (battRaw <= 1000L) battRaw / 10.0 else null
        val charging = (body[5].toInt() and 0x01) != 0
        val ts = bb.getInt(6).toLong() and 0xFFFFFFFFL
        val serial = readCString(body, 14, 25)
        val opticalDisc = bb.getInt(87)
        val fwMajor = body[91].toInt() and 0xFF
        val fwMinor = body[92].toInt() and 0xFF
        val fwBuild = body[93].toInt() and 0xFF
        val fwUnrel = bb.getInt(94).toLong() and 0xFFFFFFFFL
        val wristOn = (body[102].toInt() and 0xFF) == 1
        return Gen5HelloInfo(
            helloRevision = rev,
            batteryPct = battPct,
            charging = charging,
            tsSeconds = ts,
            serial = serial,
            opticalDiscriminator = opticalDisc,
            firmwareVersion = "$fwMajor.$fwMinor.$fwBuild.$fwUnrel",
            wristOn = wristOn
        )
    }

    /** Parse Gen5 historical v18 record (`inner[0]==0x2F, inner[1]==18, inner.size >= 109`) */
    fun parseGen5V18(inner: ByteArray): Gen5HistorySample? {
        if (inner.size < 109) return null
        if ((inner[0].toInt() and 0xFF) != WhoopCommands.PKT_HISTORICAL_DATA) return null
        if ((inner[1].toInt() and 0xFF) != 18) return null
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)

        val recordIndex = bb.getInt(3).toLong() and 0xFFFFFFFFL
        val unixSec = bb.getInt(7).toLong() and 0xFFFFFFFFL
        val hrRaw = inner[14].toInt() and 0xFF
        val hr = if (hrRaw in 25..230) hrRaw else 0

        val declaredRr = inner[15].toInt() and 0xFF
        val rr = mutableListOf<Int>()
        if (declaredRr in 1..4) {
            for (i in 0 until declaredRr) {
                val off = 16 + 2 * i
                if (off + 2 > inner.size) break
                val v = bb.getShort(off).toInt()
                if (v in MIN_RR_MS..MAX_RR_MS) rr.add(v)
            }
        }

        val dynAccel = bb.getFloat(33).takeIf { it.isFinite() && it >= 0f && it <= 16f }
        val stepCounter = bb.getShort(49).toInt() and 0xFFFF
        // Note: inner[51] on WHOOP 5.0 MG is NOT step cadence (reads 95..245 continuously during sleep).
        // Rely on verified inner[55] activityClass (0=sedentary, 1=walk, 2=run) until a true Gen5 cadence byte is verified.
        val stepCadence = 0
        val actRaw = inner[55].toInt() and 0xFF
        val actClass = if (actRaw in 0..2) actRaw else null

        val skinRaw = bb.getShort(65).toInt()
        val skinTempC = if (skinRaw != -5000) skinRaw / 100.0f else null

        val sw0 = bb.getShort(67).toInt() and 0xFFFF
        val sw1 = bb.getShort(69).toInt() and 0xFFFF
        val sw2 = bb.getShort(71).toInt() and 0xFFFF
        val saturated = ((sw0 or sw1 or sw2) and 0xF000) != 0

        val sleepByte = inner[73].toInt() and 0xFF
        val sleepState = CoarseSleepState.entries[(sleepByte ushr 4) and 0x03]
        val spo2Raw = inner[74].toInt() and 0xFF
        val logVar = bb.getFloat(105).takeIf { it.isFinite() && abs(it) < 100f }

        return Gen5HistorySample(
            recordIndex = recordIndex,
            unixSec = unixSec,
            heartRate = hr,
            rrIntervalsMs = rr,
            dynamicAccelerationG = dynAccel,
            stepMotionCounter = stepCounter,
            stepCadence = stepCadence,
            activityClass = actClass,
            skinTempC = skinTempC,
            coarseSleepState = sleepState,
            spo2Raw = spo2Raw,
            opticalSaturated = saturated,
            signalQualityLogVar = logVar
        )
    }

    /** Parse compact live HR packet (0x28): ts@2, hr@8, rrCount@9, rr1..4@10..16, wearing@18 */
    fun parseRealtimeHr(inner: ByteArray): RealtimeHr? {
        if (inner.size < 9 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_REALTIME_DATA) return null
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val ts = bb.getInt(2).toLong() and 0xFFFFFFFFL
        val hr = inner[8].toInt() and 0xFF
        val wearing = if (inner.size > 18) (inner[18].toInt() and 0xFF) == 1 else null
        // Preserve explicit off-wrist packets (hr == 0, wearing == false) so Smart Alarm & UI clear onWrist cleanly
        if (hr == 0 && wearing == false) {
            return RealtimeHr(ts, hrBpm = 0, rrMs = emptyList(), wearing = false)
        }
        if (hr !in 25..240) return null
        val rr = mutableListOf<Int>()
        val n = if (inner.size > 9) inner[9].toInt() and 0xFF else 0
        if (n in 1..4) {
            for (i in 0 until n) {
                val off = 10 + 2 * i
                if (off + 2 > inner.size) break
                val v = bb.getShort(off).toInt() and 0xFFFF
                if (v in MIN_RR_MS..MAX_RR_MS) rr.add(v)
            }
        }
        return RealtimeHr(ts, hr, rr, wearing)
    }

    /** Parse 0x33 live IMU stream (10 accel X/Y/Z int16 LE samples from offset 24, matching OpenStrap live.dart) */
    fun parseRealtimeImu(inner: ByteArray): RealtimeImu? {
        if (inner.size < 84 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_REALTIME_IMU) return null
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val ts = bb.getInt(4).toLong() and 0xFFFFFFFFL
        if (ts <= 0L) return null
        var prevMag = 0.0
        var maxDelta = 0.0
        for (i in 0 until 10) {
            val x = bb.getShort(24 + 2 * i).toDouble()
            val y = bb.getShort(24 + 2 * (10 + i)).toDouble()
            val z = bb.getShort(24 + 2 * (20 + i)).toDouble()
            val mag = sqrt(x * x + y * y + z * z) / 4096.0
            if (i > 0) {
                val d = abs(mag - prevMag)
                if (d > maxDelta) maxDelta = d
            }
            prevMag = mag
        }
        return RealtimeImu(ts, maxDelta.toFloat().coerceIn(0f, 16f))
    }

    /** Parse 0x30 EVENT packet */
    fun parseEvent(inner: ByteArray): EventInfo? {
        if (inner.size < 4 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_EVENT) return null
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val eid = bb.getShort(2).toInt() and 0xFFFF
        val ts = if (inner.size >= 8) bb.getInt(4).toLong() and 0xFFFFFFFFL else null
        val body = if (inner.size >= 12) {
            val len = bb.getShort(10).toInt() and 0xFFFF
            inner.copyOfRange(12, minOf(12 + len, inner.size))
        } else ByteArray(0)

        return when (eid) {
            EVENT_CHARGING_ON -> EventInfo(eid, ts, charging = true)
            EVENT_CHARGING_OFF -> EventInfo(eid, ts, charging = false)
            EVENT_WRIST_ON -> EventInfo(eid, ts, onWrist = true)
            EVENT_WRIST_OFF -> EventInfo(eid, ts, onWrist = false)
            EVENT_DOUBLE_TAP -> EventInfo(eid, ts, doubleTap = true)
            EVENT_BATTERY_LEVEL -> {
                if (body.size >= 12) {
                    val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                    val soc = (b.getInt(1).toLong() and 0xFFFFFFFFL) / 10.0
                    val pct = soc.takeIf { it in 0.0..100.0 }
                    val chg = body[9].toInt() != 0
                    EventInfo(eid, ts, batteryPct = pct, charging = chg)
                } else EventInfo(eid, ts)
            }
            EVENT_STRAP_CONDITION -> {
                val b = if (body.size >= 8) ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN) else null
                val pages = b?.let { it.getInt(0).toLong() and 0xFFFFFFFFL }
                val soc = b?.let { (it.getShort(6).toInt() and 0xFFFF) / 10.0 }?.takeIf { it in 0.0..100.0 }
                val chg = if (body.size >= 10) body[9].toInt() != 0 else null
                EventInfo(eid, ts, batteryPct = soc, charging = chg, pagesBehind = pages)
            }
            EVENT_HAPTICS_TERMINATED -> {
                val userDismissed = body.size >= 2 && (body[1].toInt() and 0xFF) == HAPTICS_TERM_USER_DOUBLE_TAP
                EventInfo(eid, ts, hapticsDismissedByUser = userDismissed)
            }
            else -> EventInfo(eid, ts)
        }
    }

    /**
     * Parse 0x31 METADATA sync marker (`inner[2]`: 1=start, 2=end+8B trim token, 3=complete).
     * Byte-verified on Gen4 & Gen5:
     *  - `inner[3..6]`  u32 LE strapClockEpoch
     *  - `inner[9..12]` u32 LE expectedPacketCount
     *  - `inner[13..20]` 8-byte continuation/trim token `[u32 trim_page][u32 wrap_count]`
     *    echoed VERBATIM in `CMD_HISTORICAL_RESULT (0x17)`!
     */
    fun parseSyncMeta(inner: ByteArray): SyncMetaEvent? {
        if (inner.size < 3 || (inner[0].toInt() and 0xFF) != WhoopCommands.PKT_METADATA) return null
        return when (inner[2].toInt() and 0xFF) {
            1 -> SyncMetaEvent.HistoryStart
            2 -> {
                if (inner.size < 21) return null
                val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
                val rawClock = bb.getInt(3).toLong() and 0xFFFFFFFFL
                val strapClock = rawClock.takeIf { it in 1_700_000_000L..4_102_444_800L }
                val expectedCount = bb.getInt(9).toLong() and 0xFFFFFFFFL
                val token = inner.copyOfRange(13, 21)
                SyncMetaEvent.HistoryEnd(
                    token8 = token,
                    expectedPacketCount = expectedCount,
                    strapClockEpoch = strapClock
                )
            }
            3 -> SyncMetaEvent.HistoryComplete
            else -> null
        }
    }

    private fun readCString(b: ByteArray, start: Int, end: Int): String {
        val sb = StringBuilder()
        for (i in start until minOf(end, b.size)) {
            val c = b[i].toInt() and 0xFF
            if (c == 0) break
            if (c in 0x20..0x7E) sb.append(c.toChar()) else return ""
        }
        return sb.toString()
    }
}
