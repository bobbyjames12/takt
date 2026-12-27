package dev.takt.app.data

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.RecoveryAndStrainEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.strain.PersonalStrainCalibrator
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.TrainingLoadBalancer
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.JournalEntryEntity
import dev.takt.app.data.db.JournalFactorEntity
import dev.takt.app.data.db.WorkoutEntity
import dev.takt.app.protocol.xiaomi.XiaomiWorkoutParser
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin importer for official WHOOP GDPR export ZIP archives.
 *
 * Key integrity fixes:
 *  - Keys every cycle by **`Wake onset` date** (fallback `cycleStart + 6h`), never `cycleStart.take(10)`
 *    so two sleeps starting on the same calendar date (e.g. 02:00 and 23:30) NEVER overwrite each other!
 *  - Joins `sleeps.csv` (naps) and `journal_entries.csv` strictly by exact `Cycle start time` string.
 *  - Computes real `hrvDeltaPct` vs prior 28-day `WHOOP_EXPORT` median HRV.
 *  - Computes EWMA `CTL / ATL / ACWR` on **linear TRIMP** (`strain21ToLinearTrimp`).
 */
object WhoopExportImporter {

    const val SOURCE_WHOOP_EXPORT = "WHOOP Export"
    const val JOURNAL_IMPORT_SUMMARY_RU = "Импортировано из архива WHOOP"

    private val json = Json { ignoreUnknownKeys = true }
    private val dtFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    data class ImportBundle(
        val dailySummaries: List<DailySummaryEntity>,
        val workouts: List<WorkoutEntity>,
        val journalEntries: List<JournalEntryEntity>,
        val journalFactors: List<JournalFactorEntity>,
        val observedMaxHr: Int?,
        val calibratedStrain: StrainCalibration? = null,
        val learnedSleepNeedMin: Int? = null
    )

    data class ImportResult(
        val daysImported: Int,
        val workoutsImported: Int,
        val journalEntriesImported: Int,
        val observedMaxHr: Int?,
        val calibratedStrain: StrainCalibration? = null,
        val learnedSleepNeedMin: Int? = null
    )

    private const val MAX_ZIP_ENTRIES = 1_000
    private const val MAX_CSV_BYTES = 16 * 1024 * 1024 // 16 MB per CSV cap against zip-bomb OOM
    private val ALLOWED_CSV_NAMES = setOf(
        "physiological_cycles.csv",
        "sleeps.csv",
        "workouts.csv",
        "journal_entries.csv"
    )

