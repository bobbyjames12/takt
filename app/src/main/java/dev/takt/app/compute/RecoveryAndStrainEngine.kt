package dev.takt.app.compute

import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.recovery.RecoveryEngine
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.data.db.BodyMeasurementEntity
import dev.takt.app.data.db.WorkoutEntity
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Calibrated Recovery (ln(RMSSD) + smooth Empirical Bayes shrinkage + Sleep Performance + hypoxia),
 * WHOOP-scaled Banister TRIMP Strain (smooth C¹ walking ramp, exact linear-TRIMP EWMA CTL/ATL/ACWR,
 * incomplete-day guard, Foster hard/easy polarization), Katch-McArdle + Keytel daily energy,
 * unified Karvonen zones, and orthopedic running volume tracker.
 */
object RecoveryAndStrainEngine {

    const val READINESS_Z_CAP = 4.0
    const val SOURCE_WHOOP_AUTO = "WHOOP 5.0 MG"
    private const val MAD_TO_SIGMA = 1.4826

    data class DetectedWhoopWorkout(
        val startTimeSec: Long,
        val endTimeSec: Long,
        val durationSec: Int,
        val sportKind: String,
        val sportTitleRu: String,
        val avgHr: Int,
        val maxHr: Int,
        val strainImpact: Double,
        val calories: Int,
        val hrZonesSecCsv: String
    )

    data class RunningImpactSummary(
        val km7d: Double,
        val km28dWeeklyAvg: Double,
        val kmAcwr: Double?,
        val consecutiveRunDays: Int,
        val warningRu: String?
    )

    /**
     * Resolve effective Max HR respecting age (Tanaka/Gulati), beta-blockers (`100..220`), manual
     * override (`120..220`), and multi-session confirmed peaks via [MaxHrEstimator].
     * Note: a single unconfirmed [observedMaxHr] never permanently raises auto Max HR; pass
     * multi-day [recentPeaks] for self-correcting auto estimation.
     */
    fun effectiveMaxHrBpm(
        params: AlgorithmParams,
        @Suppress("UNUSED_PARAMETER") observedMaxHr: Int? = null,
        recentPeaks: List<MaxHrPeakEvent> = emptyList(),
        asOfDate: LocalDate = LocalDate.now()
    ): Int {
        return MaxHrEstimator.resolve(params, recentPeaks, asOfDate).effectiveMaxHrBpm
    }

    /** Compute morning Recovery (1..99%, or NO_NIGHT_DATA) delegating cleanly to [RecoveryEngine] */
    fun computeRecovery(
        hrvMs: Double?,
        rhrBpm: Double?,
        respBpm: Double?,
        skinTempC: Double?,
        baseline: BaselineHistory,
        params: AlgorithmParams,
        sleepPerformancePct: Int? = null,
        sleepTotalMin: Int? = null,
        spo2Pct: Double? = null,
        circadianPenaltyPct: Int = 0,
        circadianNoteRu: String? = null,
        hrDipPct: Double? = null,
        hrr60DeltaBpm: Double? = null,
        sleepNeedMin: Int? = null,
        wasoMin: Int? = null,
        hrvQuality: MeasurementQuality = MeasurementQuality.HIGH,
        rhrQuality: MeasurementQuality = MeasurementQuality.HIGH,
        ctlLoad: Double? = null
    ): RecoveryResult = RecoveryEngine.computeRecovery(
        hrvMs = hrvMs,
        rhrBpm = rhrBpm,
        respBpm = respBpm,
        skinTempC = skinTempC,
        baseline = baseline,
        params = params,
        sleepPerformancePct = sleepPerformancePct,
        sleepTotalMin = sleepTotalMin,
        spo2Pct = spo2Pct,
        circadianPenaltyPct = circadianPenaltyPct,
        circadianNoteRu = circadianNoteRu,
        hrDipPct = hrDipPct,
        hrr60DeltaBpm = hrr60DeltaBpm,
        sleepNeedMin = sleepNeedMin,
        wasoMin = wasoMin,
        hrvQuality = hrvQuality,
        rhrQuality = rhrQuality,
        ctlLoad = ctlLoad
    )

