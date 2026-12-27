package dev.takt.app.compute

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Statistically rigorous on-device behavioral correlation engine (WHOOP Journal Impact).
 *
 * Eliminates the classic pitfalls of naive personal habit analytics:
 *  1. Engine-stratified inverse-variance pooling (`WHOOP_1HZ` vs `WHOOP_EXPORT`): a stratum only
 *     contributes when it contains BOTH `>= 2` with-days and `>= 2` without-days, so a new live
 *     habit never compares against last year's archived export controls (zero Simpson's paradox).
 *  2. Robust Theil-Sen residualization on prior-day Strain (when `N >= 14` within a stratum) plus
 *     explicit strain/weekend confounder imbalance flagging (`confounderNoteRu`).
 *  3. Exact two-sided Welch's t-test p-value (regularized incomplete beta via Lentz's algorithm),
 *     deterministic stratified percentile bootstrap 95% CI (`B = 1000`), small-sample Hedges' g,
 *     and Benjamini-Hochberg FDR (`qValueFdr`) across all evaluated factors.
 */
object CorrelationEngine {

    private const val BOOTSTRAP_SAMPLES = 1000
    private const val MIN_N_FOR_STRAIN_RESIDUALIZATION = 14

    data class DayMetricPoint(
        val dateIso: String,
        val recoveryPct: Double?,
        val hrvMs: Double?,
        val rhrBpm: Double?,
        val deepMin: Double?,
        val remMin: Double?,
        val sourceKind: String = "WHOOP_1HZ",
        val priorDayStrain: Double? = null,
        val dayOfWeek: Int? = null
    )

    data class DayFactorTag(
        val nextMorningDateIso: String,
        val factorKey: String,
        val labelRu: String,
        val category: String
    )

