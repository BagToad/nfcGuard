package com.andebugulin.nfcguard

/**
 * Pure transformation logic for the NFC unlock state machine.
 *
 * Side effects (alarm scheduling, prefs writes, logging) stay in the
 * ViewModel; everything here is `(state, args) -> state` so it can be
 * unit-tested without Android.
 */
object NfcUnlockLogic {

    fun dailyUsageKey(modeId: String, limitKey: String): String = "$modeId:$limitKey"

    /** How many times [mode] has been unlocked via [tagId] on [currentDayKey]. */
    fun getDailyUnlocksUsed(
        state: AppState,
        mode: Mode,
        tagId: String,
        currentDayKey: String
    ): Int {
        if (currentDayKey.isEmpty()) return 0
        val key = dailyUsageKey(mode.id, mode.resolveDailyLimitKey(tagId))
        val usage = state.tagDailyUnlockUsage[key] ?: return 0
        return if (usage.dayKey == currentDayKey) usage.count else 0
    }

    sealed class UnlockScanResult {
        data class Ready(val pending: PendingUnlock) : UnlockScanResult()
        data class DailyLimitReached(val modeIds: Set<String>) : UnlockScanResult()
        object NoMatch : UnlockScanResult()
    }

    /**
     * Evaluate an NFC tag scan against active modes, accounting for per-tag
     * daily unlock limits.
     */
    fun evaluateUnlockScan(
        state: AppState,
        tagId: String,
        currentDayOfWeek: Int,
        currentMinuteOfDay: Int,
        currentDayKey: String = ""
    ): UnlockScanResult {
        val modesToDeactivate = mutableSetOf<String>()
        val exhaustedModes = mutableSetOf<String>()
        val schedulesToDeactivate = mutableSetOf<String>()
        val perModeLimits = mutableMapOf<String, Long?>()
        val perModeDailyLimits = mutableMapOf<String, Int?>()
        val perModeDailyRemaining = mutableMapOf<String, Int?>()

        var aggregateLimit: Long? = null
        var limitInitialized = false

        state.activeModes.forEach { modeId ->
            val mode = state.modes.find { it.id == modeId } ?: return@forEach
            val tagIds = mode.nfcTagIds

            if (tagIds.isNotEmpty()) {
                val tagMatches = tagIds.contains(tagId) || tagIds.contains("ANY")
                if (!tagMatches) return@forEach
                if (!mode.canTagUnlock(tagId)) return@forEach

                val dailyLimit = mode.getDailyLimitForTag(tagId)
                if (dailyLimit != null && dailyLimit > 0 && currentDayKey.isNotEmpty()) {
                    val used = getDailyUnlocksUsed(state, mode, tagId, currentDayKey)
                    val remaining = (dailyLimit - used).coerceAtLeast(0)
                    if (remaining <= 0) {
                        exhaustedModes.add(modeId)
                        return@forEach
                    }
                    perModeDailyLimits[modeId] = dailyLimit
                    perModeDailyRemaining[modeId] = remaining
                } else {
                    perModeDailyLimits[modeId] = null
                    perModeDailyRemaining[modeId] = null
                }

                modesToDeactivate.add(modeId)
                val modeLimit = mode.getLimitForTag(tagId)
                perModeLimits[modeId] = modeLimit
                if (!limitInitialized) {
                    aggregateLimit = modeLimit
                    limitInitialized = true
                } else if (modeLimit != null) {
                    aggregateLimit = if (aggregateLimit == null) modeLimit else minOf(aggregateLimit!!, modeLimit)
                }
            } else {
                // No tags linked: any tag unlocks (legacy behavior), no limit
                modesToDeactivate.add(modeId)
                perModeLimits[modeId] = null
                perModeDailyLimits[modeId] = null
                perModeDailyRemaining[modeId] = null
            }

            // Mark active schedules linked to this mode that have already started today
            state.schedules.forEach inner@{ schedule ->
                if (!schedule.linkedModeIds.contains(modeId)) return@inner
                if (!state.activeSchedules.contains(schedule.id)) return@inner
                if (ScheduleClock.isRunning(schedule, currentDayOfWeek, currentMinuteOfDay)) {
                    schedulesToDeactivate.add(schedule.id)
                }
            }
        }

        if (modesToDeactivate.isEmpty()) {
            return if (exhaustedModes.isNotEmpty()) {
                UnlockScanResult.DailyLimitReached(exhaustedModes)
            } else {
                UnlockScanResult.NoMatch
            }
        }

        return UnlockScanResult.Ready(
            PendingUnlock(
                modeIds = modesToDeactivate,
                schedulesToDeactivate = schedulesToDeactivate,
                tagId = tagId,
                maxLimitMinutes = aggregateLimit,
                modeLimits = perModeLimits,
                modeDailyLimits = perModeDailyLimits,
                modeDailyRemaining = perModeDailyRemaining,
                exhaustedModeIds = exhaustedModes
            )
        )
    }

