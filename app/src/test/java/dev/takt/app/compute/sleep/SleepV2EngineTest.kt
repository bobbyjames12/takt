package dev.takt.app.compute.sleep

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.data.WhoopExportImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Comprehensive verification suite for Sleep v2:
 *  - Explicit-Duration HSMM Viterbi smoothing & minute conservation
 *  - Cardiorespiratory Coupling (CRC RSA SNR) & spectral HFnu separation of Deep vs REM
 *  - SOL / WASO / awakenings accuracy
 *  - Strict circadian alignment penalty & personal adaptive sleep need on bundled WHOOP export
 */
class SleepV2EngineTest {

    @Test
    fun spectralCrcAndHfNuDistinguishMetronomicDeepFromIrregularRem() {
        val t0Ms = 1_798_000_000_000L
        // Synthetic Deep (N3): metronomic 0.25 Hz (15 rpm) respiratory sinus arrhythmia -> high RSA SNR & high HFnu
        val deepBeats = ArrayList<HrvAndStressEngine.TimedBeat>()
        var tMs = t0Ms
        for (i in 0 until 180) {
            val sec = (tMs - t0Ms) / 1000.0
            val rr = 1040.0 + 42.0 * sin(2.0 * PI * 0.25 * sec)
            deepBeats.add(HrvAndStressEngine.TimedBeat(tMs, rr, i))
            tMs += rr.roundToInt().toLong()
        }

        // Synthetic REM: strong low-frequency sympathetic wave (0.08 Hz) + irregular breath jitter -> lower HFnu & lower RSA SNR
        val rng = Random(42)
        val remBeats = ArrayList<HrvAndStressEngine.TimedBeat>()
        tMs = t0Ms
        for (i in 0 until 180) {
            val sec = (tMs - t0Ms) / 1000.0
            val rr = 960.0 + 65.0 * sin(2.0 * PI * 0.08 * sec) + (rng.nextDouble() - 0.5) * 30.0
            remBeats.add(HrvAndStressEngine.TimedBeat(tMs, rr, i))
            tMs += rr.roundToInt().toLong()
        }

        val deepSpec = SleepFeatureExtractor.computeSpectralCrcAndHfNu(deepBeats)
        val remSpec = SleepFeatureExtractor.computeSpectralCrcAndHfNu(remBeats)
        assertNotNull(deepSpec)
        assertNotNull(remSpec)

        assertTrue(
            "Deep RSA SNR (${deepSpec!!.first}) must exceed REM RSA SNR (${remSpec!!.first})",
            deepSpec.first > remSpec.first * 1.5
        )
        assertTrue(
            "Deep HFnu (${deepSpec.second}) must substantially exceed REM HFnu (${remSpec.second})",
            deepSpec.second > remSpec.second + 0.25
        )
    }

    @Test
    fun hsmmProducesConsolidatedBoutsCapturesSolWasoAndConservesMinutes() {
        val zone = ZoneId.of("Europe/Moscow")
        val startEpoch = LocalDate.of(2026, 12, 20).atTime(23, 30).atZone(zone).toEpochSecond()
        val totalMin = 420 // 7 hours in bed
        val samples = ArrayList<OneHzSample>(totalMin * 60)

        for (sec in 0 until totalMin * 60) {
            val min = sec / 60
            // 0..14m: settling awake in bed (SOL ~ 15m)
            // 15..110m: calm deep-like sleep (low HR, high vagal, metronomic RSA)
            // 200..211m: 12-min mid-night awakening (WASO ~ 12m, 1 distinct awakening)
            // rest: consolidated light/REM sleep
            val isSolAwake = min < 15
            val isMidAwake = min in 200..211
            val isDeepWindow = min in 25..95
            val asleep = !isSolAwake && !isMidAwake
            val hr = when {
                isSolAwake || isMidAwake -> 74 + (sec % 4)
                isDeepWindow -> 54
                else -> 60 + ((sec % 7) - 3)
            }
            val rrBase = 60_000.0 / hr
            val rr = if (isDeepWindow) {
                (rrBase + 38.0 * sin(2.0 * PI * 0.25 * sec)).roundToInt()
            } else {
                (rrBase + ((sec % 5) - 2) * 14.0).roundToInt()
            }
            val motion = if (isSolAwake || isMidAwake) 0.14f else 0.01f
            val temp = if (isSolAwake || isMidAwake) 33.8f else 34.6f
            samples.add(
                OneHzSample(
                    epochSec = startEpoch + sec,
                    hrBpm = hr,
                    rrMs = listOf(rr),
                    motionG = motion,
                    skinTempC = temp,
                    coarseAsleep = asleep,
                    coarseSleepState = if (asleep) 2 else 0
                )
            )
        }

        val analysis = SleepStageEngine.analyzeNight(
            samples = samples,
            baseline = BaselineHistory(),
            params = AlgorithmParams(),
            zoneId = zone
        )
        assertNotNull(analysis)
        val a = analysis!!
        val expectedTib = Math.round(a.epochs.size * 0.5).toInt()
        assertEquals("Hamilton apportionment must conserve total in-bed minutes", expectedTib, a.awakeMin + a.lightMin + a.deepMin + a.remMin)
        assertTrue("SOL should detect ~10..20m initial awake period, got ${a.sleepOnsetLatencyMin}m", a.sleepOnsetLatencyMin in 8..22)
        assertTrue("WASO should detect mid-night awakening (>= 6m), got ${a.wasoMin}m", a.wasoMin >= 6)
        assertTrue("Should detect >= 1 distinct mid-night awakening, got ${a.awakeningsCount}", a.awakeningsCount >= 1)

        // Check HSMM bout consolidation: count single-epoch (30s) isolated Deep/REM islands -> should be 0
        var microIslands = 0
        for (i in 1 until a.epochs.lastIndex) {
            val st = a.epochs[i].stage
            if ((st == SleepStage.DEEP || st == SleepStage.REM) &&
                a.epochs[i - 1].stage != st && a.epochs[i + 1].stage != st
            ) {
                microIslands++
            }
        }
        assertEquals("HSMM must eliminate 30-second isolated Deep/REM micro-islands", 0, microIslands)
    }

