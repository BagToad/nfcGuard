package com.andebugulin.nfcguard

import kotlinx.serialization.Serializable

/**
 * Domain data types. All `@Serializable` so the whole [AppState] graph
 * can be persisted by `AppStateRepository` and exported by `ConfigManager`
 * without per-class serializers.
 *
 * Pure Kotlin — no Android imports. These types are the prerequisite
 * for moving the state machine into a `:domain` Gradle module.
 */

@Serializable
data class DayTime(
    val day: Int,
    val startHour: Int,
    val startMinute: Int,
    val endHour: Int,
    val endMinute: Int
)

@Serializable
data class TimeSlot(
    val dayTimes: List<DayTime>
) {
    val days: List<Int> get() = dayTimes.map { it.day }
    val startHour: Int get() = dayTimes.firstOrNull()?.startHour ?: 9
    val startMinute: Int get() = dayTimes.firstOrNull()?.startMinute ?: 0
    val endHour: Int get() = dayTimes.firstOrNull()?.endHour ?: 23
    val endMinute: Int get() = dayTimes.firstOrNull()?.endMinute ?: 59
    fun getTimeForDay(day: Int): DayTime? = dayTimes.find { it.day == day }
}

@Serializable
enum class TagActionMode {
    UNLOCK_ONLY,
    LOCK_AND_UNLOCK,
    LOCK_ONLY
}

@Serializable
data class Mode(
    val id: String,
    val name: String,
    val blockedApps: List<String>,
    val blockMode: BlockMode = BlockMode.BLOCK_SELECTED,
    @Deprecated("Use nfcTagIds instead. Kept for migration from older versions.")
    val nfcTagId: String? = null,
    val nfcTagIds: List<String> = emptyList(),
    /** tagId -> max unlock duration in minutes (null = permanent). Key "ANY" matches any tag. */
    val tagUnlockLimits: Map<String, Long?> = emptyMap(),
    /** tagId -> max unlocks per calendar day (null = unlimited). Key "ANY" matches any tag. */
    val tagDailyUnlockLimits: Map<String, Int?> = emptyMap(),
    /** tagId -> whether this tag can unlock, lock, or both. Defaults to UNLOCK_ONLY. */
    val tagActionModes: Map<String, TagActionMode> = emptyMap()
) {
    /** Resolved tag list: migrates the legacy single-tag field automatically. */
    val effectiveNfcTagIds: List<String>
        get() = if (nfcTagIds.isNotEmpty()) nfcTagIds
        else if (@Suppress("DEPRECATION") nfcTagId != null) listOf(@Suppress("DEPRECATION") nfcTagId!!)
        else emptyList()

    /** Returns the limit for a specific tag, prioritizing exact match over the "ANY" wildcard. */
    fun getLimitForTag(tagId: String): Long? {
        if (tagUnlockLimits.containsKey(tagId)) return tagUnlockLimits[tagId]
        if (tagUnlockLimits.containsKey("ANY")) return tagUnlockLimits["ANY"]
        return null
    }

    /** Returns the daily unlock limit for a specific tag, prioritizing exact match over "ANY". */
    fun getDailyLimitForTag(tagId: String): Int? {
        if (tagDailyUnlockLimits.containsKey(tagId)) return tagDailyUnlockLimits[tagId]
        if (tagDailyUnlockLimits.containsKey("ANY")) return tagDailyUnlockLimits["ANY"]
        return null
    }

    /** Key under which daily unlock usage is tracked for this tag ("tagId" or "ANY"). */
    fun resolveDailyLimitKey(tagId: String): String =
        if (tagDailyUnlockLimits.containsKey(tagId)) tagId
        else if (tagDailyUnlockLimits.containsKey("ANY")) "ANY"
        else tagId

    /** Returns the action role for a specific tag, defaulting to UNLOCK_ONLY. */
    fun getActionModeForTag(tagId: String): TagActionMode {
        if (tagActionModes.containsKey(tagId)) return tagActionModes[tagId]!!
        if (tagActionModes.containsKey("ANY")) return tagActionModes["ANY"]!!
        return TagActionMode.UNLOCK_ONLY
    }

    fun canTagUnlock(tagId: String): Boolean = getActionModeForTag(tagId) != TagActionMode.LOCK_ONLY

    fun canTagLock(tagId: String): Boolean {
        val action = getActionModeForTag(tagId)
        return action == TagActionMode.LOCK_ONLY || action == TagActionMode.LOCK_AND_UNLOCK
    }
}

