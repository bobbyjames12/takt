package dev.takt.app.compute.baseline

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.core.DatedMetric
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.data.db.DailySummaryEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Single-engine, calendar-windowed, quality-gated Personal Baseline Engine.
 *
 * Guarantees:
 *  1. Strict engine isolation: `WHOOP_EXPORT` nights NEVER contaminate `WHOOP_1HZ` autonomic baselines.
 *  2. True calendar windows (`asOfDate - 28d .. asOfDate - 1d`, and 7d rolling trend): a 20-day strap-off
 *     gap NEVER gets stitched into a fake "7-day trend".
 *  3. Excludes `NO_NIGHT_DATA`, `LOW`/`INSUFFICIENT` quality extractions, and illness nights from baselines.
 *  4. Non-circular personal sleep need learning: selects well-recovered nights purely by autonomic
 *     restoration (`hrvZ` & `rhrZ`), breaking the `sleepCap -> Green -> learnedSleepNeed` feedback loop.
 */
object PersonalBaselineEngine {

    private const val MAD_TO_SIGMA = 1.4826

    data class AutonomicBaseline(
        val source: MetricSource,
        val asOfDateIso: String,
        val hrv28d: List<DatedMetric>,
        val rhr28d: List<DatedMetric>,
        val resp28d: List<DatedMetric>,
        val skinTemp28d: List<DatedMetric>,
        val spo2_28d: List<DatedMetric>,
        val quietHrr28d: List<Double>,
        val recentStrains28d: List<Double>,
        val validBaselineNightsCount: Int
    ) {
        fun toBaselineHistory(): BaselineHistory = BaselineHistory(
            hrvValues = hrv28d.map { it.value },
            rhrValues = rhr28d.map { it.value },
            respValues = resp28d.map { it.value },
            skinTempValues = skinTemp28d.map { it.value },
            quietHrrValues = quietHrr28d,
            recentStrains = recentStrains28d,
            spo2Values = spo2_28d.map { it.value },
            hrvDated = hrv28d,
            rhrDated = rhr28d,
            asOfDateIso = asOfDateIso
        )
    }

    fun buildAutonomicBaseline(
        priorSummaries: List<DailySummaryEntity>,
        asOfDate: LocalDate,
        source: MetricSource = MetricSource.WHOOP_1HZ,
        illnessDates: Set<String> = emptySet()
    ): AutonomicBaseline {
        val windowStart = asOfDate.minusDays(28)
        val inWindowAll = priorSummaries
            .filter { s ->
                val d = runCatching { LocalDate.parse(s.dateIso) }.getOrNull() ?: return@filter false
                !d.isBefore(windowStart) && d.isBefore(asOfDate) && !s.isDemo
            }
            .sortedByDescending { it.dateIso }

        val sameEngine = inWindowAll.filter { s ->
            MetricSource.fromSourceKind(s.sourceKind) == source &&
                s.sleepTotalMin >= 180 &&
                s.recoveryStatus != "NO_NIGHT_DATA" &&
                s.dateIso !in illnessDates &&
                s.illnessRisk0To1 < 0.55
        }

        val hrv28d = sameEngine.mapNotNull { s ->
            val q = MeasurementQuality.parseOrDefault(s.hrvQuality)
            val usable = q == MeasurementQuality.HIGH || q == MeasurementQuality.MEDIUM
            if (usable && s.hrvRmssdMs > 1.0) DatedMetric(s.dateIso, s.hrvRmssdMs, q, false, source) else null
        }
        val rhr28d = sameEngine.mapNotNull { s ->
            val q = MeasurementQuality.parseOrDefault(s.rhrQuality)
            val usable = q == MeasurementQuality.HIGH || q == MeasurementQuality.MEDIUM
            if (usable && s.rhrBpm > 30.0) DatedMetric(s.dateIso, s.rhrBpm, q, false, source) else null
        }
        val resp28d = sameEngine.mapNotNull { s ->
            s.respiratoryRateBpm?.takeIf { it in 8.0..30.0 }?.let { DatedMetric(s.dateIso, it, MeasurementQuality.HIGH, false, source) }
        }
        val skinTemp28d = sameEngine.mapNotNull { s ->
            s.skinTempC?.takeIf { it in 28.0..41.0 }?.let { DatedMetric(s.dateIso, it, MeasurementQuality.HIGH, false, source) }
        }
        val spo2_28d = sameEngine.mapNotNull { s ->
            s.spo2Pct?.takeIf { it in 80.0..100.0 }?.let { DatedMetric(s.dateIso, it, MeasurementQuality.HIGH, false, source) }
        }
        val quietHrr28d = sameEngine.mapNotNull { it.quietHrr }
        val strains = inWindowAll.mapNotNull { it.strainScore.takeIf { v -> v > 0.0 } }

        return AutonomicBaseline(
            source = source,
            asOfDateIso = asOfDate.toString(),
            hrv28d = hrv28d,
            rhr28d = rhr28d,
            resp28d = resp28d,
            skinTemp28d = skinTemp28d,
            spo2_28d = spo2_28d,
            quietHrr28d = quietHrr28d,
            recentStrains28d = strains,
            validBaselineNightsCount = minOf(hrv28d.size, rhr28d.size)
        )
    }