    /**
     * Decide which active modes a scanned tag can unlock and which active
     * schedules should be marked deactivated.
     *
     * Returns null if no active mode matches (or all matching modes hit their
     * daily unlock limit) — caller should leave any existing pending unlock
     * untouched (matches legacy behavior).
     */
    fun computePendingUnlock(
        state: AppState,
        tagId: String,
        currentDayOfWeek: Int,
        currentMinuteOfDay: Int,
        currentDayKey: String = ""
    ): PendingUnlock? = when (
        val res = evaluateUnlockScan(state, tagId, currentDayOfWeek, currentMinuteOfDay, currentDayKey)
    ) {
        is UnlockScanResult.Ready -> res.pending
        else -> null
    }

    /**
     * New state plus the modes actually unlocked. Caller schedules
     * reactivation alarms / cancels deactivation alarms based on
     * [unlockedModeIds].
     */
    data class UnlockResult(
        val newState: AppState,
        val unlockedModeIds: Set<String>
    )

    /**
     * Apply user-confirmed unlock to state.
     *
     * - [selectedModeIds] = null means unlock all modes in pending.
     * - [reactivateAtMillis] = null means permanent unlock.
     * - Modes with a running timed deactivation get their remaining time
     *   stashed in `pausedModeRemainingMs` to be restored on reactivation.
     * - A schedule is deactivated only if ALL its linked modes will be
     *   inactive after this unlock.
     */
    fun applyUnlock(
        state: AppState,
        pending: PendingUnlock,
        selectedModeIds: Set<String>?,
        reactivateAtMillis: Long?,
        now: Long,
        currentDayOfWeek: Int,
        currentMinuteOfDay: Int,
        currentDayKey: String = ""
    ): UnlockResult {
        val modeIdsToUnlock = selectedModeIds ?: pending.modeIds

        val schedulesToDeactivate = mutableSetOf<String>()
        modeIdsToUnlock.forEach { modeId ->
            state.schedules.forEach inner@{ schedule ->
                if (!schedule.linkedModeIds.contains(modeId)) return@inner
                if (!state.activeSchedules.contains(schedule.id)) return@inner
                if (!ScheduleClock.isRunning(schedule, currentDayOfWeek, currentMinuteOfDay)) return@inner
                val allLinkedWillBeInactive = schedule.linkedModeIds.all { linkedId ->
                    modeIdsToUnlock.contains(linkedId) || !state.activeModes.contains(linkedId)
                }
                if (allLinkedWillBeInactive) {
                    schedulesToDeactivate.add(schedule.id)
                }
            }
        }

        val newReactivations = if (reactivateAtMillis != null) {
            state.timedModeReactivations + modeIdsToUnlock.associateWith { reactivateAtMillis }
        } else {
            state.timedModeReactivations
        }

        val newPausedRemaining = state.pausedModeRemainingMs.toMutableMap()
        modeIdsToUnlock.forEach { modeId ->
            val deadline = state.timedModeDeactivations[modeId] ?: return@forEach
            val remaining = (deadline - now).coerceAtLeast(0)
            if (remaining > 0) newPausedRemaining[modeId] = remaining
        }

        val newDailyUsage = state.tagDailyUnlockUsage.toMutableMap()
        val scannedTagId = pending.tagId
        if (scannedTagId != null && currentDayKey.isNotEmpty()) {
            // Prune stale day entries while recording today's unlock(s)
            newDailyUsage.entries.removeAll { it.value.dayKey != currentDayKey }
            modeIdsToUnlock.forEach { modeId ->
                val mode = state.modes.find { it.id == modeId } ?: return@forEach
                val dailyLimit = mode.getDailyLimitForTag(scannedTagId)
                if (dailyLimit != null && dailyLimit > 0) {
                    val key = dailyUsageKey(modeId, mode.resolveDailyLimitKey(scannedTagId))
                    val prev = newDailyUsage[key]
                    val nextCount = if (prev != null && prev.dayKey == currentDayKey) prev.count + 1 else 1
                    newDailyUsage[key] = DailyUnlockUsage(dayKey = currentDayKey, count = nextCount)
                }
            }
        }

        val newState = state.copy(
            activeModes = state.activeModes - modeIdsToUnlock,
            activeSchedules = state.activeSchedules - schedulesToDeactivate,
            deactivatedSchedules = state.deactivatedSchedules + schedulesToDeactivate,
            manuallyActivatedModes = state.manuallyActivatedModes - modeIdsToUnlock,
            timedModeDeactivations = state.timedModeDeactivations - modeIdsToUnlock,
            timedModeReactivations = newReactivations,
            pausedModeRemainingMs = newPausedRemaining,
            tagDailyUnlockUsage = newDailyUsage
        )

        return UnlockResult(newState, modeIdsToUnlock)
    }

    data class TapToLockResult(
        val newState: AppState,
        val lockedModeIds: Set<String>,
        val conflictedModeNames: List<String> = emptyList()
    )