    /**
     * Compute calibrated 0..21 Strain delegating cleanly to [StrainEngine] (single source of truth).
     */
    fun computeDailyStrain(
        wakingMinuteHr: List<Double>,
        restingHrBpm: Double,
        params: AlgorithmParams,
        recoveryScorePct: Int = 70,
        quietHrrPersonal: Double? = null,
        prevCtl: Double? = null,
        prevAtl: Double? = null,
        isDayInProgress: Boolean = false,
        yesterdayStrain: Double = 0.0,
        gapDays: Int = 1,
        includeWakingBaseline: Boolean = true,
        prevCtlTrimp: Double? = null,
        prevAtlTrimp: Double? = null
    ): StrainResult = StrainEngine.computeDailyStrainFromMinutes(
        wakingMinuteHr = wakingMinuteHr,
        restingHrBpm = restingHrBpm,
        params = params,
        recoveryScorePct = recoveryScorePct,
        quietHrrPersonal = quietHrrPersonal,
        prevCtl = prevCtl,
        prevAtl = prevAtl,
        isDayInProgress = isDayInProgress,
        yesterdayStrain = yesterdayStrain,
        gapDays = gapDays,
        includeWakingBaseline = includeWakingBaseline,
        isWorkoutSeries = !includeWakingBaseline,
        prevCtlLoadRaw = prevCtlTrimp,
        prevAtlLoadRaw = prevAtlTrimp
    )

    /** Continuous adaptive strain target corridor with Foster hard/easy polarization */
    fun computeAdaptiveStrainTarget(
        recoveryScorePct: Int,
        ctl: Double,
        acwr: Double,
        primaryGoal: String,
        trainingFrequency: String = "EVERY_OTHER_DAY",
        yesterdayStrain: Double = 0.0
    ): Pair<Double, Double> {
        val baseCenter = 4.0 + 12.5 * (recoveryScorePct.coerceIn(1, 99) / 100.0).pow(1.10)
        val ctlShift = ((ctl - 8.0) * 0.25).coerceIn(-1.5, 2.5)
        val acwrShift = when {
            acwr > 1.50 -> -2.8
            acwr > 1.30 -> -1.5
            acwr < 0.75 && recoveryScorePct >= 67 -> 0.8
            else -> 0.0
        }
        val goalShift = when (primaryGoal) {
            "RECOVERY" -> -1.5
            "WEIGHT_LOSS" -> 0.0
            "PEAK" -> 1.2
            else -> 0.4
        }
        val polarizationShift = if (yesterdayStrain >= 13.0) {
            when (trainingFrequency) {
                "DAILY" -> -2.2
                "EVERY_OTHER_DAY" -> -1.5
                "LOW" -> -2.0
                "ATHLETE" -> -0.8
                else -> -1.5
            }
        } else 0.0

        val center = (baseCenter + ctlShift + acwrShift + goalShift + polarizationShift).coerceIn(5.0, 18.5)
        val tMin = ((center - 2.0).coerceIn(3.0, 16.5) * 10.0).roundToInt() / 10.0
        val tMax = ((center + 2.0).coerceIn(tMin + 2.5, 20.5) * 10.0).roundToInt() / 10.0
        return tMin to tMax
    }

    /** Daily total energy expenditure (kcal): 1.13× Katch-McArdle BMR + gentle NEAT (0.12..0.26) + quadratic net Keytel (>= 0.26 HRR) */
    fun computeDailyEnergyKcal(
        wakingMinuteHr: List<Double>,
        restingHrBpm: Double,
        maxHrBpm: Double,
        params: AlgorithmParams
    ): Int {
        val bmr = params.leanBodyMassKg?.takeIf { it in 25.0..120.0 }?.let {
            370.0 + 21.6 * it
        } ?: (10.0 * params.weightKg + 6.25 * params.heightCm - 5.0 * params.ageYears + if (params.isFemale) -161.0 else 5.0)
        val bmrMult = 1.13
        val restingPerMin = (bmr / 1440.0) * bmrMult
        val span = (maxHrBpm - restingHrBpm).coerceAtLeast(40.0)

        var activeKcal = 0.0
        for (hr in wakingMinuteHr) {
            if (hr < 35.0 || hr > 235.0) continue
            val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            if (hrr >= 0.12) {
                val neatW = ((hrr - 0.12) / 0.14).coerceIn(0.0, 1.0) * 0.08
                val w = if (hrr >= 0.26) {
                    val u = ((hrr - 0.26) / 0.20).coerceIn(0.0, 1.0)
                    maxOf(neatW, u * u)
                } else neatW
                val kcalPerMin = if (params.isFemale) {
                    (-20.4022 + 0.4472 * hr - 0.1263 * params.weightKg + 0.074 * params.ageYears) / 4.184
                } else {
                    (-55.0969 + 0.6309 * hr + 0.1988 * params.weightKg + 0.2017 * params.ageYears) / 4.184
                }
                activeKcal += (kcalPerMin - restingPerMin).coerceAtLeast(0.0) * w
            }
        }
        return (bmr * bmrMult + activeKcal).roundToInt().coerceIn(900, 6500)
    }

