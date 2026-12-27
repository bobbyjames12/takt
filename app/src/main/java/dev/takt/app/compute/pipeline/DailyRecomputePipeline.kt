package dev.takt.app.compute.pipeline

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.RecoveryAndStrainEngine
import dev.takt.app.compute.RecoveryResult
import dev.takt.app.compute.SleepAnalysis
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.strain.DfaAlpha1Analyzer
import dev.takt.app.compute.strain.MechanicalLoadAnalyzer
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.PostWorkoutHrrAnalyzer
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.WorkoutFusionResolver
import dev.takt.app.data.TaktRepository.HypnoBlock
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.WorkoutEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * Pure, zero-Android-dependency multi-day physiological recompute orchestrator.
 *
 * Extracted from `TaktRepository` so the EXACT production incremental & full-window pipeline
 * (query lookback planning, cycle selection, cycle closing across hourly syncs, Step A WorkoutFusion,
 * Step C 1Hz Strain + MaxHR retraction, Sleep v3 + Recovery, Daytime Stress, and continuous CTL/ATL
 * chaining) runs deterministically in unit & hourly streaming equivalence tests!
 */
object DailyRecomputePipeline {

    /**
     * 72-hour incremental lookback strictly exceeds the maximum physiological cycle span
     * (16h merged sleep + 36h waking = 52h) plus the entire preceding closed cycle, preventing
     * incremental syncs from ever slicing an ongoing or newly-closed cycle's sleep!
     */
    const val INCREMENTAL_LOOKBACK_SEC = 72L * 3600L
    const val FULL_WINDOW_LOOKBACK_DAYS = 15L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    data class RecomputeRequest(
        val windowSamples: List<OneHzSample>,
        val existingReal: Map<String, DailySummaryEntity>,
        val workoutsInWindow: List<WorkoutEntity>,
        val params: AlgorithmParams,
        val effectiveMaxHr: Int,
        val agePriorBpm: Int,
        val initialMaxHrPeaks: List<MaxHrPeakEvent>,
        val illnessDates: Set<String>,
        val causalHrr60ByEndSec: Map<Long, Int>,
        val personalStagePrior: PersonalStagePrior,
        val zone: ZoneId,
        val maxDate: LocalDate,
        val fullWindowStartDate: LocalDate,
        val isIncremental: Boolean,
        val dirtyMinEpochSec: Long,
        val hasAnyFullNightAnywhere: Boolean,
        val manualSleepEndDateIso: String = "",
        val manualSleepEndEpochSec: Long = 0L,
        /** Optional provider for workout samples outside `windowSamples` (e.g. from Room DB). */
        val extraSamplesProvider: ((Long, Long) -> List<OneHzSample>)? = null
    )

    data class RecomputeResult(
        val segmentedCycles: List<PhysiologicalCycleSegmenter.PhysiologicalCycle>,
        val builtSummaries: List<DailySummaryEntity>,
        val updatedWorkouts: List<WorkoutEntity>,
        val workoutIdsToDelete: List<Long>,
        val updatedMaxHrPeaks: List<MaxHrPeakEvent>,
        val accumulatedDfaWindows: List<DfaAlpha1Analyzer.Alpha1Window>,
        val lastSteadyRhr: Double,
        val replaceFrom: String?,
        val replaceTo: String?
    )

    fun computeQueryStartEpoch(
        minEpoch: Long,
        maxEpoch: Long,
        isIncremental: Boolean,
        dirtyMinEpochSec: Long
    ): Long {
        val fullWindowStartEpoch = maxOf(minEpoch, maxEpoch - FULL_WINDOW_LOOKBACK_DAYS * 86_400L)
        return if (isIncremental && dirtyMinEpochSec != Long.MAX_VALUE) {
            maxOf(fullWindowStartEpoch, dirtyMinEpochSec - INCREMENTAL_LOOKBACK_SEC)
        } else {
            fullWindowStartEpoch
        }
    }

