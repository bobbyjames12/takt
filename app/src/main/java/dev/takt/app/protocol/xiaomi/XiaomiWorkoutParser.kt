package dev.takt.app.protocol.xiaomi

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Verified binary parsers for Redmi Watch 5/6 family (HyperOS / Vela) workout files:
 *  - 7-byte XiaomiActivityFileId + IEEE CRC-32 file verification
 *  - Outdoor Running / Walking / Trail V2 (subtype 0x16, v5/v6/v9)
 *  - Treadmill (subtype 0x03, v9..v13)
 *  - Pool Swimming (subtype 0x09, v6..v8 + variable lap-block details v3 + SWOLF)
 *  - Outdoor Cycling (subtype 0x17), Freestyle / Strength / HIIT / Rowing / Elliptical (generic fallback)
 *  - GPS Track v1/v2/v3 + Null-Island guard
 *  - Per-second dynamic nibble-bitmap Details (v5/v8) + 1 km split computation
 */
object XiaomiWorkoutParser {

    const val TYPE_ACTIVITY = 0
    const val TYPE_SPORTS = 1

    const val DETAIL_DETAILS = 0
    const val DETAIL_SUMMARY = 1
    const val DETAIL_GPS_TRACK = 2

    const val SUBTYPE_TREADMILL = 0x03
    const val SUBTYPE_INDOOR_CYCLING = 0x07
    const val SUBTYPE_FREESTYLE = 0x08
    const val SUBTYPE_POOL_SWIMMING = 0x09
    const val SUBTYPE_ELLIPTICAL = 0x0B
    const val SUBTYPE_ROWING = 0x0D
    const val SUBTYPE_JUMP_ROPE = 0x0E
    const val SUBTYPE_HIIT = 0x10
    const val SUBTYPE_OUTDOOR_RUN_WALK_V2 = 0x16
    const val SUBTYPE_OUTDOOR_CYCLING = 0x17

    data class ActivityFileId(
        val raw7: ByteArray,
        val timestampSec: Long,
        val timezoneQuarterHours: Int,
        val version: Int,
        val type: Int,
        val subtype: Int,
        val detailType: Int
    ) : Comparable<ActivityFileId> {
        val isSport: Boolean get() = type == TYPE_SPORTS

        /** Sort chronologically, then SUMMARY(1) -> DETAILS(0) -> GPS(2) per workout */
        override fun compareTo(other: ActivityFileId): Int {
            val tCmp = timestampSec.compareTo(other.timestampSec)
            if (tCmp != 0) return tCmp
            val orderA = detailSortOrder(detailType)
            val orderB = detailSortOrder(other.detailType)
            return orderA.compareTo(orderB)
        }

        override fun equals(other: Any?): Boolean =
            other is ActivityFileId && raw7.contentEquals(other.raw7)

        override fun hashCode(): Int = raw7.contentHashCode()

        private fun detailSortOrder(dt: Int): Int = when (dt) {
            DETAIL_SUMMARY -> 0
            DETAIL_DETAILS -> 1
            DETAIL_GPS_TRACK -> 2
            else -> 3
        }

        companion object {
            fun parse(bytes: ByteArray, offset: Int = 0): ActivityFileId {
                require(offset + 7 <= bytes.size)
                val raw = bytes.copyOfRange(offset, offset + 7)
                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val ts = bb.int.toLong() and 0xFFFFFFFFL
                val tz = raw[4].toInt()
                val ver = raw[5].toInt() and 0xFF
                val flags = raw[6].toInt() and 0xFF
                return ActivityFileId(
                    raw7 = raw,
                    timestampSec = ts,
                    timezoneQuarterHours = tz,
                    version = ver,
                    type = (flags ushr 7) and 1,
                    subtype = (flags and 0x7F) ushr 2,
                    detailType = flags and 0x03
                )
            }

            fun parseList(concatenated: ByteArray): List<ActivityFileId> {
                val count = concatenated.size / 7
                return List(count) { i -> parse(concatenated, i * 7) }
            }
        }
    }

    enum class SportKind(val labelRu: String) {
        OUTDOOR_RUN("Бег на улице"),
        TRAIL_RUN("Трейлраннинг"),
        TREADMILL("Беговая дорожка"),
        POOL_SWIM("Плавание в бассейне"),
        OPEN_WATER_SWIM("Открытая вода"),
        OUTDOOR_CYCLING("Велосипед"),
        INDOOR_CYCLING("Велотренажёр"),
        WALKING("Ходьба"),
        HIKING("Поход"),
        STRENGTH("Силовая"),
        HIIT("HIIT"),
        ROWING("Гребля"),
        ELLIPTICAL("Эллипс"),
        OTHER("Тренировка");

