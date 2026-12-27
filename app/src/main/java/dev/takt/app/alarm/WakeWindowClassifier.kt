package dev.takt.app.alarm

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.PureRrSleepNetEngine
import dev.takt.app.compute.sleep.SleepFeatureExtractor
import dev.takt.app.compute.strain.WearSiteProfile
import dev.takt.app.compute.strain.WhoopWearSite
import kotlin.math.abs

enum class LiveWakeStage { WARMING_UP, AWAKE, LIGHT, DEEP, REM }

data class AlarmNightBaseline(
    val quietHrBpm: Double,
    /** Nullable: null when no trustworthy WHOOP_1HZ HRV exists (NEVER 0.0 and NEVER WHOOP_EXPORT!). */
    val quietHrvMs: Double?,
    val source: String, // "TONIGHT_DB", "WHOOP_1HZ_14D", "FALLBACK"
    /** Optional trailing 1Hz sleep context (up to 7h) powering live PureRrSleepNetEngine inference. */
    val sleepContextSamples: List<OneHzSample> = emptyList()
)

data class WakeDecision(
    val shouldTrigger: Boolean,
    val stage: LiveWakeStage,
    val reasonRu: String? = null,
    val bufferElapsedSec: Int = 0
)

/**
 * 4-state physiological Smart Alarm classifier (AWAKE / LIGHT / DEEP / REM).
 *
 * Key safety & accuracy guarantees:
 *  1. Rejects off-wrist (`wearing == false`) and implausible HR (`!in 30..180`); IMU samples are
 *     time-indexed and expire after 300 s so stale movement never hangs in the buffer.
 *  2. Instant Awake Safety: sustained wake-up movement (>= 2.2× threshold for >= 15/20 s + HR >= +10 bpm)
 *     triggers immediately even during the 4-minute warm-up.
 *  3. Physiological staging requires >= 240 s warm-up span & >= 180 valid HR seconds before any
 *     sleep-stage decision (evaluated every 15 s on the latest 180 s window).
 *  4. Explicitly suppresses BOTH `DEEP` (very low stable HR + high RMSSD / strong RSA) AND `REM`
 *     (muscle atonia + phasic HR irregularity + suppressed RMSSD/RSA), waking strictly on `AWAKE`
 *     or confirmed `LIGHT` sleep / post-REM micro-arousal transitions.
 */