    /**
     * Selects the exact contiguous suffix of cycles that MUST be rebuilt.
     *
     * Fixes CRITICAL-1: on incremental sync, ALWAYS includes the immediately preceding cycle
     * (`firstDirtyIdx - 1`) before the first cycle whose `wakingEndSec >= dirtyMin`! When a new
     * night crosses 150 min asleep at 02:15 (`dirtyMin = 01:15`), yesterday's cycle just closed at
     * `wakingEndSec = 23:20 < dirtyMin` — including `firstDirtyIdx - 1` guarantees yesterday ALWAYS
     * transitions cleanly to `isOpen = false` with zero stale napMin and complete rest baselines!
     */
    fun selectCyclesToBuild(
        segmentedCycles: List<PhysiologicalCycleSegmenter.PhysiologicalCycle>,
        existingReal: Map<String, DailySummaryEntity>,
        fullWindowStartDate: LocalDate,
        isIncremental: Boolean,
        dirtyMinEpochSec: Long,
        windowFirstEpochSec: Long = Long.MIN_VALUE
    ): List<PhysiologicalCycleSegmenter.PhysiologicalCycle> {
        val inWindow = segmentedCycles.filter { !LocalDate.parse(it.dateIso).isBefore(fullWindowStartDate) }
        if (inWindow.isEmpty()) return emptyList()
        if (!isIncremental || dirtyMinEpochSec == Long.MAX_VALUE) return inWindow

        fun isLeftTruncated(cyc: PhysiologicalCycleSegmenter.PhysiologicalCycle): Boolean {
            if (windowFirstEpochSec == Long.MIN_VALUE) return false
            val stored = existingReal[cyc.dateIso] ?: return false
            if (stored.sourceKind != "WHOOP_1HZ") return false
            // 1. Protects BOTH a left-truncated SLEEP_CYCLE AND a phantom NO_NIGHT_DAY synthesized from
            //    waking samples after a 48h off-wrist gap sliced off that day's real sleep on the left!
            if (stored.sleepStartEpochSec > 1_600_000_000L && stored.sleepStartEpochSec < windowFirstEpochSec - 300L) {
                return true
            }
            // 2. Protects a real stored NO_NIGHT_DAY whose morning waking span was clipped by windowFirstEpochSec!
            if (cyc.kind == PhysiologicalCycleSegmenter.CycleKind.NO_NIGHT_DAY && cyc.wakingStartSec <= windowFirstEpochSec + 300L) {
                return true
            }
            return false
        }

        val firstDirtyIdx = inWindow.indexOfFirst { it.wakingEndSec >= dirtyMinEpochSec }
        var rebuildFromIdx = if (firstDirtyIdx >= 0) {
            val prevIdx = firstDirtyIdx - 1
            if (prevIdx >= 0 && !isLeftTruncated(inWindow[prevIdx])) prevIdx else firstDirtyIdx
        } else {
            if (isLeftTruncated(inWindow.last())) return emptyList()
            inWindow.lastIndex
        }

        // Also pull rebuildFromIdx back if any earlier intact in-window cycle is missing or changed sleep bounds
        for (i in 0 until rebuildFromIdx) {
            val cyc = inWindow[i]
            if (isLeftTruncated(cyc)) continue
            val stored = existingReal[cyc.dateIso]
            val isExportOwnedNoNight = cyc.kind == PhysiologicalCycleSegmenter.CycleKind.NO_NIGHT_DAY &&
                stored?.sourceKind == "WHOOP_EXPORT"
            if (isExportOwnedNoNight) continue
            val missing = stored == null
            val sleepBoundaryChanged = stored != null &&
                stored.sourceKind == "WHOOP_1HZ" &&
                cyc.kind == PhysiologicalCycleSegmenter.CycleKind.SLEEP_CYCLE &&
                stored.sleepEndEpochSec > 0L &&
                stored.sleepEndEpochSec != cyc.sleepEndSec
            if (missing || sleepBoundaryChanged) {
                rebuildFromIdx = i
                break
            }
        }
        return inWindow.subList(rebuildFromIdx, inWindow.size)
    }