    /**
     * Activate any inactive mode explicitly linked to [tagId] whose tag role
     * permits locking (`LOCK_ONLY` or `LOCK_AND_UNLOCK`), including modes
     * currently paused on a temporary timed unlock. Wildcard "ANY" and empty
     * tag lists do not trigger tap-to-lock so unrelated tags don't lock modes
     * unexpectedly.
     */
    fun applyTapToLock(
        state: AppState,
        tagId: String,
        now: Long
    ): TapToLockResult {
        val candidateModes = state.modes.filter { mode ->
            !state.activeModes.contains(mode.id) &&
                mode.nfcTagIds.contains(tagId) &&
                mode.canTagLock(tagId)
        }
        if (candidateModes.isEmpty()) {
            return TapToLockResult(state, emptySet())
        }

        var workingState = state
        val locked = mutableSetOf<String>()
        val conflicts = mutableListOf<String>()

        for (mode in candidateModes) {
            val currentlyActive = workingState.modes.filter { workingState.activeModes.contains(it.id) }
            if (currentlyActive.isNotEmpty() && currentlyActive.any { it.blockMode != mode.blockMode }) {
                conflicts.add(mode.name)
                continue
            }

            if (workingState.timedModeReactivations.containsKey(mode.id)) {
                // Mode was on a timed break — reuse reactivation so paused timers & schedules restore cleanly
                when (val res = applyReactivation(workingState, mode.id, now)) {
                    is ReactivationResult.Reactivated -> {
                        workingState = res.newState
                        locked.add(mode.id)
                    }
                    is ReactivationResult.Conflict -> conflicts.add(res.modeName)
                    else -> {}
                }
            } else {
                val schedulesToRestore = workingState.schedules
                    .filter { schedule ->
                        schedule.linkedModeIds.contains(mode.id) &&
                            workingState.deactivatedSchedules.contains(schedule.id)
                    }
                    .map { it.id }
                    .toSet()

                workingState = workingState.copy(
                    activeModes = workingState.activeModes + mode.id,
                    manuallyActivatedModes = if (schedulesToRestore.isEmpty()) {
                        workingState.manuallyActivatedModes + mode.id
                    } else {
                        workingState.manuallyActivatedModes
                    },
                    activeSchedules = workingState.activeSchedules + schedulesToRestore,
                    deactivatedSchedules = workingState.deactivatedSchedules - schedulesToRestore
                )
                locked.add(mode.id)
            }
        }

        return TapToLockResult(workingState, locked, conflicts)
    }

    sealed class ReactivationResult {
        abstract val newState: AppState

        data class ModeNotFound(override val newState: AppState) : ReactivationResult()
        data class AlreadyActive(override val newState: AppState) : ReactivationResult()
        data class Conflict(override val newState: AppState, val modeName: String) : ReactivationResult()

        /**
         * Mode reactivated. If [restoredDeactivationAt] is non-null, the
         * caller should schedule a deactivation alarm at that epoch millis
         * (mode had a running user timer when it was paused).
         */
        data class Reactivated(
            override val newState: AppState,
            val restoredDeactivationAt: Long?
        ) : ReactivationResult()
    }

    /**
     * Reactivate a mode whose temporary unlock has expired. Restores any
     * paused timed deactivation and any schedules that were deactivated
     * when the mode was paused.
     */
    fun applyReactivation(
        state: AppState,
        modeId: String,
        now: Long
    ): ReactivationResult {
        val withoutReactivationEntry = state.copy(
            timedModeReactivations = state.timedModeReactivations - modeId
        )

        val mode = state.modes.find { it.id == modeId }
            ?: return ReactivationResult.ModeNotFound(withoutReactivationEntry)

        if (state.activeModes.contains(modeId)) {
            return ReactivationResult.AlreadyActive(withoutReactivationEntry)
        }

        val currentlyActive = state.modes.filter { state.activeModes.contains(it.id) }
        if (currentlyActive.isNotEmpty() && currentlyActive.any { it.blockMode != mode.blockMode }) {
            return ReactivationResult.Conflict(withoutReactivationEntry, mode.name)
        }

        val remainingMs = state.pausedModeRemainingMs[modeId]
        val restoredDeadline = if (remainingMs != null && remainingMs > 0) now + remainingMs else null
        val newTimedDeactivations = if (restoredDeadline != null) {
            state.timedModeDeactivations + (modeId to restoredDeadline)
        } else state.timedModeDeactivations

        val schedulesToRestore = state.schedules
            .filter { schedule ->
                schedule.linkedModeIds.contains(modeId) &&
                    state.deactivatedSchedules.contains(schedule.id)
            }
            .map { it.id }
            .toSet()

        val newState = state.copy(
            activeModes = state.activeModes + modeId,
            timedModeReactivations = state.timedModeReactivations - modeId,
            timedModeDeactivations = newTimedDeactivations,
            pausedModeRemainingMs = state.pausedModeRemainingMs - modeId,
            activeSchedules = state.activeSchedules + schedulesToRestore,
            deactivatedSchedules = state.deactivatedSchedules - schedulesToRestore
        )

        return ReactivationResult.Reactivated(newState, restoredDeadline)
    }
}