class WakeWindowClassifier(
    private val baseline: AlarmNightBaseline,
    private val wearProfile: WearSiteProfile = WhoopWearSite.RIGHT_WRIST.profile(),
    private val sensitivity: Float = 1.0f,
    private val windowDeadlineEpochSec: Long = Long.MAX_VALUE
) {
    private data class TimedHr(val epochSec: Long, val hrBpm: Int, val rrMs: List<Int>)
    private data class TimedMotion(val epochSec: Long, var motionG: Float)

    private val hrWindow = ArrayDeque<TimedHr>(320)
    private val imuWindow = ArrayDeque<TimedMotion>(320)
    private val liveTailForNn = ArrayDeque<OneHzSample>(3600)

    private var lastEvalEpochSec: Long = Long.MIN_VALUE
    private var lastStage: LiveWakeStage = LiveWakeStage.WARMING_UP
    private var lightStreak: Int = 0
    private var arousalStreak: Int = 0
    private var sawRecentRem: Boolean = false

    private val motionThr: Double =
        wearProfile.smartAlarmMotionThresholdG / sensitivity.coerceIn(0.5f, 2.0f).toDouble()

    /**
     * Ingest live IMU dynamic acceleration (`0x33` emits ~5 packets/sec sharing the same integer epochSec).
     * Collapses multi-Hz packets strictly into 1 Hz per-second MAX buckets so 15/20 s Instant Awake Safety
     * and 180-s motion coverage operate on true seconds (never triggering in 3 s on a single rollover!).
     */
    fun onImuSample(epochSec: Long, dynamicMotionG: Float) {
        if (!dynamicMotionG.isFinite() || dynamicMotionG < 0f || dynamicMotionG > 16f) return
        val last = imuWindow.lastOrNull()
        when {
            last != null && last.epochSec == epochSec -> {
                if (dynamicMotionG > last.motionG) last.motionG = dynamicMotionG
            }
            last != null && epochSec < last.epochSec -> {
                // Out-of-order packet within active window: merge into existing 1 Hz bucket if present
                for (i in imuWindow.lastIndex downTo 0) {
                    val item = imuWindow[i]
                    if (item.epochSec == epochSec) {
                        if (dynamicMotionG > item.motionG) item.motionG = dynamicMotionG
                        break
                    }
                    if (item.epochSec < epochSec) break
                }
            }
            else -> {
                imuWindow.addLast(TimedMotion(epochSec, dynamicMotionG))
            }
        }
        pruneOlderThan(imuWindow, epochSec - 300L) { it.epochSec }
    }

    fun onHrSample(
        epochSec: Long,
        hrBpm: Int,
        rrMs: List<Int>,
        wearing: Boolean? = true
    ): WakeDecision {
        // Off-wrist or implausible HR pauses physiological evaluation (never false-triggers)
        if (wearing == false || hrBpm !in 30..180) {
            return WakeDecision(
                shouldTrigger = false,
                stage = lastStage,
                bufferElapsedSec = currentElapsedSpanSec()
            )
        }

        hrWindow.addLast(TimedHr(epochSec, hrBpm, rrMs))
        if (baseline.sleepContextSamples.size >= 2700 &&
            (liveTailForNn.isEmpty() || epochSec > liveTailForNn.last().epochSec)
        ) {
            liveTailForNn.addLast(OneHzSample(epochSec = epochSec, hrBpm = hrBpm, rrMs = rrMs))
            pruneOlderThan(liveTailForNn, epochSec - 3600L) { it.epochSec }
        }
        pruneOlderThan(hrWindow, epochSec - 300L) { it.epochSec }
        pruneOlderThan(imuWindow, epochSec - 300L) { it.epochSec }

        val elapsedSpan = currentElapsedSpanSec()
        val baseHr = baseline.quietHrBpm.coerceIn(38.0, 95.0)

        // 1. Instant Awake Safety (works even during the 4-minute warm-up!)
        val recentImu20 = imuWindow.filter { it.epochSec >= epochSec - 20L }
        val recentHr20 = hrWindow.filter { it.epochSec >= epochSec - 20L }
        if (recentImu20.size >= 15 && recentHr20.size >= 15) {
            val strongMoveCount = recentImu20.count { it.motionG >= 2.2 * motionThr }
            val highHrCount = recentHr20.count { (it.hrBpm - baseHr) >= 10.0 }
            if (strongMoveCount >= 15 && highHrCount >= 15) {
                lastStage = LiveWakeStage.AWAKE
                return WakeDecision(
                    shouldTrigger = true,
                    stage = LiveWakeStage.AWAKE,
                    reasonRu = "Пробуждение",
                    bufferElapsedSec = elapsedSpan
                )
            }
        }

        // 2. Require >= 240 s warm-up span & >= 180 valid HR seconds before stage classification
        if (elapsedSpan < 240 || hrWindow.size < 180) {
            lastStage = LiveWakeStage.WARMING_UP
            return WakeDecision(
                shouldTrigger = false,
                stage = LiveWakeStage.WARMING_UP,
                bufferElapsedSec = elapsedSpan
            )
        }

        // Evaluate once every 15 seconds on the latest 180-second window
        if (lastEvalEpochSec != Long.MIN_VALUE && (epochSec - lastEvalEpochSec) < 15L) {
            return WakeDecision(
                shouldTrigger = false,
                stage = lastStage,
                bufferElapsedSec = elapsedSpan
            )
        }
        lastEvalEpochSec = epochSec

        return evaluateWindow180(epochSec, baseHr, elapsedSpan)
    }

    private fun evaluateWindow180(nowSec: Long, baseHr: Double, elapsedSpan: Int): WakeDecision {
        val winStart = nowSec - 180L
        val hr180 = hrWindow.filter { it.epochSec >= winStart }
        if (hr180.size < 120) {
            return WakeDecision(false, lastStage, bufferElapsedSec = elapsedSpan)
        }

        val hrs = hr180.map { it.hrBpm.toDouble() }
        val medHr180 = HrvAndStressEngine.median(hrs)
        val hrDelta = medHr180 - baseHr
        val hrStd180 = HrvAndStressEngine.stddev(hrs) ?: 0.0
        var diffSum = 0.0
        var diffCount = 0
        for (i in 1 until hr180.size) {
            if (hr180[i].epochSec - hr180[i - 1].epochSec in 1L..2L) {
                diffSum += abs(hr180[i].hrBpm - hr180[i - 1].hrBpm)
                diffCount++
            }
        }
        val hrDiffMean180 = if (diffCount >= 30) diffSum / diffCount else 0.0

        // Motion features over 30s and 180s
        val imu180 = imuWindow.filter { it.epochSec >= winStart }
        val imu30 = imuWindow.filter { it.epochSec >= nowSec - 30L }
        val hasImu = imu180.size >= 15
        val motionFrac180 = if (hasImu) imu180.count { it.motionG > motionThr }.toDouble() / imu180.size else 0.0
        val motionP90_180 = if (hasImu) {
            val s = imu180.map { it.motionG.toDouble() }.sorted()
            s[((s.size - 1) * 0.90).toInt()]
        } else 0.0
        val motionFrac30 = if (imu30.size >= 5) imu30.count { it.motionG > motionThr }.toDouble() / imu30.size else 0.0

        // Clean NN extraction via BeatQualityFilter + spectral RSA/HFnu over the 180s window
        val imuMap = imu180.associate { it.epochSec to it.motionG }
        val oneHz180 = hr180.map { h ->
            OneHzSample(
                epochSec = h.epochSec,
                hrBpm = h.hrBpm,
                rrMs = h.rrMs,
                motionG = imuMap[h.epochSec]
            )
        }
        val beatStream = BeatQualityFilter.extract(
            samples = oneHz180,
            wearProfile = wearProfile,
            mode = ExtractionMode.NOCTURNAL
        )
        val (rmssd180, validPairs) = BeatQualityFilter.computeContiguousRmssd(beatStream.beats, minPairs = 40)
        val baseHrv = baseline.quietHrvMs?.takeIf { it > 5.0 }
        val rmssdRatio = if (rmssd180 != null && validPairs >= 40 && baseHrv != null) rmssd180 / baseHrv else null

        val timedClean = beatStream.cleanBeats.map { HrvAndStressEngine.TimedBeat(it.timeMs, it.rrMs, it.rawIndex) }
        val spectral = if (timedClean.size >= 45) SleepFeatureExtractor.computeSpectralCrcAndHfNu(timedClean) else null
        val rsaSnr180 = spectral?.first
        val hfNu180 = spectral?.second

        // 1. AWAKE (trigger immediately on clear waking movement + HR rise)
        if (hasImu && motionFrac30 >= 0.35 && hrDelta >= 4.0) {
            lastStage = LiveWakeStage.AWAKE
            return WakeDecision(true, LiveWakeStage.AWAKE, "Пробуждение", elapsedSpan)
        }

        // 1b. Live Pure-RR Neural Network stage evaluation when >= 45m of tonight's sleep context exists (~5 ms!)
        val nearDeadline = (windowDeadlineEpochSec - nowSec) in 0L..300L
        if (baseline.sleepContextSamples.size >= 2700) {
            val ctxLastSec = baseline.sleepContextSamples.last().epochSec
            val combined = ArrayList<OneHzSample>(baseline.sleepContextSamples.size + liveTailForNn.size)
            combined.addAll(baseline.sleepContextSamples)
            for (s in liveTailForNn) {
                if (s.epochSec > ctxLastSec) combined.add(s)
            }
            val nnPred = PureRrSleepNetEngine.predictLatestWakeStage(combined)
            if (nnPred != null && nnPred.confidence >= 0.52f) {
                when (nnPred.stage) {
                    SleepStage.DEEP -> {
                        lastStage = LiveWakeStage.DEEP
                        lightStreak = 0
                        arousalStreak = 0
                        return WakeDecision(false, LiveWakeStage.DEEP, bufferElapsedSec = elapsedSpan)
                    }
                    SleepStage.REM -> {
                        lastStage = LiveWakeStage.REM
                        sawRecentRem = true
                        lightStreak = 0
                        arousalStreak = 0
                        return WakeDecision(false, LiveWakeStage.REM, bufferElapsedSec = elapsedSpan)
                    }
                    SleepStage.AWAKE -> {
                        lastStage = LiveWakeStage.AWAKE
                        return WakeDecision(true, LiveWakeStage.AWAKE, "Пробуждение (AI)", elapsedSpan)
                    }
                    SleepStage.LIGHT -> {
                        lastStage = LiveWakeStage.LIGHT
                        lightStreak++
                        val needed = if (sawRecentRem || nearDeadline) 1 else 2
                        if (lightStreak >= needed) {
                            val label = if (sawRecentRem) "Лёгкая фаза после REM (AI)" else "Лёгкая фаза (AI)"
                            return WakeDecision(true, LiveWakeStage.LIGHT, label, elapsedSpan)
                        }
                        return WakeDecision(false, LiveWakeStage.LIGHT, bufferElapsedSec = elapsedSpan)
                    }
                }
            }
        }

        // 2. DEEP (HARD SUPPRESS — heuristic fallback when sleep context < 45m)
        val deepMotionQuiet = !hasImu || motionFrac180 < 0.05
        val deepVagal = (rmssdRatio != null && rmssdRatio >= 1.12) ||
            (rsaSnr180 != null && hfNu180 != null && rsaSnr180 >= 3.8 && hfNu180 >= 0.52)
        if (deepMotionQuiet && hrDelta <= 2.5 && hrDiffMean180 < 1.2 && deepVagal) {
            lastStage = LiveWakeStage.DEEP
            lightStreak = 0
            arousalStreak = 0
            return WakeDecision(false, LiveWakeStage.DEEP, bufferElapsedSec = elapsedSpan)
        }

        // 3. REM (HARD SUPPRESS — muscle atonia + phasic HR irregularity + suppressed vagal/RSA!)
        val remAtonia = !hasImu || (motionFrac180 < 0.04 && motionP90_180 < 0.85 * motionThr)
        val remPhasicHr = hrDiffMean180 >= 1.75 || hrStd180 >= 3.2
        val remVagalDrop = (rmssdRatio != null && rmssdRatio <= 0.85) ||
            (rsaSnr180 != null && hfNu180 != null && rsaSnr180 < 2.2 && hfNu180 < 0.42) ||
            (hrDelta >= 3.0 && hrDiffMean180 >= 2.2)
        if (remAtonia && remPhasicHr && remVagalDrop) {
            lastStage = LiveWakeStage.REM
            sawRecentRem = true
            lightStreak = 0
            arousalStreak = 0
            return WakeDecision(false, LiveWakeStage.REM, bufferElapsedSec = elapsedSpan)
        }

        // 4. LIGHT sleep & micro-arousal transition (confirmed over consecutive 15-s ticks!)
        val isMicroArousal = hasImu && motionFrac30 in 0.12..0.35 && hrDelta >= 2.5
        val rmssdOkForLight = rmssdRatio == null || rmssdRatio in 0.78..1.18
        val isSteadyLight = hrDelta in 2.0..11.0 &&
            hrDiffMean180 < 1.75 &&
            hrStd180 in 0.7..3.2 &&
            rmssdOkForLight

        if (isMicroArousal) {
            arousalStreak++
            lightStreak++
            lastStage = LiveWakeStage.LIGHT
            val needed = if (sawRecentRem || nearDeadline) 1 else 2
            if (arousalStreak >= needed) {
                val label = if (sawRecentRem) "Лёгкая фаза после REM" else "Лёгкая фаза"
                return WakeDecision(true, LiveWakeStage.LIGHT, label, elapsedSpan)
            }
            return WakeDecision(false, LiveWakeStage.LIGHT, bufferElapsedSec = elapsedSpan)
        } else {
            arousalStreak = 0
        }

        if (isSteadyLight) {
            lightStreak++
            lastStage = LiveWakeStage.LIGHT
            val neededTicks = if (nearDeadline) 2 else 3
            if (lightStreak >= neededTicks) {
                return WakeDecision(true, LiveWakeStage.LIGHT, "Лёгкая фаза", elapsedSpan)
            }
            return WakeDecision(false, LiveWakeStage.LIGHT, bufferElapsedSec = elapsedSpan)
        }

        // Ambiguous calm epoch — wait without false trigger
        lightStreak = 0
        return WakeDecision(false, lastStage, bufferElapsedSec = elapsedSpan)
    }

    private fun currentElapsedSpanSec(): Int {
        if (hrWindow.size < 2) return 0
        return (hrWindow.last().epochSec - hrWindow.first().epochSec).toInt().coerceAtLeast(0)
    }

    private inline fun <T> pruneOlderThan(q: ArrayDeque<T>, minEpoch: Long, epochOf: (T) -> Long) {
        while (q.isNotEmpty() && epochOf(q.first()) < minEpoch) {
            q.removeFirst()
        }
    }
}
