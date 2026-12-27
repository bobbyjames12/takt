package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.CorrelationEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.WhoopExportImporter
import dev.takt.app.data.db.BiometricSampleEntity
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.JournalEntryEntity
import dev.takt.app.data.db.JournalFactorEntity
import dev.takt.app.data.db.WorkoutEntity
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Physically grounded, deterministic real-world telemetry fixture & simulator library for ТАКТ.
 *
 * All generators use fixed seeds (`kotlin.random.Random`) and real physiological dynamics:
 *  1. [generateNight1Hz]: Full-night 1 Hz WHOOP stream with 90-min ultradian sleep architecture,
 *     spectral RSA/HFnu stage signatures, exact beat-by-beat RR packing (empty `rrMs` at HR < 60,
 *     2+ beats/sec at HR > 60), alcohol/late-meal early suppression, split-sleep WASO, PVC/PAC &
 *     optical ectopic bursts, saturation dropouts, motion bursts, and dense/sparse SpO2 with dips.
 *  2. [generateWakingDay1Hz]: Composable waking-day 1 Hz generator (calm desk, stressful meeting,
 *     commute walk, outdoor run with optional optical cadence-lock & saturation, off-wrist shower,
 *     daytime nap, post-workout HRR cooldown, right-wrist fidget spikes) + true `RedmiMinuteHr` maps.
 *  3. [generateUserHistory]: Six multi-week longitudinal user journeys covering healthy baselines,
 *     cold-start onboarding, mixed WHOOP export + live 1 Hz (Simpson's paradox), endurance athlete
 *     parasympathetic saturation vs office worker fatigue, illness prodrome + 20-day vacation gap,
 *     and confounded habit diary + 20 placebo habits for FDR testing.
 *  4. [generateHbpmWeek]: 7-day / 4-day / 14-day Omron M7 HBPM generator with alerting reading #1,
 *     non-protocol noise (`POST_WORKOUT`, `SYMPTOMS`, `DAY`), `cuffWrapLoose` inside a triple,
 *     4-reading anxiety-cluster morning, and hypertensive crisis readings (>= 180/110).
 *  5. [loadBundledWhoopExport]: CWD-independent loader for `app/src/main/assets/local_whoop_export.zip`.
 */
object RealisticTelemetryFixtures {

    val DEFAULT_ZONE: ZoneId = ZoneId.of("Europe/Moscow")
    val DEFAULT_NIGHT_START_SEC: Long =
        LocalDate.of(2026, 12, 15).atTime(23, 15).atZone(DEFAULT_ZONE).toEpochSecond()
    val DEFAULT_DAY_START_SEC: Long =
        LocalDate.of(2026, 12, 16).atTime(7, 30).atZone(DEFAULT_ZONE).toEpochSecond()

    // ============================================================================================
    // 1. REALISTIC 1 HZ FULL-NIGHT WHOOP GENERATOR
    // ============================================================================================

    enum class Spo2Mode {
        /** Continuous 1 Hz sample-and-hold SpO2 stream during sleep (supports ODI-3 desat detection). */
        DENSE_1HZ,
        /** Duty-cycled WHOOP red/IR bursts (~4 s every 5 min during sleep; sparse epoch pipeline). */
        SPARSE_5MIN,
        /** No SpO2 readings emitted (`spo2Pct = null`). */
        NONE
    }

    data class NightConfig(
        val startEpochSec: Long = DEFAULT_NIGHT_START_SEC,
        val sleepLatencyMin: Int = 18,
        val totalDurationMin: Int = 480,
        val baselineRhrBpm: Double = 58.0,
        val baselineRmssdMs: Double = 62.0,
        val respiratoryRateBpm: Double = 14.5,
        val eveningAlcoholOrLateMeal: Boolean = false,
        val midNightAwakeningMin: Int = 0,
        val midNightAwakeningAtMin: Int? = null,
        val ectopicBurstCount: Int = 0,
        val opticalSaturationBlocks: Int = 0,
        val motionBurstCount: Int = 0,
        val wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
        val includeRr: Boolean = true,
        val spo2BasePct: Double = 96.5,
        val spo2Mode: Spo2Mode = Spo2Mode.DENSE_1HZ,
        val spo2DesatDipCount: Int = 0,
        val injectSparseSpo2Spike: Boolean = false,
        val skinTempC: Double = 34.4,
        val seed: Long = 1001L
    )

    data class GeneratedNight(
        val config: NightConfig,
        val samples: List<OneHzSample>,
        val startEpochSec: Long,
        val endEpochSec: Long,
        val groundTruthStagesBy30s: List<SleepStage>,
        val expectedSolMin: Int,
        val expectedWasoMin: Int,
        val expectedDeepMin: Int,
        val expectedRemMin: Int,
        val expectedLightMin: Int,
        val expectedAwakeMin: Int,
        val expectedRhrBpm: Double,
        val expectedRmssdMs: Double,
        val expectedRespBpm: Double,
        val ectopicEpochSecs: List<Long>,
        val saturationRanges: List<LongRange>,
        val motionBurstRanges: List<LongRange>,
        val spo2DesatRanges: List<LongRange>
    ) {
        fun toBiometricEntities(source: String = "WHOOP_5_MG"): List<BiometricSampleEntity> =
            samples.map { s ->
                BiometricSampleEntity(
                    epochSec = s.epochSec,
                    hrBpm = s.hrBpm,
                    rrCsv = s.rrMs.joinToString(","),
                    motionG = s.motionG,
                    skinTempC = s.skinTempC,
                    spo2Pct = s.spo2Pct,
                    coarseSleepState = s.coarseSleepState,
                    opticalSaturated = s.opticalSaturated,
                    source = source,
                    stepCadence = s.stepCadence,
                    activityClass = s.activityClass,
                    signalQualityLogVar = s.signalQualityLogVar
                )
            }
    }

    /** Convenience overload with direct named arguments. */
    fun generateNight1Hz(
        startEpochSec: Long = DEFAULT_NIGHT_START_SEC,
        sleepLatencyMin: Int = 18,
        totalDurationMin: Int = 480,
        baselineRhrBpm: Double = 58.0,
        baselineRmssdMs: Double = 62.0,
        respiratoryRateBpm: Double = 14.5,
        eveningAlcoholOrLateMeal: Boolean = false,
        midNightAwakeningMin: Int = 0,
        midNightAwakeningAtMin: Int? = null,
        ectopicBurstCount: Int = 0,
        opticalSaturationBlocks: Int = 0,
        motionBurstCount: Int = 0,
        wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
        includeRr: Boolean = true,
        spo2BasePct: Double = 96.5,
        spo2Mode: Spo2Mode = Spo2Mode.DENSE_1HZ,
        spo2DesatDipCount: Int = 0,
        injectSparseSpo2Spike: Boolean = false,
        skinTempC: Double = 34.4,
        seed: Long = 1001L
    ): GeneratedNight = generateNight1Hz(
        NightConfig(
            startEpochSec = startEpochSec,
            sleepLatencyMin = sleepLatencyMin,
            totalDurationMin = totalDurationMin,
            baselineRhrBpm = baselineRhrBpm,
            baselineRmssdMs = baselineRmssdMs,
            respiratoryRateBpm = respiratoryRateBpm,
            eveningAlcoholOrLateMeal = eveningAlcoholOrLateMeal,
            midNightAwakeningMin = midNightAwakeningMin,
            midNightAwakeningAtMin = midNightAwakeningAtMin,
            ectopicBurstCount = ectopicBurstCount,
            opticalSaturationBlocks = opticalSaturationBlocks,
            motionBurstCount = motionBurstCount,
            wearSite = wearSite,
            includeRr = includeRr,
            spo2BasePct = spo2BasePct,
            spo2Mode = spo2Mode,
            spo2DesatDipCount = spo2DesatDipCount,
            injectSparseSpo2Spike = injectSparseSpo2Spike,
            skinTempC = skinTempC,
            seed = seed
        )
    )

    fun generateNight1Hz(config: NightConfig): GeneratedNight {
        require(config.totalDurationMin >= 30) { "totalDurationMin must be >= 30" }
        val rng = Random(config.seed)
        val totalSec = config.totalDurationMin * 60
        val startSec = config.startEpochSec
        val endSec = startSec + totalSec - 1L
        val motionScale = config.wearSite.profile().motionNoiseScale.toFloat()

        // 1. Build minute-resolution ultradian 90-min sleep architecture
        val stageByMin = buildUltradianStageByMinute(
            totalDurationMin = config.totalDurationMin,
            sleepLatencyMin = config.sleepLatencyMin.coerceIn(0, config.totalDurationMin - 20),
            midNightAwakeningMin = config.midNightAwakeningMin.coerceIn(0, config.totalDurationMin / 3),
            midNightAwakeningAtMin = config.midNightAwakeningAtMin
        )
        val groundTruthStages30s = List(config.totalDurationMin * 2) { ep -> stageByMin[ep / 2] }

        // 2. Place artifact windows (saturation blocks, nocturnal motion bursts, SpO2 desat dips)
        val asleepSecs = (0 until totalSec).filter { stageByMin[it / 60] != SleepStage.AWAKE }
        val saturationMask = BooleanArray(totalSec)
        val saturationRanges = ArrayList<LongRange>()
        if (config.opticalSaturationBlocks > 0 && asleepSecs.size > 600) {
            val usableStart = asleepSecs.first() + 180
            val usableEnd = asleepSecs.last() - 180
            val spacing = maxOf(60, (usableEnd - usableStart) / (config.opticalSaturationBlocks + 1))
            for (b in 0 until config.opticalSaturationBlocks) {
                val dur = 12 + rng.nextInt(13) // 12..24 s
                val center = (usableStart + spacing * (b + 1) + rng.nextInt(-25, 26))
                    .coerceIn(usableStart, maxOf(usableStart, usableEnd - dur))
                val lo = center
                val hi = (center + dur - 1).coerceAtMost(totalSec - 1)
                for (s in lo..hi) saturationMask[s] = true
                saturationRanges.add((startSec + lo)..(startSec + hi))
            }
        }

        val motionBurstMask = BooleanArray(totalSec)
        val motionBurstRanges = ArrayList<LongRange>()
        if (config.motionBurstCount > 0 && asleepSecs.size > 600) {
            val usableStart = asleepSecs.first() + 120
            val usableEnd = asleepSecs.last() - 120
            val spacing = maxOf(60, (usableEnd - usableStart) / (config.motionBurstCount + 1))
            for (b in 0 until config.motionBurstCount) {
                val dur = 12 + rng.nextInt(14) // 12..25 s
                val offset = spacing / 2
                var lo = (usableStart + offset + spacing * b + rng.nextInt(-20, 21))
                    .coerceIn(usableStart, maxOf(usableStart, usableEnd - dur))
                if (saturationMask[lo]) lo = (lo + 45).coerceAtMost(maxOf(usableStart, usableEnd - dur))
                val hi = (lo + dur - 1).coerceAtMost(totalSec - 1)
                for (s in lo..hi) if (!saturationMask[s]) motionBurstMask[s] = true
                motionBurstRanges.add((startSec + lo)..(startSec + hi))
            }
        }

        val spo2DipOffsetBySec = DoubleArray(totalSec)
        val spo2DesatRanges = ArrayList<LongRange>()
        if (config.spo2DesatDipCount > 0 && config.spo2Mode != Spo2Mode.NONE && asleepSecs.size > 1200) {
            val usableStart = asleepSecs.first() + 420 // leave >= 7 min clean baseline first
            val usableEnd = asleepSecs.last() - 240
            val spacing = maxOf(360, (usableEnd - usableStart) / (config.spo2DesatDipCount + 1))
            for (d in 0 until config.spo2DesatDipCount) {
                var lo = (usableStart + spacing * (d + 1)).coerceIn(usableStart, maxOf(usableStart, usableEnd - 70))
                // Nudge clear of saturation, motion bursts, or awake windows so ODI-3 gating sees clean dips
                var attempts = 0
                while (attempts < 12 && (
                        stageByMin[lo / 60] == SleepStage.AWAKE ||
                        stageByMin[((lo + 65).coerceAtMost(totalSec - 1)) / 60] == SleepStage.AWAKE ||
                        hasArtifactNear(saturationMask, motionBurstMask, lo, lo + 65, guardSec = 25)
                    )
                ) {
                    lo = (lo + 90).coerceAtMost(maxOf(usableStart, usableEnd - 70))
                    attempts++
                }
                val dipDur = 60
                val dropDepth = 4.5 + rng.nextDouble() * 1.5 // 4.5..6.0 pts drop
                val hi = (lo + dipDur - 1).coerceAtMost(totalSec - 1)
                for (s in lo..hi) {
                    val u = s - lo
                    val factor = when {
                        u < 12 -> u / 12.0
                        u <= 48 -> 1.0
                        else -> (dipDur - u).coerceAtLeast(0) / 12.0
                    }
                    spo2DipOffsetBySec[s] = -dropDepth * factor
                }
                spo2DesatRanges.add((startSec + lo)..(startSec + hi))
            }
        }

        // 3. Precompute smooth instantaneous physiological HR & target RMSSD curves (1 Hz)
        val instHr = DoubleArray(totalSec)
        val instRmssd = DoubleArray(totalSec)
        val instTemp = FloatArray(totalSec)
        val instMotion = FloatArray(totalSec)
        val sleepStartMin = config.sleepLatencyMin.coerceIn(0, config.totalDurationMin - 1)
        val sleepTotalSpanSec = maxOf(1, (config.totalDurationMin - sleepStartMin) * 60)
        var remPhasicBump = 0.0

        for (sec in 0 until totalSec) {
            val min = sec / 60
            val stage = stageByMin[min]
            val elapsedMin = sec / 60.0

            // Alcohol / heavy late-meal first-2.5h autonomic perturbation (cos-tapered 90..150m)
            val alcoholFactor = if (config.eveningAlcoholOrLateMeal && elapsedMin < 150.0) {
                if (elapsedMin <= 90.0) 1.0 else 0.5 * (1.0 + cos(PI * (elapsedMin - 90.0) / 60.0))
            } else 0.0

            // Smooth physiological nocturnal HR contour: settles over first 45m asleep, nadir ~60%, gentle morning rise
            val sleepProgress = ((sec - sleepStartMin * 60).toDouble() / sleepTotalSpanSec.toDouble()).coerceIn(0.0, 1.0)
            val nocturnalContour = when {
                stage == SleepStage.AWAKE -> 0.0
                sleepProgress < 0.12 -> 4.0 * (1.0 - sleepProgress / 0.12)
                sleepProgress < 0.65 -> -2.2 * sin(PI * (sleepProgress - 0.12) / 0.53)
                else -> -1.0 + 3.0 * ((sleepProgress - 0.65) / 0.35)
            }

            // Phasic REM HR surges (15..35s accelerations typical of REM dream bursts)
            if (stage == SleepStage.REM) {
                if (sec % 35 == 0 && rng.nextDouble() < 0.45) {
                    remPhasicBump = 3.0 + rng.nextDouble() * 4.5
                } else {
                    remPhasicBump *= 0.94
                }
            } else {
                remPhasicBump *= 0.85
            }

            val stageHrOffset = when (stage) {
                SleepStage.AWAKE -> 12.5 + 2.5 * sin(2.0 * PI * sec / 47.0)
                SleepStage.DEEP -> -1.8
                // Real human N2 Light sleep: slow VLF/LF K-complex HR undulations (high 5-min hrStd5m & SDNN
                // vs N3 Deep, while keeping beat-to-beat 1s HR jitter low vs phasic REM!)
                SleepStage.LIGHT -> 0.4 + 2.3 * sin(2.0 * PI * sec / 95.0) + 1.5 * sin(2.0 * PI * sec / 185.0 + 1.1)
                SleepStage.REM -> 3.0 + remPhasicBump
            }
            val motionHrBump = if (motionBurstMask[sec]) 9.0 + rng.nextDouble() * 5.0 else 0.0
            val hrNoiseSd = when (stage) {
                SleepStage.DEEP -> 0.40
                SleepStage.LIGHT -> 0.55
                SleepStage.REM -> 1.35
                SleepStage.AWAKE -> 1.1
            }
            instHr[sec] = (config.baselineRhrBpm + stageHrOffset + nocturnalContour + 10.0 * alcoholFactor + motionHrBump +
                rng.nextGaussian(0.0, hrNoiseSd))
                .coerceIn(36.0, 145.0)

            val stageRmssdMult = when (stage) {
                SleepStage.AWAKE -> 0.48
                SleepStage.DEEP -> 1.03
                // Real PSG (CAP healthy): N2 Light preserves strong vagal RMSSD alongside higher SDNN/LF
                SleepStage.LIGHT -> 1.14
                SleepStage.REM -> 0.56
            }
            instRmssd[sec] = (config.baselineRmssdMs * stageRmssdMult * (1.0 - 0.35 * alcoholFactor))
                .coerceIn(10.0, 180.0)

            // Distal skin temperature: cool while awake before onset, rises on vasodilation at sleep onset, dips during WASO
            val solWarmFrac = if (sleepStartMin > 0 && min < sleepStartMin) {
                (min.toDouble() / sleepStartMin.toDouble()).coerceIn(0.0, 1.0)
            } else 1.0
            val tempOffset = when {
                stage == SleepStage.AWAKE && min < sleepStartMin -> -0.60 * (1.0 - solWarmFrac) - 0.15
                stage == SleepStage.AWAKE -> -0.38
                stage == SleepStage.DEEP -> 0.12
                stage == SleepStage.LIGHT -> 0.02
                else -> -0.04
            } + 0.18 * alcoholFactor
            instTemp[sec] = (config.skinTempC + tempOffset + rng.nextGaussian(0.0, 0.025)).toFloat()

            // Wear-site-scaled motionG
            val baseMotion = when {
                motionBurstMask[sec] -> (0.13f + rng.nextFloat() * 0.14f) * motionScale
                stage == SleepStage.AWAKE -> {
                    val tossing = if ((sec % 11) < 5) 0.085f + rng.nextFloat() * 0.11f else 0.035f + rng.nextFloat() * 0.03f
                    tossing * motionScale
                }
                stage == SleepStage.DEEP -> (0.004f + rng.nextFloat() * 0.007f) * motionScale
                stage == SleepStage.REM -> (0.005f + rng.nextFloat() * 0.008f) * motionScale // REM atonia!
                else -> {
                    val microShift = if (rng.nextDouble() < 0.02) 0.038f else 0.008f + rng.nextFloat() * 0.011f
                    microShift * motionScale
                }
            }
            instMotion[sec] = baseMotion.coerceIn(0.002f, 0.90f)
        }

        // 4. Continuous beat-by-beat RR synthesis & exact 1 Hz bucket packing
        val rrBySecIdx = HashMap<Int, MutableList<Int>>(totalSec)
        val ectopicEpochSecs = ArrayList<Long>()

        if (config.includeRr) {
            val fResp = (config.respiratoryRateBpm / 60.0).coerceIn(0.16, 0.40)
            val fLf = 0.085
            val remJitterPhaseFreq = 0.21

            // Pre-select timestamps for ectopic bursts (spread across clean asleep windows)
            val ectopicOrderedTargetSecs = ArrayList<Int>()
            if (config.ectopicBurstCount > 0 && asleepSecs.size > 600) {
                val loS = asleepSecs.first() + 180
                val hiS = asleepSecs.last() - 180
                val step = maxOf(60, (hiS - loS) / (config.ectopicBurstCount + 1))
                for (k in 0 until config.ectopicBurstCount) {
                    var target = (loS + step * (k + 1) + rng.nextInt(-20, 21)).coerceIn(loS, hiS)
                    if (saturationMask[target]) target = (target + 35).coerceAtMost(hiS)
                    ectopicOrderedTargetSecs.add(target)
                }
                ectopicOrderedTargetSecs.sort()
            }
            var nextEctopicPtr = 0

            var tBeatMs = startSec * 1000L + 140L
            val endMs = (startSec + totalSec) * 1000L
            var remPhase = 0.0
            var prevBeatSec = 0.0

            while (tBeatMs < endMs) {
                val secIdx = ((tBeatMs / 1000L) - startSec).toInt()
                if (secIdx !in 0 until totalSec) break

                val stage = stageByMin[secIdx / 60]
                val hrNow = instHr[secIdx]
                val meanRr = 60_000.0 / hrNow
                val targetRmssd = instRmssd[secIdx]
                val tRelSec = (tBeatMs - startSec * 1000L) / 1000.0
                val dtSec = (tRelSec - prevBeatSec).coerceIn(0.3, 2.0)
                prevBeatSec = tRelSec

                // Closed-form sinusoid amplitude yielding exact target RMSSD across any HR (42..120 bpm)
                val sinFactor = (sqrt(2.0) * abs(sin(PI * fResp * (meanRr / 1000.0)))).coerceAtLeast(0.35)
                val maxSafeAmp = meanRr * 0.165 // stays safely within ±20% physiological RSA bounds

                val rrDouble = when (stage) {
                    SleepStage.DEEP -> {
                        // Strong metronomic RSA peak (high RSA SNR & high HFnu ~0.85+)
                        val amp = (targetRmssd / sinFactor).coerceIn(10.0, maxSafeAmp)
                        meanRr + amp * sin(2.0 * PI * fResp * tRelSec) +
                            rng.nextGaussian(0.0, targetRmssd * 0.08)
                    }
                    SleepStage.LIGHT -> {
                        // Real human N2 Light sleep: strong RSA centered at exact fResp with symmetric HF broadening
                        // (lowers N2 rsaCoh cleanly without biasing respiratory rate) + substantial LF wave (higher SDNN,
                        // balanced SD1/SD2 & intermediate HFnu ~0.52-0.58)
                        val ampHf = (targetRmssd * 0.86 / sinFactor).coerceIn(8.0, maxSafeAmp * 0.90)
                        val ampLf = (ampHf * 1.22).coerceIn(12.0, maxSafeAmp * 0.95)
                        meanRr +
                            0.55 * ampHf * sin(2.0 * PI * fResp * tRelSec) +
                            0.47 * ampHf * sin(2.0 * PI * (fResp + 0.045) * tRelSec + 0.9) +
                            0.47 * ampHf * sin(2.0 * PI * (fResp - 0.045).coerceAtLeast(0.16) * tRelSec + 2.1) +
                            ampLf * sin(2.0 * PI * fLf * tRelSec + 0.7) +
                            0.45 * ampLf * sin(2.0 * PI * 0.055 * tRelSec + 1.8) +
                            rng.nextGaussian(0.0, targetRmssd * 0.18)
                    }
                    SleepStage.REM -> {
                        // Irregular breathing collapses HF RSA peak; dominant LF sympathetic wave depresses HFnu (<0.30)
                        val freqDrift = remJitterPhaseFreq + 0.08 * sin(2.0 * PI * 0.023 * tRelSec) +
                            rng.nextGaussian(0.0, 0.03)
                        remPhase += 2.0 * PI * freqDrift.coerceIn(0.12, 0.38) * dtSec
                        val ampHf = (targetRmssd * 0.22 / sinFactor).coerceIn(3.0, maxSafeAmp * 0.35)
                        val ampLf = (targetRmssd * 1.45).coerceIn(18.0, maxSafeAmp * 1.05)
                        meanRr +
                            ampHf * sin(remPhase) +
                            ampLf * sin(2.0 * PI * 0.075 * tRelSec) +
                            0.55 * ampLf * sin(2.0 * PI * 0.105 * tRelSec + 1.3) +
                            rng.nextGaussian(0.0, targetRmssd * 0.30)
                    }
                    SleepStage.AWAKE -> {
                        val ampLf = (targetRmssd * 1.1).coerceIn(12.0, maxSafeAmp * 0.8)
                        meanRr +
                            ampLf * sin(2.0 * PI * 0.09 * tRelSec) +
                            rng.nextGaussian(0.0, targetRmssd * 0.35)
                    }
                }

                val normalRr = rrDouble.roundToInt().coerceIn(340, 1880)

                // Suppress RR during optical saturation blocks
                if (saturationMask[secIdx]) {
                    tBeatMs += normalRr.toLong()
                    continue
                }

                // Inject deterministic realistic ectopic / optical beat artifact if reached
                if (nextEctopicPtr < ectopicOrderedTargetSecs.size && secIdx >= ectopicOrderedTargetSecs[nextEctopicPtr]) {
                    val burstIdx = nextEctopicPtr++
                    ectopicEpochSecs.add(startSec + secIdx)
                    when (burstIdx % 3) {
                        0 -> {
                            // Classic PVC couplet: premature (-24%) + compensatory pause (+26%)
                            val shortRr = (meanRr * (0.74 + rng.nextDouble() * 0.04)).roundToInt().coerceIn(320, 1700)
                            val compRr = (meanRr * (1.23 + rng.nextDouble() * 0.05)).roundToInt().coerceIn(450, 2100)
                            rrBySecIdx.getOrPut(secIdx) { ArrayList(2) }.add(shortRr)
                            tBeatMs += shortRr.toLong()
                            val nextIdx = ((tBeatMs / 1000L) - startSec).toInt()
                            if (nextIdx in 0 until totalSec && !saturationMask[nextIdx]) {
                                rrBySecIdx.getOrPut(nextIdx) { ArrayList(2) }.add(compRr)
                            }
                            tBeatMs += compRr.toLong()
                        }
                        1 -> {
                            // Borderline PAC/PVC (-17% premature + +19% compensatory)
                            val shortRr = (meanRr * (0.81 + rng.nextDouble() * 0.03)).roundToInt().coerceIn(340, 1750)
                            val compRr = (meanRr * (1.17 + rng.nextDouble() * 0.04)).roundToInt().coerceIn(450, 2050)
                            rrBySecIdx.getOrPut(secIdx) { ArrayList(2) }.add(shortRr)
                            tBeatMs += shortRr.toLong()
                            val nextIdx = ((tBeatMs / 1000L) - startSec).toInt()
                            if (nextIdx in 0 until totalSec && !saturationMask[nextIdx]) {
                                rrBySecIdx.getOrPut(nextIdx) { ArrayList(2) }.add(compRr)
                            }
                            tBeatMs += compRr.toLong()
                        }
                        else -> {
                            // Alternate missed optical beat (~2x RR) vs doubled/halved optical split (0.5x + 0.5x)
                            if ((burstIdx / 3) % 2 == 0) {
                                val missedRr = (meanRr * 1.95).roundToInt().coerceIn(800, 2180)
                                rrBySecIdx.getOrPut(secIdx) { ArrayList(2) }.add(missedRr)
                                tBeatMs += missedRr.toLong()
                            } else {
                                val half1 = (meanRr * 0.49).roundToInt().coerceIn(290, 950)
                                val half2 = (meanRr * 0.51).roundToInt().coerceIn(290, 950)
                                val bucket = rrBySecIdx.getOrPut(secIdx) { ArrayList(3) }
                                bucket.add(half1)
                                bucket.add(half2)
                                tBeatMs += (half1 + half2).toLong()
                            }
                        }
                    }
                    continue
                }

                rrBySecIdx.getOrPut(secIdx) { ArrayList(2) }.add(normalRr)
                tBeatMs += normalRr.toLong()
            }
        }

        // 5. Assemble 1 Hz OneHzSample stream with realistic SpO2 & signal quality
        val samples = ArrayList<OneHzSample>(totalSec)
        var heldSpo2 = config.spo2BasePct.roundToInt().coerceIn(85, 100)
        var sparseBurstCount = 0
        val sparseSpikeBurstIdx = if (config.injectSparseSpo2Spike) 12 else -1

        for (sec in 0 until totalSec) {
            val stage = stageByMin[sec / 60]
            val isAsleep = stage != SleepStage.AWAKE
            val isSat = saturationMask[sec]
            val isMotBurst = motionBurstMask[sec]

            if (sec % 5 == 0) {
                val baseWithDip = config.spo2BasePct + spo2DipOffsetBySec[sec] + rng.nextGaussian(0.0, 0.35)
                heldSpo2 = baseWithDip.roundToInt().coerceIn(78, 100)
            }

            val spo2Val: Int? = when (config.spo2Mode) {
                Spo2Mode.NONE -> null
                Spo2Mode.DENSE_1HZ -> when {
                    !isAsleep -> null
                    isSat -> 79 // corrupted optical SpO2 inside saturation block
                    isMotBurst -> 84 // motion-corrupted SpO2 inside toss burst
                    else -> heldSpo2
                }
                Spo2Mode.SPARSE_5MIN -> when {
                    !isAsleep -> null
                    isSat -> if (sec % 300 in 0..3) 79 else null
                    sec % 300 in 0..3 -> {
                        if (sec % 300 == 0) sparseBurstCount++
                        if (sparseBurstCount == sparseSpikeBurstIdx) {
                            (config.spo2BasePct - 9.0).roundToInt().coerceIn(78, 95)
                        } else if (isMotBurst) {
                            84
                        } else {
                            heldSpo2
                        }
                    }
                    else -> null
                }
            }

            val hrOut = when {
                isSat -> if ((sec / 30) % 2 == 0) 0 else 168 // mix zero & saturated spurious readings
                else -> instHr[sec].roundToInt().coerceIn(36, 210)
            }
            val sqLogVar = when {
                isSat -> 2.4f
                isMotBurst -> 1.3f + rng.nextFloat() * 0.7f
                stage == SleepStage.AWAKE -> 0.4f + rng.nextFloat() * 0.6f
                else -> -1.4f + rng.nextFloat() * 0.6f
            }

            samples.add(
                OneHzSample(
                    epochSec = startSec + sec,
                    hrBpm = hrOut,
                    rrMs = if (isSat) emptyList() else rrBySecIdx[sec].orEmpty(),
                    motionG = instMotion[sec],
                    skinTempC = instTemp[sec],
                    spo2Pct = spo2Val,
                    coarseAsleep = isAsleep,
                    coarseSleepState = if (isAsleep) 2 else 0,
                    opticalSaturated = isSat,
                    stepCadence = 0,
                    activityClass = 0,
                    signalQualityLogVar = sqLogVar
                )
            )
        }

        val expectedDeepMin = stageByMin.count { it == SleepStage.DEEP }
        val expectedRemMin = stageByMin.count { it == SleepStage.REM }
        val expectedLightMin = stageByMin.count { it == SleepStage.LIGHT }
        val expectedAwakeMin = stageByMin.count { it == SleepStage.AWAKE }
        val expectedSolMin = config.sleepLatencyMin.coerceIn(0, config.totalDurationMin - 20)
        val expectedWasoMin = (expectedAwakeMin - expectedSolMin).coerceAtLeast(0)

        return GeneratedNight(
            config = config,
            samples = samples,
            startEpochSec = startSec,
            endEpochSec = endSec,
            groundTruthStagesBy30s = groundTruthStages30s,
            expectedSolMin = expectedSolMin,
            expectedWasoMin = expectedWasoMin,
            expectedDeepMin = expectedDeepMin,
            expectedRemMin = expectedRemMin,
            expectedLightMin = expectedLightMin,
            expectedAwakeMin = expectedAwakeMin,
            expectedRhrBpm = config.baselineRhrBpm,
            expectedRmssdMs = config.baselineRmssdMs,
            expectedRespBpm = config.respiratoryRateBpm,
            ectopicEpochSecs = ectopicEpochSecs,
            saturationRanges = saturationRanges,
            motionBurstRanges = motionBurstRanges,
            spo2DesatRanges = spo2DesatRanges
        )
    }

    private fun buildUltradianStageByMinute(
        totalDurationMin: Int,
        sleepLatencyMin: Int,
        midNightAwakeningMin: Int,
        midNightAwakeningAtMin: Int?
    ): Array<SleepStage> {
        val stages = Array(totalDurationMin) { SleepStage.LIGHT }
        for (m in 0 until sleepLatencyMin) stages[m] = SleepStage.AWAKE

        val minWasoLo = sleepLatencyMin + 25
        val maxWasoLo = totalDurationMin - midNightAwakeningMin - 20
        val wasoRange: IntRange = if (midNightAwakeningMin > 0 && maxWasoLo >= minWasoLo) {
            val defaultStart = sleepLatencyMin + ((totalDurationMin - sleepLatencyMin) * 0.48).toInt()
            val lo = (midNightAwakeningAtMin ?: defaultStart).coerceIn(minWasoLo, maxWasoLo)
            lo until (lo + midNightAwakeningMin)
        } else {
            IntRange.EMPTY
        }
        for (m in wasoRange) stages[m] = SleepStage.AWAKE

        var asleepMin = 0
        for (m in sleepLatencyMin until totalDurationMin) {
            if (m in wasoRange) continue
            val cycleIdx = asleepMin / 90
            val pos = asleepMin % 90
            stages[m] = when (cycleIdx) {
                0 -> when {
                    pos < 12 -> SleepStage.LIGHT
                    pos < 52 -> SleepStage.DEEP   // 40m early SWS
                    pos < 80 -> SleepStage.LIGHT
                    else -> SleepStage.REM        // 10m first REM
                }
                1 -> when {
                    pos < 14 -> SleepStage.LIGHT
                    pos < 46 -> SleepStage.DEEP   // 32m second SWS
                    pos < 74 -> SleepStage.LIGHT
                    else -> SleepStage.REM        // 16m REM
                }
                2 -> when {
                    pos < 20 -> SleepStage.LIGHT
                    pos < 38 -> SleepStage.DEEP   // 18m mid-night SWS (clean anchor after early alcohol)
                    pos < 66 -> SleepStage.LIGHT
                    else -> SleepStage.REM        // 24m REM
                }
                3 -> when {
                    pos < 25 -> SleepStage.LIGHT
                    pos < 35 -> SleepStage.DEEP   // 10m late SWS
                    pos < 62 -> SleepStage.LIGHT
                    else -> SleepStage.REM        // 28m REM
                }
                else -> when {
                    pos < 58 -> SleepStage.LIGHT
                    else -> SleepStage.REM        // 32m final-cycle REM
                }
            }
            asleepMin++
        }
        return stages
    }

    private fun hasArtifactNear(
        maskA: BooleanArray,
        maskB: BooleanArray,
        lo: Int,
        hi: Int,
        guardSec: Int
    ): Boolean {
        val a = (lo - guardSec).coerceAtLeast(0)
        val b = (hi + guardSec).coerceAtMost(maskA.lastIndex)
        for (i in a..b) {
            if (maskA[i] || maskB[i]) return true
        }
        return false
    }

    // ============================================================================================
    // 2. REALISTIC 1 HZ FULL-DAY WAKING GENERATOR + MATCHING REDMI MINUTE-HR
    // ============================================================================================

    enum class CadenceLockMode {
        /** Clean optical HR tracking true physiological HR. */
        NONE,
        /** Optical PPG locks onto 2x stride cadence (184 bpm @ stepCadence = 92) for 4 min while true HR is ~145. */
        DOUBLE_CADENCE_184_AT_92,
        /** Optical PPG locks onto 1x step cadence (176 bpm @ stepCadence = 176) for 4 min while true HR is ~143. */
        ONE_TO_ONE_176_AT_176
    }

    sealed class WakingBlock {
        abstract val durationMin: Int

        /** Calm seated desk work: HR = sleepRhr + 10..12, natural ±14..15% RSA, low motion. */
        data class CalmDesk(
            override val durationMin: Int = 90,
            val hrOffsetAboveSleepRhr: Double = 11.0,
            val rsaAmpPct: Double = 0.145
        ) : WakingBlock()

        /** Acute seated cognitive/emotional stress: HR +22..28 above calm desk, crushed RSA, still stationary. */
        data class StressfulMeeting(
            override val durationMin: Int = 45,
            val hrDeltaAboveCalmDesk: Double = 25.0,
            val rsaCrushAmpMs: Double = 11.0
        ) : WakingBlock()

        /** Brisk commute walk: activityClass = 1, stepCadence ~112, sustained walking IMU motion. */
        data class BriskCommuteWalk(
            override val durationMin: Int = 30,
            val targetHrBpm: Int = 112,
            val stepCadence: Int = 112
        ) : WakingBlock()

        /**
         * Recorded outdoor run: activityClass = 2, stepCadence ~176, physiological ramp up to [peakHrBpm],
         * optional optical cadence-lock window, optional optical saturation dropout, optional mid-run pause.
         */
        data class OutdoorRun(
            override val durationMin: Int = 45,
            val startHrBpm: Int = 118,
            val peakHrBpm: Int = 184,
            val stepCadence: Int = 176,
            val cadenceLockMode: CadenceLockMode = CadenceLockMode.NONE,
            val opticalSaturationSec: Int = 0,
            val includePauseMin: Int = 0,
            val distanceMeters: Int = 7800,
            val redmiTrueHrOffsetBpm: Int = 0
        ) : WakingBlock()

        /** Off-wrist shower or charging gap: omits packets (default) or emits zero-HR off-wrist rows. */
        data class OffWristShowerGap(
            override val durationMin: Int = 20,
            val emitZeroSamples: Boolean = false
        ) : WakingBlock()

        /** Daytime nap (`coarseAsleep = true`, low HR, quiet motion). */
        data class DaytimeNap(
            override val durationMin: Int = 35,
            val hrOffsetAboveSleepRhr: Double = 2.5
        ) : WakingBlock()

        /** Post-workout passive recovery cooldown with explicit HRR60 & HRR120 exponential drop. */
        data class PostWorkoutCooldown(
            override val durationMin: Int = 5,
            val peakHrBpm: Int = 178,
            val hrr60DropBpm: Int = 34,
            val hrr120DropBpm: Int = 52
        ) : WakingBlock()

        /** Seated right-wrist desk work with brief 2–3s wrist-flexion optical HR spikes for Hampel filter tests. */
        data class DeskWithOpticalSpikes(
            override val durationMin: Int = 30,
            val hrOffsetAboveSleepRhr: Double = 11.0,
            val spikeCount: Int = 6,
            val spikeHrBpm: Int = 148
        ) : WakingBlock()
    }

    data class GeneratedWorkout(
        val startEpochSec: Long,
        val endEpochSec: Long,
        val activeDurationSec: Int,
        val range: LongRange,
        val redmiMinuteHr: Map<Long, Double>,
        val redmiAvgHr: Int,
        val redmiMaxHr: Int,
        val cadenceLockRanges: List<LongRange>,
        val entity: WorkoutEntity
    )

    data class GeneratedWakingDay(
        val samples: List<OneHzSample>,
        val startEpochSec: Long,
        val endEpochSec: Long,
        val sleepRhrBpm: Double,
        val sleepRmssdMs: Double,
        val wearSite: WhoopWearSite,
        val redmiMinuteHrByEpochMin: Map<Long, Double>,
        val workouts: List<GeneratedWorkout>,
        val blockRanges: List<Pair<WakingBlock, LongRange>>
    )

    fun defaultRealisticWakingBlocks(
        cadenceLockMode: CadenceLockMode = CadenceLockMode.NONE
    ): List<WakingBlock> = listOf(
        WakingBlock.CalmDesk(durationMin = 75),
        WakingBlock.BriskCommuteWalk(durationMin = 25, targetHrBpm = 110, stepCadence = 112),
        WakingBlock.CalmDesk(durationMin = 120),
        WakingBlock.StressfulMeeting(durationMin = 45, hrDeltaAboveCalmDesk = 25.0),
        WakingBlock.CalmDesk(durationMin = 150),
        WakingBlock.BriskCommuteWalk(durationMin = 25, targetHrBpm = 114, stepCadence = 114),
        WakingBlock.OutdoorRun(durationMin = 45, peakHrBpm = 184, stepCadence = 176, cadenceLockMode = cadenceLockMode),
        WakingBlock.PostWorkoutCooldown(durationMin = 5, peakHrBpm = 182, hrr60DropBpm = 35, hrr120DropBpm = 54),
        WakingBlock.OffWristShowerGap(durationMin = 20, emitZeroSamples = false),
        WakingBlock.CalmDesk(durationMin = 120)
    )

    fun generateWakingDay1Hz(
        startEpochSec: Long = DEFAULT_DAY_START_SEC,
        sleepRhrBpm: Double = 57.0,
        sleepRmssdMs: Double = 65.0,
        wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
        blocks: List<WakingBlock> = defaultRealisticWakingBlocks(),
        zoneId: ZoneId = DEFAULT_ZONE,
        seed: Long = 2001L
    ): GeneratedWakingDay {
        val rng = Random(seed)
        val motionScale = wearSite.profile().motionNoiseScale.toFloat()
        val samples = ArrayList<OneHzSample>(blocks.sumOf { it.durationMin } * 60)
        val blockRanges = ArrayList<Pair<WakingBlock, LongRange>>(blocks.size)
        val workouts = ArrayList<GeneratedWorkout>()
        val allRedmiMinuteHr = LinkedHashMap<Long, Double>()

        var cursorSec = startEpochSec
        var tBeatMs = startEpochSec * 1000L + 120L

        for (block in blocks) {
            val durSec = block.durationMin * 60
            val blockStart = cursorSec
            val blockEnd = cursorSec + durSec - 1L
            blockRanges.add(block to (blockStart..blockEnd))

            when (block) {
                is WakingBlock.OffWristShowerGap -> {
                    if (block.emitZeroSamples) {
                        for (s in 0 until durSec) {
                            samples.add(
                                OneHzSample(
                                    epochSec = blockStart + s,
                                    hrBpm = 0,
                                    rrMs = emptyList(),
                                    motionG = 0.0f,
                                    skinTempC = 24.5f,
                                    coarseAsleep = false,
                                    coarseSleepState = 0,
                                    opticalSaturated = false,
                                    stepCadence = 0,
                                    activityClass = 0,
                                    signalQualityLogVar = 3.0f
                                )
                            )
                        }
                    }
                    cursorSec += durSec
                    tBeatMs = cursorSec * 1000L + 120L
                }

                is WakingBlock.CalmDesk -> {
                    val baseHr = sleepRhrBpm + block.hrOffsetAboveSleepRhr
                    val minuteAcc = LinkedHashMap<Long, MutableList<Double>>()
                    val instHr = DoubleArray(durSec) { s ->
                        (baseHr + 1.5 * sin(2.0 * PI * s / 180.0) + rng.nextGaussian(0.0, 0.7))
                            .coerceIn(42.0, 120.0)
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { meanRr -> (meanRr * block.rsaAmpPct).coerceIn(45.0, meanRr * 0.17) },
                        respFreqHz = 0.22,
                        jitterMs = 4.5,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        val ep = blockStart + s
                        val hrVal = instHr[s]
                        minuteAcc.getOrPut(ep / 60L) { ArrayList(60) }.add(hrVal)
                        // Subtle realistic desk typing/mouse motion, strictly below quiet ceiling
                        val mot = ((0.010f + rng.nextFloat() * 0.015f) * motionScale).coerceAtMost(0.050f * motionScale)
                        samples.add(
                            OneHzSample(
                                epochSec = ep,
                                hrBpm = hrVal.roundToInt(),
                                rrMs = rrMap[s].orEmpty(),
                                motionG = mot,
                                skinTempC = (33.5f + rng.nextGaussian(0.0, 0.05).toFloat()),
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                stepCadence = 0,
                                activityClass = 0,
                                signalQualityLogVar = -1.0f + rng.nextFloat() * 0.4f
                            )
                        )
                    }
                    minuteAcc.forEach { (m, vals) -> allRedmiMinuteHr[m] = round1(vals.average()) }
                    cursorSec += durSec
                }

                is WakingBlock.DeskWithOpticalSpikes -> {
                    val baseHr = sleepRhrBpm + block.hrOffsetAboveSleepRhr
                    val instHr = DoubleArray(durSec) { s ->
                        (baseHr + 1.2 * sin(2.0 * PI * s / 150.0) + rng.nextGaussian(0.0, 0.6))
                            .coerceIn(42.0, 120.0)
                    }
                    val spikeSecs = HashSet<Int>()
                    if (block.spikeCount > 0 && durSec > 60) {
                        val step = (durSec - 40) / (block.spikeCount + 1)
                        for (k in 1..block.spikeCount) {
                            val c = (20 + step * k).coerceIn(15, durSec - 15)
                            spikeSecs.add(c)
                            spikeSecs.add(c + 1)
                        }
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { meanRr -> (meanRr * 0.13).coerceIn(40.0, meanRr * 0.16) },
                        respFreqHz = 0.23,
                        jitterMs = 5.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        val ep = blockStart + s
                        val isSpike = s in spikeSecs
                        val hrOut = if (isSpike) block.spikeHrBpm + rng.nextInt(-3, 4) else instHr[s].roundToInt()
                        val mot = if (isSpike) (0.095f * motionScale) else ((0.012f + rng.nextFloat() * 0.016f) * motionScale)
                        samples.add(
                            OneHzSample(
                                epochSec = ep,
                                hrBpm = hrOut,
                                rrMs = if (isSpike) listOf((60_000.0 / hrOut).roundToInt()) else rrMap[s].orEmpty(),
                                motionG = mot,
                                skinTempC = 33.4f,
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                stepCadence = 0,
                                activityClass = 0,
                                signalQualityLogVar = if (isSpike) 1.5f else -0.9f
                            )
                        )
                    }
                    cursorSec += durSec
                }

                is WakingBlock.StressfulMeeting -> {
                    val seatedBase = sleepRhrBpm + 11.0
                    val peakStressHr = seatedBase + block.hrDeltaAboveCalmDesk
                    val instHr = DoubleArray(durSec) { s ->
                        val ramp = (s / 90.0).coerceIn(0.0, 1.0)
                        val wave = 2.5 * sin(2.0 * PI * s / 120.0)
                        (seatedBase + (peakStressHr - seatedBase) * ramp + wave + rng.nextGaussian(0.0, 0.9))
                            .coerceIn(55.0, 155.0)
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { block.rsaCrushAmpMs },
                        respFreqHz = 0.30,
                        jitterMs = 3.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        val ep = blockStart + s
                        val mot = ((0.012f + rng.nextFloat() * 0.014f) * motionScale).coerceAtMost(0.045f * motionScale)
                        samples.add(
                            OneHzSample(
                                epochSec = ep,
                                hrBpm = instHr[s].roundToInt(),
                                rrMs = rrMap[s].orEmpty(),
                                motionG = mot,
                                skinTempC = 33.1f, // peripheral vasoconstriction under sympathetic stress
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                stepCadence = 0,
                                activityClass = 0,
                                signalQualityLogVar = -0.8f
                            )
                        )
                    }
                    cursorSec += durSec
                }

                is WakingBlock.BriskCommuteWalk -> {
                    val seatedBase = sleepRhrBpm + 12.0
                    val instHr = DoubleArray(durSec) { s ->
                        val up = (s / 90.0).coerceIn(0.0, 1.0)
                        val down = ((durSec - 1 - s) / 60.0).coerceIn(0.0, 1.0)
                        val env = minOf(up, down)
                        (seatedBase + (block.targetHrBpm - seatedBase) * env + 2.0 * sin(2.0 * PI * s / 90.0) +
                            rng.nextGaussian(0.0, 1.0)).coerceIn(55.0, 155.0)
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { 16.0 },
                        respFreqHz = 0.32,
                        jitterMs = 5.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        val ep = blockStart + s
                        val cad = (block.stepCadence + rng.nextInt(-3, 4)).coerceIn(80, 145)
                        val mot = (0.17f + rng.nextFloat() * 0.07f) * motionScale
                        samples.add(
                            OneHzSample(
                                epochSec = ep,
                                hrBpm = instHr[s].roundToInt(),
                                rrMs = rrMap[s].orEmpty(),
                                motionG = mot,
                                skinTempC = 33.2f,
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                stepCadence = cad,
                                activityClass = 1,
                                signalQualityLogVar = 0.2f
                            )
                        )
                    }
                    cursorSec += durSec
                }

                is WakingBlock.OutdoorRun -> {
                    val pauseSec = (block.includePauseMin * 60).coerceIn(0, durSec / 3)
                    val pauseStart = if (pauseSec > 0) (durSec * 0.50).toInt() else -1
                    val pauseRange = if (pauseSec > 0) pauseStart until (pauseStart + pauseSec) else IntRange.EMPTY

                    val satSec = block.opticalSaturationSec.coerceIn(0, durSec / 4)
                    val satStart = if (satSec > 0) (durSec * 0.68).toInt() else -1
                    val satRange = if (satSec > 0) satStart until (satStart + satSec) else IntRange.EMPTY

                    // Cadence lock window placed early-to-mid run (minutes 4..8) when true HR is still aerobic (~142..148)
                    val lockRange: IntRange = if (block.cadenceLockMode != CadenceLockMode.NONE && durSec >= 600) {
                        val lStart = minOf(240, durSec / 5)
                        val lEnd = minOf(lStart + 240, durSec - 180)
                        lStart until lEnd
                    } else IntRange.EMPTY
                    val lockRanges = if (!lockRange.isEmpty()) {
                        listOf((blockStart + lockRange.first)..(blockStart + lockRange.last))
                    } else emptyList()

                    val trueHrCurve = DoubleArray(durSec)
                    val opticalHrCurve = DoubleArray(durSec)
                    val cadenceArr = IntArray(durSec)
                    val actClassArr = IntArray(durSec)
                    val workoutRedmiAcc = LinkedHashMap<Long, MutableList<Double>>()

                    val warmupSec = minOf(240, (durSec * 0.16).toInt()).coerceAtLeast(60)
                    val cruiseHr = block.startHrBpm + 0.55 * (block.peakHrBpm - block.startHrBpm)

                    for (s in 0 until durSec) {
                        val inPause = s in pauseRange
                        val frac = s.toDouble() / durSec.toDouble()
                        val trueHr = when {
                            inPause -> {
                                val pFrac = ((s - pauseRange.first) / 45.0).coerceIn(0.0, 1.0)
                                val pauseTarget = sleepRhrBpm + 30.0
                                (cruiseHr - (cruiseHr - pauseTarget) * pFrac + rng.nextGaussian(0.0, 0.8))
                                    .coerceIn(70.0, 195.0)
                            }
                            s < warmupSec -> {
                                val w = s.toDouble() / warmupSec.toDouble()
                                block.startHrBpm + (cruiseHr - block.startHrBpm) * w + rng.nextGaussian(0.0, 0.9)
                            }
                            frac < 0.80 -> {
                                val m = (s - warmupSec).toDouble() / maxOf(1.0, durSec * 0.80 - warmupSec)
                                cruiseHr + (block.peakHrBpm * 0.91 - cruiseHr) * m + rng.nextGaussian(0.0, 1.0)
                            }
                            else -> {
                                // Sustained threshold finish ramp reaching peakHrBpm cleanly (>= 30s at top)
                                val f = ((frac - 0.80) / 0.15).coerceIn(0.0, 1.0)
                                block.peakHrBpm * 0.91 + (block.peakHrBpm - block.peakHrBpm * 0.91) * f +
                                    rng.nextGaussian(0.0, 0.7)
                            }
                        }.coerceIn(65.0, 220.0)

                        trueHrCurve[s] = trueHr
                        if (!inPause) {
                            val epMin = (blockStart + s) / 60L
                            workoutRedmiAcc.getOrPut(epMin) { ArrayList(60) }
                                .add((trueHr + block.redmiTrueHrOffsetBpm).coerceIn(65.0, 220.0))
                        }

                        val inLock = s in lockRange && !inPause
                        val cad = when {
                            inPause -> 0
                            inLock && block.cadenceLockMode == CadenceLockMode.DOUBLE_CADENCE_184_AT_92 -> 92
                            inLock && block.cadenceLockMode == CadenceLockMode.ONE_TO_ONE_176_AT_176 -> 176
                            else -> (block.stepCadence + rng.nextInt(-3, 4)).coerceIn(145, 205)
                        }
                        cadenceArr[s] = cad
                        actClassArr[s] = if (inPause) 0 else 2

                        opticalHrCurve[s] = when {
                            inLock && block.cadenceLockMode == CadenceLockMode.DOUBLE_CADENCE_184_AT_92 ->
                                184.0 + rng.nextGaussian(0.0, 0.6)
                            inLock && block.cadenceLockMode == CadenceLockMode.ONE_TO_ONE_176_AT_176 ->
                                176.0 + rng.nextGaussian(0.0, 0.6)
                            else -> trueHr
                        }.coerceIn(65.0, 220.0)
                    }

                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = opticalHrCurve,
                        rsaAmpFn = { 7.5 },
                        respFreqHz = 0.45,
                        jitterMs = 3.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        val ep = blockStart + s
                        val isSat = s in satRange
                        val inPause = s in pauseRange
                        val mot = if (inPause) {
                            (0.018f + rng.nextFloat() * 0.012f) * motionScale
                        } else {
                            (0.40f + rng.nextFloat() * 0.18f) * motionScale
                        }
                        samples.add(
                            OneHzSample(
                                epochSec = ep,
                                hrBpm = if (isSat) 0 else opticalHrCurve[s].roundToInt(),
                                rrMs = if (isSat) emptyList() else rrMap[s].orEmpty(),
                                motionG = mot,
                                skinTempC = 32.8f,
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                opticalSaturated = isSat,
                                stepCadence = cadenceArr[s],
                                activityClass = actClassArr[s],
                                signalQualityLogVar = when {
                                    isSat -> 2.5f
                                    s in lockRange -> 1.1f
                                    else -> 0.1f
                                }
                            )
                        )
                    }

                    val redmiMinMap = workoutRedmiAcc.entries
                        .sortedBy { it.key }
                        .associate { (m, vals) -> m to round1(vals.average()) }
                    allRedmiMinuteHr.putAll(redmiMinMap)

                    val activeTrueHrs = (0 until durSec).filter { it !in pauseRange }.map { trueHrCurve[it] }
                    val redmiAvg = activeTrueHrs.average().roundToInt()
                    val redmiMax = activeTrueHrs.maxOrNull()?.roundToInt() ?: block.peakHrBpm
                    val activeSec = (durSec - pauseSec).coerceAtLeast(60)
                    val dateIso = Instant.ofEpochSecond(blockStart).atZone(zoneId).toLocalDate().toString()
                    val avgPace = if (block.distanceMeters > 0) (activeSec * 1000) / block.distanceMeters else null

                    workouts.add(
                        GeneratedWorkout(
                            startEpochSec = blockStart,
                            endEpochSec = blockEnd,
                            activeDurationSec = activeSec,
                            range = blockStart..blockEnd,
                            redmiMinuteHr = redmiMinMap,
                            redmiAvgHr = redmiAvg,
                            redmiMaxHr = redmiMax,
                            cadenceLockRanges = lockRanges,
                            entity = WorkoutEntity(
                                startTimeSec = blockStart,
                                endTimeSec = blockEnd,
                                dateIso = dateIso,
                                sportKind = "OUTDOOR_RUN",
                                sportTitleRu = "Бег",
                                sourceDevice = "Redmi Watch 6 Lite",
                                durationSec = activeSec,
                                distanceMeters = block.distanceMeters,
                                calories = (activeSec / 60.0 * 11.5).roundToInt(),
                                avgPaceSecPerKm = avgPace,
                                bestPaceSecPerKm = avgPace?.let { (it * 0.91).roundToInt() },
                                avgHr = redmiAvg,
                                maxHr = redmiMax,
                                avgCadenceSpm = block.stepCadence,
                                avgStrideCm = 118,
                                strainImpact = 0.0,
                                redmiMinuteHrJson = encodeMinuteHrJson(redmiMinMap),
                                isDemo = false
                            )
                        )
                    )
                    cursorSec += durSec
                }

                is WakingBlock.PostWorkoutCooldown -> {
                    // Exponential vagal reactivation curve hitting exact hrr60 & hrr120 drops
                    val hr60 = (block.peakHrBpm - block.hrr60DropBpm).toDouble()
                    val hr120 = (block.peakHrBpm - block.hrr120DropBpm).toDouble()
                    val asymHr = (sleepRhrBpm + 26.0).coerceAtMost(hr120 - 4.0)
                    val tau = 72.0
                    val instHr = DoubleArray(durSec) { s ->
                        val h = when {
                            s <= 60 -> block.peakHrBpm - (block.peakHrBpm - hr60) * (1.0 - exp(-s / 38.0)) / (1.0 - exp(-60.0 / 38.0))
                            s <= 120 -> hr60 - (hr60 - hr120) * ((s - 60) / 60.0)
                            else -> asymHr + (hr120 - asymHr) * exp(-(s - 120) / tau)
                        }
                        (h + rng.nextGaussian(0.0, 0.5)).coerceIn(50.0, 215.0)
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { 18.0 },
                        respFreqHz = 0.30,
                        jitterMs = 4.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        samples.add(
                            OneHzSample(
                                epochSec = blockStart + s,
                                hrBpm = instHr[s].roundToInt(),
                                rrMs = rrMap[s].orEmpty(),
                                motionG = (0.022f + rng.nextFloat() * 0.014f) * motionScale,
                                skinTempC = 33.4f,
                                coarseAsleep = false,
                                coarseSleepState = 0,
                                stepCadence = 0,
                                activityClass = 0,
                                signalQualityLogVar = -0.5f
                            )
                        )
                    }
                    cursorSec += durSec
                }

                is WakingBlock.DaytimeNap -> {
                    val napHr = sleepRhrBpm + block.hrOffsetAboveSleepRhr
                    val instHr = DoubleArray(durSec) {
                        (napHr + rng.nextGaussian(0.0, 0.5)).coerceIn(40.0, 100.0)
                    }
                    val rrMap = synthesizeBlockRr(
                        blockStart = blockStart,
                        durSec = durSec,
                        startBeatMs = tBeatMs,
                        hrCurve = instHr,
                        rsaAmpFn = { meanRr -> (meanRr * 0.11).coerceIn(35.0, meanRr * 0.15) },
                        respFreqHz = 0.24,
                        jitterMs = 4.0,
                        rng = rng
                    ) { tBeatMs = it }

                    for (s in 0 until durSec) {
                        samples.add(
                            OneHzSample(
                                epochSec = blockStart + s,
                                hrBpm = instHr[s].roundToInt(),
                                rrMs = rrMap[s].orEmpty(),
                                motionG = (0.006f + rng.nextFloat() * 0.006f) * motionScale,
                                skinTempC = 34.4f,
                                coarseAsleep = true,
                                coarseSleepState = 2,
                                stepCadence = 0,
                                activityClass = 0,
                                signalQualityLogVar = -1.3f
                            )
                        )
                    }
                    cursorSec += durSec
                }
            }
        }

        return GeneratedWakingDay(
            samples = samples,
            startEpochSec = startEpochSec,
            endEpochSec = (cursorSec - 1L).coerceAtLeast(startEpochSec),
            sleepRhrBpm = sleepRhrBpm,
            sleepRmssdMs = sleepRmssdMs,
            wearSite = wearSite,
            redmiMinuteHrByEpochMin = allRedmiMinuteHr,
            workouts = workouts,
            blockRanges = blockRanges
        )
    }

    private fun synthesizeBlockRr(
        blockStart: Long,
        durSec: Int,
        startBeatMs: Long,
        hrCurve: DoubleArray,
        rsaAmpFn: (meanRrMs: Double) -> Double,
        respFreqHz: Double,
        jitterMs: Double,
        rng: Random,
        onEndBeatMs: (Long) -> Unit
    ): Map<Int, List<Int>> {
        val out = HashMap<Int, MutableList<Int>>(durSec)
        val blockStartMs = blockStart * 1000L
        val blockEndMs = (blockStart + durSec) * 1000L
        var tMs = if (startBeatMs in blockStartMs until blockEndMs) startBeatMs else blockStartMs + 100L
        while (tMs < blockEndMs) {
            val s = ((tMs - blockStartMs) / 1000L).toInt().coerceIn(0, durSec - 1)
            val meanRr = 60_000.0 / hrCurve[s]
            val amp = rsaAmpFn(meanRr)
            val relSec = (tMs - blockStartMs) / 1000.0
            val rr = (meanRr + amp * sin(2.0 * PI * respFreqHz * relSec) + rng.nextGaussian(0.0, jitterMs))
                .roundToInt()
                .coerceIn(290, 1850)
            out.getOrPut(s) { ArrayList(2) }.add(rr)
            tMs += rr.toLong()
        }
        onEndBeatMs(tMs)
        return out
    }

    private fun encodeMinuteHrJson(map: Map<Long, Double>): String {
        if (map.isEmpty()) return ""
        return map.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { (k, v) ->
            "\"$k\":${String.format(Locale.US, "%.1f", v)}"
        }
    }

    // ============================================================================================
    // 3. REALISTIC MULTI-WEEK USER JOURNEYS
    // ============================================================================================

    enum class UserJourneyKind {
        /** Journey A: 30 days clean consistent `WHOOP_1HZ` user. */
        HEALTHY_CONSISTENT,
        /** Journey B: Day 1 sleep-less, days 2–14 calibrating, days 15–30 ready. */
        COLD_START,
        /** Journey C: 120 days `WHOOP_EXPORT` (HRV ~30 ms) + 10 days live `WHOOP_1HZ` (HRV ~58 ms). */
        MIXED_EXPORT_AND_LIVE,
        /** Journey D1: Endurance athlete (`ATHLETE`, CTL ~14, RHR 47..51) entering parasympathetic saturation. */
        ENDURANCE_ATHLETE_SATURATION,
        /** Journey D2: Regular office worker (`EVERY_OTHER_DAY`, RHR 62) with real sympathetic fatigue / illness. */
        OFFICE_WORKER_FATIGUE,
        /** Journey E: 21d baseline + 3d illness prodrome + 20-day strap-off vacation gap + 5d return. */
        ILLNESS_PRODROME_AND_VACATION_GAP,
        /** Journey F: 90d habit diary with strain-confounded Magnesium, harmful Alcohol (-14%), & 20 random placebos. */
        HABIT_DIARY_CONFOUNDED_AND_FDR
    }

    data class GeneratedUserJourney(
        val kind: UserJourneyKind,
        val params: AlgorithmParams,
        val dailySummaries: List<DailySummaryEntity>,
        val journalEntries: List<JournalEntryEntity> = emptyList(),
        val journalFactors: List<JournalFactorEntity> = emptyList(),
        val workouts: List<WorkoutEntity> = emptyList(),
        val baselineHistoryForLastDay: BaselineHistory,
        val notes: String = ""
    ) {
        /** Build strictly prior BaselineHistory (most-recent-first) before index [dayIndex]. */
        fun baselineHistoryBefore(
            dayIndex: Int,
            maxNights: Int = 28,
            sameSourceOnly: Boolean = true
        ): BaselineHistory {
            if (dayIndex <= 0 || dayIndex > dailySummaries.size) return BaselineHistory()
            val targetSource = dailySummaries.getOrNull(dayIndex)?.sourceKind
            val prior = dailySummaries.subList(0, dayIndex)
                .filter {
                    it.sleepTotalMin >= 180 &&
                        (!sameSourceOnly || targetSource == null || it.sourceKind == targetSource)
                }
                .takeLast(maxNights)
                .reversed()
            return BaselineHistory(
                hrvValues = prior.mapNotNull { it.hrvRmssdMs.takeIf { v -> v > 1.0 } },
                rhrValues = prior.mapNotNull { it.rhrBpm.takeIf { v -> v > 30.0 } },
                respValues = prior.mapNotNull { it.respiratoryRateBpm },
                skinTempValues = prior.mapNotNull { it.skinTempC },
                quietHrrValues = prior.mapNotNull { it.quietHrr },
                recentStrains = prior.map { it.strainScore },
                spo2Values = prior.mapNotNull { it.spo2Pct }
            )
        }

        /** Convert summaries to `CorrelationEngine.DayMetricPoint` keyed by `dateIso`. */
        fun toCorrelationMetrics(
            includePriorDayStrain: Boolean = true
        ): Map<String, CorrelationEngine.DayMetricPoint> {
            val strainByDate = dailySummaries.associate { it.dateIso to it.strainScore }
            return dailySummaries
                .filter { it.sleepTotalMin >= 180 }
                .associate { d ->
                    val parsedDate = runCatching { LocalDate.parse(d.dateIso) }.getOrNull()
                    val prevStrain = if (includePriorDayStrain && parsedDate != null) {
                        strainByDate[parsedDate.minusDays(1).toString()]
                    } else null
                    d.dateIso to CorrelationEngine.DayMetricPoint(
                        dateIso = d.dateIso,
                        recoveryPct = d.recoveryPct.toDouble(),
                        hrvMs = d.hrvRmssdMs.takeIf { it > 1.0 },
                        rhrBpm = d.rhrBpm.takeIf { it > 30.0 },
                        deepMin = d.deepMin.toDouble(),
                        remMin = d.remMin.toDouble(),
                        sourceKind = d.sourceKind,
                        priorDayStrain = prevStrain,
                        dayOfWeek = parsedDate?.dayOfWeek?.value
                    )
                }
        }

        /** Convert `journalFactors` to `CorrelationEngine.DayFactorTag`. */
        fun toCorrelationTags(): List<CorrelationEngine.DayFactorTag> =
            journalFactors.map { f ->
                CorrelationEngine.DayFactorTag(
                    nextMorningDateIso = f.affectsMorningDateIso,
                    factorKey = f.factorKey,
                    labelRu = f.labelRu,
                    category = f.category
                )
            }
    }

    /** Convenience helper returning Journey D as a direct side-by-side pair `(athlete, officeWorker)`. */
    fun generateAthleteVsOfficePair(
        endDate: LocalDate = LocalDate.of(2026, 12, 24),
        seed: Long = 3400L
    ): Pair<GeneratedUserJourney, GeneratedUserJourney> =
        generateUserHistory(UserJourneyKind.ENDURANCE_ATHLETE_SATURATION, endDate = endDate, seed = seed) to
            generateUserHistory(UserJourneyKind.OFFICE_WORKER_FATIGUE, endDate = endDate, seed = seed + 1L)

    fun generateUserHistory(
        kind: UserJourneyKind,
        endDate: LocalDate = LocalDate.of(2026, 12, 24),
        zoneId: ZoneId = DEFAULT_ZONE,
        seed: Long = 3000L + kind.ordinal * 101L
    ): GeneratedUserJourney = when (kind) {
        UserJourneyKind.HEALTHY_CONSISTENT -> buildHealthyConsistentJourney(endDate, zoneId, seed)
        UserJourneyKind.COLD_START -> buildColdStartJourney(endDate, zoneId, seed)
        UserJourneyKind.MIXED_EXPORT_AND_LIVE -> buildMixedExportAndLiveJourney(endDate, zoneId, seed)
        UserJourneyKind.ENDURANCE_ATHLETE_SATURATION -> buildEnduranceAthleteJourney(endDate, zoneId, seed)
        UserJourneyKind.OFFICE_WORKER_FATIGUE -> buildOfficeWorkerFatigueJourney(endDate, zoneId, seed)
        UserJourneyKind.ILLNESS_PRODROME_AND_VACATION_GAP -> buildIllnessAndVacationJourney(endDate, zoneId, seed)
        UserJourneyKind.HABIT_DIARY_CONFOUNDED_AND_FDR -> buildHabitConfoundedFdrJourney(endDate, zoneId, seed)
    }

    private fun buildHealthyConsistentJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            trainingFrequency = "EVERY_OTHER_DAY",
            primaryGoal = "FITNESS",
            restingHrFallbackBpm = 57.0
        )
        val totalDays = 30
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val tracker = EwmaTracker(seedStrain = 9.0)

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            val hrv = (62.0 + rng.nextGaussian(0.0, 5.5)).coerceIn(45.0, 82.0)
            val rhr = (57.0 + rng.nextGaussian(0.0, 1.2)).coerceIn(53.0, 61.5)
            val resp = (14.8 + rng.nextGaussian(0.0, 0.35)).coerceIn(13.5, 16.0)
            val temp = (34.40 + rng.nextGaussian(0.0, 0.11)).coerceIn(34.0, 34.8)
            val spo2 = (96.8 + rng.nextGaussian(0.0, 0.45)).coerceIn(95.0, 99.0)
            val sleepMin = (475 + rng.nextGaussian(0.0, 20.0).roundToInt()).coerceIn(420, 530)
            val strain = if (i % 2 == 0) (11.5 + rng.nextDouble() * 3.0) else (6.5 + rng.nextDouble() * 2.5)
            val rec = (72 + ((hrv - 62.0) * 1.4 - (rhr - 57.0) * 3.5).roundToInt()).coerceIn(42, 95)

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.40) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 23,
                    bedtimeMin = (15 + rng.nextInt(-18, 19)).coerceIn(0, 59),
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = 62.0
                )
            )
        }
        return GeneratedUserJourney(
            kind = UserJourneyKind.HEALTHY_CONSISTENT,
            params = params,
            dailySummaries = summaries,
            baselineHistoryForLastDay = baselineFromList(summaries.dropLast(1)),
            notes = "30d clean WHOOP_1HZ baseline (HRV ~62 ms, RHR ~57 bpm, regular 23:15 sleep)."
        )
    }

    private fun buildColdStartJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            trainingFrequency = "EVERY_OTHER_DAY",
            primaryGoal = "FITNESS",
            restingHrFallbackBpm = 60.0
        )
        val totalDays = 30
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val tracker = EwmaTracker(seedStrain = 7.5)

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            if (i == 0) {
                // Day 1: band paired mid-afternoon, zero prior sleep, waking daytime strain only
                val strain = 5.4
                val ew = tracker.step(strain, gapDays = 1)
                summaries.add(
                    DailySummaryEntity(
                        dateIso = date.toString(),
                        recoveryPct = 0,
                        recoveryLabelRu = "Калибровка",
                        hrvRmssdMs = 0.0,
                        hrvDeltaPct = 0,
                        rhrBpm = 0.0,
                        strainScore = strain,
                        strainTargetMin = 6.0,
                        strainTargetMax = 10.0,
                        stressScore0To3 = 0.9,
                        stressLevelRu = "Низкий",
                        sleepTotalMin = 0,
                        sleepNeedMin = params.baseSleepNeedMin,
                        sleepDebtMin = 0,
                        sleepEfficiencyPct = 0,
                        sleepPerformancePct = 0,
                        awakeMin = 0,
                        lightMin = 0,
                        deepMin = 0,
                        remMin = 0,
                        respiratoryRateBpm = null,
                        skinTempC = null,
                        skinTempDeltaC = null,
                        spo2Pct = null,
                        sleepStartEpochSec = 0L,
                        sleepEndEpochSec = 0L,
                        hypnogramJson = "[]",
                        stressSeriesCsv = "0.70,0.85,1.10,0.95",
                        isDemo = false,
                        energyKcal = 1850,
                        acwrRatio = ew.acwr,
                        ctlLoad = ew.ctl,
                        atlLoad = ew.atl,
                        sourceKind = "WHOOP_1HZ",
                        recoveryStatus = "NO_NIGHT_DATA",
                        hrvQuality = "INSUFFICIENT",
                        rhrQuality = "INSUFFICIENT"
                    )
                )
                continue
            }

            // Days 2..14 calibrating (<14 prior valid nights), Days 15..30 ready (>=14 prior valid nights)
            val hrv = (56.0 + rng.nextGaussian(0.0, 5.0)).coerceIn(40.0, 74.0)
            val rhr = (59.5 + rng.nextGaussian(0.0, 1.3)).coerceIn(55.0, 64.0)
            val resp = (15.1 + rng.nextGaussian(0.0, 0.35)).coerceIn(13.8, 16.5)
            val temp = (34.35 + rng.nextGaussian(0.0, 0.12)).coerceIn(33.9, 34.7)
            val spo2 = (96.5 + rng.nextGaussian(0.0, 0.5)).coerceIn(94.8, 99.0)
            val sleepMin = (465 + rng.nextGaussian(0.0, 22.0).roundToInt()).coerceIn(400, 520)
            val strain = if (i % 3 == 0) (12.0 + rng.nextDouble() * 2.5) else (7.0 + rng.nextDouble() * 2.5)
            val rec = (69 + ((hrv - 56.0) * 1.3 - (rhr - 59.5) * 3.2).roundToInt()).coerceIn(38, 92)

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 6) round2(temp - 34.35) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 23,
                    bedtimeMin = 20,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = if (i >= 4) 56.0 else null
                )
            )
        }
        return GeneratedUserJourney(
            kind = UserJourneyKind.COLD_START,
            params = params,
            dailySummaries = summaries,
            baselineHistoryForLastDay = baselineFromList(summaries.dropLast(1)),
            notes = "Day 1 sleep-less unboxing, Days 2..14 calibrating (<14 valid nights), Days 15..30 calibrated."
        )
    }

    private fun buildMixedExportAndLiveJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            trainingFrequency = "EVERY_OTHER_DAY",
            primaryGoal = "FITNESS",
            restingHrFallbackBpm = 58.0
        )
        val exportDays = 120
        val liveDays = 10
        val totalDays = exportDays + liveDays
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val journalEntries = ArrayList<JournalEntryEntity>()
        val journalFactors = ArrayList<JournalFactorEntity>()
        val tracker = EwmaTracker(seedStrain = 9.5)

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            val isLive = i >= exportDays
            val sourceKind = if (isLive) "WHOOP_1HZ" else "WHOOP_EXPORT"
            val hrvBase = if (isLive) 58.0 else 30.0
            val hrvSd = if (isLive) 5.5 else 3.8

            // Simpson's paradox probe: "sauna" (0 true HRV effect) logged mostly in WHOOP_1HZ era;
            // "alcohol" genuinely lowers recovery by -12% & HRV by -20% in BOTH eras.
            val prevDate = date.minusDays(1)
            val hadSauna = if (i > 0) (rng.nextDouble() < if (isLive) 0.80 else 0.10) else false
            val hadAlcohol = if (i > 0) (rng.nextDouble() < 0.20) else false

            val hrv = (hrvBase * (if (hadAlcohol) 0.80 else 1.0) + rng.nextGaussian(0.0, hrvSd))
                .coerceIn(15.0, 110.0)
            val rhr = (58.0 + (if (hadAlcohol) 4.0 else 0.0) + rng.nextGaussian(0.0, 1.4))
                .coerceIn(52.0, 70.0)
            val resp = (15.0 + rng.nextGaussian(0.0, 0.35)).coerceIn(13.5, 17.0)
            val temp = (34.4 + rng.nextGaussian(0.0, 0.14)).coerceIn(33.9, 35.0)
            val spo2 = (96.6 + rng.nextGaussian(0.0, 0.5)).coerceIn(94.5, 99.0)
            val sleepMin = (468 + rng.nextGaussian(0.0, 26.0).roundToInt()).coerceIn(360, 540)
            val strain = (7.5 + rng.nextDouble() * 7.5)
            val baseRec = if (isLive) 69.0 else 66.0
            val rec = (baseRec + (if (hadAlcohol) -12.0 else 0.0) + rng.nextGaussian(0.0, 6.0))
                .roundToInt().coerceIn(22, 97)

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.4) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    strainScore = strain,
                    sourceKind = sourceKind,
                    bedtimeHour = 23,
                    bedtimeMin = 30,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = hrvBase
                )
            )

            val labels = mutableListOf<String>()
            if (hadSauna) {
                labels.add("Сауна")
                journalFactors.add(
                    JournalFactorEntity(
                        entryDateIso = prevDate.toString(),
                        affectsMorningDateIso = date.toString(),
                        factorKey = "sauna",
                        labelRu = "Сауна",
                        category = "Восстановление",
                        valence = "positive"
                    )
                )
            }
            if (hadAlcohol) {
                labels.add("Алкоголь")
                journalFactors.add(
                    JournalFactorEntity(
                        entryDateIso = prevDate.toString(),
                        affectsMorningDateIso = date.toString(),
                        factorKey = "alcohol",
                        labelRu = "Алкоголь",
                        category = "Питание",
                        valence = "negative"
                    )
                )
            }
            if (labels.isNotEmpty()) {
                journalEntries.add(
                    JournalEntryEntity(
                        dateIso = prevDate.toString(),
                        rawText = labels.joinToString(", "),
                        aiSummaryRu = "Тестовый дневник",
                        parsedByAi = true
                    )
                )
            }
        }

        return GeneratedUserJourney(
            kind = UserJourneyKind.MIXED_EXPORT_AND_LIVE,
            params = params,
            dailySummaries = summaries,
            journalEntries = journalEntries,
            journalFactors = journalFactors,
            baselineHistoryForLastDay = baselineFromList(summaries.dropLast(1).filter { it.sourceKind == "WHOOP_1HZ" }),
            notes = "120d WHOOP_EXPORT (HRV ~30 ms) + 10d live WHOOP_1HZ (HRV ~58 ms); sauna tests Simpson's paradox."
        )
    }

    private fun buildEnduranceAthleteJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            maxHrBpm = 192,
            ageYears = 27,
            weightKg = 71.0,
            restingHrFallbackBpm = 49.0,
            baseSleepNeedMin = 510,
            trainingFrequency = "ATHLETE",
            primaryGoal = "PEAK"
        )
        val totalDays = 31 // 28 baseline + 3 parasympathetic saturation days
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val tracker = EwmaTracker(seedStrain = 14.0)

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            val isSaturated = i >= 28
            val hrv = if (isSaturated) {
                (63.0 + rng.nextGaussian(0.0, 2.5)).coerceIn(58.0, 68.0) // ↓HRV -28% from 88 ms baseline
            } else {
                (88.0 + rng.nextGaussian(0.0, 5.5)).coerceIn(76.0, 102.0)
            }
            val rhr = if (isSaturated) {
                (45.0 + rng.nextGaussian(0.0, 0.6)).coerceIn(43.8, 46.2) // ↓RHR -4 bpm below 49 bpm baseline!
            } else {
                (49.0 + rng.nextGaussian(0.0, 1.0)).coerceIn(47.0, 51.0)
            }
            val resp = (13.8 + rng.nextGaussian(0.0, 0.25)).coerceIn(13.0, 14.6)
            val temp = (34.30 + rng.nextGaussian(0.0, 0.08)).coerceIn(34.0, 34.6)
            val spo2 = (97.5 + rng.nextGaussian(0.0, 0.3)).coerceIn(96.5, 99.0)
            val sleepMin = (495 + rng.nextGaussian(0.0, 16.0).roundToInt()).coerceIn(455, 540)
            val strain = when {
                i % 7 == 6 -> 9.0 + rng.nextDouble() * 2.0 // weekly easy recovery day
                i % 2 == 0 -> 15.2 + rng.nextDouble() * 2.5
                else -> 13.0 + rng.nextDouble() * 2.0
            }
            val rec = if (isSaturated) 74 else (76 + rng.nextInt(-8, 9)).coerceIn(55, 96)

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.30) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 22,
                    bedtimeMin = 45,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = 88.0,
                    autonomicState = if (isSaturated) "PARASYMPATHETIC_SATURATION" else "BALANCED"
                )
            )
        }
        return GeneratedUserJourney(
            kind = UserJourneyKind.ENDURANCE_ATHLETE_SATURATION,
            params = params,
            dailySummaries = summaries,
            baselineHistoryForLastDay = baselineFromList(summaries.take(28)),
            notes = "Endurance athlete (CTL ~14, RHR 47..51, HRV ~88 ms) entering parasympathetic saturation on last 3 days (↓HRV ~63 + ↓RHR ~45, clean temp/resp)."
        )
    }

    private fun buildOfficeWorkerFatigueJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            maxHrBpm = 188,
            ageYears = 32,
            weightKg = 84.0,
            restingHrFallbackBpm = 62.0,
            baseSleepNeedMin = 480,
            trainingFrequency = "EVERY_OTHER_DAY",
            primaryGoal = "FITNESS"
        )
        val totalDays = 31 // 28 baseline + 3 sympathetic fatigue / early illness days
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val tracker = EwmaTracker(seedStrain = 7.8)

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            val fatigueDay = i - 27 // 1, 2, 3 on final 3 days
            val hrv = when (fatigueDay) {
                1 -> 41.0
                2 -> 37.5
                3 -> 34.0
                else -> (56.0 + rng.nextGaussian(0.0, 4.5)).coerceIn(45.0, 68.0)
            }
            val rhr = when (fatigueDay) {
                1 -> 66.5
                2 -> 68.5
                3 -> 70.0
                else -> (62.0 + rng.nextGaussian(0.0, 1.1)).coerceIn(59.5, 64.5)
            }
            val resp = when (fatigueDay) {
                1 -> 15.8
                2 -> 16.5
                3 -> 17.4
                else -> (15.2 + rng.nextGaussian(0.0, 0.3)).coerceIn(14.3, 16.0)
            }
            val temp = when (fatigueDay) {
                1 -> 34.55
                2 -> 34.80
                3 -> 35.15
                else -> (34.35 + rng.nextGaussian(0.0, 0.10)).coerceIn(34.05, 34.65)
            }
            val spo2 = (96.4 - (if (fatigueDay == 3) 1.0 else 0.0) + rng.nextGaussian(0.0, 0.4)).coerceIn(94.0, 99.0)
            val sleepMin = if (fatigueDay > 0) 415 else (455 + rng.nextGaussian(0.0, 22.0).roundToInt()).coerceIn(390, 510)
            val strain = if (i % 2 == 0) (9.5 + rng.nextDouble() * 2.5) else (5.5 + rng.nextDouble() * 2.0)
            val rec = when (fatigueDay) {
                1 -> 39
                2 -> 28
                3 -> 21
                else -> (68 + rng.nextInt(-10, 11)).coerceIn(42, 92)
            }

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.35) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 23,
                    bedtimeMin = 40,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = 56.0,
                    autonomicState = when (fatigueDay) {
                        1, 2 -> "SYMPATHETIC_FATIGUE"
                        3 -> "ILLNESS_WARNING"
                        else -> "BALANCED"
                    },
                    illnessRisk0To1 = when (fatigueDay) {
                        1 -> 0.28
                        2 -> 0.56
                        3 -> 0.82
                        else -> 0.04
                    }
                )
            )
        }
        return GeneratedUserJourney(
            kind = UserJourneyKind.OFFICE_WORKER_FATIGUE,
            params = params,
            dailySummaries = summaries,
            baselineHistoryForLastDay = baselineFromList(summaries.take(28)),
            notes = "Regular office worker (EVERY_OTHER_DAY, RHR ~62, HRV ~56) entering real sympathetic fatigue & prodromal illness on final 3 days."
        )
    }

    private fun buildIllnessAndVacationJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            trainingFrequency = "DAILY",
            primaryGoal = "FITNESS",
            restingHrFallbackBpm = 57.0
        )
        // Timeline: 21d baseline + 3d illness prodrome + [20-day missing strap-off vacation gap] + 5d return
        // Total calendar span = 21 + 3 + 20 + 5 = 49 days (29 recorded summaries)
        val startDate = endDate.minusDays(48L)
        val summaries = ArrayList<DailySummaryEntity>(29)
        val journalEntries = ArrayList<JournalEntryEntity>()
        val tracker = EwmaTracker(seedStrain = 10.5)

        // Phase 1: 21 clean baseline days (offsets 0..20)
        for (i in 0 until 21) {
            val date = startDate.plusDays(i.toLong())
            val hrv = (64.0 + rng.nextGaussian(0.0, 4.5)).coerceIn(52.0, 78.0)
            val rhr = (57.0 + rng.nextGaussian(0.0, 1.0)).coerceIn(54.5, 59.5)
            val resp = (14.8 + rng.nextGaussian(0.0, 0.25)).coerceIn(14.0, 15.6)
            val temp = (34.35 + rng.nextGaussian(0.0, 0.09)).coerceIn(34.05, 34.65)
            val spo2 = (97.0 + rng.nextGaussian(0.0, 0.35)).coerceIn(95.8, 98.5)
            val strain = if (i % 2 == 0) (11.5 + rng.nextDouble() * 2.5) else (8.0 + rng.nextDouble() * 2.0)

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = (73 + rng.nextInt(-8, 9)).coerceIn(50, 94),
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.35) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = 475 + rng.nextInt(-18, 19),
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 23,
                    bedtimeMin = 15,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = 64.0
                )
            )
        }

        // Phase 2: 3 illness prodrome days (offsets 21, 22, 23): Temp +0.6°C, Resp +1.8/min, RHR +6, HRV -30%
        val prodromeSteps = listOf(
            // (dTemp, dResp, dRhr, hrvMult, dSpo2, strain, rec, illnessRisk)
            ProdromeDay(0.35, 0.9, 3.0, 0.82, -0.3, 6.5, 44, 0.38),
            ProdromeDay(0.55, 1.5, 5.0, 0.73, -0.8, 4.5, 31, 0.65),
            ProdromeDay(0.65, 1.9, 6.2, 0.68, -1.2, 3.0, 22, 0.84)
        )
        prodromeSteps.forEachIndexed { idx, p ->
            val date = startDate.plusDays((21 + idx).toLong())
            val hrv = round1(64.0 * p.hrvMult)
            val rhr = round1(57.0 + p.dRhr)
            val resp = round1(14.8 + p.dResp)
            val temp = round2(34.35 + p.dTemp)
            val spo2 = round1(97.0 + p.dSpo2)
            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = p.rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = p.dTemp,
                    spo2Pct = spo2,
                    sleepTotalMin = 490 + idx * 15,
                    strainScore = p.strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 22,
                    bedtimeMin = 30,
                    zoneId = zoneId,
                    ewma = tracker.step(p.strain, gapDays = 1),
                    priorHrvMed = 64.0,
                    autonomicState = if (idx >= 1) "ILLNESS_WARNING" else "SYMPATHETIC_FATIGUE",
                    illnessRisk0To1 = p.illnessRisk
                )
            )
            if (idx == 2) {
                journalEntries.add(
                    JournalEntryEntity(
                        dateIso = date.toString(),
                        rawText = "Першит горло, озноб, температура",
                        aiSummaryRu = "Признаки ОРВИ",
                        parsedByAi = true,
                        isIllness = true
                    )
                )
            }
        }

        // Phase 3: 20-day strap-off vacation gap (offsets 24..43 omitted completely!)
        // Phase 4: 5 post-vacation return days (offsets 44..48; first return day has gapDays = 21)
        for (r in 0 until 5) {
            val date = startDate.plusDays((44 + r).toLong())
            val gap = if (r == 0) 21 else 1
            val hrv = (65.0 + rng.nextGaussian(0.0, 4.0)).coerceIn(55.0, 76.0)
            val rhr = (56.5 + rng.nextGaussian(0.0, 1.0)).coerceIn(54.0, 59.0)
            val resp = (14.7 + rng.nextGaussian(0.0, 0.25)).coerceIn(14.0, 15.4)
            val temp = (34.35 + rng.nextGaussian(0.0, 0.08)).coerceIn(34.1, 34.6)
            val spo2 = (97.1 + rng.nextGaussian(0.0, 0.3)).coerceIn(96.0, 98.5)
            val strain = 7.5 + r * 0.8

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = 76 + rng.nextInt(-5, 6),
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = round2(temp - 34.35),
                    spo2Pct = spo2,
                    sleepTotalMin = 480 + rng.nextInt(-15, 16),
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = 23,
                    bedtimeMin = 15,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = gap),
                    priorHrvMed = 64.0
                )
            )
        }

        return GeneratedUserJourney(
            kind = UserJourneyKind.ILLNESS_PRODROME_AND_VACATION_GAP,
            params = params,
            dailySummaries = summaries,
            journalEntries = journalEntries,
            baselineHistoryForLastDay = baselineFromList(summaries.dropLast(1)),
            notes = "21d baseline -> 3d illness prodrome (+0.65C, +1.9 rpm, +6.2 bpm, -32% HRV) -> 20d strap-off gap -> 5d return."
        )
    }

    private data class ProdromeDay(
        val dTemp: Double,
        val dResp: Double,
        val dRhr: Double,
        val hrvMult: Double,
        val dSpo2: Double,
        val strain: Double,
        val rec: Int,
        val illnessRisk: Double
    )

    private fun buildHabitConfoundedFdrJourney(
        endDate: LocalDate,
        zoneId: ZoneId,
        seed: Long
    ): GeneratedUserJourney {
        val rng = Random(seed)
        val params = AlgorithmParams(
            trainingFrequency = "EVERY_OTHER_DAY",
            primaryGoal = "FITNESS",
            restingHrFallbackBpm = 58.0
        )
        val totalDays = 90
        val startDate = endDate.minusDays((totalDays - 1).toLong())
        val summaries = ArrayList<DailySummaryEntity>(totalDays)
        val journalEntries = ArrayList<JournalEntryEntity>(totalDays)
        val journalFactors = ArrayList<JournalFactorEntity>(totalDays * 8)
        val tracker = EwmaTracker(seedStrain = 9.5)

        // Pre-draw day-level strains & habits so day `d` habits + day `d` strain cleanly determine morning `d + 1`!
        val dayStrains = DoubleArray(totalDays) { d ->
            val isHardDay = rng.nextDouble() < 0.40
            if (isHardDay) round1(14.5 + rng.nextDouble() * 4.0) else round1(5.0 + rng.nextDouble() * 5.0)
        }
        val placeboProbs = DoubleArray(20) { k -> 0.20 + (k % 6) * 0.045 }

        // Pre-generate habits logged on day `d` (affecting morning `d + 1`)
        val tookMagnesium = BooleanArray(totalDays)
        val drankAlcohol = BooleanArray(totalDays)
        val earlyBedtime = BooleanArray(totalDays)
        val placebos = Array(totalDays) { BooleanArray(20) }

        for (d in 0 until totalDays - 1) {
            val hard = dayStrains[d] >= 14.0
            // Confounded habit: user takes Magnesium 85% of the time after hard training, only 8% on easy days!
            tookMagnesium[d] = rng.nextDouble() < if (hard) 0.85 else 0.08
            // Independent real negative habit (~24% prevalence)
            drankAlcohol[d] = rng.nextDouble() < 0.24
            // Independent real positive habit (~30% prevalence)
            earlyBedtime[d] = rng.nextDouble() < 0.30
            // 20 pure-null random placebo habits
            for (p in 0 until 20) {
                placebos[d][p] = rng.nextDouble() < placeboProbs[p]
            }
        }

        for (i in 0 until totalDays) {
            val date = startDate.plusDays(i.toLong())
            val prevIdx = i - 1
            val prevHard = prevIdx >= 0 && dayStrains[prevIdx] >= 14.0
            val prevAlc = prevIdx >= 0 && drankAlcohol[prevIdx]
            val prevEarly = prevIdx >= 0 && earlyBedtime[prevIdx]
            // Note: prevMag has TRUE causal effect = 0.0% (slightly +0.5% to verify zero harm!)
            val prevMag = prevIdx >= 0 && tookMagnesium[prevIdx]

            val recEffect =
                (if (prevHard) -11.0 else 0.0) +
                    (if (prevAlc) -14.0 else 0.0) +
                    (if (prevEarly) 8.0 else 0.0) +
                    (if (prevMag) 0.5 else 0.0)
            val hrvEffect =
                (if (prevHard) -10.0 else 0.0) +
                    (if (prevAlc) -14.0 else 0.0) +
                    (if (prevEarly) 7.0 else 0.0)
            val rhrEffect =
                (if (prevHard) 2.6 else 0.0) +
                    (if (prevAlc) 4.5 else 0.0) +
                    (if (prevEarly) -1.5 else 0.0)
            val remEffectMin = if (prevAlc) -18 else 0
            val deepEffectMin = if (prevEarly) 12 else 0

            val rec = (70.0 + recEffect + rng.nextGaussian(0.0, 4.2)).roundToInt().coerceIn(12, 98)
            val hrv = (62.0 + hrvEffect + rng.nextGaussian(0.0, 4.0)).coerceIn(24.0, 98.0)
            val rhr = (58.0 + rhrEffect + rng.nextGaussian(0.0, 1.0)).coerceIn(51.0, 74.0)
            val resp = (14.9 + (if (prevAlc) 0.6 else 0.0) + rng.nextGaussian(0.0, 0.25)).coerceIn(13.5, 17.5)
            val temp = (34.4 + rng.nextGaussian(0.0, 0.10)).coerceIn(34.0, 34.8)
            val spo2 = (96.8 + rng.nextGaussian(0.0, 0.4)).coerceIn(95.0, 99.0)
            val sleepMin = (465 + (if (prevEarly) 25 else 0) + rng.nextGaussian(0.0, 18.0).roundToInt())
                .coerceIn(370, 540)
            val deepMin = (92 + deepEffectMin + rng.nextInt(-8, 9)).coerceIn(45, 150)
            val remMin = (108 + remEffectMin + rng.nextInt(-8, 9)).coerceIn(45, 160)
            val strain = dayStrains[i]

            summaries.add(
                makeDailySummary(
                    date = date,
                    recoveryPct = rec,
                    hrvMs = hrv,
                    rhrBpm = rhr,
                    respBpm = resp,
                    skinTempC = temp,
                    skinTempDeltaC = if (i >= 5) round2(temp - 34.4) else null,
                    spo2Pct = spo2,
                    sleepTotalMin = sleepMin,
                    deepMinOverride = deepMin,
                    remMinOverride = remMin,
                    strainScore = strain,
                    sourceKind = "WHOOP_1HZ",
                    bedtimeHour = if (prevEarly) 22 else 23,
                    bedtimeMin = if (prevEarly) 30 else 35,
                    zoneId = zoneId,
                    ewma = tracker.step(strain, gapDays = 1),
                    priorHrvMed = 62.0
                )
            )

            // Record journal factors for day `i` affecting next morning `i + 1`
            if (i < totalDays - 1) {
                val entryIso = date.toString()
                val nextMorningIso = date.plusDays(1).toString()
                val labels = ArrayList<String>()
                if (tookMagnesium[i]) {
                    labels.add("Магний")
                    journalFactors.add(
                        JournalFactorEntity(
                            entryDateIso = entryIso,
                            affectsMorningDateIso = nextMorningIso,
                            factorKey = "magnesium",
                            labelRu = "Магний",
                            category = "Восстановление",
                            valence = "positive"
                        )
                    )
                }
                if (drankAlcohol[i]) {
                    labels.add("Алкоголь")
                    journalFactors.add(
                        JournalFactorEntity(
                            entryDateIso = entryIso,
                            affectsMorningDateIso = nextMorningIso,
                            factorKey = "alcohol",
                            labelRu = "Алкоголь",
                            category = "Питание",
                            valence = "negative"
                        )
                    )
                }
                if (earlyBedtime[i]) {
                    labels.add("Ранний отбой")
                    journalFactors.add(
                        JournalFactorEntity(
                            entryDateIso = entryIso,
                            affectsMorningDateIso = nextMorningIso,
                            factorKey = "early_bedtime",
                            labelRu = "Ранний отбой",
                            category = "Сон",
                            valence = "positive"
                        )
                    )
                }
                for (p in 0 until 20) {
                    if (placebos[i][p]) {
                        val num = String.format(Locale.US, "%02d", p + 1)
                        val key = "placebo_$num"
                        val lbl = "Плацебо #$num"
                        journalFactors.add(
                            JournalFactorEntity(
                                entryDateIso = entryIso,
                                affectsMorningDateIso = nextMorningIso,
                                factorKey = key,
                                labelRu = lbl,
                                category = "Привычка",
                                valence = "neutral"
                            )
                        )
                    }
                }
                if (labels.isNotEmpty()) {
                    journalEntries.add(
                        JournalEntryEntity(
                            dateIso = entryIso,
                            rawText = labels.joinToString(", "),
                            aiSummaryRu = "Дневник привычек",
                            parsedByAi = true
                        )
                    )
                }
            }
        }

        return GeneratedUserJourney(
            kind = UserJourneyKind.HABIT_DIARY_CONFOUNDED_AND_FDR,
            params = params,
            dailySummaries = summaries,
            journalEntries = journalEntries,
            journalFactors = journalFactors,
            baselineHistoryForLastDay = baselineFromList(summaries.dropLast(1)),
            notes = "90d habit diary: Magnesium confounded by hard strain (true 0%, naive ~-8%), Alcohol true -14% Recovery, Early Bedtime true +8%, + 20 null placebos for FDR control."
        )
    }

    private data class EwmaState(val ctl: Double, val atl: Double, val acwr: Double)

    private class EwmaTracker(seedStrain: Double) {
        private val cal = StrainCalibration.DEFAULT
        private var ctlLinear = strainToLinear(seedStrain)
        private var atlLinear = ctlLinear

        fun step(strainScore: Double, gapDays: Int): EwmaState {
            val skipped = (gapDays - 1).coerceIn(0, 30)
            if (skipped > 0) {
                atlLinear *= 0.75.pow(skipped)
                ctlLinear *= (27.0 / 29.0).pow(skipped)
            }
            val load = strainToLinear(strainScore)
            atlLinear += 0.25 * (load - atlLinear)
            ctlLinear += (2.0 / 29.0) * (load - ctlLinear)
            val acwr = if (ctlLinear >= 5.0) atlLinear / ctlLinear else 1.0
            return EwmaState(
                ctl = round1(linearToStrain(ctlLinear)),
                atl = round1(linearToStrain(atlLinear)),
                acwr = round2(acwr)
            )
        }

        private fun strainToLinear(s: Double): Double {
            val clamped = s.coerceIn(0.0, 20.95)
            if (clamped <= 0.0) return 0.0
            val inner = -ln((1.0 - clamped / 21.0).coerceAtLeast(1e-6))
            return cal.capacityC * inner.pow(1.0 / cal.concavityP)
        }

        private fun linearToStrain(load: Double): Double {
            if (load <= 0.0) return 0.0
            return (21.0 * (1.0 - exp(-(load / cal.capacityC).pow(cal.concavityP)))).coerceIn(0.0, 21.0)
        }
    }

    private fun makeDailySummary(
        date: LocalDate,
        recoveryPct: Int,
        hrvMs: Double,
        rhrBpm: Double,
        respBpm: Double?,
        skinTempC: Double?,
        skinTempDeltaC: Double?,
        spo2Pct: Double?,
        sleepTotalMin: Int,
        strainScore: Double,
        sourceKind: String,
        bedtimeHour: Int,
        bedtimeMin: Int,
        zoneId: ZoneId,
        ewma: EwmaState,
        priorHrvMed: Double?,
        deepMinOverride: Int? = null,
        remMinOverride: Int? = null,
        autonomicState: String = "BALANCED",
        illnessRisk0To1: Double = 0.0
    ): DailySummaryEntity {
        val awakeMin = (sleepTotalMin * 0.06).roundToInt().coerceIn(8, 45)
        val stageCap = maxOf(20, sleepTotalMin / 2)
        val deepMin = (deepMinOverride ?: (sleepTotalMin * 0.21).roundToInt()).coerceIn(20, stageCap)
        val remMin = (remMinOverride ?: (sleepTotalMin * 0.23).roundToInt()).coerceIn(20, stageCap)
        val lightMin = (sleepTotalMin - deepMin - remMin).coerceAtLeast(30)
        val tibMin = sleepTotalMin + awakeMin
        val effPct = ((sleepTotalMin * 100.0) / maxOf(1, tibMin)).roundToInt().coerceIn(0, 100)
        val needMin = 480
        val sleepPerf = ((sleepTotalMin * 100.0) / needMin).roundToInt().coerceIn(25, 100)
        val sleepBedDate = if (bedtimeHour >= 18) date.minusDays(1) else date
        val sleepStartSec = sleepBedDate.atTime(bedtimeHour, bedtimeMin).atZone(zoneId).toEpochSecond()
        val sleepEndSec = sleepStartSec + tibMin * 60L
        val hrvDeltaPct = if (priorHrvMed != null && priorHrvMed > 1.0) {
            (((hrvMs - priorHrvMed) / priorHrvMed) * 100.0).roundToInt()
        } else 0
        val recLabel = when {
            recoveryPct >= 67 -> "Высокое"
            recoveryPct >= 34 -> "Среднее"
            else -> "Низкое"
        }
        val hypnoJson = "[{\"s\":0,\"m\":$awakeMin},{\"s\":1,\"m\":${lightMin / 2}},{\"s\":2,\"m\":$deepMin}," +
            "{\"s\":3,\"m\":$remMin},{\"s\":1,\"m\":${lightMin - lightMin / 2}}]"

        return DailySummaryEntity(
            dateIso = date.toString(),
            recoveryPct = recoveryPct.coerceIn(1, 99),
            recoveryLabelRu = recLabel,
            hrvRmssdMs = round1(hrvMs),
            hrvDeltaPct = hrvDeltaPct,
            rhrBpm = round1(rhrBpm),
            strainScore = round1(strainScore),
            strainTargetMin = round1((ewma.ctl - 2.0).coerceIn(4.0, 16.0)),
            strainTargetMax = round1((ewma.ctl + 2.5).coerceIn(7.0, 19.5)),
            stressScore0To3 = 0.85,
            stressLevelRu = "Низкий",
            sleepTotalMin = sleepTotalMin,
            sleepNeedMin = needMin,
            sleepDebtMin = (needMin - sleepTotalMin).coerceIn(0, 150),
            sleepEfficiencyPct = effPct,
            sleepPerformancePct = sleepPerf,
            awakeMin = awakeMin,
            lightMin = lightMin,
            deepMin = deepMin,
            remMin = remMin,
            respiratoryRateBpm = respBpm?.let { round1(it) },
            skinTempC = skinTempC?.let { round2(it) },
            skinTempDeltaC = skinTempDeltaC?.let { round2(it) },
            spo2Pct = spo2Pct?.let { round1(it) },
            sleepStartEpochSec = sleepStartSec,
            sleepEndEpochSec = sleepEndSec,
            hypnogramJson = hypnoJson,
            stressSeriesCsv = "0.60,0.80,1.05,0.90,0.75,0.65",
            isDemo = false,
            energyKcal = (2050 + strainScore * 95.0).roundToInt(),
            acwrRatio = ewma.acwr,
            ctlLoad = ewma.ctl,
            atlLoad = ewma.atl,
            sourceKind = sourceKind,
            wearSite = "RIGHT_WRIST",
            sleepSolMin = (awakeMin * 0.6).roundToInt().coerceAtLeast(5),
            sleepWasoMin = (awakeMin * 0.4).roundToInt(),
            sleepAwakenings = 1,
            autonomicState = autonomicState,
            illnessRisk0To1 = illnessRisk0To1,
            spo2LowPct = spo2Pct?.let { round1(it - 1.5) },
            spo2ValidMin = if (spo2Pct != null) 380 else null,
            daytimeRestHrBpm = round1(rhrBpm + 10.5),
            daytimeRestRmssdMs = round1(hrvMs * 0.72)
        )
    }

    private fun baselineFromList(days: List<DailySummaryEntity>): BaselineHistory {
        val valid = days.filter { it.sleepTotalMin >= 180 }.takeLast(28).reversed()
        return BaselineHistory(
            hrvValues = valid.mapNotNull { it.hrvRmssdMs.takeIf { v -> v > 1.0 } },
            rhrValues = valid.mapNotNull { it.rhrBpm.takeIf { v -> v > 30.0 } },
            respValues = valid.mapNotNull { it.respiratoryRateBpm },
            skinTempValues = valid.mapNotNull { it.skinTempC },
            quietHrrValues = valid.mapNotNull { it.quietHrr },
            recentStrains = valid.map { it.strainScore },
            spo2Values = valid.mapNotNull { it.spo2Pct }
        )
    }

    // ============================================================================================
    // 4. REALISTIC 7-DAY OMRON M7 HBPM GENERATOR
    // ============================================================================================

    data class HbpmConfig(
        val endDate: LocalDate = LocalDate.of(2026, 12, 24),
        val totalDays: Int = 7,
        val baseMorningSys: Int = 128,
        val baseMorningDia: Int = 81,
        val baseEveningSys: Int = 122,
        val baseEveningDia: Int = 77,
        val basePulseBpm: Int = 66,
        /** ESH Day-1 orientation elevation applied on the earliest day of the series. */
        val day1ElevationSys: Int = 10,
        val day1ElevationDia: Int = 6,
        /** When true, reading #1 of triple sessions exhibits a +10..+14 mmHg alerting spike. */
        val includeAlertingReading1: Boolean = true,
        /** Include the 3 individual sub-readings alongside each session summary row. */
        val includeSubReadings: Boolean = true,
        /** Mix realistic non-HBPM noise rows (`POST_WORKOUT`, `SYMPTOMS`, `DAY`). */
        val includeNoiseReadings: Boolean = false,
        /** Inject a `cuffWrapLoose = true` +30 mmHg spike inside one morning triple session. */
        val includeCuffWrapLooseInTriple: Boolean = false,
        /** Inject a 4-reading morning anxiety cluster on one day to test over-weighting bias. */
        val includeAnxietyClusterMorning: Boolean = false,
        /** Inject a hypertensive crisis reading (>= 180/110). */
        val includeCrisisReading: Boolean = false,
        val zoneId: ZoneId = ZoneOffset.UTC,
        val seed: Long = 4001L
    )

    data class GeneratedHbpmDataset(
        val config: HbpmConfig,
        val allRows: List<BloodPressureEntity>,
        val summaryOnlyRows: List<BloodPressureEntity>,
        val tripleSessionInputs: List<Pair<String, List<BloodPressureAnalyzer.SingleBpInput>>>,
        val cuffLooseTripleInputs: List<BloodPressureAnalyzer.SingleBpInput>?,
        val anxietyClusterRows: List<BloodPressureEntity>,
        val noiseRows: List<BloodPressureEntity>,
        val crisisRow: BloodPressureEntity?,
        val endDate: LocalDate,
        val zoneId: ZoneId
    )

    /** Clean 7-day Omron M7 HBPM dataset (morning + evening triple sessions, optional realistic noise). */
    fun generateHbpmWeek(config: HbpmConfig = HbpmConfig()): GeneratedHbpmDataset {
        require(config.totalDays >= 1) { "totalDays must be >= 1" }
        val rng = Random(config.seed)
        val startDate = config.endDate.minusDays((config.totalDays - 1).toLong())
        val allRows = ArrayList<BloodPressureEntity>()
        val summaryOnly = ArrayList<BloodPressureEntity>()
        val tripleInputs = ArrayList<Pair<String, List<BloodPressureAnalyzer.SingleBpInput>>>()
        var cuffLooseTriple: List<BloodPressureAnalyzer.SingleBpInput>? = null
        val anxietyRows = ArrayList<BloodPressureEntity>()
        val noiseRows = ArrayList<BloodPressureEntity>()
        var crisisRow: BloodPressureEntity? = null

        val cuffLooseDayIdx = (config.totalDays / 2).coerceIn(0, config.totalDays - 1)
        val anxietyDayIdx = (config.totalDays - 2).coerceIn(0, config.totalDays - 1)

        for (d in 0 until config.totalDays) {
            val day = startDate.plusDays(d.toLong())
            val dayIso = day.toString()
            val d1Sys = if (d == 0) config.day1ElevationSys else 0
            val d1Dia = if (d == 0) config.day1ElevationDia else 0

            // --- Morning Triple Session (07:45) ---
            val mBaseEpoch = day.atTime(7, 45).atZone(config.zoneId).toEpochSecond()
            val mTargetSys = config.baseMorningSys + d1Sys + rng.nextInt(-2, 3)
            val mTargetDia = config.baseMorningDia + d1Dia + rng.nextInt(-2, 2)
            val mPulse = config.basePulseBpm + 2 + rng.nextInt(-2, 3)
            val mSessionId = "hbpm_${dayIso}_morning"

            val isCuffLooseSession = config.includeCuffWrapLooseInTriple && d == cuffLooseDayIdx
            val replaceMorningWithAnxietyCluster =
                config.includeAnxietyClusterMorning && d == anxietyDayIdx && !isCuffLooseSession
            if (!replaceMorningWithAnxietyCluster) {
                val mReadings = if (isCuffLooseSession) {
                    // Reading #2 has loose cuff wrap (+30/+17 mmHg artifact) sandwiched between two clean readings
                    listOf(
                        BloodPressureAnalyzer.SingleBpInput(
                            sysMmHg = mTargetSys,
                            diaMmHg = mTargetDia,
                            pulseBpm = mPulse,
                            epochSec = mBaseEpoch,
                            cuffWrapLoose = false
                        ),
                        BloodPressureAnalyzer.SingleBpInput(
                            sysMmHg = mTargetSys + 30,
                            diaMmHg = mTargetDia + 17,
                            pulseBpm = mPulse + 4,
                            epochSec = mBaseEpoch + 65L,
                            cuffWrapLoose = true
                        ),
                        BloodPressureAnalyzer.SingleBpInput(
                            sysMmHg = mTargetSys - 1,
                            diaMmHg = mTargetDia - 1,
                            pulseBpm = mPulse - 1,
                            epochSec = mBaseEpoch + 130L,
                            cuffWrapLoose = false
                        )
                    ).also { cuffLooseTriple = it }
                } else {
                    buildTripleInputs(
                        baseEpoch = mBaseEpoch,
                        settledSys = mTargetSys,
                        settledDia = mTargetDia,
                        settledPulse = mPulse,
                        alertingFirstSpikeSys = if (config.includeAlertingReading1) 10 + rng.nextInt(0, 5) else 1,
                        alertingFirstSpikeDia = if (config.includeAlertingReading1) 6 + rng.nextInt(0, 3) else 1
                    )
                }
                tripleInputs.add(mSessionId to mReadings)
                appendTripleRows(
                    sessionId = mSessionId,
                    dateIso = dayIso,
                    contextTag = "MORNING",
                    readings = mReadings,
                    includeSubReadings = config.includeSubReadings,
                    allOut = allRows,
                    summaryOut = summaryOnly
                )
            }

            // --- Evening Triple Session (20:30) ---
            val eBaseEpoch = day.atTime(20, 30).atZone(config.zoneId).toEpochSecond()
            val eTargetSys = config.baseEveningSys + d1Sys + rng.nextInt(-2, 3)
            val eTargetDia = config.baseEveningDia + d1Dia + rng.nextInt(-2, 2)
            val ePulse = config.basePulseBpm - 2 + rng.nextInt(-2, 3)
            val eSessionId = "hbpm_${dayIso}_evening"

            val eReadings = buildTripleInputs(
                baseEpoch = eBaseEpoch,
                settledSys = eTargetSys,
                settledDia = eTargetDia,
                settledPulse = ePulse,
                alertingFirstSpikeSys = if (config.includeAlertingReading1 && d % 2 == 0) 9 + rng.nextInt(0, 4) else 1,
                alertingFirstSpikeDia = if (config.includeAlertingReading1 && d % 2 == 0) 5 + rng.nextInt(0, 3) else 0
            )
            tripleInputs.add(eSessionId to eReadings)
            appendTripleRows(
                sessionId = eSessionId,
                dateIso = dayIso,
                contextTag = "EVENING",
                readings = eReadings,
                includeSubReadings = config.includeSubReadings,
                allOut = allRows,
                summaryOut = summaryOnly
            )

            // --- Anxiety-cluster morning (4 rapid elevated standalone readings) ---
            if (config.includeAnxietyClusterMorning && d == anxietyDayIdx) {
                val clusterSpecs = listOf(
                    Triple(0, 152, 95),
                    Triple(6, 147, 92),
                    Triple(13, 141, 89),
                    Triple(21, 136, 86)
                )
                for ((idx, spec) in clusterSpecs.withIndex()) {
                    val (minOff, sys, dia) = spec
                    val ep = day.atTime(8, 10 + minOff).atZone(config.zoneId).toEpochSecond()
                    val row = BloodPressureEntity(
                        epochSec = ep,
                        dateIso = dayIso,
                        sysMmHg = sys,
                        diaMmHg = dia,
                        pulseBpm = 88 - idx * 4,
                        mapMmHg = computeMapLocal(sys, dia),
                        sessionId = null,
                        readingIndex = 0,
                        isSessionSummary = false,
                        contextTag = "MORNING",
                        note = "Тревога, повторный замер #${idx + 1}"
                    )
                    anxietyRows.add(row)
                    allRows.add(row)
                    summaryOnly.add(row)
                }
            }
        }

        // --- Non-protocol realistic noise readings (POST_WORKOUT, SYMPTOMS, DAY) ---
        if (config.includeNoiseReadings) {
            val dDay = startDate.plusDays(minOf(1, config.totalDays - 1).toLong())
            val dWorkout = startDate.plusDays(minOf(2, config.totalDays - 1).toLong())
            val dSymptoms = startDate.plusDays(minOf(4, config.totalDays - 1).toLong())

            val noiseList = listOf(
                BloodPressureEntity(
                    epochSec = dDay.atTime(13, 25).atZone(config.zoneId).toEpochSecond(),
                    dateIso = dDay.toString(),
                    sysMmHg = 138,
                    diaMmHg = 87,
                    pulseBpm = 78,
                    mapMmHg = computeMapLocal(138, 87),
                    contextTag = "DAY",
                    note = "Днём после кофе в офисе"
                ),
                BloodPressureEntity(
                    epochSec = dWorkout.atTime(18, 15).atZone(config.zoneId).toEpochSecond(),
                    dateIso = dWorkout.toString(),
                    sysMmHg = 156,
                    diaMmHg = 94,
                    pulseBpm = 104,
                    mapMmHg = computeMapLocal(156, 94),
                    contextTag = "POST_WORKOUT",
                    note = "Через 10 мин после пробежки"
                ),
                BloodPressureEntity(
                    epochSec = dSymptoms.atTime(14, 40).atZone(config.zoneId).toEpochSecond(),
                    dateIso = dSymptoms.toString(),
                    sysMmHg = 164,
                    diaMmHg = 98,
                    pulseBpm = 92,
                    mapMmHg = computeMapLocal(164, 98),
                    contextTag = "SYMPTOMS",
                    note = "Тяжесть в затылке"
                )
            )
            noiseRows.addAll(noiseList)
            allRows.addAll(noiseList)
            summaryOnly.addAll(noiseList)
        }

        // --- Hypertensive crisis reading (>= 180/110) ---
        if (config.includeCrisisReading) {
            val crisisDay = config.endDate.minusDays(1)
            val crisis = BloodPressureEntity(
                epochSec = crisisDay.atTime(15, 50).atZone(config.zoneId).toEpochSecond(),
                dateIso = crisisDay.toString(),
                sysMmHg = 186,
                diaMmHg = 114,
                pulseBpm = 98,
                mapMmHg = computeMapLocal(186, 114),
                contextTag = "SYMPTOMS",
                irregularHeartbeat = false,
                note = "Резкая головная боль, шум в ушах"
            )
            crisisRow = crisis
            allRows.add(crisis)
            summaryOnly.add(crisis)
        }

        return GeneratedHbpmDataset(
            config = config,
            allRows = allRows.sortedBy { it.epochSec },
            summaryOnlyRows = summaryOnly.sortedBy { it.epochSec },
            tripleSessionInputs = tripleInputs,
            cuffLooseTripleInputs = cuffLooseTriple,
            anxietyClusterRows = anxietyRows,
            noiseRows = noiseRows,
            crisisRow = crisisRow,
            endDate = config.endDate,
            zoneId = config.zoneId
        )
    }

    /** Preset: Fresh 4-day HBPM episode with strong Day-1 orientation elevation (ESH 2023 Day-1 exclusion). */
    fun generateHbpmFresh4DayEpisode(
        endDate: LocalDate = LocalDate.of(2026, 12, 24),
        zoneId: ZoneId = ZoneOffset.UTC,
        seed: Long = 4101L
    ): GeneratedHbpmDataset = generateHbpmWeek(
        HbpmConfig(
            endDate = endDate,
            totalDays = 4,
            baseMorningSys = 130,
            baseMorningDia = 82,
            baseEveningSys = 124,
            baseEveningDia = 78,
            day1ElevationSys = 14,
            day1ElevationDia = 8,
            includeAlertingReading1 = true,
            zoneId = zoneId,
            seed = seed
        )
    )

    /** Preset: Continuous 14-day steady tracking (Day 1 of rolling 7-day window is NOT an orientation day). */
    fun generateHbpmContinuous14DayTracking(
        endDate: LocalDate = LocalDate.of(2026, 12, 24),
        zoneId: ZoneId = ZoneOffset.UTC,
        seed: Long = 4201L
    ): GeneratedHbpmDataset = generateHbpmWeek(
        HbpmConfig(
            endDate = endDate,
            totalDays = 14,
            baseMorningSys = 127,
            baseMorningDia = 80,
            baseEveningSys = 121,
            baseEveningDia = 76,
            day1ElevationSys = 12, // occurs 13 days ago, outside the last 7-day rolling window!
            day1ElevationDia = 7,
            includeAlertingReading1 = true,
            zoneId = zoneId,
            seed = seed
        )
    )

    /** Preset: Full 7-day realistic noisy week with ALL real-world artifacts enabled simultaneously. */
    fun generateHbpmNoisyRealisticWeek(
        endDate: LocalDate = LocalDate.of(2026, 12, 24),
        zoneId: ZoneId = ZoneOffset.UTC,
        seed: Long = 4301L
    ): GeneratedHbpmDataset = generateHbpmWeek(
        HbpmConfig(
            endDate = endDate,
            totalDays = 7,
            baseMorningSys = 128,
            baseMorningDia = 81,
            baseEveningSys = 122,
            baseEveningDia = 77,
            day1ElevationSys = 10,
            day1ElevationDia = 6,
            includeAlertingReading1 = true,
            includeSubReadings = true,
            includeNoiseReadings = true,
            includeCuffWrapLooseInTriple = true,
            includeAnxietyClusterMorning = true,
            includeCrisisReading = true,
            zoneId = zoneId,
            seed = seed
        )
    )

    /** Standalone triple input with `cuffWrapLoose = true` on reading #1 (for direct `evaluateTripleSession` tests). */
    fun cuffLooseFirstReadingTriple(baseEpoch: Long = DEFAULT_DAY_START_SEC): List<BloodPressureAnalyzer.SingleBpInput> =
        listOf(
            BloodPressureAnalyzer.SingleBpInput(158, 98, 72, epochSec = baseEpoch, cuffWrapLoose = true),
            BloodPressureAnalyzer.SingleBpInput(126, 80, 66, epochSec = baseEpoch + 65L, cuffWrapLoose = false),
            BloodPressureAnalyzer.SingleBpInput(125, 79, 65, epochSec = baseEpoch + 130L, cuffWrapLoose = false)
        )

    /** Standalone triple input with `cuffWrapLoose = true` on reading #2 (mid-session loose cuff). */
    fun cuffLooseMiddleReadingTriple(baseEpoch: Long = DEFAULT_DAY_START_SEC): List<BloodPressureAnalyzer.SingleBpInput> =
        listOf(
            BloodPressureAnalyzer.SingleBpInput(127, 80, 67, epochSec = baseEpoch, cuffWrapLoose = false),
            BloodPressureAnalyzer.SingleBpInput(158, 99, 71, epochSec = baseEpoch + 65L, cuffWrapLoose = true),
            BloodPressureAnalyzer.SingleBpInput(125, 79, 66, epochSec = baseEpoch + 130L, cuffWrapLoose = false)
        )

    private fun buildTripleInputs(
        baseEpoch: Long,
        settledSys: Int,
        settledDia: Int,
        settledPulse: Int,
        alertingFirstSpikeSys: Int,
        alertingFirstSpikeDia: Int
    ): List<BloodPressureAnalyzer.SingleBpInput> = listOf(
        BloodPressureAnalyzer.SingleBpInput(
            sysMmHg = settledSys + alertingFirstSpikeSys,
            diaMmHg = settledDia + alertingFirstSpikeDia,
            pulseBpm = settledPulse + if (alertingFirstSpikeSys > 5) 4 else 1,
            epochSec = baseEpoch
        ),
        BloodPressureAnalyzer.SingleBpInput(
            sysMmHg = settledSys + 1,
            diaMmHg = settledDia,
            pulseBpm = settledPulse,
            epochSec = baseEpoch + 65L
        ),
        BloodPressureAnalyzer.SingleBpInput(
            sysMmHg = settledSys - 1,
            diaMmHg = settledDia,
            pulseBpm = settledPulse - 1,
            epochSec = baseEpoch + 130L
        )
    )

    private fun appendTripleRows(
        sessionId: String,
        dateIso: String,
        contextTag: String,
        readings: List<BloodPressureAnalyzer.SingleBpInput>,
        includeSubReadings: Boolean,
        allOut: MutableList<BloodPressureEntity>,
        summaryOut: MutableList<BloodPressureEntity>
    ) {
        if (includeSubReadings) {
            readings.forEachIndexed { idx, r ->
                allOut.add(
                    BloodPressureEntity(
                        epochSec = r.epochSec,
                        dateIso = dateIso,
                        sysMmHg = r.sysMmHg,
                        diaMmHg = r.diaMmHg,
                        pulseBpm = r.pulseBpm,
                        mapMmHg = computeMapLocal(r.sysMmHg, r.diaMmHg),
                        sessionId = sessionId,
                        readingIndex = idx + 1,
                        isSessionSummary = false,
                        irregularHeartbeat = r.irregularHeartbeat,
                        afibDetected = r.afibDetected,
                        bodyMovement = r.bodyMovement,
                        cuffWrapLoose = r.cuffWrapLoose,
                        contextTag = contextTag
                    )
                )
            }
        }
        val eval = BloodPressureAnalyzer.evaluateTripleSession(readings)
        val summaryRow = BloodPressureEntity(
            epochSec = readings.last().epochSec + 1L,
            dateIso = dateIso,
            sysMmHg = eval.finalSys,
            diaMmHg = eval.finalDia,
            pulseBpm = eval.finalPulse,
            mapMmHg = eval.mapMmHg,
            sessionId = sessionId,
            readingIndex = 0,
            isSessionSummary = true,
            tripleMethodRu = eval.methodLabelRu,
            irregularHeartbeat = eval.anyIhb,
            afibDetected = eval.anyAfib,
            bodyMovement = eval.anyMovement,
            cuffWrapLoose = eval.anyCuffLoose,
            contextTag = contextTag,
            isArtifactCompromised = eval.isArtifactCompromised
        )
        allOut.add(summaryRow)
        summaryOut.add(summaryRow)
    }

    private fun computeMapLocal(sys: Int, dia: Int): Int = (dia + (sys - dia) / 3.0).roundToInt()

    // ============================================================================================
    // 5. REAL BUNDLED WHOOP EXPORT LOADER
    // ============================================================================================

    /**
     * Locate and parse `app/src/main/assets/local_whoop_export.zip` via [WhoopExportImporter],
     * working cleanly whether Gradle/IDE CWD is the project root, `app/`, or any nested directory.
     */
    fun loadBundledWhoopExport(
        params: AlgorithmParams = AlgorithmParams()
    ): WhoopExportImporter.ImportBundle {
        val zipFile = locateBundledWhoopExportZip()
        if (zipFile != null) {
            return zipFile.inputStream().use { WhoopExportImporter.parseZip(it, params) }
        }
        val clStream = RealisticTelemetryFixtures::class.java.classLoader
            ?.getResourceAsStream("local_whoop_export.zip")
        if (clStream != null) {
            return clStream.use { WhoopExportImporter.parseZip(it, params) }
        }
        error(
            "Could not locate local_whoop_export.zip from working directory '${System.getProperty("user.dir")}'. " +
                "Expected app/src/main/assets/local_whoop_export.zip or src/main/assets/local_whoop_export.zip."
        )
    }

    fun locateBundledWhoopExportZip(): File? {
        val directCandidates = listOf(
            File("src/main/assets/local_whoop_export.zip"),
            File("app/src/main/assets/local_whoop_export.zip")
        )
        directCandidates.firstOrNull { it.isFile }?.let { return it }

        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var depth = 0
        while (dir != null && depth < 6) {
            val fromRoot = File(dir, "app/src/main/assets/local_whoop_export.zip")
            if (fromRoot.isFile) return fromRoot
            val fromModule = File(dir, "src/main/assets/local_whoop_export.zip")
            if (fromModule.isFile) return fromModule
            dir = dir.parentFile
            depth++
        }
        return null
    }

    // ============================================================================================
    // INTERNAL DETERMINISTIC MATH HELPERS
    // ============================================================================================

    private fun Random.nextGaussian(mean: Double = 0.0, sd: Double = 1.0): Double {
        val u1 = nextDouble().coerceAtLeast(1e-12)
        val u2 = nextDouble()
        val z = sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
        return mean + sd * z
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0

    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
