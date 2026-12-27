package dev.takt.app.alarm

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.recovery.NocturnalAutonomicAnalyzer
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.data.SecureStore
import dev.takt.app.data.db.BiometricSampleEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.TaktDao

/**
 * Single clean baseline resolver shared by [WearableSyncService] and [SmartAlarmReceiver].
 *
 * Hierarchy:
 *  1. Tonight's actual quiet sleep from `biometric_samples` (`[now - 7h .. now]`) when >= 60 min
 *     (>= 12 valid 5-min windows) of clean quiet sleep exist -> adapts automatically to illness/fever/alcohol!
 *  2. 14-day median strictly from `WHOOP_1HZ` real nights (`!isDemo && sleepTotalMin >= 180 && recoveryStatus != NO_NIGHT_DATA`),
 *     NEVER `WHOOP_EXPORT` (different HRV scale) and NEVER `0.0` HRV!
 *  3. Cold-start fallback: `params.restingHrFallbackBpm`, `quietHrvMs = null`.
 */
object SmartAlarmBaselineResolver {

    suspend fun resolve(
        dao: TaktDao,
        secureStore: SecureStore,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): AlarmNightBaseline {
        val params = secureStore.getAlgorithmParams()
        val tonightSamples = runCatching {
            dao.getSamplesBetween(nowEpochSec - 7L * 3600L, nowEpochSec)
        }.getOrDefault(emptyList())
        val recentSummaries = runCatching {
            dao.getRealDailySummaries(28)
        }.getOrDefault(emptyList())

        return resolvePure(
            tonightRaw = tonightSamples,
            recentSummaries = recentSummaries,
            params = params
        )
    }

    /** Pure deterministic overload for unit & scenario testing without Room/Android. */
    fun resolvePure(
        tonightRaw: List<BiometricSampleEntity>,
        recentSummaries: List<DailySummaryEntity>,
        params: AlgorithmParams
    ): AlarmNightBaseline {
        val wearProfile = params.wearSite.profile()

        // Priority 1: Tonight's actual quiet sleep from biometric_samples
        val oneHzTonight = if (tonightRaw.size >= 2700) {
            tonightRaw.sortedBy { it.epochSec }.map { e ->
                OneHzSample(
                    epochSec = e.epochSec,
                    hrBpm = e.hrBpm,
                    rrMs = if (e.rrCsv.isBlank()) emptyList() else e.rrCsv.split(",").mapNotNull { it.trim().toIntOrNull() },
                    motionG = e.motionG,
                    skinTempC = e.skinTempC,
                    spo2Pct = e.spo2Pct,
                    coarseAsleep = e.coarseSleepState == 2,
                    coarseSleepState = e.coarseSleepState,
                    opticalSaturated = e.opticalSaturated,
                    stepCadence = e.stepCadence,
                    activityClass = e.activityClass,
                    signalQualityLogVar = e.signalQualityLogVar
                )
            }
        } else emptyList()

        if (oneHzTonight.size >= 3600) {
            val beats = BeatQualityFilter.extract(oneHzTonight, wearProfile = wearProfile, mode = ExtractionMode.NOCTURNAL)
            val nocturnal = NocturnalAutonomicAnalyzer.analyze(oneHzTonight, beats, wearProfile)
            val tonightHr = nocturnal.rhrBpm
            if (tonightHr.value != null && tonightHr.coverage.validWindows >= 12) {
                val tonightHrv = nocturnal.hrvRmssdMs.value?.takeIf {
                    nocturnal.hrvRmssdMs.quality == MeasurementQuality.HIGH ||
                        nocturnal.hrvRmssdMs.quality == MeasurementQuality.MEDIUM
                }
                return AlarmNightBaseline(
                    quietHrBpm = tonightHr.value,
                    quietHrvMs = tonightHrv,
                    source = "TONIGHT_DB",
                    sleepContextSamples = oneHzTonight
                )
            }
        }

        // Priority 2: 14-day median strictly from WHOOP_1HZ real nights (NEVER WHOOP_EXPORT, NEVER 0.0!)
        val cleanWhoop1Hz = recentSummaries
            .filter {
                !it.isDemo &&
                    it.sourceKind == "WHOOP_1HZ" &&
                    it.sleepTotalMin >= 180 &&
                    it.recoveryStatus != "NO_NIGHT_DATA" &&
                    it.rhrBpm > 30.0 &&
                    MeasurementQuality.parseOrDefault(it.rhrQuality) != MeasurementQuality.INSUFFICIENT
            }
            .sortedByDescending { it.dateIso }
            .take(14)

        if (cleanWhoop1Hz.isNotEmpty()) {
            val medHr = HrvAndStressEngine.median(cleanWhoop1Hz.map { it.rhrBpm })
            val validHrvs = cleanWhoop1Hz.mapNotNull { s ->
                val q = MeasurementQuality.parseOrDefault(s.hrvQuality)
                if (s.hrvRmssdMs > 5.0 && (q == MeasurementQuality.HIGH || q == MeasurementQuality.MEDIUM)) {
                    s.hrvRmssdMs
                } else null
            }
            val medHrv = if (validHrvs.isNotEmpty()) HrvAndStressEngine.median(validHrvs) else null
            return AlarmNightBaseline(
                quietHrBpm = medHr,
                quietHrvMs = medHrv,
                source = "WHOOP_1HZ_14D",
                sleepContextSamples = oneHzTonight
            )
        }

        // Priority 3: Honest cold-start fallback (no fake 60 ms HRV threshold)
        return AlarmNightBaseline(
            quietHrBpm = params.restingHrFallbackBpm.coerceIn(40.0, 95.0),
            quietHrvMs = null,
            source = "FALLBACK",
            sleepContextSamples = oneHzTonight
        )
    }
}