    fun computeImpacts(
        metricsByDate: Map<String, DayMetricPoint>,
        factorTags: List<DayFactorTag>,
        minSamplesWith: Int = 5,
        excludedMorningDates: Set<String> = emptySet(),
        minSamplesWithout: Int = minSamplesWith
    ): List<FactorImpact> {
        val effMinWith = minSamplesWith.coerceAtLeast(2)
        val effMinWithout = minSamplesWithout.coerceAtLeast(2)

        val cleanMetrics = if (excludedMorningDates.isEmpty()) metricsByDate
        else metricsByDate.filterKeys { it !in excludedMorningDates }
        if (cleanMetrics.size < effMinWith + effMinWithout || factorTags.isEmpty()) return emptyList()

        // 1. Group by calculation engine and apply within-engine Theil-Sen residualization on priorDayStrain
        val byEngineRaw = cleanMetrics.values.groupBy { it.sourceKind }
        val strataPrepared = byEngineRaw.mapValues { (_, list) ->
            prepareStratum(list)
        }

        val groupedTags = factorTags.groupBy { it.factorKey }
        val rawCandidates = mutableListOf<RawFactorCandidate>()

        for ((key, occurrences) in groupedTags) {
            val datesWithAll = occurrences.map { it.nextMorningDateIso }.toHashSet()
            val matchedStrata = mutableListOf<MatchedStratum>()

            for ((_, stratum) in strataPrepared) {
                val withPts = stratum.points.filter { it.dateIso in datesWithAll }
                val withoutPts = stratum.points.filter { it.dateIso !in datesWithAll }
                // Require both arms present in a stratum so cross-engine control leakage is impossible.
                if (withPts.size >= 2 && withoutPts.size >= 2) {
                    matchedStrata.add(
                        MatchedStratum(
                            withPoints = withPts,
                            withoutPoints = withoutPts,
                            strainResidualized = stratum.strainResidualized
                        )
                    )
                }
            }

            if (matchedStrata.isEmpty()) continue
            val totalWith = matchedStrata.sumOf { it.withPoints.size }
            val totalWithout = matchedStrata.sumOf { it.withoutPoints.size }
            if (totalWith < effMinWith || totalWithout < effMinWithout) continue

            val recStats = evaluateStratifiedMetric(matchedStrata, { it.recoveryPct }, key)
            val hrvStats = evaluateStratifiedMetric(matchedStrata, { it.hrvMs }, key + "_hrv")
            val rhrStats = evaluateStratifiedMetric(matchedStrata, { it.rhrBpm }, key + "_rhr")
            val deepStats = evaluateStratifiedMetric(matchedStrata, { it.deepMin }, key + "_deep")
            val remStats = evaluateStratifiedMetric(matchedStrata, { it.remMin }, key + "_rem")

            val primary = recStats ?: hrvStats ?: continue
            val confounderNote = detectConfounderNote(matchedStrata, totalWith, totalWithout)
            val rep = occurrences.last()

            rawCandidates.add(
                RawFactorCandidate(
                    factorKey = key,
                    labelRu = rep.labelRu,
                    category = rep.category,
                    sampleDaysWith = totalWith,
                    sampleDaysWithout = totalWithout,
                    deltaRecoveryPct = recStats?.delta ?: 0.0,
                    recoveryCi95Low = recStats?.ci95Low ?: 0.0,
                    recoveryCi95High = recStats?.ci95High ?: 0.0,
                    deltaHrvMs = hrvStats?.delta ?: 0.0,
                    deltaRhrBpm = rhrStats?.delta ?: 0.0,
                    deltaDeepMin = deepStats?.delta ?: 0.0,
                    deltaRemMin = remStats?.delta ?: 0.0,
                    pValue = primary.pValue,
                    hedgesG = primary.hedgesG,
                    ci95ExcludesZero = primary.ci95ExcludesZero,
                    confounderNoteRu = confounderNote
                )
            )
        }

        if (rawCandidates.isEmpty()) return emptyList()

        // 2. Benjamini-Hochberg FDR across all evaluated factors
        val qValues = benjaminiHochberg(rawCandidates.map { it.pValue })

        val results = rawCandidates.mapIndexed { idx, c ->
            val q = qValues[idx]
            val tier = when {
                c.sampleDaysWith >= 7 && c.sampleDaysWithout >= 7 &&
                    q < 0.10 && c.ci95ExcludesZero && abs(c.hedgesG) >= 0.45 -> EvidenceTier.SIGNIFICANT
                c.sampleDaysWith >= 5 && c.sampleDaysWithout >= 5 &&
                    c.pValue < 0.10 && abs(c.hedgesG) >= 0.35 -> EvidenceTier.MODERATE
                else -> EvidenceTier.PRELIMINARY
            }

            val sampleWeight = min(1.0, c.sampleDaysWith / 10.0) * min(1.0, c.sampleDaysWithout / 10.0)
            val statWeight = (1.0 - q).coerceIn(0.0, 1.0)
            val effectWeight = (abs(c.hedgesG) / 1.2).coerceIn(0.0, 1.0)
            val confidence = (sampleWeight * (0.15 + 0.55 * statWeight + 0.30 * effectWeight)).coerceIn(0.0, 1.0)

            FactorImpact(
                factorKey = c.factorKey,
                labelRu = c.labelRu,
                category = c.category,
                sampleDaysWith = c.sampleDaysWith,
                sampleDaysWithout = c.sampleDaysWithout,
                deltaRecoveryPct = round1(c.deltaRecoveryPct),
                deltaHrvMs = round1(c.deltaHrvMs),
                deltaRhrBpm = round1(c.deltaRhrBpm),
                deltaDeepMin = round1(c.deltaDeepMin),
                deltaRemMin = round1(c.deltaRemMin),
                confidence0To1 = confidence,
                recoveryCi95Low = round1(c.recoveryCi95Low),
                recoveryCi95High = round1(c.recoveryCi95High),
                pValue = c.pValue,
                qValueFdr = q,
                hedgesG = round2(c.hedgesG),
                evidenceTier = tier,
                confounderNoteRu = c.confounderNoteRu
            )
        }

        return results.sortedWith(
            compareBy<FactorImpact> { it.evidenceTier.ordinal }
                .thenByDescending { it.confidence0To1 * (abs(it.deltaRecoveryPct) + abs(it.deltaHrvMs) * 0.5) }
        )
    }

    private data class PreparedStratum(
        val points: List<DayMetricPoint>,
        val strainResidualized: Boolean
    )

    private data class MatchedStratum(
        val withPoints: List<DayMetricPoint>,
        val withoutPoints: List<DayMetricPoint>,
        val strainResidualized: Boolean
    )

    private data class MetricInference(
        val delta: Double,
        val se: Double,
        val df: Double,
        val pValue: Double,
        val ci95Low: Double,
        val ci95High: Double,
        val hedgesG: Double,
        val ci95ExcludesZero: Boolean
    )

    private data class StratumMetricSummary(
        val withWin: List<Double>,
        val withoutWin: List<Double>,
        val delta: Double,
        val rawSeSq: Double,
        val weight: Double,
        val df: Double,
        val hedgesG: Double
    )