@Serializable
data class Schedule(
    val id: String,
    val name: String,
    val timeSlot: TimeSlot,
    val linkedModeIds: List<String>,
    val hasEndTime: Boolean = false
)

/**
 * A registered physical tag.
 *
 * Which modes a tag unlocks lives on [Mode.nfcTagIds], never here. This class
 * once carried its own `linkedModeIds`, written but never read; with the tag
 * screen now able to author links too, keeping it would have made a second
 * source of truth for the same relationship. Older exports may still contain
 * the key — `ignoreUnknownKeys` drops it on import.
 */
@Serializable
data class NfcTag(
    val id: String,
    val name: String
)

@Serializable
enum class BlockMode {
    BLOCK_SELECTED,
    ALLOW_SELECTED
}

@Serializable
data class DailyUnlockUsage(
    /** Local calendar date key, e.g. "2026-12-13". */
    val dayKey: String,
    val count: Int = 0
)

@Serializable
data class AppState(
    val modes: List<Mode> = emptyList(),
    val schedules: List<Schedule> = emptyList(),
    val nfcTags: List<NfcTag> = emptyList(),
    val activeModes: Set<String> = emptySet(),
    /** Schedules that activated their modes. */
    val activeSchedules: Set<String> = emptySet(),
    /** Schedules manually deactivated by the user (won't auto-reactivate this cycle). */
    val deactivatedSchedules: Set<String> = emptySet(),
    /** Modes activated by user tap (not by schedule). */
    val manuallyActivatedModes: Set<String> = emptySet(),
    /** modeId -> epoch millis when it should auto-deactivate. */
    val timedModeDeactivations: Map<String, Long> = emptyMap(),
    /** modeId -> epoch millis when it should auto-reactivate after NFC unlock. */
    val timedModeReactivations: Map<String, Long> = emptyMap(),
    /** modeId -> remaining deactivation ms saved when mode was paused by NFC unlock. */
    val pausedModeRemainingMs: Map<String, Long> = emptyMap(),
    /**
     * scheduleId -> epoch millis its start last ran. Lets
     * [ScheduleTransitions.missedScheduleStarts] tell a start that never ran
     * from one the user has since unlocked.
     */
    val scheduleLastStartedAt: Map<String, Long> = emptyMap(),
    /** "modeId:tagKey" -> unlock count for a given local calendar day. */
    val tagDailyUnlockUsage: Map<String, DailyUnlockUsage> = emptyMap()
)

/** Pending NFC unlock awaiting user duration choice. Not persisted; UI-only. */
data class PendingUnlock(
    val modeIds: Set<String>,
    val schedulesToDeactivate: Set<String>,
    /** Tag that was scanned, used to apply its specific limit. */
    val tagId: String? = null,
    /** Most restrictive limit among all modes being unlocked. */
    val maxLimitMinutes: Long? = null,
    /** Per-mode limit: modeId -> limit (null = permanent). */
    val modeLimits: Map<String, Long?> = emptyMap(),
    /** Per-mode daily limit: modeId -> max unlocks/day (null = unlimited). */
    val modeDailyLimits: Map<String, Int?> = emptyMap(),
    /** Per-mode remaining unlocks today (before this unlock): modeId -> remaining (null = unlimited). */
    val modeDailyRemaining: Map<String, Int?> = emptyMap(),
    /** Active modes matching this tag that were skipped because their daily unlock limit was reached. */
    val exhaustedModeIds: Set<String> = emptySet()
)

/** Result of attempting to activate a mode from the UI. */
enum class ActivationResult {
    SUCCESS,
    BLOCK_MODE_CONFLICT,
    MODE_NOT_FOUND
}