    @Test
    fun strictCircadianModePenalizesChaoticLateScheduleAndLearnsSleepNeedFromRealExport() {
        val zone = ZoneId.of("Europe/Moscow")
        val base = LocalDate.of(2026, 12, 1)

        // Stable 7-night history 23:30 -> 07:30
        val stablePrior = (0L until 7L).map { d ->
            val s = base.plusDays(d).atTime(23, 30).atZone(zone).toEpochSecond()
            val e = base.plusDays(d + 1).atTime(7, 30).atZone(zone).toEpochSecond()
            s to e
        }
        val goodStart = base.plusDays(7).atTime(23, 35).atZone(zone).toEpochSecond()
        val goodEnd = base.plusDays(8).atTime(7, 35).atZone(zone).toEpochSecond()
        val goodCirc = CircadianAndSleepQualityEngine.evaluateCircadian(goodStart, goodEnd, stablePrior, zone)
        val goodQual = CircadianAndSleepQualityEngine.evaluateQuality(465, 480, 110, 105, 96, 8, goodCirc)

        // Chaotic late-night schedule (bedtimes swinging 22:00..05:30, tonight 04:30 -> 12:30, same 7h45m sleep!)
        val chaoticStarts = listOf(22 to 0, 4 to 0, 23 to 0, 5 to 30, 1 to 30, 5 to 0, 23 to 30)
        val chaoticPrior = chaoticStarts.mapIndexed { idx, (h, m) ->
            val day = if (h < 12) base.plusDays(idx.toLong() + 1L) else base.plusDays(idx.toLong())
            val s = day.atTime(h, m).atZone(zone).toEpochSecond()
            s to (s + 8 * 3600L)
        }
        val lateStart = base.plusDays(8).atTime(4, 30).atZone(zone).toEpochSecond()
        val lateEnd = base.plusDays(8).atTime(12, 30).atZone(zone).toEpochSecond()
        val badCirc = CircadianAndSleepQualityEngine.evaluateCircadian(lateStart, lateEnd, chaoticPrior, zone)
        val badQual = CircadianAndSleepQualityEngine.evaluateQuality(465, 480, 110, 105, 96, 8, badCirc)

        assertEquals("Stable 23:35 bedtime must incur 0% circadian Recovery penalty", 0, goodCirc.recoveryPenaltyPct)
        assertTrue("Chaotic 04:30 bedtime must incur strict circadian Recovery penalty (>= 6%), got ${badCirc.recoveryPenaltyPct}%", badCirc.recoveryPenaltyPct >= 6)
        assertNotNull("Strict circadian penalty must emit a Russian insight", badCirc.noteRu)
        assertTrue(
            "Stable Sleep Score (${goodQual.compositePerformancePct}%) must clearly beat chaotic 04:30 Sleep Score (${badQual.compositePerformancePct}%)",
            goodQual.compositePerformancePct >= badQual.compositePerformancePct + 8
        )

        // Real bundled WHOOP export personal sleep need learning (141 nights -> converges ~475..495m vs static 510m)
        val zipFile = listOf(
            File("src/main/assets/local_whoop_export.zip"),
            File("app/src/main/assets/local_whoop_export.zip")
        ).firstOrNull { it.exists() }
        assertNotNull(zipFile)
        val bundle = zipFile!!.inputStream().use { WhoopExportImporter.parseZip(it, AlgorithmParams()) }
        assertNotNull("Bundled export must learn personal sleep need", bundle.learnedSleepNeedMin)
        assertTrue(
            "Learned sleep need on user export must settle around 470..500m (got ${bundle.learnedSleepNeedMin}m)",
            bundle.learnedSleepNeedMin!! in 470..500
        )
    }
}