    /** Unified Karvonen (%HRR) heart-rate zone distribution across WHOOP & Redmi Watch */
    fun computeKarvonenZones(
        hrSamples: List<Int>,
        secondsPerSample: Int,
        restingHrBpm: Double,
        maxHrBpm: Int
    ): IntArray {
        val out = IntArray(5)
        val span = (maxHrBpm - restingHrBpm).coerceAtLeast(40.0)
        for (hr in hrSamples) {
            if (hr !in 35..235) continue
            val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            out[karvonenZoneIndex(hrr)] += secondsPerSample
        }
        return out
    }

    /**
     * Compute isolated workout Strain (0..21), properly accounting for variable sampling cadence
     * (WHOOP 1s vs Redmi Watch 5s/10s detail rows) and forwarding personal quiet-waking HRR.
     */
    fun computeWorkoutStrain(
        hrSamples: List<Int>,
        durationSec: Int,
        fallbackAvgHr: Int?,
        restingHrBpm: Double,
        params: AlgorithmParams,
        secondsPerSample: Int = 1,
        quietHrrPersonal: Double? = null
    ): Double {
        val valid = hrSamples.filter { it in 35..235 }
        val minuteSeries = when {
            valid.size >= 10 && secondsPerSample in 1..60 -> {
                val buckets = LinkedHashMap<Int, MutableList<Double>>()
                for (i in valid.indices) {
                    val minIdx = (i * secondsPerSample) / 60
                    buckets.getOrPut(minIdx) { ArrayList() }.add(valid[i].toDouble())
                }
                buckets.values.map { it.average() }
            }
            valid.size >= 3 && secondsPerSample > 60 -> {
                val reps = maxOf(1, (secondsPerSample / 60.0).roundToInt())
                valid.flatMap { hr -> List(reps) { hr.toDouble() } }
            }
            fallbackAvgHr != null && fallbackAvgHr > 40 -> {
                val mins = maxOf(1, durationSec / 60)
                List(mins) { fallbackAvgHr.toDouble() }
            }
            else -> return 0.0
        }
        return computeDailyStrain(
            wakingMinuteHr = minuteSeries,
            restingHrBpm = restingHrBpm,
            params = params,
            quietHrrPersonal = quietHrrPersonal,
            includeWakingBaseline = false
        ).score0To21
    }