    private data class RawFactorCandidate(
        val factorKey: String,
        val labelRu: String,
        val category: String,
        val sampleDaysWith: Int,
        val sampleDaysWithout: Int,
        val deltaRecoveryPct: Double,
        val recoveryCi95Low: Double,
        val recoveryCi95High: Double,
        val deltaHrvMs: Double,
        val deltaRhrBpm: Double,
        val deltaDeepMin: Double,
        val deltaRemMin: Double,
        val pValue: Double,
        val hedgesG: Double,
        val ci95ExcludesZero: Boolean,
        val confounderNoteRu: String?
    )

    private fun prepareStratum(rawPoints: List<DayMetricPoint>): PreparedStratum {
        val strainVals = rawPoints.mapNotNull { it.priorDayStrain?.takeIf { s -> s.isFinite() } }
        if (strainVals.size < MIN_N_FOR_STRAIN_RESIDUALIZATION) {
            return PreparedStratum(rawPoints, strainResidualized = false)
        }
        val strainRange = (strainVals.maxOrNull() ?: 0.0) - (strainVals.minOrNull() ?: 0.0)
        if (strainRange < 2.0) {
            return PreparedStratum(rawPoints, strainResidualized = false)
        }

        val medStrain = HrvAndStressEngine.median(strainVals)
        val recSlope = theilSenSlope(rawPoints, { it.priorDayStrain }, { it.recoveryPct })?.coerceIn(-6.0, 2.0)
        val hrvSlope = theilSenSlope(rawPoints, { it.priorDayStrain }, { it.hrvMs })?.coerceIn(-6.0, 3.0)
        val rhrSlope = theilSenSlope(rawPoints, { it.priorDayStrain }, { it.rhrBpm })?.coerceIn(-1.5, 2.5)

        if (recSlope == null && hrvSlope == null && rhrSlope == null) {
            return PreparedStratum(rawPoints, strainResidualized = false)
        }

        val adjusted = rawPoints.map { p ->
            val st = p.priorDayStrain
            if (st == null || !st.isFinite()) p
            else {
                val dx = st - medStrain
                p.copy(
                    recoveryPct = p.recoveryPct?.let { y -> if (recSlope != null) y - recSlope * dx else y },
                    hrvMs = p.hrvMs?.let { y -> if (hrvSlope != null) y - hrvSlope * dx else y },
                    rhrBpm = p.rhrBpm?.let { y -> if (rhrSlope != null) y - rhrSlope * dx else y }
                )
            }
        }
        return PreparedStratum(adjusted, strainResidualized = true)
    }

    /** Robust Theil-Sen median pairwise slope (29.3% breakdown point). */
    internal fun theilSenSlope(
        points: List<DayMetricPoint>,
        xSel: (DayMetricPoint) -> Double?,
        ySel: (DayMetricPoint) -> Double?
    ): Double? {
        val pairs = points.mapNotNull { p ->
            val x = xSel(p)?.takeIf { it.isFinite() } ?: return@mapNotNull null
            val y = ySel(p)?.takeIf { it.isFinite() } ?: return@mapNotNull null
            x to y
        }
        if (pairs.size < MIN_N_FOR_STRAIN_RESIDUALIZATION) return null
        // Bound O(n^2) cost deterministically if history ever exceeds 400 days.
        val sample = if (pairs.size > 400) pairs.takeLast(400) else pairs
        val slopes = ArrayList<Double>()
        for (i in 0 until sample.lastIndex) {
            val (xi, yi) = sample[i]
            for (j in i + 1 until sample.size) {
                val (xj, yj) = sample[j]
                val dx = xj - xi
                if (abs(dx) >= 0.25) {
                    slopes.add((yj - yi) / dx)
                }
            }
        }
        if (slopes.size < 20) return null
        return HrvAndStressEngine.median(slopes)
    }

