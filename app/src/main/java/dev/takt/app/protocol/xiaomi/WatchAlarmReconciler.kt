package dev.takt.app.protocol.xiaomi

import dev.takt.app.data.db.UnifiedAlarmEntity

/**
 * Pure JVM two-way reconciler between local Room [UnifiedAlarmEntity] rows and
 * Redmi Watch 6 Lite alarms (Xiaomi Schedule service, CMD 17).
 *
 * Guarantees loop-free, offline-safe convergence across watch <-> app:
 *  - `WatchAlarm.smart == 1` maps 1:1 to `UnifiedAlarmEntity.smartEnabled == true` (AI Light-sleep window);
 *    `WatchAlarm.smart == 2` maps to `smartEnabled == false` (exact-time normal alarm).
 *  - Pending local deletes delete their counterpart on the watch and hard-delete locally once gone.
 *  - Linked local alarms deleted on the watch are hard-deleted locally instead of being resurrected.
 *  - Repeating alarms temporarily paused on the watch after an early Light-sleep wake
 *    (`nowMs < suppressedUntilEpochMs`) expect `enabled == false` on the watch until the deadline passes,
 *    then automatically re-enable on the watch for tomorrow without losing local `enabled == true`.
 *  - Unlinked local alarms match an identical watch alarm or push via `ALARM_CREATE` (skipping in-flight IDs).
 *  - Unclaimed watch alarms import locally immediately (so alarms created on the watch appear natively in ТАКТ).
 */
object WatchAlarmReconciler {

    data class WatchEditCommand(
        val watchAlarm: XiaomiWireProto.WatchAlarm,
        val localAlarmId: Long
    )

    data class ReconcilePlan(
        val toInsert: List<UnifiedAlarmEntity>,
        val toUpdate: List<UnifiedAlarmEntity>,
        val toHardDeleteIds: List<Long>,
        val watchCreates: List<UnifiedAlarmEntity>,
        val watchEdits: List<WatchEditCommand>,
        val watchDeleteIds: List<Int>,
        /** Local IDs of alarms whose enabled state was turned OFF directly on the watch during this snapshot. */
        val disabledOnWatchLocalIds: Set<Long>
    )

    /** Normalize Xiaomi V2 repeat fields so 7-day weekly (127) and empty weekly (0) never ping-pong. */
    fun normalizeRepeat(repeatMode: Int, repeatFlags: Int): Pair<Int, Int> {
        val masked = repeatFlags and 0x7F
        return when (repeatMode) {
            0 -> 0 to 0
            1 -> 1 to 0
            5 -> when (masked) {
                0 -> 0 to 0
                0x7F -> 1 to 0
                else -> 5 to masked
            }
            else -> if (masked in 1..0x7E) 5 to masked else 1 to 0
        }
    }

    fun formatRepeatRu(repeatMode: Int, repeatFlags: Int): String {
        val (mode, flags) = normalizeRepeat(repeatMode, repeatFlags)
        return when (mode) {
            0 -> "Один раз"
            1 -> "Ежедневно"
            else -> when (flags) {
                0x1F -> "Пн–Пт"
                0x60 -> "Выходные"
                else -> {
                    val names = arrayOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
                    (0..6).filter { (flags and (1 shl it)) != 0 }.joinToString(", ") { names[it] }
                        .ifBlank { "Один раз" }
                }
            }
        }
    }