    fun recompute(req: RecomputeRequest): RecomputeResult {
        val wearProfile = req.params.wearSite.profile()
        val sleepCycles = PhysiologicalCycleSegmenter.segment(
            samples = req.windowSamples,
            zoneId = req.zone,
            manualSleepEndDateIso = req.manualSleepEndDateIso,
            manualSleepEndEpochSec = req.manualSleepEndEpochSec,
            allowShortBootstrapSleep = !req.hasAnyFullNightAnywhere,
            wearProfile = wearProfile
        )
        val noNightCycles = PhysiologicalCycleSegmenter.segmentUnownedNoNightDays(
            samples = req.windowSamples,
            sleepCycles = sleepCycles,
            zoneId = req.zone,
            minSamplesPerDay = if (sleepCycles.isEmpty() && !req.hasAnyFullNightAnywhere) 300 else 600
        )
        val segmentedCycles = (sleepCycles + noNightCycles).sortedBy { it.dateIso }

        val windowFirstEpoch = req.windowSamples.minOfOrNull { it.epochSec } ?: Long.MIN_VALUE
        val cyclesToBuild = selectCyclesToBuild(
            segmentedCycles = segmentedCycles,
            existingReal = req.existingReal,
            fullWindowStartDate = req.fullWindowStartDate,
            isIncremental = req.isIncremental,
            dirtyMinEpochSec = req.dirtyMinEpochSec,
            windowFirstEpochSec = windowFirstEpoch
        )

        val workingReal = LinkedHashMap(req.existingReal)
        val workingWorkouts = req.workoutsInWindow.toMutableList()
        val updatedWorkoutsById = LinkedHashMap<Long, WorkoutEntity>()
        val workoutIdsToDelete = LinkedHashSet<Long>()
        val causalHrr60ByEndSec = LinkedHashMap(req.causalHrr60ByEndSec)
        val accumulatedDfaWindows = mutableListOf<DfaAlpha1Analyzer.Alpha1Window>()
        var maxHrPeaks = req.initialMaxHrPeaks
        var lastSteadyRhr = req.params.restingHrFallbackBpm

        val builtSummaries = mutableListOf<DailySummaryEntity>()
        var lastBuiltDateIso: String? = null
        var runningCtl: Double? = null
        var runningAtl: Double? = null
        var runningCtlLoad: Double? = null
        var runningAtlLoad: Double? = null
        var prevDayNapMin = cyclesToBuild.firstOrNull()?.let { firstCyc ->
            val prevDateIso = LocalDate.parse(firstCyc.dateIso).minusDays(1).toString()
            workingReal[prevDateIso]?.napMin ?: 0
        } ?: 0

        for (cyc in cyclesToBuild) {
            val cursorDate = LocalDate.parse(cyc.dateIso)
            val isNoNightDay = cyc.kind == PhysiologicalCycleSegmenter.CycleKind.NO_NIGHT_DAY
            // Never overwrite an imported WHOOP_EXPORT night OR an already-stored WHOOP_1HZ night whose
            // sleep fell before `windowFirstEpoch` with a phantom NO_NIGHT_DAY!
            val storedForDate = workingReal[cyc.dateIso]
            if (isNoNightDay && storedForDate != null && (
                    storedForDate.sourceKind == "WHOOP_EXPORT" ||
                        (storedForDate.sourceKind == "WHOOP_1HZ" && storedForDate.sleepTotalMin > 0 &&
                            storedForDate.sleepStartEpochSec in 1_600_000_001L until (windowFirstEpoch - 300L))
                    )
            ) {
                prevDayNapMin = 0
                continue
            }
            val wakingRaw = req.windowSamples.filter { it.epochSec in cyc.wakingStartSec..cyc.wakingEndSec }
            val sleepSpan = if (isNoNightDay) {
                emptyList()
            } else {
                req.windowSamples.filter { it.epochSec in cyc.sleepStartSec..cyc.sleepEndSec }
            }
            if (isNoNightDay && wakingRaw.size < 300) {
                prevDayNapMin = 0
                continue
            }

            // Separate Strain/EWMA history (ALL real days incl. short sleeps & NO_NIGHT_DATA) from
            // strict full-night autonomic baseline history (>= 180m, non-illness, single-engine).
            val priorForStrain = workingReal.values
                .filter { !it.isDemo && it.dateIso < cyc.dateIso }
                .sortedByDescending { it.dateIso }
            val priorSleepFull = priorForStrain
                .filter { it.sleepTotalMin >= 180 && it.recoveryStatus != "NO_NIGHT_DATA" }
                .take(28)
            val priorSameEngine = priorSleepFull.filter { it.sourceKind == "WHOOP_1HZ" }
            val autonomicBaseline = PersonalBaselineEngine.buildAutonomicBaseline(
                priorSummaries = workingReal.values.toList(),
                asOfDate = cursorDate,
                source = MetricSource.WHOOP_1HZ,
                illnessDates = req.illnessDates
            )
            val baseline = autonomicBaseline.toBaselineHistory()

            val lastSame = priorSameEngine.firstOrNull()
            val debtGapDays = if (lastSame != null) {
                ChronoUnit.DAYS.between(LocalDate.parse(lastSame.dateIso), cursorDate).toInt().coerceAtLeast(1)
            } else 1
            val carriedDebt = lastSame?.sleepDebtMin ?: 0
            val prevDay = priorForStrain.firstOrNull()
            val yesterdayStrain = if (prevDay?.dateIso == cursorDate.minusDays(1).toString()) prevDay.strainScore else 0.0

            val siteQuietMotionVals = priorSameEngine
                .filter { it.wearSite == req.params.wearSite.name }
                .take(14)
                .mapNotNull { it.quietMotionG }
            val personalQuietMotionG = if (siteQuietMotionVals.size >= 3) {
                HrvAndStressEngine.median(siteQuietMotionVals)
            } else null

            val conditionedWaking = SignalConditioner.condition(
                samples = wakingRaw,
                profile = wearProfile,
                personalQuietMotionG = personalQuietMotionG
            )
            val useRunningForCycle = lastBuiltDateIso != null && prevDay?.dateIso == lastBuiltDateIso
            val quietHrrPersonal = if (baseline.quietHrrValues.size >= 3) {
                HrvAndStressEngine.median(baseline.quietHrrValues)
            } else null

            var sleep: SleepAnalysis? = null
            var recovery: RecoveryResult? = null
            var todayNapMin = 0

            if (!isNoNightDay && sleepSpan.size >= 300) {
                val awakeHrs = conditionedWaking.filterNot { it.isAsleep }.map { it.hrBpm }
                val awakeMedianHr = if (awakeHrs.isNotEmpty()) HrvAndStressEngine.median(awakeHrs) else 72.0
                // Pass `isCycleOpen = cyc.isOpen` so an ongoing main sleep (< 150m so far) at the
                // live trailing edge of an open cycle NEVER gets misclassified as a daytime nap!
                val detectedNap = SleepStageEngine.detectDaytimeNaps(
                    wakingSamples = wakingRaw,
                    awakeMedianHr = awakeMedianHr,
                    isCycleOpen = cyc.isOpen
                )

                val napCreditForTonight = if (debtGapDays == 1) prevDayNapMin else 0
                val priorSleepWindows = priorSleepFull
                    .filter { it.sleepStartEpochSec > 1_600_000_000L && it.sleepEndEpochSec > it.sleepStartEpochSec }
                    .take(14)
                    .reversed()
                    .map { it.sleepStartEpochSec to it.sleepEndEpochSec }
                val analyzedSleep = SleepStageEngine.analyzeNight(
                    samples = sleepSpan,
                    baseline = baseline,
                    params = req.params,
                    priorSleepDebtMin = carriedDebt,
                    dayStrainForNeed = if (yesterdayStrain > 0.0) yesterdayStrain else 8.0,
                    napCreditMin = napCreditForTonight,
                    gapDays = debtGapDays,
                    priorSleepWindows = priorSleepWindows,
                    zoneId = req.zone,
                    personalStagePrior = req.personalStagePrior
                )
                if (analyzedSleep != null) {
                    sleep = analyzedSleep
                    todayNapMin = detectedNap
                    prevDayNapMin = detectedNap

                    val hrrPriorToSleep = causalHrr60ByEndSec.entries
                        .filter { it.key < cyc.sleepStartSec }
                        .sortedByDescending { it.key }
                    val recentSleepHrr = hrrPriorToSleep.firstOrNull()
                        ?.takeIf { (cyc.sleepStartSec - it.key) <= 48L * 3600L }
                    val recoveryHrr60Delta = if (recentSleepHrr != null) {
                        PostWorkoutHrrAnalyzer.evaluateDeltaVsBaseline(
                            latestHrr60 = recentSleepHrr.value,
                            priorHrr60s = hrrPriorToSleep.drop(1).map { it.value }
                        )
                    } else null

                    recovery = RecoveryAndStrainEngine.computeRecovery(
                        hrvMs = analyzedSleep.sleepHrvRmssdMs,
                        rhrBpm = analyzedSleep.sleepRhrBpm,
                        respBpm = analyzedSleep.respiratoryRateBpm,
                        skinTempC = analyzedSleep.avgSkinTempC,
                        baseline = baseline,
                        params = req.params,
                        sleepPerformancePct = analyzedSleep.sleepPerformancePct,
                        sleepTotalMin = analyzedSleep.totalSleepMin,
                        spo2Pct = analyzedSleep.avgSpo2Pct,
                        circadianPenaltyPct = analyzedSleep.circadianRecoveryPenaltyPct,
                        circadianNoteRu = analyzedSleep.circadianNoteRu,
                        hrDipPct = analyzedSleep.hrDipPct,
                        hrr60DeltaBpm = recoveryHrr60Delta,
                        sleepNeedMin = analyzedSleep.sleepNeedMin,
                        wasoMin = analyzedSleep.wasoMin,
                        hrvQuality = analyzedSleep.hrvQuality,
                        rhrQuality = analyzedSleep.rhrQuality,
                        ctlLoad = (if (useRunningForCycle) runningCtl else null) ?: prevDay?.ctlLoad
                    )
                } else {
                    // Graceful degradation (MEDIUM-3b): if the entire night was optically saturated
                    // (`analyzedSleep == null`), do NOT drop the waking day — degrade to NO_NIGHT_DATA!
                    prevDayNapMin = 0
                    if (wakingRaw.size < 300) continue
                }
            } else {
                prevDayNapMin = 0
                if (!isNoNightDay && wakingRaw.size < 300) continue
            }

            val steadyRhr = if (baseline.rhrValues.size >= 3) {
                HrvAndStressEngine.median(baseline.rhrValues)
            } else {
                sleep?.sleepRhrBpm ?: req.params.restingHrFallbackBpm
            }
            lastSteadyRhr = steadyRhr
            val hrvBaselineMedForStress = if (baseline.hrvValues.size >= 3) {
                HrvAndStressEngine.median(baseline.hrvValues)
            } else {
                sleep?.sleepHrvRmssdMs ?: if (sleep != null) 60.0 else null
            }

            // Step A: Unified WorkoutFusionResolver + HRR60/120 + IMU Mechanical Load + Strictly-Gated DFA α1
            val overlappingWorkouts = workingWorkouts.filter {
                it.id !in workoutIdsToDelete && it.startTimeSec <= cyc.wakingEndSec && it.endTimeSec >= cyc.wakingStartSec
            }
            for (w in overlappingWorkouts) {
                if (w.sourceDevice == RecoveryAndStrainEngine.SOURCE_WHOOP_AUTO) {
                    workoutIdsToDelete.add(w.id)
                    continue
                }
                if (!w.sourceDevice.startsWith("Redmi")) continue
                val redmiMinMap = decodeMinuteHrMap(w.redmiMinuteHrJson)
                val redmiValidHrs = redmiMinMap.values.filter { it in 40.0..230.0 }
                val redmiAvgFromMap = redmiValidHrs.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                val redmiMaxFromMap = redmiValidHrs.maxOrNull()?.roundToInt()

                val rawWorkoutWin = if (w.startTimeSec >= cyc.wakingStartSec && w.endTimeSec <= cyc.wakingEndSec) {
                    wakingRaw.filter { it.epochSec in w.startTimeSec..w.endTimeSec }
                } else {
                    req.extraSamplesProvider?.invoke(w.startTimeSec, w.endTimeSec)
                        ?: req.windowSamples.filter { it.epochSec in w.startTimeSec..w.endTimeSec }
                }
                val whoopForWorkout = if (w.startTimeSec >= cyc.wakingStartSec && w.endTimeSec <= cyc.wakingEndSec) {
                    conditionedWaking.filter { it.epochSec in w.startTimeSec..w.endTimeSec }
                } else {
                    SignalConditioner.condition(
                        samples = rawWorkoutWin,
                        profile = wearProfile,
                        personalQuietMotionG = personalQuietMotionG
                    )
                }

                val fused = WorkoutFusionResolver.resolve(
                    startSec = w.startTimeSec,
                    endSec = w.endTimeSec,
                    activeDurationSec = w.durationSec,
                    existingCalories = if (w.sourceDevice == "Redmi GPS + WHOOP HR") 0 else w.calories,
                    redmiAvgHr = when {
                        w.sourceDevice == "Redmi GPS + WHOOP HR" -> null
                        redmiAvgFromMap != null -> redmiAvgFromMap
                        w.sourceDevice == "Redmi + WHOOP" -> null
                        else -> w.avgHr
                    },
                    redmiMaxHr = when {
                        w.sourceDevice == "Redmi GPS + WHOOP HR" -> null
                        redmiMaxFromMap != null -> redmiMaxFromMap
                        w.sourceDevice == "Redmi + WHOOP" -> null
                        else -> w.maxHr
                    },
                    redmiMinuteHr = redmiMinMap,
                    conditionedWhoop = whoopForWorkout,
                    steadyRhrBpm = steadyRhr,
                    effectiveMaxHrBpm = req.effectiveMaxHr,
                    params = req.params,
                    previousSourceDevice = w.sourceDevice,
                    existingHrZonesSecCsv = w.hrZonesSecCsv
                )
                val hrrRes = PostWorkoutHrrAnalyzer.analyze(
                    workoutEndSec = w.endTimeSec,
                    conditionedSamples = conditionedWaking,
                    restingHrBpm = steadyRhr
                )
                (hrrRes?.hrr60Bpm ?: w.hrr60Bpm)?.takeIf { it in 5..90 }?.let {
                    causalHrr60ByEndSec[w.endTimeSec] = it
                }
                val workoutMech = MechanicalLoadAnalyzer.computeWorkoutMechanicalLoad(rawWorkoutWin, wearProfile)
                val dfaWins = DfaAlpha1Analyzer.extractCleanWindows(rawWorkoutWin)
                accumulatedDfaWindows.addAll(dfaWins)
                val singleWorkoutDfa = DfaAlpha1Analyzer.estimateThresholds(dfaWins, steadyRhr, req.effectiveMaxHr)

                val updated = w.copy(
                    sourceDevice = fused.sourceDevice,
                    avgHr = fused.avgHr,
                    maxHr = fused.maxHr,
                    strainImpact = fused.strainImpact,
                    hrZonesSecCsv = fused.hrZonesSecCsv,
                    calories = fused.calories,
                    hrr60Bpm = hrrRes?.hrr60Bpm ?: w.hrr60Bpm,
                    hrr120Bpm = hrrRes?.hrr120Bpm ?: w.hrr120Bpm,
                    mechanicalLoad = if (workoutMech > 0) workoutMech else w.mechanicalLoad,
                    dfaCleanWindows = dfaWins.size,
                    dfaEstimatedLt1Hr = singleWorkoutDfa?.lt1HrBpm ?: w.dfaEstimatedLt1Hr,
                    dfaEstimatedLt2Hr = singleWorkoutDfa?.lt2HrBpm ?: w.dfaEstimatedLt2Hr
                )
                if (updated != w) {
                    updatedWorkoutsById[updated.id] = updated
                    val idx = workingWorkouts.indexOfFirst { it.id == updated.id }
                    if (idx >= 0) workingWorkouts[idx] = updated
                }
            }

            // Step C: Unified 1Hz Daily Strain with workout windows & exact per-minute Redmi gap-fill
            val dayWorkouts = workingWorkouts.filter {
                it.id !in workoutIdsToDelete && it.startTimeSec <= cyc.wakingEndSec && it.endTimeSec >= cyc.wakingStartSec
            }
            val workoutWindows = dayWorkouts.map { StrainEngine.WorkoutTimeWindow(it.startTimeSec, it.endTimeSec) }
            val redmiMinuteForMaxHr = LinkedHashMap<Long, Double>()
            dayWorkouts.forEach { w ->
                if (w.redmiMinuteHrJson.isNotBlank()) {
                    redmiMinuteForMaxHr.putAll(decodeMinuteHrMap(w.redmiMinuteHrJson))
                }
            }
            val candidatePeak = MaxHrEstimator.extractCandidatePeak(
                rawSamples = wakingRaw,
                conditioned = conditionedWaking,
                agePriorBpm = req.agePriorBpm,
                redmiMinuteHr = redmiMinuteForMaxHr,
                dateIso = cyc.dateIso
            )
            if (redmiMinuteForMaxHr.isNotEmpty()) {
                // Watch cross-sensor HR is authoritative: retract any earlier unconfirmed WHOOP-only peak for this date
                maxHrPeaks = MaxHrEstimator.retractUnconfirmedPeakForDate(maxHrPeaks, cyc.dateIso)
            }
            if (candidatePeak != null) {
                maxHrPeaks = MaxHrEstimator.mergePeak(maxHrPeaks, candidatePeak, req.maxDate)
            }

            val winFirstMin = cyc.wakingStartSec / 60L
            val winLastMin = cyc.wakingEndSec / 60L
            val redmiGapFill = LinkedHashMap<Long, Double>()
            for (w in dayWorkouts) {
                val firstMin = maxOf(winFirstMin, w.startTimeSec / 60L)
                val lastMin = minOf(winLastMin, w.endTimeSec / 60L)
                if (lastMin < firstMin) continue
                val persistedMinHr = decodeMinuteHrMap(w.redmiMinuteHrJson)
                if (persistedMinHr.isNotEmpty()) {
                    for ((mKey, mHr) in persistedMinHr) {
                        if (mKey in firstMin..lastMin && mHr in 40.0..230.0) {
                            redmiGapFill.putIfAbsent(mKey, mHr)
                        }
                    }
                } else {
                    val wHr = w.avgHr?.takeIf { it in 40..225 }?.toDouble() ?: continue
                    for (m in firstMin..lastMin) {
                        redmiGapFill.putIfAbsent(m, wHr)
                    }
                }
            }

            val strainGapDays = prevDay?.let {
                runCatching { ChronoUnit.DAYS.between(LocalDate.parse(it.dateIso), cursorDate).toInt().coerceAtLeast(1) }.getOrDefault(1)
            } ?: 1

            val prior6dLinearLoads = (6L downTo 1L).map { offset ->
                val dIso = cursorDate.minusDays(offset).toString()
                val row = workingReal[dIso]
                if (row != null && !row.isDemo) {
                    StrainEngine.strain21ToLinearLoad(row.effectiveStrainCost ?: row.strainScore, req.params.strainCalibration)
                } else 0.0
            }
            val dailyMechLoad = MechanicalLoadAnalyzer.computeDailyMechanicalLoad(wakingRaw, wearProfile)

            val hrrPriorToWakingEnd = causalHrr60ByEndSec.entries
                .filter { it.key <= cyc.wakingEndSec }
                .sortedByDescending { it.key }
            val recentStrainHrr = hrrPriorToWakingEnd.firstOrNull()
                ?.takeIf { (cyc.wakingEndSec - it.key) <= 48L * 3600L }
            val strainHrr60Delta = if (recentStrainHrr != null) {
                PostWorkoutHrrAnalyzer.evaluateDeltaVsBaseline(
                    latestHrr60 = recentStrainHrr.value,
                    priorHrr60s = hrrPriorToWakingEnd.drop(1).map { it.value }
                )
            } else null

            val strain = StrainEngine.computeDailyStrain1Hz(
                conditionedWaking = conditionedWaking,
                restingHrBpm = steadyRhr,
                params = req.params,
                workoutWindows = workoutWindows,
                redmiGapFillMinutes = redmiGapFill,
                recoveryScorePct = recovery?.scorePctOrNull,
                quietHrrPersonal = quietHrrPersonal,
                prevCtl = (if (useRunningForCycle) runningCtl else null) ?: prevDay?.ctlLoad,
                prevAtl = (if (useRunningForCycle) runningAtl else null) ?: prevDay?.atlLoad,
                isDayInProgress = cyc.isOpen,
                yesterdayStrain = yesterdayStrain,
                gapDays = strainGapDays,
                prevCtlLoadRaw = if (useRunningForCycle) runningCtlLoad else null,
                prevAtlLoadRaw = if (useRunningForCycle) runningAtlLoad else null,
                circadianPenaltyPct = sleep?.circadianRecoveryPenaltyPct ?: 0,
                illnessRisk0To1 = recovery?.illnessRisk0To1 ?: 0.0,
                prior6dLinearLoads = prior6dLinearLoads,
                hrr60DeltaBpm = strainHrr60Delta,
                hrv7dCvPct = recovery?.hrv7dCvPct,
                mechanicalLoad = dailyMechLoad,
                effectiveMaxHrBpmOverride = req.effectiveMaxHr
            )

            val quietMotionG = (wearProfile.locomotorMotionFloorG * 0.65).toFloat()
            val locomotorByEpoch = conditionedWaking.associate { it.epochSec to it.locomotorConfidence }
            val workoutRanges = workoutWindows.map { it.startSec..it.endSec }
            val restCutoffIso = cursorDate.minusDays(21).toString()
            // Strictly independent of Recovery% (no cross-module coupling between Recovery and Stress baselines)
            val cleanDaytimePeers = priorSameEngine.filter {
                it.dateIso >= restCutoffIso &&
                    it.dateIso !in req.illnessDates &&
                    it.illnessRisk0To1 < 0.55
            }
            val priorDaytimeRestHrs = cleanDaytimePeers.mapNotNull { it.daytimeRestHrBpm }
            val priorDaytimeRestRmssds = cleanDaytimePeers.mapNotNull { it.daytimeRestRmssdMs }

            val stressAnchorSec = sleep?.endEpochSec ?: wakingRaw.firstOrNull()?.epochSec ?: cyc.wakingStartSec
            val stressSeries = HrvAndStressEngine.computeDaytimeStressSeries(
                wakingSamples = wakingRaw,
                anchorEpochSec = stressAnchorSec,
                nocturnalRhrBpm = steadyRhr,
                nocturnalHrvMs = hrvBaselineMedForStress,
                priorDaytimeRestHrs = priorDaytimeRestHrs,
                priorDaytimeRestRmssds = priorDaytimeRestRmssds,
                quietMotionG = quietMotionG,
                locomotorByEpoch = locomotorByEpoch,
                workoutRanges = workoutRanges
            )

            val entity = if (sleep != null && recovery != null) {
                val hypnoBlocks = compressEpochsToBlocks(
                    stages = sleep.epochs.map { it.stage },
                    targetStageMins = intArrayOf(sleep.awakeMin, sleep.lightMin, sleep.deepMin, sleep.remMin)
                )
                val hrvDeltaPct = if (hrvBaselineMedForStress != null && hrvBaselineMedForStress > 0 && sleep.sleepHrvRmssdMs != null) {
                    (((sleep.sleepHrvRmssdMs - hrvBaselineMedForStress) / hrvBaselineMedForStress) * 100.0).roundToInt()
                } else 0
                val persistedDaytimeRestHr = if (!cyc.isOpen) stressSeries.measuredRestHrBpm else null
                val persistedDaytimeRestRmssd = if (!cyc.isOpen) stressSeries.measuredRestRmssdMs else null

                DailySummaryEntity(
                    dateIso = cyc.dateIso,
                    recoveryPct = recovery.scorePct,
                    recoveryLabelRu = recovery.stateLabelRu,
                    hrvRmssdMs = sleep.sleepHrvRmssdMs ?: 0.0,
                    hrvDeltaPct = hrvDeltaPct,
                    rhrBpm = sleep.sleepRhrBpm ?: 0.0,
                    strainScore = strain.score0To21,
                    strainTargetMin = strain.targetMin,
                    strainTargetMax = strain.targetMax,
                    stressScore0To3 = stressSeries.dayMeanScore ?: 0.0,
                    stressLevelRu = stressSeries.dayLevelRu,
                    sleepTotalMin = sleep.totalSleepMin,
                    sleepNeedMin = sleep.sleepNeedMin,
                    sleepDebtMin = sleep.sleepDebtMin,
                    sleepEfficiencyPct = sleep.efficiencyPct,
                    sleepPerformancePct = sleep.sleepPerformancePct,
                    awakeMin = sleep.awakeMin,
                    lightMin = sleep.lightMin,
                    deepMin = sleep.deepMin,
                    remMin = sleep.remMin,
                    respiratoryRateBpm = sleep.respiratoryRateBpm,
                    skinTempC = sleep.avgSkinTempC,
                    skinTempDeltaC = sleep.skinTempDeltaC,
                    spo2Pct = sleep.avgSpo2Pct,
                    spo2LowPct = sleep.spo2LowPct,
                    spo2DesatPerHour = sleep.spo2DesatPerHour,
                    spo2ValidMin = sleep.spo2ValidMin.takeIf { it > 0 },
                    sleepStartEpochSec = sleep.startEpochSec,
                    sleepEndEpochSec = sleep.endEpochSec,
                    hypnogramJson = json.encodeToString(hypnoBlocks),
                    stressSeriesCsv = stressSeries.bucketsCsv,
                    isDemo = false,
                    napMin = todayNapMin,
                    quietHrr = strain.quietHrrMeasured,
                    energyKcal = strain.energyKcal,
                    acwrRatio = strain.acwrRatio,
                    ctlLoad = strain.ctlLoad,
                    atlLoad = strain.atlLoad,
                    bodyInsightRu = recovery.insightRu.orEmpty(),
                    sourceKind = "WHOOP_1HZ",
                    quietMotionG = strain.quietMotionGMeasured,
                    wearSite = req.params.wearSite.name,
                    autonomicLoadPct = strain.autonomicLoadSharePct,
                    sleepSolMin = sleep.sleepOnsetLatencyMin,
                    sleepWasoMin = sleep.wasoMin,
                    sleepAwakenings = sleep.awakeningsCount,
                    sleepSriPct = sleep.sleepSriPct,
                    circadianPenaltyPct = sleep.circadianRecoveryPenaltyPct,
                    hrv7dRollingMs = recovery.hrv7dRollingMs,
                    hrv7dCvPct = recovery.hrv7dCvPct,
                    autonomicState = recovery.autonomicState,
                    illnessRisk0To1 = recovery.illnessRisk0To1,
                    hrDipPct = sleep.hrDipPct,
                    trainingMonotony = strain.trainingMonotony,
                    effectiveStrainCost = strain.effectiveStrainCost,
                    mechanicalLoad = strain.mechanicalLoad,
                    daytimeRestHrBpm = persistedDaytimeRestHr,
                    daytimeRestRmssdMs = persistedDaytimeRestRmssd,
                    recoveryStatus = recovery.status.name,
                    hrvQuality = sleep.hrvQuality.name,
                    hrvValidWindows = sleep.hrvValidWindows.takeIf { it > 0 },
                    rhrQuality = sleep.rhrQuality.name,
                    sleepStageConfidence = sleep.stageConfidence0To1
                )
            } else {
                DailySummaryEntity(
                    dateIso = cyc.dateIso,
                    recoveryPct = 0,
                    recoveryLabelRu = "Нет данных сна",
                    hrvRmssdMs = 0.0,
                    hrvDeltaPct = 0,
                    rhrBpm = 0.0,
                    strainScore = strain.score0To21,
                    strainTargetMin = strain.targetMin,
                    strainTargetMax = strain.targetMax,
                    stressScore0To3 = stressSeries.dayMeanScore ?: 0.0,
                    stressLevelRu = stressSeries.dayLevelRu,
                    sleepTotalMin = 0,
                    sleepNeedMin = req.params.learnedSleepNeedMin ?: req.params.baseSleepNeedMin,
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
                    stressSeriesCsv = stressSeries.bucketsCsv,
                    isDemo = false,
                    quietHrr = strain.quietHrrMeasured,
                    energyKcal = strain.energyKcal,
                    acwrRatio = strain.acwrRatio,
                    ctlLoad = strain.ctlLoad,
                    atlLoad = strain.atlLoad,
                    sourceKind = "WHOOP_1HZ",
                    quietMotionG = strain.quietMotionGMeasured,
                    wearSite = req.params.wearSite.name,
                    autonomicLoadPct = strain.autonomicLoadSharePct,
                    trainingMonotony = strain.trainingMonotony,
                    effectiveStrainCost = strain.effectiveStrainCost,
                    mechanicalLoad = strain.mechanicalLoad,
                    daytimeRestHrBpm = null,
                    daytimeRestRmssdMs = null,
                    recoveryStatus = "NO_NIGHT_DATA",
                    hrvQuality = MeasurementQuality.INSUFFICIENT.name,
                    rhrQuality = MeasurementQuality.INSUFFICIENT.name
                )
            }

            builtSummaries.add(entity)
            workingReal[entity.dateIso] = entity
            lastBuiltDateIso = entity.dateIso
            runningCtl = strain.ctlRaw ?: strain.ctlLoad
            runningAtl = strain.atlRaw ?: strain.atlLoad
            runningCtlLoad = strain.ctlTrimpRaw
            runningAtlLoad = strain.atlTrimpRaw
        }

        val replaceFrom = if (builtSummaries.isNotEmpty()) {
            if (!req.isIncremental) req.fullWindowStartDate.toString() else builtSummaries.first().dateIso
        } else null
        val replaceTo = if (builtSummaries.isNotEmpty()) {
            maxOf(req.maxDate.toString(), builtSummaries.last().dateIso)
        } else null

        return RecomputeResult(
            segmentedCycles = segmentedCycles,
            builtSummaries = builtSummaries,
            updatedWorkouts = updatedWorkoutsById.values.toList(),
            workoutIdsToDelete = workoutIdsToDelete.toList(),
            updatedMaxHrPeaks = maxHrPeaks,
            accumulatedDfaWindows = accumulatedDfaWindows,
            lastSteadyRhr = lastSteadyRhr,
            replaceFrom = replaceFrom,
            replaceTo = replaceTo
        )
    }