    private fun evaluateStratifiedMetric(
        strata: List<MatchedStratum>,
        selector: (DayMetricPoint) -> Double?,
        seedKey: String
    ): MetricInference? {
        val summaries = mutableListOf<StratumMetricSummary>()
        for (s in strata) {
            val rawW = s.withPoints.mapNotNull(selector).filter { it.isFinite() }
            val rawWo = s.withoutPoints.mapNotNull(selector).filter { it.isFinite() }
            if (rawW.size < 2 || rawWo.size < 2) continue

            val (wWin, h1) = winsorizeWithEffectiveN(rawW)
            val (woWin, h0) = winsorizeWithEffectiveN(rawWo)
            val n1 = wWin.size
            val n0 = woWin.size
            val mean1 = wWin.average()
            val mean0 = woWin.average()
            val delta = mean1 - mean0

            val var1 = sampleVariance(wWin, mean1)
            val var0 = sampleVariance(woWin, mean0)
            // Exact variance of sample winsorized mean (s_w^2 / n) with finite-sample df = h - 1
            // reflecting unclamped observations so heavy-tail clamping keeps conservative t-tails.
            val v1 = var1 / n1.toDouble()
            val v0 = var0 / n0.toDouble()
            val rawSeSq = v1 + v0
            val df = if (rawSeSq > 1e-12) {
                val denom = (v1 * v1) / (h1 - 1).toDouble() + (v0 * v0) / (h0 - 1).toDouble()
                if (denom > 1e-18) ((rawSeSq * rawSeSq) / denom).coerceAtLeast(1.0) else (h1 + h0 - 2).toDouble()
            } else {
                (h1 + h0 - 2).toDouble().coerceAtLeast(1.0)
            }

            val pooledVar = (((n1 - 1) * var1) + ((n0 - 1) * var0)) / (n1 + n0 - 2).toDouble().coerceAtLeast(1.0)
            val pooledSd = sqrt(pooledVar.coerceAtLeast(0.0))
            val dfPooled = n1 + n0 - 2
            val jFactor = if (dfPooled >= 2) (1.0 - 3.0 / (4.0 * dfPooled - 1.0)).coerceIn(0.5, 1.0) else 0.8
            val hedgesG = when {
                pooledSd > 1e-4 -> jFactor * (delta / pooledSd)
                abs(delta) > 1e-6 -> sign(delta) * 3.0
                else -> 0.0
            }

            // Quantization variance floor (0.25 per integer-rounded health observation -> 0.25/n1 + 0.25/n0)
            // prevents a small constant-tie stratum from exploding to weight 10,000 and overpowering 80+ real days!
            val quantVarFloor = 0.25 / wWin.size.toDouble() + 0.25 / woWin.size.toDouble()
            val effSeSq = rawSeSq.coerceAtLeast(quantVarFloor)
            summaries.add(
                StratumMetricSummary(
                    withWin = wWin,
                    withoutWin = woWin,
                    delta = delta,
                    rawSeSq = effSeSq,
                    weight = 1.0 / effSeSq,
                    df = df,
                    hedgesG = hedgesG
                )
            )
        }
        if (summaries.isEmpty()) return null

        val sumW = summaries.sumOf { it.weight }
        val pooledDelta = summaries.sumOf { it.weight * it.delta } / sumW
        val pooledHedgesG = summaries.sumOf { it.weight * it.hedgesG } / sumW
        val allZeroVar = summaries.all { it.rawSeSq <= 1e-12 }

        val pooledSe: Double
        val pooledDf: Double
        if (summaries.size == 1) {
            val only = summaries[0]
            pooledSe = sqrt(only.rawSeSq.coerceAtLeast(0.0))
            pooledDf = only.df
        } else {
            // Exact variance of fixed-weight linear combination sum(a_e * delta_e), a_e = w_e / sumW
            val exactVar = summaries.sumOf { s ->
                val a = s.weight / sumW
                a * a * s.rawSeSq
            }
            pooledSe = sqrt(exactVar.coerceAtLeast(0.0))
            val denom = summaries.sumOf { s ->
                val a = s.weight / sumW
                val term = a * a * s.rawSeSq
                if (s.df > 0.0) (term * term) / s.df else 0.0
            }
            pooledDf = if (exactVar > 1e-12 && denom > 1e-18) {
                ((exactVar * exactVar) / denom).coerceAtLeast(1.0)
            } else {
                summaries.sumOf { it.df }.coerceAtLeast(1.0)
            }
        }

        val pValue = when {
            abs(pooledDelta) <= 1e-9 -> 1.0
            allZeroVar || pooledSe <= 1e-9 -> {
                // Degenerate zero-variance separation (e.g., constant groups after tie-median winsorization)
                val minArm = summaries.sumOf { min(it.withWin.size, it.withoutWin.size) }.coerceAtLeast(2)
                val syntheticSe = 0.5 / sqrt(minArm.toDouble())
                twoSidedWelchPValue(abs(pooledDelta) / syntheticSe, pooledDf)
            }
            else -> twoSidedWelchPValue(abs(pooledDelta) / pooledSe, pooledDf)
        }

        // Deterministic stratified percentile bootstrap (B = 1000)
        val rng = Random(seedKey.hashCode())
        val bootDeltas = DoubleArray(BOOTSTRAP_SAMPLES)
        for (b in 0 until BOOTSTRAP_SAMPLES) {
            var num = 0.0
            for (s in summaries) {
                val n1 = s.withWin.size
                val n0 = s.withoutWin.size
                var sum1 = 0.0
                for (i in 0 until n1) sum1 += s.withWin[rng.nextInt(n1)]
                var sum0 = 0.0
                for (i in 0 until n0) sum0 += s.withoutWin[rng.nextInt(n0)]
                num += s.weight * ((sum1 / n1) - (sum0 / n0))
            }
            bootDeltas[b] = num / sumW
        }
        bootDeltas.sort()
        val ciLow = bootDeltas[(BOOTSTRAP_SAMPLES * 0.025).toInt()]
        val ciHigh = bootDeltas[(BOOTSTRAP_SAMPLES * 0.975).toInt().coerceAtMost(BOOTSTRAP_SAMPLES - 1)]
        val ciExcludesZero = (ciLow > 0.0 && ciHigh > 0.0) || (ciLow < 0.0 && ciHigh < 0.0)

        return MetricInference(
            delta = pooledDelta,
            se = pooledSe,
            df = pooledDf,
            pValue = pValue.coerceIn(0.0, 1.0),
            ci95Low = ciLow,
            ci95High = ciHigh,
            hedgesG = pooledHedgesG,
            ci95ExcludesZero = ciExcludesZero
        )
    }