    fun reconcile(
        localAlarms: List<UnifiedAlarmEntity>,
        watchAlarms: List<XiaomiWireProto.WatchAlarm>,
        inFlightCreateAlarmIds: Set<Long>,
        nowMs: Long
    ): ReconcilePlan {
        val watchById = watchAlarms.associateBy { it.id }
        val claimedWatchIds = mutableSetOf<Int>()

        val toInsert = mutableListOf<UnifiedAlarmEntity>()
        val toUpdate = mutableListOf<UnifiedAlarmEntity>()
        val toHardDeleteIds = mutableListOf<Long>()
        val watchCreates = mutableListOf<UnifiedAlarmEntity>()
        val watchEdits = mutableListOf<WatchEditCommand>()
        val watchDeleteIds = mutableListOf<Int>()
        val disabledOnWatchLocalIds = mutableSetOf<Long>()

        // Pass 1: pendingDelete rows (two-phase delete until confirmed gone from watch snapshot)
        for (local in localAlarms) {
            if (!local.pendingDelete) continue
            val wid = local.watchAlarmId
            if (wid != null && wid in watchById) {
                watchDeleteIds.add(wid)
                claimedWatchIds.add(wid)
            } else {
                toHardDeleteIds.add(local.id)
            }
        }

        // Pass 2: active local rows already linked to a watchAlarmId
        for (local in localAlarms) {
            if (local.pendingDelete) continue
            val wid = local.watchAlarmId ?: continue
            val wa = watchById[wid]
            if (wa != null) {
                claimedWatchIds.add(wid)
                val isSuppressedNow = local.suppressedUntilEpochMs > nowMs
                val suppressionExpired = local.suppressedUntilEpochMs > 0L && nowMs >= local.suppressedUntilEpochMs
                val expectedWatchEnabled = if (isSuppressedNow) false else local.enabled

                val (locMode, locFlags) = normalizeRepeat(local.repeatMode, local.repeatFlags)
                val (wMode, wFlags) = normalizeRepeat(wa.repeatMode, wa.repeatFlags)
                val watchSmartBool = wa.smart == 1

                val matchesWatch = wa.hour == local.hour &&
                    wa.minute == local.minute &&
                    wMode == locMode &&
                    wFlags == locFlags &&
                    wa.enabled == expectedWatchEnabled &&
                    watchSmartBool == local.smartEnabled

                val needPushToWatch = local.dirtyForWatch || isSuppressedNow || suppressionExpired

                if (needPushToWatch) {
                    if (matchesWatch) {
                        val cleanedSuppressed = if (suppressionExpired) 0L else local.suppressedUntilEpochMs
                        if (local.dirtyForWatch || cleanedSuppressed != local.suppressedUntilEpochMs) {
                            toUpdate.add(
                                local.copy(
                                    repeatMode = locMode,
                                    repeatFlags = locFlags,
                                    dirtyForWatch = false,
                                    suppressedUntilEpochMs = cleanedSuppressed
                                )
                            )
                        }
                    } else {
                        // Push desired state to watch; keep dirtyForWatch/suppression until watch echoes it back
                        if (suppressionExpired && !local.dirtyForWatch) {
                            toUpdate.add(
                                local.copy(
                                    dirtyForWatch = true,
                                    suppressedUntilEpochMs = 0L
                                )
                            )
                        }
                        watchEdits.add(
                            WatchEditCommand(
                                watchAlarm = XiaomiWireProto.WatchAlarm(
                                    id = wid,
                                    hour = local.hour.coerceIn(0, 23),
                                    minute = local.minute.coerceIn(0, 59),
                                    repeatMode = locMode,
                                    repeatFlags = locFlags,
                                    enabled = expectedWatchEnabled,
                                    smart = if (local.smartEnabled) 1 else 2
                                ),
                                localAlarmId = local.id
                            )
                        )
                    }
                } else if (!matchesWatch) {
                    // Clean linked alarm changed directly on the watch wrist -> mirror immediately into ТАКТ!
                    if (local.enabled && !wa.enabled) {
                        disabledOnWatchLocalIds.add(local.id)
                    }
                    toUpdate.add(
                        local.copy(
                            hour = wa.hour.coerceIn(0, 23),
                            minute = wa.minute.coerceIn(0, 59),
                            repeatMode = wMode,
                            repeatFlags = wFlags,
                            enabled = wa.enabled,
                            smartEnabled = watchSmartBool,
                            smartWindowMin = if (watchSmartBool && local.smartWindowMin < 5) 30 else local.smartWindowMin,
                            dirtyForWatch = false,
                            suppressedUntilEpochMs = 0L
                        )
                    )
                }
            } else {
                // Disappeared from watch while linked -> deleted on the watch itself
                toHardDeleteIds.add(local.id)
            }
        }

        // Pass 3: unlinked local alarms (pair with an identical unclaimed watch alarm, else push to watch)
        for (local in localAlarms) {
            if (local.pendingDelete || local.watchAlarmId != null) continue
            val (locMode, locFlags) = normalizeRepeat(local.repeatMode, local.repeatFlags)
            val match = watchAlarms.firstOrNull { wa ->
                if (wa.id in claimedWatchIds) return@firstOrNull false
                val (wMode, wFlags) = normalizeRepeat(wa.repeatMode, wa.repeatFlags)
                wa.hour == local.hour &&
                    wa.minute == local.minute &&
                    wMode == locMode &&
                    wFlags == locFlags
            }
            if (match != null) {
                claimedWatchIds.add(match.id)
                val watchSmartBool = match.smart == 1
                val linked = local.copy(
                    watchAlarmId = match.id,
                    repeatMode = locMode,
                    repeatFlags = locFlags,
                    dirtyForWatch = false
                )
                if (local.dirtyForWatch && (match.enabled != local.enabled || watchSmartBool != local.smartEnabled)) {
                    toUpdate.add(linked.copy(dirtyForWatch = true))
                    watchEdits.add(
                        WatchEditCommand(
                            watchAlarm = XiaomiWireProto.WatchAlarm(
                                id = match.id,
                                hour = local.hour.coerceIn(0, 23),
                                minute = local.minute.coerceIn(0, 59),
                                repeatMode = locMode,
                                repeatFlags = locFlags,
                                enabled = local.enabled,
                                smart = if (local.smartEnabled) 1 else 2
                            ),
                            localAlarmId = local.id
                        )
                    )
                } else {
                    toUpdate.add(
                        linked.copy(
                            enabled = match.enabled,
                            smartEnabled = watchSmartBool,
                            smartWindowMin = if (watchSmartBool && local.smartWindowMin < 5) 30 else local.smartWindowMin
                        )
                    )
                }
            } else if (local.id !in inFlightCreateAlarmIds) {
                watchCreates.add(local.copy(repeatMode = locMode, repeatFlags = locFlags))
            }
        }

        // Pass 4: import remaining unclaimed alarms created directly on the watch
        for (wa in watchAlarms) {
            if (wa.id in claimedWatchIds) continue
            val (wMode, wFlags) = normalizeRepeat(wa.repeatMode, wa.repeatFlags)
            val smartOn = wa.smart == 1
            toInsert.add(
                UnifiedAlarmEntity(
                    hour = wa.hour.coerceIn(0, 23),
                    minute = wa.minute.coerceIn(0, 59),
                    enabled = wa.enabled,
                    repeatMode = wMode,
                    repeatFlags = wFlags,
                    smartEnabled = smartOn,
                    smartWindowMin = 30,
                    useWhoopHaptics = true,
                    useWatchVibration = true,
                    usePhoneBackupSound = true,
                    backupDelaySec = 45,
                    watchAlarmId = wa.id,
                    dirtyForWatch = false,
                    pendingDelete = false
                )
            )
        }

        return ReconcilePlan(
            toInsert = toInsert,
            toUpdate = toUpdate,
            toHardDeleteIds = toHardDeleteIds,
            watchCreates = watchCreates,
            watchEdits = watchEdits,
            watchDeleteIds = watchDeleteIds,
            disabledOnWatchLocalIds = disabledOnWatchLocalIds
        )
    }
}