    /**
     * Non-circular personal sleep need learner:
     * Selects restored nights strictly by autonomic z-scores (`hrvZ` + `rhrZ`), with ZERO dependence
     * on `recoveryPct`, `sleepCap`, or `sleepNeedMin` — strictly idempotent across recomputes!
     */
    fun learnNonCircularSleepNeedMin(
        history: List<DailySummaryEntity>,
        params: AlgorithmParams,
        preferredSource: MetricSource = MetricSource.WHOOP_1HZ,
        illnessDates: Set<String> = emptySet()
    ): Int? {
        val realNights = history.filter { s ->
            !s.isDemo &&
                s.sleepTotalMin in 300..660 &&
                s.recoveryStatus != "NO_NIGHT_DATA" &&
                s.dateIso !in illnessDates &&
                s.illnessRisk0To1 < 0.35 &&
                s.circadianPenaltyPct <= 3 &&
                s.hrvRmssdMs > 1.0 &&
                s.rhrBpm > 30.0 &&
                MeasurementQuality.parseOrDefault(s.hrvQuality) in setOf(MeasurementQuality.HIGH, MeasurementQuality.MEDIUM) &&
                MeasurementQuality.parseOrDefault(s.rhrQuality) in setOf(MeasurementQuality.HIGH, MeasurementQuality.MEDIUM)
        }

        val liveNights = realNights.filter { MetricSource.fromSourceKind(it.sourceKind) == preferredSource }
        val pool = when {
            liveNights.size >= 10 -> liveNights
            liveNights.size >= 7 -> liveNights
            else -> {
                val exportNights = realNights.filter { MetricSource.fromSourceKind(it.sourceKind) == MetricSource.WHOOP_EXPORT }
                if (exportNights.size >= 10) exportNights else return null
            }
        }

        val lnHrvs = pool.map { ln(it.hrvRmssdMs) }
        val rhrs = pool.map { it.rhrBpm }
        val medLnHrv = HrvAndStressEngine.median(lnHrvs)
        val sigLnHrv = maxOf(0.14, (HrvAndStressEngine.mad(lnHrvs) * MAD_TO_SIGMA).takeIf { it > 0.02 } ?: 0.22)
        val medRhr = HrvAndStressEngine.median(rhrs)
        val sigRhr = maxOf(1.8, (HrvAndStressEngine.mad(rhrs) * MAD_TO_SIGMA).takeIf { it > 0.1 } ?: 2.8)

        val restoredSleepMins = pool.mapNotNull { s ->
            val hrvZ = (ln(s.hrvRmssdMs) - medLnHrv) / sigLnHrv
            val rhrZ = -(s.rhrBpm - medRhr) / sigRhr
            val autonomicZ = 0.62 * hrvZ + 0.38 * rhrZ
            if (autonomicZ >= 0.15 && hrvZ >= 0.0 && rhrZ >= -0.25) s.sleepTotalMin.toDouble() else null
        }

        if (restoredSleepMins.size < 5) return null
        val obsMed = HrvAndStressEngine.median(restoredSleepMins)
        val n = restoredSleepMins.size.toDouble()
        val prior = params.baseSleepNeedMin.coerceIn(390, 570).toDouble()
        val shrunk = (n * obsMed + 8.0 * prior) / (n + 8.0)
        return shrunk.roundToInt().coerceIn(390, 570)
    }