    private fun detectConfounderNote(
        strata: List<MatchedStratum>,
        totalWith: Int,
        totalWithout: Int
    ): String? {
        val withAll = strata.flatMap { it.withPoints }
        val withoutAll = strata.flatMap { it.withoutPoints }
        val anyResidualized = strata.any { it.strainResidualized }

        val strainW = withAll.mapNotNull { it.priorDayStrain?.takeIf { v -> v.isFinite() } }
        val strainWo = withoutAll.mapNotNull { it.priorDayStrain?.takeIf { v -> v.isFinite() } }
        val strainImbalance = if (strainW.size >= 3 && strainWo.size >= 3) {
            abs(strainW.average() - strainWo.average())
        } else 0.0

        val weekendSkew = if (totalWith >= 4 && totalWithout >= 4) {
            val wDow = withAll.mapNotNull { resolveDayOfWeek(it) }
            val woDow = withoutAll.mapNotNull { resolveDayOfWeek(it) }
            if (wDow.size >= 4 && woDow.size >= 4) {
                val fracW = wDow.count { it == 6 || it == 7 }.toDouble() / wDow.size
                val fracWo = woDow.count { it == 6 || it == 7 }.toDouble() / woDow.size
                abs(fracW - fracWo)
            } else 0.0
        } else 0.0

        val hasStrain = strainImbalance >= 2.5
        val hasWeekend = weekendSkew >= 0.40
        return when {
            hasStrain && hasWeekend ->
                "Перекос по нагрузке (Δ${round1(strainImbalance)}) и выходным" + if (anyResidualized) " · учтено" else ""
            hasStrain ->
                "Нагрузка отличалась (Δ${round1(strainImbalance)} Strain)" + if (anyResidualized) " · учтено" else ""
            hasWeekend ->
                "Перекос по дням недели (${(weekendSkew * 100).roundToInt()}%)"
            else -> null
        }
    }

    private fun resolveDayOfWeek(p: DayMetricPoint): Int? =
        p.dayOfWeek ?: runCatching { LocalDate.parse(p.dateIso).dayOfWeek.value }.getOrNull()