        companion object {
            fun fromXiaomiCode(code: Int, fallbackSubtype: Int): SportKind = when (code) {
                1 -> OUTDOOR_RUN
                2, 15 -> WALKING
                3, 4 -> HIKING
                5 -> TRAIL_RUN
                6 -> OUTDOOR_CYCLING
                7 -> INDOOR_CYCLING
                8 -> TREADMILL
                9 -> POOL_SWIM
                10 -> OPEN_WATER_SWIM
                12 -> ELLIPTICAL
                13 -> ROWING
                16 -> HIIT
                17, 25 -> STRENGTH
                else -> fromSubtype(fallbackSubtype)
            }

            fun fromSubtype(subtype: Int): SportKind = when (subtype) {
                SUBTYPE_OUTDOOR_RUN_WALK_V2 -> OUTDOOR_RUN
                SUBTYPE_TREADMILL -> TREADMILL
                SUBTYPE_POOL_SWIMMING -> POOL_SWIM
                SUBTYPE_OUTDOOR_CYCLING -> OUTDOOR_CYCLING
                SUBTYPE_INDOOR_CYCLING -> INDOOR_CYCLING
                SUBTYPE_ELLIPTICAL -> ELLIPTICAL
                SUBTYPE_ROWING -> ROWING
                SUBTYPE_HIIT -> HIIT
                SUBTYPE_FREESTYLE -> STRENGTH
                else -> OTHER
            }
        }
    }

    data class GpsPoint(
        val timestampSec: Long,
        val lat: Double,
        val lon: Double,
        val altitudeMeters: Float? = null,
        val speedMps: Float? = null,
        val accuracyMeters: Float? = null,
        val heartRate: Int? = null,
        val cadenceSpm: Int? = null,
        val paceSecPerKm: Int? = null
    )

    data class KmSplit(
        val kmIndex: Int,
        val distanceMeters: Int,
        val durationSec: Int,
        val paceSecPerKm: Int,
        val avgHr: Int?,
        val avgCadence: Int?
    )

    data class SwimLap(
        val lapIndex: Int,
        val durationSec: Int,
        val strokes: Int,
        val swolf: Int,
        val styleRu: String,
        val avgHr: Int?
    )

    data class ParsedWorkoutSummary(
        val fileId: ActivityFileId,
        val sportKind: SportKind,
        val startTimeSec: Long,
        val endTimeSec: Long,
        val activeSeconds: Int,
        val distanceMeters: Int,
        val calories: Int,
        val avgPaceSecPerKm: Int?,
        val bestPaceSecPerKm: Int?,
        val avgHr: Int?,
        val maxHr: Int?,
        val minHr: Int?,
        val steps: Int?,
        val avgCadenceSpm: Int?,
        val avgStrideCm: Int?,
        val aerobicEffect: Float?,
        val anaerobicEffect: Float?,
        val vo2Max: Int?,
        val hrZoneSeconds: IntArray, // [Z1..Z5]
        // Swimming-specific
        val poolLengthMeters: Int? = null,
        val swimLaps: Int? = null,
        val totalStrokes: Int? = null,
        val avgSwolf: Int? = null,
        val avgStrokeRate: Int? = null,
        val swimStyleRu: String? = null
    )

    data class DetailSecond(
        val timestampSec: Long,
        val hr: Int?,
        val steps: Int,
        val distanceDm: Int,
        val cadence: Int?,
        val paceSecPerKm: Int?,
        val kmReached: Boolean
    )