    internal fun decodeMinuteHrMap(raw: String): Map<Long, Double> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val decoded = json.decodeFromString<Map<String, Double>>(raw)
            val out = LinkedHashMap<Long, Double>(decoded.size)
            for ((k, v) in decoded) {
                val mKey = k.toLongOrNull() ?: continue
                if (v in 35.0..235.0) out[mKey] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    internal fun compressEpochsToBlocks(
        stages: List<SleepStage>,
        targetStageMins: IntArray? = null
    ): List<HypnoBlock> {
        if (stages.isEmpty()) return emptyList()
        val blocks = mutableListOf<HypnoBlock>()
        var cur = stages.first()
        var count = 0
        var accHalf = 0
        var prevRounded = 0
        for (st in stages) {
            if (st == cur) {
                count++
            } else {
                val curRounded = ((accHalf + count) * 0.5).roundToInt()
                val mins = (curRounded - prevRounded).coerceAtLeast(0)
                if (mins > 0) blocks.add(HypnoBlock(cur.ordinal, mins))
                accHalf += count
                prevRounded = curRounded
                cur = st
                count = 1
            }
        }
        val curRounded = ((accHalf + count) * 0.5).roundToInt()
        val mins = (curRounded - prevRounded).coerceAtLeast(0)
        if (mins > 0) blocks.add(HypnoBlock(cur.ordinal, mins))

        if (targetStageMins != null && targetStageMins.size == 4) {
            for (s in 0..3) {
                var diff = targetStageMins[s] - blocks.filter { it.s == s }.sumOf { it.m }
                if (diff > 0) {
                    val idx = blocks.withIndex().filter { it.value.s == s }.maxByOrNull { it.value.m }?.index
                    if (idx != null) {
                        blocks[idx] = blocks[idx].copy(m = blocks[idx].m + diff)
                    } else {
                        blocks.add(HypnoBlock(s, diff))
                    }
                } else if (diff < 0) {
                    var rem = -diff
                    while (rem > 0) {
                        val idx = blocks.withIndex().filter { it.value.s == s && it.value.m > 1 }.maxByOrNull { it.value.m }?.index
                            ?: blocks.indexOfFirst { it.s == s }
                        if (idx < 0) break
                        val curM = blocks[idx].m
                        val take = minOf(rem, curM - 1).takeIf { it > 0 } ?: 1
                        val nextM = curM - take
                        if (nextM <= 0) blocks.removeAt(idx) else blocks[idx] = blocks[idx].copy(m = nextM)
                        rem -= take
                    }
                }
            }
        }
        return blocks
    }
}