    private fun winsorizeWithEffectiveN(values: List<Double>): Pair<List<Double>, Int> {
        val n = values.size
        if (n < 5) return values to n.coerceAtLeast(2)
        val med = HrvAndStressEngine.median(values)
        val madSigma = HrvAndStressEngine.mad(values) * 1.4826
        // When >= 50% of integer observations tie (mad == 0), estimate robust scale AFTER dropping
        // the single most extreme observation: preserves genuine multi-point spread (preventing zero-
        // variance weight explosions on tied groups) while still clamping a single extreme outlier!
        val sigma = if (madSigma > 1e-4) {
            madSigma
        } else {
            val farthestIdx = values.indices.maxByOrNull { abs(values[it] - med) } ?: -1
            val trimmed = values.filterIndexed { idx, _ -> idx != farthestIdx }
            val trimmedStd = HrvAndStressEngine.stddev(trimmed) ?: 0.0
            maxOf(0.5, trimmedStd)
        }
        val limit = 2.5 * sigma
        val lo = med - limit
        val hi = med + limit
        var unclamped = 0
        val out = values.map { v ->
            if (v in lo..hi) {
                unclamped++
                v
            } else {
                v.coerceIn(lo, hi)
            }
        }
        val effectiveH = unclamped.coerceIn(maxOf(2, (n + 1) / 2), n)
        return out to effectiveH
    }

    private fun sampleVariance(values: List<Double>, mean: Double): Double {
        if (values.size < 2) return 0.0
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        return sumSq / (values.size - 1).toDouble()
    }

    /** Benjamini-Hochberg step-up FDR adjustment. */
    internal fun benjaminiHochberg(pValues: List<Double>): List<Double> {
        val m = pValues.size
        if (m == 0) return emptyList()
        val indexed = pValues.mapIndexed { idx, p -> idx to p.coerceIn(0.0, 1.0) }
            .sortedBy { it.second }
        val qOut = DoubleArray(m)
        var runningMin = 1.0
        for (rankDesc in m downTo 1) {
            val (origIdx, p) = indexed[rankDesc - 1]
            val candidate = (p * m.toDouble() / rankDesc.toDouble()).coerceAtMost(1.0)
            runningMin = min(runningMin, candidate)
            qOut[origIdx] = runningMin
        }
        return qOut.toList()
    }

    /** Exact two-sided Student-t p-value: P(|T_df| >= |t|) = I_{df / (df + t^2)}(df / 2, 1 / 2). */
    internal fun twoSidedWelchPValue(absT: Double, df: Double): Double {
        if (!absT.isFinite() || !df.isFinite() || df <= 0.0) return 1.0
        if (absT <= 0.0) return 1.0
        val x = df / (df + absT * absT)
        return regularizedIncompleteBeta(x, df * 0.5, 0.5).coerceIn(0.0, 1.0)
    }

    /** Regularized incomplete beta I_x(a, b) via symmetry transform + modified Lentz continued fraction. */
    private fun regularizedIncompleteBeta(x: Double, a: Double, b: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        val lnBt = lnGamma(a + b) - lnGamma(a) - lnGamma(b) + a * ln(x) + b * ln(1.0 - x)
        val bt = exp(lnBt)
        return if (x < (a + 1.0) / (a + b + 2.0)) {
            bt * betaContinuedFraction(x, a, b) / a
        } else {
            1.0 - bt * betaContinuedFraction(1.0 - x, b, a) / b
        }
    }

    private fun betaContinuedFraction(x: Double, a: Double, b: Double): Double {
        val fpMin = 1e-30
        val eps = 1e-12
        val qab = a + b
        val qap = a + 1.0
        val qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if (abs(d) < fpMin) d = fpMin
        d = 1.0 / d
        var h = d
        for (m in 1..200) {
            val m2 = 2 * m
            // Even step
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if (abs(d) < fpMin) d = fpMin
            c = 1.0 + aa / c
            if (abs(c) < fpMin) c = fpMin
            d = 1.0 / d
            h *= d * c
            // Odd step
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if (abs(d) < fpMin) d = fpMin
            c = 1.0 + aa / c
            if (abs(c) < fpMin) c = fpMin
            d = 1.0 / d
            val del = d * c
            h *= del
            if (abs(del - 1.0) < eps) break
        }
        return h
    }

    /** Lanczos approximation for ln(Gamma(z)), accurate to ~1e-13 for z > 0. */
    private fun lnGamma(z: Double): Double {
        val g = 7.0
        val coeffs = doubleArrayOf(
            0.99999999999980993,
            676.5203681218851,
            -1259.1392167224028,
            771.32342877765313,
            -176.61502916214059,
            12.507343278686905,
            -0.13857109526572012,
            9.9843695780195716e-6,
            1.5056327351493116e-7
        )
        val x = z - 1.0
        var sum = coeffs[0]
        for (i in 1 until coeffs.size) {
            sum += coeffs[i] / (x + i)
        }
        val t = x + g + 0.5
        return 0.5 * ln(2.0 * Math.PI) + (x + 0.5) * ln(t) - t + ln(sum)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