    /** Verify standard IEEE CRC-32 stored in the last 4 LE bytes over [0 .. len-5] */
    fun verifyFileCrc32(rawFile: ByteArray): Boolean {
        if (rawFile.size < 13) return false
        val crc = CRC32()
        crc.update(rawFile, 0, rawFile.size - 4)
        val stored = ByteBuffer.wrap(rawFile, rawFile.size - 4, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        return crc.value == stored
    }

    /** Parse Summary binary file for Outdoor Run/Walk V2, Treadmill, Pool Swimming, or generic sport */
    fun parseSummary(rawFile: ByteArray): ParsedWorkoutSummary? {
        if (rawFile.size < 20 || !verifyFileCrc32(rawFile)) return null
        val fileId = ActivityFileId.parse(rawFile, 0)
        val payloadEnd = rawFile.size - 4
        val bb = ByteBuffer.wrap(rawFile, 8, payloadEnd - 8).order(ByteOrder.LITTLE_ENDIAN)

        return when (fileId.subtype) {
            SUBTYPE_OUTDOOR_RUN_WALK_V2 -> parseOutdoorRunWalkV2Summary(fileId, bb)
            SUBTYPE_POOL_SWIMMING -> parsePoolSwimSummary(fileId, bb)
            SUBTYPE_TREADMILL -> parseTreadmillSummary(fileId, bb)
            else -> parseGenericSportSummary(fileId, bb)
        }
    }

    private fun parseOutdoorRunWalkV2Summary(
        fileId: ActivityFileId,
        bb: ByteBuffer
    ): ParsedWorkoutSummary? {
        val headerSize = when {
            fileId.version >= 9 -> 13
            fileId.version >= 5 -> 9
            fileId.version == 4 -> 7
            fileId.version == 2 -> 6
            else -> 5
        }
        if (bb.remaining() < headerSize + 36) return null
        bb.skip(headerSize)

        val workoutCode = bb.u16()
        val sport = SportKind.fromXiaomiCode(workoutCode, fileId.subtype)
        val start = bb.u32()
        val end = bb.u32()
        val activeSec = bb.i32().coerceAtLeast(1)
        bb.skip(4) // validDuration
        val distM = bb.i32().coerceAtLeast(0)
        val calTotal = bb.u16()
        val calBurnt = bb.u16()

        var paceAvg: Int? = null
        var paceBest: Int? = null
        if (fileId.version >= 5 && bb.remaining() >= 20) {
            paceAvg = bb.i32().takeIf { it in 120..1800 }
            paceBest = bb.i32().takeIf { it in 120..1800 } // fastest pace (smallest sec/km)
            bb.i32() // paceWorst (slowest pace, largest sec/km)
            bb.float // speedAvgKmh
            bb.float // speedMaxKmh
        }

        val steps = if (bb.remaining() >= 4) bb.i32().takeIf { it > 0 } else null
        var strideCm: Int? = null
        var cadenceAvg: Int? = null
        if (fileId.version >= 5 && bb.remaining() >= 6) {
            strideCm = bb.u16().takeIf { it in 35..250 }
            cadenceAvg = bb.u16().takeIf { it in 60..240 }
            bb.u16() // cadenceMax
        }

        val hrAvg = if (bb.remaining() >= 3) bb.u8().takeIf { it in 35..230 } else null
        val hrMax = if (bb.remaining() >= 2) bb.u8().takeIf { it in 35..230 } else null
        val hrMin = if (bb.remaining() >= 1) bb.u8().takeIf { it in 35..230 } else null

        var aerobic: Float? = null
        var anaerobic: Float? = null
        var vo2: Int? = null
        val zones = IntArray(5)

        if (bb.remaining() >= 20 + 4 + 1 + 4 + 1 + 1 + 2 + 2 + 1 + 20) {
            bb.skip(20) // altitude / elevation block
            aerobic = bb.float.takeIf { it.isFinite() && it in 0f..5.5f }
            bb.skip(1)
            anaerobic = bb.float.takeIf { it.isFinite() && it in 0f..5.5f }
            bb.skip(if (fileId.version >= 9) 6 else 1)
            if (bb.remaining() >= 26) {
                vo2 = bb.u8().takeIf { it in 20..90 }
                bb.skip(2)
                bb.u16() // recoveryTimeHours
                bb.skip(1)
                val z5 = bb.i32().coerceAtLeast(0)
                val z4 = bb.i32().coerceAtLeast(0)
                val z3 = bb.i32().coerceAtLeast(0)
                val z2 = bb.i32().coerceAtLeast(0)
                val z1 = bb.i32().coerceAtLeast(0)
                zones[0] = z1; zones[1] = z2; zones[2] = z3; zones[3] = z4; zones[4] = z5
            }
        }

        val computedPace = paceAvg ?: if (distM >= 100) ((activeSec * 1000.0) / distM).roundToInt() else null
        return ParsedWorkoutSummary(
            fileId = fileId,
            sportKind = sport,
            startTimeSec = if (start > 1_500_000_000L) start else fileId.timestampSec,
            endTimeSec = if (end > start) end else fileId.timestampSec + activeSec,
            activeSeconds = activeSec,
            distanceMeters = distM,
            calories = maxOf(calTotal, calBurnt),
            avgPaceSecPerKm = computedPace,
            bestPaceSecPerKm = paceBest,
            avgHr = hrAvg,
            maxHr = hrMax,
            minHr = hrMin,
            steps = steps,
            avgCadenceSpm = cadenceAvg,
            avgStrideCm = strideCm,
            aerobicEffect = aerobic,
            anaerobicEffect = anaerobic,
            vo2Max = vo2,
            hrZoneSeconds = zones
        )
    }

    private fun parsePoolSwimSummary(
        fileId: ActivityFileId,
        bb: ByteBuffer
    ): ParsedWorkoutSummary? {
        val headerSize = when {
            fileId.version >= 8 -> 8
            fileId.version == 7 -> 5
            else -> 4
        }
        if (bb.remaining() < headerSize + 18) return null
        bb.skip(headerSize)

        val start = bb.u32()
        val end = bb.u32()
        val activeSec = bb.i32().coerceAtLeast(1)
        val distM = bb.i32().coerceAtLeast(0)
        val calBurnt = bb.u16()

        var paceAvg: Int? = null
        var paceMin: Int? = null
        if (fileId.version >= 7 && bb.remaining() >= 12) {
            paceAvg = bb.i32().takeIf { it in 60..3600 }
            bb.i32() // paceMax
            paceMin = bb.i32().takeIf { it in 60..3600 }
        }
        var strokes: Int? = null
        var styleRu: String? = null
        var strokeRateAvg: Int? = null
        var laps: Int? = null
        var swolfAvg: Int? = null
        var poolLen: Int? = null
        var calTotal = calBurnt

        if (bb.remaining() >= 14) {
            bb.skip(1)
            bb.u16() // recoveryTimeHours
            strokes = bb.u16().takeIf { it > 0 }
            val styleCode = bb.u8()
            // NOTE: Xiaomi firmware genuinely uses DIFFERENT swim style enums in Summary vs Lap Details
            // (confirmed in Gadgetbridge XiaomiSimpleActivityParser.java vs WorkoutDetailsParser.java).
            // Summary: 1=Брасс, 2=Кроль, 3=На спине, 4=Баттерфляй. Do NOT unify with parsePoolSwimLaps!
            styleRu = when (styleCode) {
                1 -> "Брасс"
                2 -> "Кроль"
                3 -> "На спине"
                4 -> "Баттерфляй"
                else -> "Комплекс"
            }
            if (fileId.version >= 7 && bb.remaining() >= 2) {
                strokeRateAvg = bb.u8().takeIf { it > 0 }
                bb.u8() // maxStrokeRate
            }
            if (bb.remaining() >= 7) {
                laps = bb.u16().takeIf { it > 0 }
                swolfAvg = bb.u16().takeIf { it in 10..200 }
                bb.u16() // minSwolf
                poolLen = bb.u8().takeIf { it in 10..100 }
            }
            if (bb.remaining() >= 2) {
                calTotal = maxOf(calTotal, bb.u16())
            }
        }

        return ParsedWorkoutSummary(
            fileId = fileId,
            sportKind = SportKind.POOL_SWIM,
            startTimeSec = if (start > 1_500_000_000L) start else fileId.timestampSec,
            endTimeSec = if (end > start) end else fileId.timestampSec + activeSec,
            activeSeconds = activeSec,
            distanceMeters = distM,
            calories = calTotal,
            avgPaceSecPerKm = paceAvg,
            bestPaceSecPerKm = paceMin,
            avgHr = null,
            maxHr = null,
            minHr = null,
            steps = null,
            avgCadenceSpm = null,
            avgStrideCm = null,
            aerobicEffect = null,
            anaerobicEffect = null,
            vo2Max = null,
            hrZoneSeconds = IntArray(5),
            poolLengthMeters = poolLen,
            swimLaps = laps,
            totalStrokes = strokes,
            avgSwolf = swolfAvg,
            avgStrokeRate = strokeRateAvg,
            swimStyleRu = styleRu
        )
    }

    private fun parseTreadmillSummary(
        fileId: ActivityFileId,
        bb: ByteBuffer
    ): ParsedWorkoutSummary? {
        val headerSize = when {
            fileId.version >= 13 -> 12
            fileId.version >= 11 -> 9
            fileId.version == 10 -> 8
            else -> 6
        }
        if (bb.remaining() < headerSize + 18) return null
        bb.skip(headerSize)

        val start = bb.u32()
        val end = bb.u32()
        val activeSec = bb.i32().coerceAtLeast(1)
        val distM = bb.i32().coerceAtLeast(0)
        val calBurnt = bb.u16()
        var paceAvg: Int? = null
        var paceMin: Int? = null
        if (fileId.version >= 10 && bb.remaining() >= 12) {
            paceAvg = bb.i32().takeIf { it in 120..1800 }
            bb.i32()
            paceMin = bb.i32().takeIf { it in 120..1800 }
        }
        val steps = if (bb.remaining() >= 4) bb.i32().takeIf { it > 0 } else null
        var strideCm: Int? = null
        var cadenceAvg: Int? = null
        if (fileId.version >= 10 && bb.remaining() >= 6) {
            strideCm = bb.u16().takeIf { it in 35..250 }
            cadenceAvg = bb.u16().takeIf { it in 60..240 }
            bb.u16()
        }
        val hrAvg = if (bb.remaining() >= 3) bb.u8().takeIf { it in 35..230 } else null
        val hrMax = if (bb.remaining() >= 2) bb.u8().takeIf { it in 35..230 } else null
        val hrMin = if (bb.remaining() >= 1) bb.u8().takeIf { it in 35..230 } else null

        return ParsedWorkoutSummary(
            fileId = fileId,
            sportKind = SportKind.TREADMILL,
            startTimeSec = if (start > 1_500_000_000L) start else fileId.timestampSec,
            endTimeSec = if (end > start) end else fileId.timestampSec + activeSec,
            activeSeconds = activeSec,
            distanceMeters = distM,
            calories = calBurnt,
            avgPaceSecPerKm = paceAvg ?: if (distM >= 100) ((activeSec * 1000.0) / distM).roundToInt() else null,
            bestPaceSecPerKm = paceMin,
            avgHr = hrAvg,
            maxHr = hrMax,
            minHr = hrMin,
            steps = steps,
            avgCadenceSpm = cadenceAvg,
            avgStrideCm = strideCm,
            aerobicEffect = null,
            anaerobicEffect = null,
            vo2Max = null,
            hrZoneSeconds = IntArray(5)
        )
    }

    private fun parseGenericSportSummary(
        fileId: ActivityFileId,
        bb: ByteBuffer
    ): ParsedWorkoutSummary? {
        // Fallback summary for Cycling / Strength / HIIT / Rowing / Elliptical / Any Watch Workout
        val headerSize = when {
            fileId.version >= 8 -> 8
            fileId.version >= 5 -> 6
            else -> 4
        }
        if (bb.remaining() < headerSize + 14) return null
        bb.skip(headerSize)
        val firstWord = bb.u32()
        val hasTypePrefix = firstWord < 1_500_000_000L
        val sport = if (hasTypePrefix) {
            SportKind.fromXiaomiCode((firstWord and 0xFFFFL).toInt(), fileId.subtype)
        } else {
            SportKind.fromSubtype(fileId.subtype)
        }
        val start = if (hasTypePrefix && bb.remaining() >= 4) bb.u32() else firstWord
        val end = if (bb.remaining() >= 4) bb.u32() else start + 1800
        val activeSec = if (bb.remaining() >= 4) bb.i32().coerceAtLeast(1) else (end - start).toInt().coerceAtLeast(1)
        val cal = if (bb.remaining() >= 2) bb.u16() else 0

        return ParsedWorkoutSummary(
            fileId = fileId,
            sportKind = sport,
            startTimeSec = if (start > 1_500_000_000L) start else fileId.timestampSec,
            endTimeSec = if (end > start) end else fileId.timestampSec + activeSec,
            activeSeconds = activeSec,
            distanceMeters = 0,
            calories = cal,
            avgPaceSecPerKm = null,
            bestPaceSecPerKm = null,
            avgHr = null,
            maxHr = null,
            minHr = null,
            steps = null,
            avgCadenceSpm = null,
            avgStrideCm = null,
            aerobicEffect = null,
            anaerobicEffect = null,
            vo2Max = null,
            hrZoneSeconds = IntArray(5)
        )
    }

    /** Parse GPS Track binary file (detailType = 2, v1=12B, v2=18B, v3=26B per point) */
    fun parseGpsTrack(rawFile: ByteArray): List<GpsPoint> {
        if (rawFile.size <= 16 || !verifyFileCrc32(rawFile)) return emptyList()
        val fileId = ActivityFileId.parse(rawFile, 0)
        val pointSize = when (fileId.version) {
            1 -> 12
            2 -> 18
            else -> 26
        }
        val dataStart = 9 // 7B fileId + 1B 0x00 + 1B header
        val dataEnd = rawFile.size - 4
        if (dataEnd - dataStart < pointSize) return emptyList()

        val bb = ByteBuffer.wrap(rawFile, dataStart, dataEnd - dataStart).order(ByteOrder.LITTLE_ENDIAN)
        val points = mutableListOf<GpsPoint>()
        while (bb.remaining() >= pointSize) {
            val ts = bb.u32()
            val lon = bb.float.toDouble()
            val lat = bb.float.toDouble()
            var acc: Float? = null
            var speed: Float? = null
            var alt: Float? = null
            if (pointSize >= 18) {
                acc = bb.float.takeIf { it.isFinite() }
                val packed = bb.u16()
                speed = ((packed and 0xFFF0) ushr 4) / 10.0f
            }
            if (pointSize >= 26) {
                alt = bb.float.takeIf { it.isFinite() && abs(it) < 10000f }
                bb.float // hdop
            }
            // Null-Island & range guard
            if (lat in -90.0..90.0 && lon in -180.0..180.0 && (abs(lat) > 0.001 || abs(lon) > 0.001)) {
                points.add(GpsPoint(ts, lat, lon, alt, speed, acc))
            }
        }
        return points
    }

    /** Parse Outdoor Running/Walking per-second Details (subtype 0x16, v5/v8 nibble bitmap) */
    fun parseOutdoorDetails(rawFile: ByteArray): List<DetailSecond> {
        if (rawFile.size < 30 || !verifyFileCrc32(rawFile)) return emptyList()
        val fileId = ActivityFileId.parse(rawFile, 0)
        if (fileId.subtype != SUBTYPE_OUTDOOR_RUN_WALK_V2) return emptyList()

        val bitmapSize = if (fileId.version >= 8) 7 else 5
        val groupCount = if (fileId.version >= 8) 13 else 9
        val segHeaderSize = if (fileId.version >= 8) 27 else 17
        val groupBytes = intArrayOf(1, 1, 1, 1, 1, 4, 1, 1, 2, 2, 2, 2, 2)

        val payloadEnd = rawFile.size - 4
        if (8 + bitmapSize + segHeaderSize > payloadEnd) return emptyList()

        val present = BooleanArray(groupCount) { g ->
            val byteVal = rawFile[8 + g / 2].toInt() and 0xFF
            val nibble = if (g % 2 == 0) (byteVal ushr 4) and 0x0F else byteVal and 0x0F
            (nibble and 0x08) != 0
        }
        val recordSize = (0 until groupCount).sumOf { if (present[it]) groupBytes[it] else 0 }
        if (recordSize <= 0) return emptyList()

        val bb = ByteBuffer.wrap(rawFile, 8 + bitmapSize, payloadEnd - (8 + bitmapSize))
            .order(ByteOrder.LITTLE_ENDIAN)
        val out = mutableListOf<DetailSecond>()

        while (bb.remaining() >= segHeaderSize) {
            val segStartPos = bb.position()
            bb.skip(4)
            val count = bb.i32()
            val startTs = bb.u32()
            if (count <= 0 || count > 86400 || startTs < 1_500_000_000L) break
            bb.position(segStartPos + segHeaderSize)

            for (i in 0 until count) {
                if (bb.remaining() < recordSize) break
                var steps = 0
                var hr: Int? = null
                var kmReached = false
                var distDm = 0
                var cadence: Int? = null
                var pace: Int? = null

                for (g in 0 until groupCount) {
                    if (!present[g]) continue
                    when (g) {
                        0 -> { val b = bb.u8(); steps = b and 0x0F }
                        1 -> hr = bb.u8().takeIf { it in 35..230 }
                        2 -> kmReached = (bb.u8() and 0x80) != 0
                        3 -> distDm = bb.u8()
                        4 -> bb.u8() // strideCm
                        5 -> bb.skip(4)
                        6 -> bb.skip(1)
                        7 -> cadence = bb.u8().takeIf { it in 60..240 }
                        8 -> pace = bb.u16().takeIf { it in 120..1800 }
                        else -> bb.skip(groupBytes[g])
                    }
                }
                out.add(DetailSecond(startTs + i, hr, steps, distDm, cadence, pace, kmReached))
            }
        }
        return out
    }

    /** Parse Pool Swimming variable lap-block Details (subtype 0x09, v3) */
    fun parsePoolSwimLaps(rawFile: ByteArray): List<SwimLap> {
        if (rawFile.size < 30 || !verifyFileCrc32(rawFile)) return emptyList()
        val fileId = ActivityFileId.parse(rawFile, 0)
        if (fileId.subtype != SUBTYPE_POOL_SWIMMING) return emptyList()
        val payloadEnd = rawFile.size - 4
        val startTs = fileId.timestampSec
        if (startTs < 1_500_000_000L) return emptyList()

        // Discover block offsets starting with 15 (firstLapStartTs) then scanning offset >= 20
        val offsets = mutableListOf(15)
        var scan = 20
        while (scan + 4 <= payloadEnd) {
            val candidate = ByteBuffer.wrap(rawFile, scan, 4).order(ByteOrder.LITTLE_ENDIAN)
                .int.toLong() and 0xFFFFFFFFL
            if (candidate in startTs..(startTs + 7200) && scan - offsets.last() >= 4) {
                offsets.add(scan)
                scan += 4
            } else {
                scan++
            }
        }
        if (offsets.size < 2) return emptyList()

        var curStart = ByteBuffer.wrap(rawFile, 15, 4).order(ByteOrder.LITTLE_ENDIAN)
            .int.toLong() and 0xFFFFFFFFL
        val laps = mutableListOf<SwimLap>()

        for (idx in 1 until offsets.size) {
            val blockStart = offsets[idx]
            val blockEnd = if (idx + 1 < offsets.size) offsets[idx + 1] else payloadEnd
            val size = blockEnd - blockStart
            if (size == 10) continue // wall rest block; keep curStart unchanged
            if (size < 9) continue

            val lapEnd = ByteBuffer.wrap(rawFile, blockStart, 4).order(ByteOrder.LITTLE_ENDIAN)
                .int.toLong() and 0xFFFFFFFFL
            val durSec = (lapEnd - curStart).toInt().coerceIn(5, 600)
            curStart = lapEnd
            val styleCode = rawFile[blockStart + 4].toInt() and 0xFF
            // NOTE: Lap Details genuinely differ from Summary enum
            // (confirmed in Gadgetbridge WorkoutDetailsParser.java: 1=freestyle, 2=backstroke, 3=breaststroke, 4=butterfly).
            val styleRu = when (styleCode) {
                1 -> "Кроль"
                2 -> "На спине"
                3 -> "Брасс"
                4 -> "Баттерфляй"
                else -> "Комплекс"
            }
            val strokes = rawFile[blockStart + 7].toInt() and 0xFF

            // Locate first valid contiguous HR run (>= 10 consecutive bytes in 60..220 bpm) and average ONLY that run
            var hrSum = 0
            var hrCount = 0
            var runStart = -1
            var bestStart = -1
            var bestEnd = -1
            val limit = blockEnd - 1
            for (p in blockStart + 8 until limit) {
                val b = rawFile[p].toInt() and 0xFF
                if (b in 60..220) {
                    if (runStart < 0) runStart = p
                } else {
                    if (runStart >= 0 && p - runStart >= 10) {
                        bestStart = runStart
                        bestEnd = p
                        break
                    }
                    runStart = -1
                }
            }
            if (bestStart < 0 && runStart >= 0 && limit - runStart >= 10) {
                bestStart = runStart
                bestEnd = limit
            }
            if (bestStart >= 0) {
                for (p in bestStart until bestEnd) {
                    hrSum += (rawFile[p].toInt() and 0xFF)
                    hrCount++
                }
            }

            laps.add(
                SwimLap(
                    lapIndex = laps.size + 1,
                    durationSec = durSec,
                    strokes = strokes,
                    swolf = durSec + strokes,
                    styleRu = styleRu,
                    avgHr = if (hrCount > 0) hrSum / hrCount else null
                )
            )
        }
        return laps
    }

    /** Merge GPS track with per-second Details & compute 1 km splits */
    fun mergeTrackAndComputeSplits(
        gps: List<GpsPoint>,
        details: List<DetailSecond>
    ): Pair<List<GpsPoint>, List<KmSplit>> {
        val detailByTs = details.associateBy { it.timestampSec }
        val merged = gps.map { pt ->
            val d = detailByTs[pt.timestampSec]
            if (d != null) {
                pt.copy(
                    heartRate = d.hr ?: pt.heartRate,
                    cadenceSpm = d.cadence ?: pt.cadenceSpm,
                    paceSecPerKm = d.paceSecPerKm ?: pt.paceSecPerKm
                )
            } else pt
        }

        // Compute per-kilometer splits using a single authoritative trigger (either GPS `kmReached` flags
        // when present, OR pedometer `accDistDm >= 10_000` with remainder carryover) so double-firing never
        // produces phantom 0:30/km micro-splits or 50:00/km missing-distance splits.
        val hasGpsKmFlags = details.any { it.kmReached }
        val splits = mutableListOf<KmSplit>()
        var kmIdx = 1
        var accDistDm = 0
        var accSec = 0
        var hrSum = 0; var hrCnt = 0
        var cadSum = 0; var cadCnt = 0

        for (d in details) {
            accDistDm += d.distanceDm
            accSec += 1
            d.hr?.let { hrSum += it; hrCnt++ }
            d.cadence?.let { cadSum += it; cadCnt++ }

            val trigger = if (hasGpsKmFlags) d.kmReached && accSec >= 60 else accDistDm >= 10_000
            if (trigger) {
                val distM = if (hasGpsKmFlags) {
                    if (accDistDm in 7_000..13_000) accDistDm / 10 else 1000
                } else {
                    1000
                }
                val pace = ((accSec * 1000.0) / distM).roundToInt()
                splits.add(
                    KmSplit(
                        kmIndex = kmIdx++,
                        distanceMeters = distM,
                        durationSec = accSec,
                        paceSecPerKm = pace,
                        avgHr = if (hrCnt > 0) hrSum / hrCnt else null,
                        avgCadence = if (cadCnt > 0) cadSum / cadCnt else null
                    )
                )
                accDistDm = if (hasGpsKmFlags) 0 else (accDistDm - 10_000).coerceAtLeast(0)
                accSec = 0; hrSum = 0; hrCnt = 0; cadSum = 0; cadCnt = 0
            }
        }
        if (accDistDm >= 1500 && accSec >= 30) {
            val distM = accDistDm / 10
            val pace = ((accSec * 1000.0) / distM).roundToInt()
            splits.add(
                KmSplit(
                    kmIndex = kmIdx,
                    distanceMeters = distM,
                    durationSec = accSec,
                    paceSecPerKm = pace,
                    avgHr = if (hrCnt > 0) hrSum / hrCnt else null,
                    avgCadence = if (cadCnt > 0) cadSum / cadCnt else null
                )
            )
        }
        return merged to splits
    }

    /** Compute cumulative elevation gain (m) with 3-point smoothing & 3.0m hysteresis noise filter */
    fun computeElevationGainMeters(gps: List<GpsPoint>): Int? {
        val alts = gps.mapNotNull { it.altitudeMeters?.takeIf { a -> a.isFinite() && a in -400f..9000f } }
        if (alts.size < 3) return null
        val smoothed = FloatArray(alts.size) { i ->
            when (i) {
                0 -> (alts[0] + alts[1]) / 2f
                alts.lastIndex -> (alts[i - 1] + alts[i]) / 2f
                else -> (alts[i - 1] + alts[i] + alts[i + 1]) / 3f
            }
        }
        var anchor = smoothed[0]
        var gain = 0f
        val hysteresis = 3.0f
        for (i in 1 until smoothed.size) {
            val a = smoothed[i]
            if (a >= anchor + hysteresis) {
                gain += (a - anchor)
                anchor = a
            } else if (a <= anchor - hysteresis) {
                anchor = a
            }
        }
        return gain.roundToInt().coerceAtLeast(0)
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
    private fun ByteBuffer.i32(): Int = int
    private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFFFFFFL
    private fun ByteBuffer.skip(n: Int) { position((position() + n).coerceAtMost(limit())) }
}