    private fun readEntryBoundedUtf8(zis: ZipInputStream, maxBytes: Int = MAX_CSV_BYTES): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("CSV внутри ZIP превышает лимит ${maxBytes / (1024 * 1024)} МБ")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun parseZip(input: InputStream, params: AlgorithmParams): ImportBundle {
        var cyclesCsv: String? = null
        var sleepsCsv: String? = null
        var workoutsCsv: String? = null
        var journalCsv: String? = null

        ZipInputStream(input).use { zis ->
            var entry = zis.nextEntry
            var entryCount = 0
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IllegalArgumentException("ZIP-архив содержит слишком много файлов (> $MAX_ZIP_ENTRIES)")
                }
                val name = entry.name.substringAfterLast('/').lowercase(Locale.US)
                if (!entry.isDirectory && name in ALLOWED_CSV_NAMES) {
                    val content = readEntryBoundedUtf8(zis)
                    when (name) {
                        "physiological_cycles.csv" -> cyclesCsv = content
                        "sleeps.csv" -> sleepsCsv = content
                        "workouts.csv" -> workoutsCsv = content
                        "journal_entries.csv" -> journalCsv = content
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // Join naps strictly by exact `Cycle start time` string
        val napByCycleStart = HashMap<String, Int>()
        sleepsCsv?.let { csv ->
            val rows = parseCsvRows(csv)
            val hdr = rows.firstOrNull() ?: return@let
            val col = headerMap(hdr)
            for (i in 1 until rows.size) {
                val r = rows[i]
                if (!col.str(r, "nap").equals("true", ignoreCase = true)) continue
                val cycleKey = col.str(r, "cycle start time").take(19)
                val asleepMin = col.dbl(r, "asleep duration (min)")?.roundToInt() ?: 0
                if (cycleKey.length == 19 && asleepMin > 0) {
                    napByCycleStart[cycleKey] = (napByCycleStart[cycleKey] ?: 0) + asleepMin
                }
            }
        }

        var observedMaxHr: Int? = null
        val cycleStartToWakeDate = HashMap<String, String>()
        val openCycleKeys = HashSet<String>()
        val rawCycles = mutableListOf<Triple<String, String, DailySummaryEntity>>() // (wakeDateIso, cycleStartKey, entity)

        cyclesCsv?.let { csv ->
            val rows = parseCsvRows(csv)
            val hdr = rows.firstOrNull() ?: return@let
            val col = headerMap(hdr)
            for (i in 1 until rows.size) {
                val r = rows[i]
                val cycleKey = col.str(r, "cycle start time").take(19)
                if (cycleKey.length != 19) continue
                val wakeRaw = col.str(r, "wake onset").take(19)
                val wakeDateIso = deriveWakeDateIso(cycleKey, wakeRaw) ?: continue

                val rec = col.dbl(r, "recovery score %")?.roundToInt() ?: continue
                val rhr = col.dbl(r, "resting heart rate (bpm)") ?: continue
                val hrv = col.dbl(r, "heart rate variability (ms)") ?: continue
                val rawStrain = col.dbl(r, "day strain")
                val isOpenCycle = col.str(r, "cycle end time").isBlank() && rawStrain == null
                if (isOpenCycle) openCycleKeys.add(wakeDateIso)
                val strain = rawStrain ?: 0.0
                val kcal = col.dbl(r, "energy burned (cal)")?.roundToInt() ?: 0
                val maxHr = col.dbl(r, "max hr (bpm)")?.roundToInt()
                if (maxHr != null && maxHr in 120..225) {
                    observedMaxHr = maxOf(observedMaxHr ?: 0, maxHr)
                }

                val tzOffset = parseZoneOffset(col.str(r, "cycle timezone"))
                val sStart = parseEpochSec(col.str(r, "sleep onset"), tzOffset)
                val sEnd = parseEpochSec(wakeRaw, tzOffset)

                val sleepPerf = col.dbl(r, "sleep performance %")?.roundToInt() ?: 0
                val sleepConsistency = col.dbl(r, "sleep consistency %")?.roundToInt()?.coerceIn(0, 100)
                val resp = col.dbl(r, "respiratory rate (rpm)")
                val asleepMin = col.dbl(r, "asleep duration (min)")?.roundToInt() ?: 0
                val lightMin = col.dbl(r, "light sleep duration (min)")?.roundToInt() ?: 0
                val deepMin = col.dbl(r, "deep (sws) duration (min)")?.roundToInt() ?: 0
                val remMin = col.dbl(r, "rem duration (min)")?.roundToInt() ?: 0
                val awakeMin = col.dbl(r, "awake duration (min)")?.roundToInt() ?: 0
                val needMin = col.dbl(r, "sleep need (min)")?.roundToInt() ?: params.baseSleepNeedMin
                val debtMin = col.dbl(r, "sleep debt (min)")?.roundToInt() ?: 0
                val effPct = col.dbl(r, "sleep efficiency %")?.roundToInt() ?: 0
                val tempC = col.dbl(r, "skin temp (celsius)")
                val spo2 = col.dbl(r, "blood oxygen %")

                val blocks = buildList {
                    val a1 = if (awakeMin > 0) (awakeMin * 0.3).roundToInt().coerceAtLeast(1) else 0
                    val a2 = (awakeMin - a1).coerceAtLeast(0)
                    val l1 = lightMin / 2
                    val l2 = lightMin - l1
                    if (a1 > 0) add(TaktRepository.HypnoBlock(0, a1))
                    if (l1 > 0) add(TaktRepository.HypnoBlock(1, l1))
                    if (deepMin > 0) add(TaktRepository.HypnoBlock(2, deepMin))
                    if (remMin > 0) add(TaktRepository.HypnoBlock(3, remMin))
                    if (l2 > 0) add(TaktRepository.HypnoBlock(1, l2))
                    if (a2 > 0) add(TaktRepository.HypnoBlock(0, a2))
                }

                val hasValidNight = rec in 1..99 && asleepMin >= 120
                cycleStartToWakeDate[cycleKey] = wakeDateIso
                rawCycles.add(
                    Triple(
                        wakeDateIso,
                        cycleKey,
                        DailySummaryEntity(
                            dateIso = wakeDateIso,
                            recoveryPct = if (hasValidNight) rec.coerceIn(1, 99) else 0,
                            recoveryLabelRu = when {
                                !hasValidNight -> "Нет данных сна"
                                rec >= 67 -> "Высокое"
                                rec >= 34 -> "Среднее"
                                else -> "Низкое"
                            },
                            hrvRmssdMs = if (hrv > 1.0) hrv else 0.0,
                            hrvDeltaPct = 0,
                            rhrBpm = if (rhr > 30.0) rhr else 0.0,
                            strainScore = (strain * 10.0).roundToInt() / 10.0,
                            strainTargetMin = 8.0,
                            strainTargetMax = 12.0,
                            stressScore0To3 = 0.0,
                            stressLevelRu = "Нет данных",
                            sleepTotalMin = asleepMin,
                            sleepNeedMin = needMin,
                            sleepDebtMin = debtMin,
                            sleepEfficiencyPct = effPct,
                            sleepPerformancePct = sleepPerf,
                            awakeMin = awakeMin,
                            lightMin = lightMin,
                            deepMin = deepMin,
                            remMin = remMin,
                            respiratoryRateBpm = resp,
                            skinTempC = tempC,
                            skinTempDeltaC = null,
                            spo2Pct = spo2,
                            sleepStartEpochSec = sStart,
                            sleepEndEpochSec = sEnd,
                            hypnogramJson = json.encodeToString(blocks),
                            stressSeriesCsv = "",
                            isDemo = false,
                            napMin = (napByCycleStart[cycleKey] ?: 0).coerceIn(0, 180),
                            energyKcal = kcal,
                            sourceKind = "WHOOP_EXPORT",
                            sleepSriPct = sleepConsistency,
                            recoveryStatus = if (hasValidNight) "READY" else "NO_NIGHT_DATA",
                            hrvQuality = if (hrv > 1.0) "HIGH" else "INSUFFICIENT",
                            rhrQuality = if (rhr > 30.0) "HIGH" else "INSUFFICIENT"
                        )
                    )
                )
            }
        }

        // Parse workouts.csv first so we can auto-fit personal StrainCalibration before building EWMA CTL/ATL
        val workouts = mutableListOf<WorkoutEntity>()
        val calAnchors = mutableListOf<PersonalStrainCalibrator.WorkoutCalibrationAnchor>()
        workoutsCsv?.let { csv ->
            val rows = parseCsvRows(csv)
            val hdr = rows.firstOrNull() ?: return@let
            val col = headerMap(hdr)
            for (i in 1 until rows.size) {
                val r = rows[i]
                val tzOffset = parseZoneOffset(col.str(r, "cycle timezone"))
                val startSec = parseEpochSec(col.str(r, "workout start time"), tzOffset)
                if (startSec <= 0L) continue
                val endSecRaw = parseEpochSec(col.str(r, "workout end time"), tzOffset)
                val durMinRaw = col.dbl(r, "duration (min)")
                val durMin = durMinRaw?.roundToInt() ?: 0
                val endSec = if (endSecRaw > startSec) endSecRaw else startSec + durMin.coerceAtLeast(1) * 60L
                val durationSec = (endSec - startSec).toInt().coerceAtLeast(60)
                val activityName = col.str(r, "activity name")
                val sportKind = mapWhoopSport(activityName)
                val strain = col.dbl(r, "activity strain") ?: 0.0
                val kcal = col.dbl(r, "energy burned (cal)")?.roundToInt() ?: 0
                val maxHr = col.dbl(r, "max hr (bpm)")?.roundToInt()
                val avgHr = col.dbl(r, "average hr (bpm)")?.roundToInt()
                if (maxHr != null && maxHr in 120..225) {
                    observedMaxHr = maxOf(observedMaxHr ?: 0, maxHr)
                }
                val zoneFracs = DoubleArray(5) { idx ->
                    ((col.dbl(r, "hr zone ${idx + 1} %") ?: 0.0) / 100.0).coerceIn(0.0, 1.0)
                }
                if (strain > 0.5 && avgHr != null && avgHr in 65..225 && durationSec >= 300) {
                    calAnchors.add(
                        PersonalStrainCalibrator.WorkoutCalibrationAnchor(
                            durationMin = (durMinRaw ?: (durationSec / 60.0)),
                            avgHrBpm = avgHr.toDouble(),
                            observedStrain = strain,
                            isHighIntensity = sportKind == XiaomiWorkoutParser.SportKind.OUTDOOR_RUN ||
                                sportKind == XiaomiWorkoutParser.SportKind.OUTDOOR_CYCLING ||
                                strain >= 9.0,
                            zoneFractions = zoneFracs.takeIf { it.sum() >= 0.05 }
                        )
                    )
                }
                val zSec = IntArray(5) { idx ->
                    (zoneFracs[idx] * durationSec).roundToInt().coerceAtLeast(0)
                }
                val dateIso = col.str(r, "workout start time").take(10).ifBlank {
                    col.str(r, "cycle start time").take(10)
                }
                if (dateIso.length != 10) continue

                workouts.add(
                    WorkoutEntity(
                        startTimeSec = startSec,
                        endTimeSec = endSec,
                        dateIso = dateIso,
                        sportKind = sportKind.name,
                        sportTitleRu = activityName.ifBlank { sportKind.labelRu }.let { translateSport(it, sportKind) },
                        sourceDevice = SOURCE_WHOOP_EXPORT,
                        durationSec = durationSec,
                        distanceMeters = 0,
                        calories = kcal,
                        avgPaceSecPerKm = null,
                        bestPaceSecPerKm = null,
                        avgHr = avgHr,
                        maxHr = maxHr,
                        avgCadenceSpm = null,
                        avgStrideCm = null,
                        strainImpact = (strain * 10.0).roundToInt() / 10.0,
                        hrZonesSecCsv = zSec.joinToString(","),
                        isDemo = false
                    )
                )
            }
        }

        // Deduplicate by wakeDateIso (keep richer cycle), sort oldest -> newest
        val deduped = rawCycles.groupBy { it.first }
            .mapValues { (_, list) ->
                list.maxBy { it.third.sleepTotalMin + if (it.third.strainScore > 0) 100 else 0 }.third
            }
            .values
            .sortedBy { it.dateIso }

        val exportRhrs = deduped.mapNotNull { it.rhrBpm.takeIf { r -> r in 35.0..95.0 } }
        val exportSteadyRhr = if (exportRhrs.isNotEmpty()) HrvAndStressEngine.median(exportRhrs.takeLast(28)) else params.restingHrFallbackBpm
        val calMaxHr = MaxHrEstimator.resolve(params, emptyList()).effectiveMaxHrBpm
        val fittedCalibration = if (calAnchors.size >= 6) {
            PersonalStrainCalibrator.fitFromWhoopWorkouts(
                anchors = calAnchors,
                steadyRhrBpm = exportSteadyRhr,
                maxHrBpm = calMaxHr,
                isFemale = params.isFemale
            )
        } else null
        val learnedSleepNeed = PersonalBaselineEngine.learnNonCircularSleepNeedMin(
            history = deduped,
            params = params,
            preferredSource = MetricSource.WHOOP_EXPORT
        )
        val ewmaCal = fittedCalibration ?: params.strainCalibration

        val seedStrain = when (params.trainingFrequency) {
            "LOW" -> 5.0
            "DAILY" -> 10.5
            "ATHLETE" -> 13.5
            else -> 7.5
        }
        var ctlLoad = StrainEngine.ewmaInputLoad(StrainEngine.strain21ToLinearLoad(seedStrain, ewmaCal), ewmaCal)
        var atlLoad = ctlLoad
        var yesterdayStrain = seedStrain
        var prevDate: LocalDate? = null

        val tempHist = ArrayList<Double>()
        val hrvHist = ArrayList<Double>()
        val recentLoads = ArrayList<Double>(8)
        val summaries = ArrayList<DailySummaryEntity>(deduped.size)
        val minCtlForAcwr = StrainEngine.strain21ToLinearLoad(2.5, ewmaCal).coerceAtLeast(5.0)

        for (d in deduped) {
            val curDate = runCatching { LocalDate.parse(d.dateIso) }.getOrNull()
            val gapDays = if (prevDate != null && curDate != null) {
                ChronoUnit.DAYS.between(prevDate, curDate).toInt().coerceAtLeast(1)
            } else 1
            val skipped = (gapDays - 1).coerceIn(0, 120)
            if (skipped > 0) {
                atlLoad *= 0.75.pow(skipped)
                ctlLoad *= (27.0 / 29.0).pow(skipped)
                yesterdayStrain = 0.0
                repeat(minOf(skipped, 7)) { recentLoads.add(0.0) }
            }

            val isOpenExportDay = d.dateIso in openCycleKeys && d.strainScore <= 0.0
            val prevCtlDisplay = StrainEngine.linearLoadToStrain21(ctlLoad, ewmaCal)
            val prevAtlDisplay = StrainEngine.linearLoadToStrain21(atlLoad, ewmaCal)
            val prevAcwr = if (ctlLoad >= minCtlForAcwr) atlLoad / ctlLoad else 1.0
            // Compute morning target monotony strictly from PRIOR days before appending today's completed load
            val monotonyForTarget = TrainingLoadBalancer.computeMonotony7d(recentLoads.takeLast(7), ewmaCal)
            val (tMin, tMax) = TrainingLoadBalancer.computeAdaptiveTargetV2(
                recoveryScorePct = if (d.recoveryStatus == "NO_NIGHT_DATA") null else d.recoveryPct,
                ctl = prevCtlDisplay,
                atl = prevAtlDisplay,
                acwr = prevAcwr,
                primaryGoal = params.primaryGoal,
                trainingFrequency = params.trainingFrequency,
                yesterdayStrain = yesterdayStrain,
                trainingMonotony = monotonyForTarget
            )

            // Preserve decayed CTL/ATL on an open (in-progress) final export cycle with blank Day Strain
            // so live WHOOP_1HZ takeover never starts with an artificially -25% cratered ATL!
            val rawDayLoad = StrainEngine.strain21ToLinearLoad(d.strainScore, ewmaCal)
            val monotony: Double?
            if (!isOpenExportDay) {
                recentLoads.add(rawDayLoad)
                monotony = TrainingLoadBalancer.computeMonotony7d(recentLoads.takeLast(7), ewmaCal)
                val dayLoad = StrainEngine.ewmaInputLoad(rawDayLoad, ewmaCal)
                atlLoad += 0.25 * (dayLoad - atlLoad)
                ctlLoad += (2.0 / 29.0) * (dayLoad - ctlLoad)
                yesterdayStrain = d.strainScore
            } else {
                monotony = monotonyForTarget
            }
            if (curDate != null) prevDate = curDate
            val acwr = if (ctlLoad >= minCtlForAcwr) atlLoad / ctlLoad else 1.0

            val tempDelta = if (d.skinTempC != null && tempHist.size >= 5) {
                d.skinTempC - HrvAndStressEngine.median(tempHist.takeLast(28))
            } else null
            val hrvDeltaPct = if (d.hrvRmssdMs > 1.0 && hrvHist.size >= 3) {
                val med = HrvAndStressEngine.median(hrvHist.takeLast(28))
                if (med > 0.0) (((d.hrvRmssdMs - med) / med) * 100.0).roundToInt() else 0
            } else 0

            if (d.skinTempC != null && d.sleepTotalMin >= 180) tempHist.add(d.skinTempC)
            if (d.hrvRmssdMs > 1.0 && d.sleepTotalMin >= 180) hrvHist.add(d.hrvRmssdMs)

            summaries.add(
                d.copy(
                    hrvDeltaPct = hrvDeltaPct,
                    strainTargetMin = tMin,
                    strainTargetMax = tMax,
                    skinTempDeltaC = tempDelta,
                    ctlLoad = (StrainEngine.linearLoadToStrain21(ctlLoad, ewmaCal) * 10.0).roundToInt() / 10.0,
                    atlLoad = (StrainEngine.linearLoadToStrain21(atlLoad, ewmaCal) * 10.0).roundToInt() / 10.0,
                    acwrRatio = (acwr * 100.0).roundToInt() / 100.0,
                    trainingMonotony = monotony
                )
            )
        }

        // Build chronological wake-date lookup for next-morning journal attribution (strictly +1 day!)
        val orderedCycleKeys = cycleStartToWakeDate.entries.sortedBy { it.key }
        val nextWakeDateByCycleKey = HashMap<String, String>()
        for (i in orderedCycleKeys.indices) {
            val cur = orderedCycleKeys[i]
            val curDate = runCatching { LocalDate.parse(cur.value) }.getOrNull()
            val nextCandidate = orderedCycleKeys.getOrNull(i + 1)?.value
            val nextCandidateDate = nextCandidate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val nextDate = if (curDate != null && nextCandidateDate != null && ChronoUnit.DAYS.between(curDate, nextCandidateDate) == 1L) {
                nextCandidate
            } else {
                curDate?.plusDays(1)?.toString() ?: cur.value
            }
            nextWakeDateByCycleKey[cur.key] = nextDate
        }

        // Parse journal_entries.csv joined strictly by exact `Cycle start time`
        val jEntries = mutableListOf<JournalEntryEntity>()
        val jFactors = mutableListOf<JournalFactorEntity>()
        journalCsv?.let { csv ->
            val rows = parseCsvRows(csv)
            val hdr = rows.firstOrNull() ?: return@let
            val col = headerMap(hdr)
            val grouped = HashMap<String, MutableList<Pair<String, String>>>()
            for (i in 1 until rows.size) {
                val r = rows[i]
                val cycleKey = col.str(r, "cycle start time").take(19)
                if (cycleKey.length != 19) continue
                val q = col.str(r, "question text")
                val yes = col.str(r, "answered yes").equals("true", ignoreCase = true)
                if (q.isNotBlank() && yes) {
                    grouped.getOrPut(cycleKey) { mutableListOf() }.add(q to col.str(r, "notes"))
                }
            }
            val winningCycleByDate = rawCycles.groupBy { it.first }
                .mapValues { (_, list) ->
                    list.maxBy { it.third.sleepTotalMin + if (it.third.strainScore > 0) 100 else 0 }.second
                }
            val orderedEntries = grouped.entries.sortedWith(
                compareByDescending<Map.Entry<String, MutableList<Pair<String, String>>>> { e ->
                    val d = cycleStartToWakeDate[e.key] ?: e.key.take(10)
                    winningCycleByDate[d] == e.key
                }.thenBy { it.key }
            )
            val usedEntryDates = HashSet<String>()
            for ((cycleKey, yesItems) in orderedEntries) {
                val entryDate = cycleStartToWakeDate[cycleKey] ?: cycleKey.take(10)
                if (!usedEntryDates.add(entryDate)) continue
                val affects = nextWakeDateByCycleKey[cycleKey]
                    ?: runCatching { LocalDate.parse(entryDate).plusDays(1).toString() }.getOrDefault(entryDate)
                val labels = mutableListOf<String>()
                val seenFactorKeys = HashSet<String>()
                for ((q, notes) in yesItems) {
                    val mapped = mapWhoopJournalQuestion(q) ?: continue
                    labels.add(mapped.labelRu)
                    if (!seenFactorKeys.add(mapped.key)) continue
                    jFactors.add(
                        JournalFactorEntity(
                            entryDateIso = entryDate,
                            affectsMorningDateIso = affects,
                            factorKey = mapped.key,
                            labelRu = mapped.labelRu,
                            category = mapped.category,
                            intensity = notes.take(40),
                            valence = mapped.valence
                        )
                    )
                }
                if (labels.isNotEmpty()) {
                    jEntries.add(
                        JournalEntryEntity(
                            dateIso = entryDate,
                            rawText = "Импорт WHOOP: " + labels.distinct().joinToString(", "),
                            aiSummaryRu = JOURNAL_IMPORT_SUMMARY_RU,
                            parsedByAi = false,
                            isDemo = false
                        )
                    )
                }
            }
        }

        return ImportBundle(
            dailySummaries = summaries,
            workouts = workouts,
            journalEntries = jEntries,
            journalFactors = jFactors,
            observedMaxHr = observedMaxHr,
            calibratedStrain = fittedCalibration,
            learnedSleepNeedMin = learnedSleepNeed
        )
    }

    private fun deriveWakeDateIso(cycleStart: String, wakeOnset: String): String? {
        if (wakeOnset.length >= 10) {
            val d = wakeOnset.take(10)
            if (runCatching { LocalDate.parse(d) }.isSuccess) return d
        }
        return runCatching {
            LocalDateTime.parse(cycleStart.take(19), dtFmt).plusHours(6).toLocalDate().toString()
        }.getOrNull()
    }

    private data class MappedFactor(val key: String, val labelRu: String, val category: String, val valence: String)

    private fun mapWhoopJournalQuestion(q: String): MappedFactor? {
        val l = q.lowercase(Locale.US)
        return when {
            "caffeine" in l -> MappedFactor("high_caffeine", "Кофеин", "Кофеин", "negative")
            "food close to bedtime" in l || "late meal" in l -> MappedFactor("late_meal", "Поздняя еда", "Питание", "negative")
            "hydrated" in l -> MappedFactor("hydration_2l", "Хорошая гидратация", "Питание", "positive")
            "screen device" in l -> MappedFactor("screens_late", "Экраны перед сном", "Сон", "negative")
            "sunlight" in l -> MappedFactor("morning_sunlight", "Утренний свет", "Сон", "positive")
            "alcohol" in l -> MappedFactor("alcohol", "Алкоголь", "Питание", "negative")
            "breakfast" in l -> MappedFactor("breakfast", "Завтрак", "Питание", "neutral")
            "afternoon snack" in l -> MappedFactor("afternoon_snack", "Перекус днём", "Питание", "neutral")
            "magnesium" in l -> MappedFactor("magnesium", "Магний", "Восстановление", "positive")
            "stress" in l -> MappedFactor("high_stress", "Стресс", "Стресс", "negative")
            else -> null
        }
    }

    private fun mapWhoopSport(name: String): XiaomiWorkoutParser.SportKind {
        val l = name.lowercase(Locale.US)
        return when {
            "run" in l -> XiaomiWorkoutParser.SportKind.OUTDOOR_RUN
            "walk" in l || "hik" in l -> XiaomiWorkoutParser.SportKind.WALKING
            "swim" in l -> XiaomiWorkoutParser.SportKind.POOL_SWIM
            "cycl" in l || "bike" in l -> XiaomiWorkoutParser.SportKind.OUTDOOR_CYCLING
            "weight" in l || "strength" in l || "functional" in l -> XiaomiWorkoutParser.SportKind.STRENGTH
            else -> XiaomiWorkoutParser.SportKind.OTHER
        }
    }

    private fun translateSport(raw: String, kind: XiaomiWorkoutParser.SportKind): String =
        when (kind) {
            XiaomiWorkoutParser.SportKind.OUTDOOR_RUN -> "Бег"
            XiaomiWorkoutParser.SportKind.WALKING -> "Ходьба"
            XiaomiWorkoutParser.SportKind.POOL_SWIM -> "Плавание"
            XiaomiWorkoutParser.SportKind.OUTDOOR_CYCLING -> "Велосипед"
            XiaomiWorkoutParser.SportKind.STRENGTH -> "Силовая"
            else -> raw
        }

    private fun parseZoneOffset(raw: String): ZoneOffset {
        val clean = raw.removePrefix("UTC").trim()
        return runCatching { if (clean.isBlank()) ZoneOffset.UTC else ZoneOffset.of(clean) }
            .getOrDefault(ZoneOffset.UTC)
    }

    private fun parseEpochSec(raw: String, offset: ZoneOffset): Long {
        if (raw.length < 19) return 0L
        return runCatching { LocalDateTime.parse(raw.take(19), dtFmt).toEpochSecond(offset) }.getOrDefault(0L)
    }

    private class HeaderMap(private val idx: Map<String, Int>) {
        fun str(row: List<String>, name: String): String {
            val i = idx[name] ?: return ""
            return row.getOrNull(i)?.trim().orEmpty()
        }
        fun dbl(row: List<String>, name: String): Double? = str(row, name).toDoubleOrNull()
    }

    private fun headerMap(hdr: List<String>): HeaderMap =
        HeaderMap(hdr.mapIndexed { i, h -> h.trim().removePrefix("\uFEFF").lowercase(Locale.US) to i }.toMap())

    internal fun parseCsvRows(csv: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        val reader = BufferedReader(InputStreamReader(csv.byteInputStream(Charsets.UTF_8), Charsets.UTF_8))
        val text = reader.readText()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                inQuotes -> {
                    if (ch == '"') {
                        if (i + 1 < text.length && text[i + 1] == '"') {
                            field.append('"'); i++
                        } else {
                            inQuotes = false
                        }
                    } else {
                        field.append(ch)
                    }
                }
                ch == '"' -> inQuotes = true
                ch == ',' -> {
                    row.add(field.toString())
                    field.setLength(0)
                }
                ch == '\n' -> {
                    row.add(field.toString())
                    field.setLength(0)
                    if (row.any { it.isNotBlank() }) rows.add(row)
                    row = ArrayList()
                }
                ch == '\r' -> Unit
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            if (row.any { it.isNotBlank() }) rows.add(row)
        }
        return rows
    }
}