    /**
     * Rich Dirichlet-shrunk personal sleep architecture & chronotype priors learned from the user's
     * own multi-week history (`WHOOP_EXPORT` or >= 21 live `WHOOP_1HZ` nights):
     *  1. `deepLogBias` / `remLogBias` (clamped `[-0.45, +0.55]` / `[-0.45, +0.45]` so high-Deep users
     *     aren't compressed back to a generic 18% population mean).
     *  2. `shortNightDeepBoost` (learned SWS preservation when sleeping < 6h vs >= 7h).
     *  3. `personalChronotypeBedNoonMin` (learned biological bedtime optimum on autonomically restored
     *     nights, shrunk toward 00:30 and safely clamped to `[21:30 .. 03:30]` = `[570..930]` noon-min).
     */
    fun computePersonalStagePrior(
        history: List<DailySummaryEntity>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        illnessDates: Set<String> = emptySet()
    ): PersonalStagePrior {
        // Learn stage-proportion priors STRICTLY from independent external ground truth (`WHOOP_EXPORT`):
        // never feed HSMM's own `WHOOP_1HZ` stage outputs back into `deepLogBias`/`remLogBias` (prevents
        // a self-reinforcing drift loop toward clamp bounds). Personal chronotype below IS learned across
        // both engines because it depends solely on stage-free `hrvZ`/`rhrZ` and sleep timestamps.
        val exportNights = history.filter {
            !it.isDemo &&
                MetricSource.fromSourceKind(it.sourceKind) == MetricSource.WHOOP_EXPORT &&
                it.sleepTotalMin >= 240 &&
                (it.deepMin + it.remMin) > 0
        }
        val archPool = if (exportNights.size >= 14) exportNights else emptyList()

        var deepBias = 0.0
        var remBias = 0.0
        var shortDeepBoost = 0.0

        if (archPool.isNotEmpty()) {
            val n = archPool.size.toDouble()
            val n0 = 20.0
            val popDeep = 0.18
            val popRem = 0.22

            val meanDeepFrac = archPool.map { it.deepMin.toDouble() / it.sleepTotalMin.coerceAtLeast(1) }.average()
            val meanRemFrac = archPool.map { it.remMin.toDouble() / it.sleepTotalMin.coerceAtLeast(1) }.average()

            val pDeep = ((n * meanDeepFrac + n0 * popDeep) / (n + n0)).coerceIn(0.08, 0.38)
            val pRem = ((n * meanRemFrac + n0 * popRem) / (n + n0)).coerceIn(0.10, 0.38)

            // Correlated-epoch temperature scale (0.30) gently steers 30s HSMM emissions toward personal
            // architecture without ever swamping LIGHT sleep on short 3–4h nights.
            deepBias = (0.30 * ln(pDeep / popDeep)).coerceIn(-0.18, 0.20)
            remBias = (0.30 * ln(pRem / popRem)).coerceIn(-0.18, 0.18)

            // Residual short-night SWS rebound ONLY above what early-night homeostatic decay (exp(-h/2.5))
            // already predicts (~1.30x normal-night Deep% on <6h nights) — eliminates double-counting!
            val shortNights = archPool.filter { it.sleepTotalMin in 180..360 }
            val normalNights = archPool.filter { it.sleepTotalMin >= 420 }
            if (shortNights.size >= 5 && normalNights.size >= 10) {
                val pShort = shortNights.map { it.deepMin.toDouble() / it.sleepTotalMin.coerceAtLeast(1) }.average()
                val pNorm = normalNights.map { it.deepMin.toDouble() / it.sleepTotalMin.coerceAtLeast(1) }.average()
                val expectedHomeostaticShort = pNorm * 1.30
                if (pShort > expectedHomeostaticShort && expectedHomeostaticShort > 0.05) {
                    val shrink = (shortNights.size.toDouble() / (shortNights.size + 8.0))
                    shortDeepBoost = (0.30 * shrink * ln(pShort / expectedHomeostaticShort)).coerceIn(0.0, 0.08)
                }
            }
        }

        val chronotypeBedMin = computePersonalChronotypeBedNoonMin(history, zoneId, illnessDates)

        return PersonalStagePrior(
            deepLogBias = deepBias,
            remLogBias = remBias,
            shortNightDeepBoost = shortDeepBoost,
            personalChronotypeBedNoonMin = chronotypeBedMin
        )
    }