    /** Calibrated Weibull-Borg mapping from linear cardiovascular load -> WHOOP 0.0..21.0 scale */
    fun trimpToStrain21(
        excessTrimp: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double = StrainEngine.linearLoadToStrain21(excessTrimp, calibration)

    /** Exact mathematical inverse of [trimpToStrain21] for scale-invariant linear-load EWMA math */
    fun strain21ToLinearTrimp(
        strain: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double = StrainEngine.strain21ToLinearLoad(strain, calibration)

    /** Calibration-relative soft saturation cap preventing extreme days from exploding ATL/ACWR */
    fun ewmaInputTrimp(
        rawTrimp: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double = StrainEngine.ewmaInputLoad(rawTrimp, calibration)

    /** Orthopedic running impact volume tracker (protects joints/shins when ramping to daily runs) */
    fun computeRunningImpactSummary(
        workouts: List<WorkoutEntity>,
        asOfDateIso: String
    ): RunningImpactSummary {
        val asOf = runCatching { LocalDate.parse(asOfDateIso) }.getOrNull()
            ?: return RunningImpactSummary(0.0, 0.0, null, 0, null)
        val runs = workouts.filter {
            !it.isDemo && (it.sportKind == "OUTDOOR_RUN" || it.sportKind == "TRAIL_RUN" || it.sportKind == "TREADMILL")
        }
        val kmByDate = HashMap<LocalDate, Double>()
        val runDates = HashSet<LocalDate>()
        for (w in runs) {
            val d = runCatching { LocalDate.parse(w.dateIso) }.getOrNull() ?: continue
            if (d.isAfter(asOf)) continue
            runDates.add(d)
            if (w.distanceMeters > 0) {
                kmByDate[d] = (kmByDate[d] ?: 0.0) + w.distanceMeters / 1000.0
            }
        }
        var km7d = 0.0
        var kmPrior21d = 0.0
        val priorWeeksWithDistance = HashSet<Int>()
        for ((d, km) in kmByDate) {
            val age = ChronoUnit.DAYS.between(d, asOf)
            if (age in 0L..6L) km7d += km
            if (age in 7L..27L) {
                kmPrior21d += km
                priorWeeksWithDistance.add(((age - 7L) / 7L).toInt())
            }
        }
        val km28d = km7d + kmPrior21d
        val km28Weekly = km28d / 4.0
        // Uncoupled chronic baseline (prior 21 days = 3 weeks) requiring >= 2 prior weeks with real GPS distance
        // so Week 1 runners or WHOOP_EXPORT imports (distanceMeters = 0) never trigger bogus +300% ACWR alarms.
        val priorWeeklyAvg = kmPrior21d / 3.0
        val kmAcwr = if (priorWeeksWithDistance.size >= 2 && priorWeeklyAvg >= 3.0) {
            ((km7d / priorWeeklyAvg) * 100.0).roundToInt() / 100.0
        } else null

        var streak = 0
        var cursor = if (asOf in runDates) asOf else asOf.minusDays(1)
        while (cursor in runDates) {
            streak++
            cursor = cursor.minusDays(1)
        }

        val sortedRuns = runs
            .filter { w -> runCatching { !LocalDate.parse(w.dateIso).isAfter(asOf) }.getOrDefault(false) }
            .sortedByDescending { it.startTimeSec }
        val recentTwoHeavyLegs = sortedRuns.take(2).let { lastTwo ->
            lastTwo.size == 2 &&
                lastTwo.all { run ->
                    val d = runCatching { LocalDate.parse(run.dateIso) }.getOrNull()
                    d != null && ChronoUnit.DAYS.between(d, asOf) in 0L..7L && (run.legsFeel != null && run.legsFeel <= 2)
                }
        }
        val latestRun = sortedRuns.firstOrNull()
        val highRpeMismatch = latestRun != null &&
            latestRun.durationSec >= 1800 &&
            runCatching { ChronoUnit.DAYS.between(LocalDate.parse(latestRun.dateIso), asOf) in 0L..2L }.getOrDefault(false) &&
            latestRun.sRpe != null && latestRun.sRpe >= 8 && latestRun.strainImpact < 10.5

        val warning = when {
            recentTwoHeavyLegs ->
                "Ноги/суставы тяжёлые 2 пробежки подряд — дайте 1–2 дня отдыха или замените бег на плавание."
            highRpeMismatch ->
                "Высокий RPE (${latestRun!!.sRpe}/10) при умеренном пульсе — вероятна мышечная усталость или нехватка гликогена."
            streak >= 6 -> "Бег $streak дн. подряд — добавьте день отдыха для связок и надкостницы."
            kmAcwr != null && kmAcwr > 1.20 && km7d >= 12.0 ->
                "Беговой объём вырос на +${((kmAcwr - 1.0) * 100.0).roundToInt()}% за неделю — снизьте темп для защиты суставов."
            else -> null
        }
        return RunningImpactSummary(
            km7d = (km7d * 10.0).roundToInt() / 10.0,
            km28dWeeklyAvg = (km28Weekly * 10.0).roundToInt() / 10.0,
            kmAcwr = kmAcwr,
            consecutiveRunDays = streak,
            warningRu = warning
        )
    }

    /** Contextual body composition insights from Xiaomi Scale S400 (never alters % Recovery directly) */
    fun computeBodyCompositionInsight(
        historyDesc: List<BodyMeasurementEntity>,
        latestStrain: Double
    ): String {
        if (historyDesc.size < 2) return ""
        val newest = historyDesc[0]
        val prev = historyDesc[1]
        val dtSec = newest.epochSec - prev.epochSec
        if (dtSec in 3600L..(36L * 3600L) && prev.weightKg > 30.0) {
            val dwPct = ((newest.weightKg - prev.weightKg) / prev.weightKg) * 100.0
            val dz50 = if (newest.impedanceLowOhm != null && prev.impedanceLowOhm != null) {
                newest.impedanceLowOhm - prev.impedanceLowOhm
            } else null
            val dWater = if (newest.waterPct != null && prev.waterPct != null) {
                newest.waterPct - prev.waterPct
            } else null
            if (dwPct <= -1.2 && ((dz50 != null && dz50 >= 25.0) || (dWater != null && dWater <= -1.5))) {
                return "Весы: похоже на нехватку воды (${String.format(Locale.US, "%.1f", dwPct)}% за сутки). Пейте больше перед пробежкой."
            }
            if (dwPct >= 1.5 && latestStrain >= 11.0 && (dWater == null || dWater >= 0.3)) {
                return "Весы: скачок веса после нагрузки похож на задержку воды и гликогена, не жир."
            }
        }
        val twoWeeksAgo = historyDesc.firstOrNull { newest.epochSec - it.epochSec >= 10L * 86400L }
        if (twoWeeksAgo != null && newest.muscleMassKg != null && twoWeeksAgo.muscleMassKg != null) {
            val dm = newest.muscleMassKg - twoWeeksAgo.muscleMassKg
            if (dm <= -0.8) {
                return "Весы: мышцы снизились на ${String.format(Locale.US, "%.1f", abs(dm))} кг за 2 недели — проверьте белок и восстановление."
            }
        }
        return ""
    }

    /** Net active Keytel calories for an isolated workout (gross Keytel minus BMR/1440) */
    fun computeWorkoutNetKcal(minuteHrs: List<Double>, params: AlgorithmParams): Int {
        val bmr = params.leanBodyMassKg?.takeIf { it in 25.0..120.0 }?.let {
            370.0 + 21.6 * it
        } ?: (10.0 * params.weightKg + 6.25 * params.heightCm - 5.0 * params.ageYears + if (params.isFemale) -161.0 else 5.0)
        val restPerMin = bmr / 1440.0
        var active = 0.0
        for (hr in minuteHrs) {
            if (hr !in 35.0..235.0) continue
            val gross = if (params.isFemale) {
                (-20.4022 + 0.4472 * hr - 0.1263 * params.weightKg + 0.074 * params.ageYears) / 4.184
            } else {
                (-55.0969 + 0.6309 * hr + 0.1988 * params.weightKg + 0.2017 * params.ageYears) / 4.184
            }
            active += (gross - restPerMin).coerceAtLeast(0.0)
        }
        return active.roundToInt().coerceAtLeast(0)
    }

    /**
     * Exact-duration Karvonen (%HRR) zone distribution using Hamilton largest-remainder apportionment.
     * Guarantees `zones.sum() == totalDurationSec` even at 55..99% WHOOP coverage or 5s/10s watch cadence.
     */
    fun computeKarvonenZonesScaled(
        hrSamples: List<Int>,
        totalDurationSec: Int,
        restingHrBpm: Double,
        maxHrBpm: Int
    ): IntArray {
        val out = IntArray(5)
        if (totalDurationSec <= 0) return out
        val counts = IntArray(5)
        val span = (maxHrBpm - restingHrBpm).coerceAtLeast(40.0)
        var totalHits = 0
        for (hr in hrSamples) {
            if (hr !in 35..235) continue
            val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            counts[karvonenZoneIndex(hrr)]++
            totalHits++
        }
        if (totalHits == 0) return out
        val exact = DoubleArray(5) { z -> (counts[z].toDouble() * totalDurationSec) / totalHits.toDouble() }
        for (z in 0..4) out[z] = exact[z].toInt()
        var rem = totalDurationSec - out.sum()
        val order = (0..4).sortedByDescending { z -> exact[z] - out[z] }
        for (z in order) {
            if (rem <= 0) break
            if (counts[z] > 0) {
                out[z]++
                rem--
            }
        }
        return out
    }

    data class AutoOverlapDecision(
        val skip: Boolean,
        val reuseId: Long,
        val deleteIds: List<Long>
    )

    /**
     * Step B reconciliation for auto-detected WHOOP workouts:
     *  - Skip if any non-auto workout (Redmi or WHOOP Export) overlaps within ±15 min.
     *  - Reuse/prune ONLY auto rows outside `alreadyKeptAutoIds` and within ±3 min overlap
     *    so two separate back-to-back WHOOP sessions (5..14 min apart) never collide or erase each other.
     */
    fun resolveWhoopAutoOverlap(
        detectedStartSec: Long,
        detectedEndSec: Long,
        overlapsWithin15Min: List<WorkoutEntity>,
        alreadyKeptAutoIds: Set<Long>
    ): AutoOverlapDecision {
        if (overlapsWithin15Min.any { it.sourceDevice != SOURCE_WHOOP_AUTO }) {
            return AutoOverlapDecision(skip = true, reuseId = 0L, deleteIds = emptyList())
        }
        val matchingAuto = overlapsWithin15Min.filter {
            it.id !in alreadyKeptAutoIds &&
                it.startTimeSec <= detectedEndSec + 180L &&
                it.endTimeSec >= detectedStartSec - 180L
        }
        val keepId = matchingAuto.firstOrNull()?.id ?: 0L
        val toDelete = if (matchingAuto.size > 1) matchingAuto.drop(1).map { it.id } else emptyList()
        return AutoOverlapDecision(skip = false, reuseId = keepId, deleteIds = toDelete)
    }

    /**
     * Build clean, pause-trimmed, coverage-scaled per-minute HR series for an isolated workout:
     *  - Drops optical-saturated PPG spikes and 1s boundary edge minutes.
     *  - Preserves chronological order while trimming low-HR pause minutes if span exceeds active duration.
     *  - Backfills missing WHOOP minutes from Redmi detail HR first, then observed workout avgHr
     *    so 55% coverage never halves workout Strain or net calories.
     */
    fun buildWorkoutMinuteSeries(
        samples: List<OneHzSample>,
        durationSec: Int,
        fallbackAvgHr: Int?,
        restingHrBpm: Double,
        params: AlgorithmParams,
        redmiMinuteHr: Map<Long, Double> = emptyMap()
    ): List<Double> {
        val clean = samples.filter { !it.opticalSaturated && it.hrBpm in 40..230 }
        val obsBuckets = clean.groupBy { it.epochSec / 60L }.toSortedMap()
        val substantialBuckets = obsBuckets.filterValues { it.size >= 15 }.ifEmpty { obsBuckets }
        val obsByMin = substantialBuckets.mapValues { (_, list) -> list.map { it.hrBpm.toDouble() }.average() }
        val expectedMins = maxOf(1, (durationSec / 60.0).roundToInt())
        val minuteSeries = ArrayList<Double>(expectedMins)

        if (obsByMin.size > expectedMins) {
            val span = (effectiveMaxHrBpm(params) - restingHrBpm).coerceAtLeast(40.0)
            val pauseFloorHr = restingHrBpm + 0.30 * span
            val indexed = obsByMin.entries.toList() // chronological by minute key
            val excess = indexed.size - expectedMins
            val dropKeys = indexed
                .filter { it.value < pauseFloorHr }
                .sortedBy { it.value }
                .take(excess)
                .map { it.key }
                .toHashSet()
            val afterPauseTrim = indexed.filter { it.key !in dropKeys }.map { it.value }
            if (afterPauseTrim.size <= expectedMins) {
                minuteSeries.addAll(afterPauseTrim)
            } else {
                for (k in 0 until expectedMins) {
                    val pos = ((k.toDouble() * afterPauseTrim.size) / expectedMins.toDouble()).toInt()
                        .coerceIn(0, afterPauseTrim.lastIndex)
                    minuteSeries.add(afterPauseTrim[pos])
                }
            }
        } else if (obsByMin.size == expectedMins) {
            minuteSeries.addAll(obsByMin.values)
        } else {
            minuteSeries.addAll(obsByMin.values)
            for ((mKey, rHr) in redmiMinuteHr.toSortedMap()) {
                if (minuteSeries.size >= expectedMins) break
                if (!obsByMin.containsKey(mKey) && rHr in 40.0..230.0) {
                    minuteSeries.add(rHr)
                }
            }
            val fillHr = (if (obsByMin.isNotEmpty()) obsByMin.values.average() else fallbackAvgHr?.toDouble())
                ?: return emptyList()
            while (minuteSeries.size < expectedMins) {
                minuteSeries.add(fillHr)
            }
        }
        return minuteSeries
    }

    /** Coverage-aware isolated workout Strain (0..21) using `buildWorkoutMinuteSeries` */
    fun computeWorkoutStrainFromSamples(
        samples: List<OneHzSample>,
        durationSec: Int,
        fallbackAvgHr: Int?,
        restingHrBpm: Double,
        params: AlgorithmParams,
        quietHrrPersonal: Double? = null,
        redmiMinuteHr: Map<Long, Double> = emptyMap()
    ): Double {
        val minuteSeries = buildWorkoutMinuteSeries(
            samples = samples,
            durationSec = durationSec,
            fallbackAvgHr = fallbackAvgHr,
            restingHrBpm = restingHrBpm,
            params = params,
            redmiMinuteHr = redmiMinuteHr
        )
        if (minuteSeries.isEmpty()) return 0.0
        return computeDailyStrain(
            wakingMinuteHr = minuteSeries,
            restingHrBpm = restingHrBpm,
            params = params,
            quietHrrPersonal = quietHrrPersonal,
            includeWakingBaseline = false
        ).score0To21
    }

    /** Auto-detect contiguous high-effort workouts from waking 1Hz WHOOP samples */
    fun detectWhoopWorkouts(
        wakingSamples: List<OneHzSample>,
        restingHrBpm: Double,
        params: AlgorithmParams,
        quietHrrPersonal: Double? = null
    ): List<DetectedWhoopWorkout> {
        val waking = wakingSamples.filter {
            !it.opticalSaturated && !it.coarseAsleep && it.coarseSleepState != 2 && it.hrBpm in 35..225
        }
        if (waking.size < 600) return emptyList()
        val buckets = waking.groupBy { it.epochSec / 60L }.toSortedMap()
        val baseMaxHr = effectiveMaxHrBpm(params)
        val span = (baseMaxHr - restingHrBpm).coerceAtLeast(40.0)

        val episodes = mutableListOf<Pair<Long, Long>>()
        var activeStart: Long? = null
        var lastActive: Long = 0L
        var activeMins = 0
        for ((minKey, chunk) in buckets) {
            val isActive = if (chunk.size >= 15) {
                val avgHr = chunk.map { it.hrBpm.toDouble() }.average()
                ((avgHr - restingHrBpm) / span) >= 0.45
            } else false
            if (isActive) {
                if (activeStart == null) {
                    activeStart = minKey
                    activeMins = 1
                } else if (minKey - lastActive <= 4L) {
                    activeMins++
                } else {
                    if (lastActive - activeStart + 1L >= 12L && activeMins >= 10) {
                        episodes.add(activeStart to lastActive)
                    }
                    activeStart = minKey
                    activeMins = 1
                }
                lastActive = minKey
            } else if (activeStart != null && minKey - lastActive > 4L) {
                if (lastActive - activeStart + 1L >= 12L && activeMins >= 10) {
                    episodes.add(activeStart to lastActive)
                }
                activeStart = null
                activeMins = 0
            }
        }
        if (activeStart != null && lastActive - activeStart + 1L >= 12L && activeMins >= 10) {
            episodes.add(activeStart to lastActive)
        }

        val results = mutableListOf<DetectedWhoopWorkout>()
        for ((aMin, bMin) in episodes) {
            val loSec = aMin * 60L
            val hiSec = (bMin + 1L) * 60L - 1L
            val epSamples = waking.filter { it.epochSec in loSec..hiSec }.sortedBy { it.epochSec }
            if (epSamples.isEmpty()) continue
            val startSec = epSamples.first().epochSec
            val endSec = epSamples.last().epochSec
            val durationSec = (endSec - startSec).toInt().coerceAtLeast(60)
            val validHrs = epSamples.map { it.hrBpm }
            if (validHrs.size < maxOf(30, (durationSec * 0.50).roundToInt())) continue

            val avgHr = validHrs.average().roundToInt()
            val maxHr = validHrs.max()
            val avgHrr = ((avgHr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            val motions = epSamples.mapNotNull { it.motionG?.toDouble() }
            val avgMotionNorm = if (motions.isNotEmpty()) {
                motions.average() / params.wearSite.profile().motionNoiseScale
            } else 0.0
            // Guard against illness tachycardia, sauna, or hot showers masquerading as workouts
            if (avgMotionNorm < 0.08 && avgHrr < 0.58) continue

            val (sportKind, sportTitle) = when {
                avgMotionNorm >= 0.45 && avgHrr >= 0.55 -> "OUTDOOR_RUN" to "Бег (WHOOP)"
                avgMotionNorm >= 0.15 && avgHrr >= 0.48 -> "OTHER" to "Тренировка (WHOOP)"
                else -> "OTHER" to "Кардио (WHOOP)"
            }
            val effMax = effectiveMaxHrBpm(params, maxHr)
            val strain = computeWorkoutStrainFromSamples(
                samples = epSamples,
                durationSec = durationSec,
                fallbackAvgHr = avgHr,
                restingHrBpm = restingHrBpm,
                params = params.copy(maxHrBpm = effMax),
                quietHrrPersonal = quietHrrPersonal
            )
            val zonesCsv = computeKarvonenZonesScaled(validHrs, durationSec, restingHrBpm, effMax).joinToString(",")
            val scaledMinuteHrs = buildWorkoutMinuteSeries(
                samples = epSamples,
                durationSec = durationSec,
                fallbackAvgHr = avgHr,
                restingHrBpm = restingHrBpm,
                params = params.copy(maxHrBpm = effMax)
            )
            val kcal = computeWorkoutNetKcal(scaledMinuteHrs, params)
            results.add(
                DetectedWhoopWorkout(
                    startTimeSec = startSec,
                    endTimeSec = endSec,
                    durationSec = durationSec,
                    sportKind = sportKind,
                    sportTitleRu = sportTitle,
                    avgHr = avgHr,
                    maxHr = maxHr,
                    strainImpact = strain,
                    calories = kcal,
                    hrZonesSecCsv = zonesCsv
                )
            )
        }
        return results
    }

    /** Dual-device workout fusion policy (filters optical-saturated spikes & requires >= 50% WHOOP 1Hz coverage) */
    fun fuseDualDeviceHeartRate(
        redmiAvgHr: Int?,
        redmiMaxHr: Int?,
        whoopSamplesInWindow: List<OneHzSample>,
        durationSec: Int = 60
    ): Triple<Int?, Int?, String> {
        val whoopHrs = whoopSamplesInWindow.mapNotNull {
            if (!it.opticalSaturated) it.hrBpm.takeIf { h -> h in 40..230 } else null
        }
        val minRequired = maxOf(30, (durationSec * 0.50).roundToInt())
        return when {
            whoopHrs.size >= minRequired && redmiAvgHr != null -> {
                Triple(whoopHrs.average().roundToInt(), maxOf(whoopHrs.max(), redmiMaxHr ?: 0), "Redmi + WHOOP")
            }
            whoopHrs.size >= minRequired -> {
                Triple(whoopHrs.average().roundToInt(), whoopHrs.max(), "Redmi GPS + WHOOP HR")
            }
            redmiAvgHr != null -> {
                Triple(redmiAvgHr, redmiMaxHr, "Redmi Watch 6 Lite")
            }
            else -> Triple(null, null, "Redmi Watch 6 Lite")
        }
    }

    private fun karvonenZoneIndex(hrr: Double): Int = when {
        hrr < 0.50 -> 0
        hrr < 0.60 -> 1
        hrr < 0.70 -> 2
        hrr < 0.85 -> 3
        else -> 4
    }
}