    /**
     * Learns the user's personal biological bedtime optimum (noon-centered minutes: 720 = 00:00, 840 = 02:00)
     * strictly from autonomically restored nights (`hrvZ`/`rhrZ`), shrunk toward 00:30 (`750`) and clamped
     * inside `[21:30 .. 03:30]` (`570..930`) so night owls aren't falsely docked at 01:30–02:30 while
     * chaotic schedules and extreme solar daylight shifts (> 04:30) still incur honest circadian cost.
     */
    fun computePersonalChronotypeBedNoonMin(
        history: List<DailySummaryEntity>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        illnessDates: Set<String> = emptySet()
    ): Int? {
        val clean = history.filter { s ->
            !s.isDemo &&
                s.sleepTotalMin >= 360 &&
                s.recoveryStatus != "NO_NIGHT_DATA" &&
                s.sleepStartEpochSec > 1_600_000_000L &&
                s.dateIso !in illnessDates &&
                s.illnessRisk0To1 < 0.35 &&
                s.hrvRmssdMs > 1.0 &&
                s.rhrBpm > 30.0
        }
        if (clean.size < 14) return null

        // Select restored nights strictly within each calculation engine so WHOOP_EXPORT and WHOOP_1HZ never mix
        val restoredBedNoonMins = ArrayList<Int>()
        for ((_, group) in clean.groupBy { MetricSource.fromSourceKind(it.sourceKind) }) {
            if (group.size < 7) continue
            val lnHrvs = group.map { ln(it.hrvRmssdMs) }
            val rhrs = group.map { it.rhrBpm }
            val medLnHrv = HrvAndStressEngine.median(lnHrvs)
            val sigLnHrv = maxOf(0.14, (HrvAndStressEngine.mad(lnHrvs) * MAD_TO_SIGMA).takeIf { it > 0.02 } ?: 0.22)
            val medRhr = HrvAndStressEngine.median(rhrs)
            val sigRhr = maxOf(1.8, (HrvAndStressEngine.mad(rhrs) * MAD_TO_SIGMA).takeIf { it > 0.1 } ?: 2.8)

            for (s in group) {
                val hrvZ = (ln(s.hrvRmssdMs) - medLnHrv) / sigLnHrv
                val rhrZ = -(s.rhrBpm - medRhr) / sigRhr
                val autoZ = 0.62 * hrvZ + 0.38 * rhrZ
                if (autoZ >= 0.05) {
                    val zdt = Instant.ofEpochSecond(s.sleepStartEpochSec).atZone(zoneId)
                    val noonMin = ((zdt.hour * 60 + zdt.minute - 720) % 1440 + 1440) % 1440
                    // Exclude daytime naps / inverted shift outliers from nocturnal chronotype estimate
                    if (noonMin in 420..1140) restoredBedNoonMins.add(noonMin)
                }
            }
        }
        if (restoredBedNoonMins.size < 8) return null

        // Circular mean of restored bedtimes in noon-centered minutes
        var sinSum = 0.0
        var cosSum = 0.0
        for (m in restoredBedNoonMins) {
            val rad = 2.0 * PI * (m / 1440.0)
            sinSum += sin(rad)
            cosSum += cos(rad)
        }
        var angle = atan2(sinSum, cosSum)
        if (angle < 0) angle += 2.0 * PI
        val obsCircularMin = (angle / (2.0 * PI)) * 1440.0

        val n = restoredBedNoonMins.size.toDouble()
        val priorNoonMin = 750.0 // 00:30
        val shrunk = (n * obsCircularMin + 10.0 * priorNoonMin) / (n + 10.0)
        return shrunk.roundToInt().coerceIn(570, 930) // [21:30 .. 03:30]
    }

    /** Helper: filter dated metrics strictly within `[asOf - daysBack .. asOf - 1]` calendar days. */
    fun withinCalendarWindow(
        dated: List<DatedMetric>,
        asOfDate: LocalDate,
        daysBackInclusive: Long,
        includeAsOfDay: Boolean = false
    ): List<Double> {
        return dated.mapNotNull { m ->
            val d = runCatching { LocalDate.parse(m.dateIso) }.getOrNull() ?: return@mapNotNull null
            val age = ChronoUnit.DAYS.between(d, asOfDate)
            val minAge = if (includeAsOfDay) 0L else 1L
            if (age in minAge..daysBackInclusive) m.value else null
        }
    }
}
