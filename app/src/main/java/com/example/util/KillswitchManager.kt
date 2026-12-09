package com.example.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import androidx.compose.runtime.Immutable
import com.example.FocusApplication
import com.example.receiver.KillswitchReceiver
import com.example.service.FocusAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil

@Immutable
data class KillswitchSchedule(
    val id: Long,
    val name: String,
    val startHour: Int,
    val startMinute: Int,
    val endHour: Int,
    val endMinute: Int,
    val daysOfWeek: Set<Int> = setOf(2, 3, 4, 5, 6), // Calendar.MONDAY..SUNDAY (2,3,4,5,6,7,1)
    val isEnabled: Boolean = true,
    val createdAt: Long = 0L
)

data class ActiveScheduleWindow(
    val schedule: KillswitchSchedule,
    val startTrueTimeMs: Long,
    val endTrueTimeMs: Long,
    val startDateKey: String
)

data class NextScheduleOccurrence(
    val schedule: KillswitchSchedule,
    val startTrueTimeMs: Long,
    val endTrueTimeMs: Long
)

@Immutable
data class KillswitchBreakStatus(
    val isActive: Boolean = false,
    val isBreakActive: Boolean = false,
    val isScheduled: Boolean = false,
    val activeScheduleName: String? = null,
    val sessionStartTrueTimeMs: Long = 0L,
    val sessionEndTrueTimeMs: Long = 0L,
    val breakEndTrueTimeMs: Long = 0L,
    val totalDurationMinutes: Int = 0,
    val totalWindows: Int = 1,
    val currentWindowIndex: Int = 0,
    val lastUsedWindowIndex: Int = -1,
    val nextWindowStartTrueTimeMs: Long = 0L,
    val canStartBreakNow: Boolean = false,
    val hasNextWindowBeforeEnd: Boolean = false
)

/**
 * Central Killswitch Manager.
 *
 * Enforces a strict full-phone lockdown for deep focus via either manual sessions or
 * tamper-proof recurring/overnight schedules evaluated against TimeIntegrityManager True Time.
 * Supports uncapped Fixed 90-Minute Window emergency breaks (1 non-stacking 10m break per
 * sequential 90-minute window, verified via commitment pledge).
 */
object KillswitchManager {

    private const val TAG = "KillswitchManager"
    const val PREFS_NAME = "focus_killswitch_prefs"

    // Manual Killswitch keys
    const val KEY_MANUAL_START_TIME = "killswitch_manual_start_time"
    const val KEY_END_TIME = "killswitch_end_time"
    const val KEY_END_ELAPSED = "killswitch_end_elapsed"

    // Schedules JSON key (auto-synced to GZIP Cloud Backup via BackupManager listener)
    const val KEY_SCHEDULES_JSON = "killswitch_schedules_json"

    // Effective session & 90-min window break state keys
    const val KEY_ACTIVE_SESSION_ID = "killswitch_active_session_id"
    const val KEY_ACTIVE_START_TIME = "killswitch_active_start_time"
    const val KEY_ACTIVE_END_TIME = "killswitch_active_end_time"
    const val KEY_ACTIVE_IS_SCHEDULED = "killswitch_active_is_scheduled"
    const val KEY_ACTIVE_SCHEDULE_NAME = "killswitch_active_schedule_name"
    const val KEY_LAST_USED_WINDOW_INDEX = "killswitch_last_used_window_index"

    // Break keys
    const val KEY_BREAK_USED = "killswitch_break_used"
    const val KEY_BREAK_END_TIME = "killswitch_break_end_time"
    const val KEY_BREAK_END_ELAPSED = "killswitch_break_end_elapsed"

    const val WINDOW_DURATION_MS = 90L * 60L * 1000L // 90 minutes per fixed window
    const val BREAK_DURATION_MS = 10L * 60L * 1000L  // 10 minutes per break

    const val REQ_CODE_SESSION = 9040
    const val REQ_CODE_BREAK = 9041
    const val REQ_CODE_SCHEDULE_START = 9042

    private val stateLock = Any()

    @Volatile private var schedulesList: List<KillswitchSchedule> = emptyList()
    @Volatile private var manualStartTime: Long = 0L
    @Volatile private var killswitchEndTime: Long = 0L
    @Volatile private var killswitchEndElapsed: Long = 0L

    @Volatile private var activeSessionId: String = ""
    @Volatile private var activeStartTime: Long = 0L
    @Volatile private var activeEndTime: Long = 0L
    @Volatile private var activeIsScheduled: Boolean = false
    @Volatile private var activeScheduleName: String? = null
    @Volatile private var lastUsedWindowIndex: Int = -1

    @Volatile private var killswitchBreakUsed: Boolean = false
    @Volatile private var killswitchBreakEndTime: Long = 0L
    @Volatile private var killswitchBreakEndElapsed: Long = 0L
    @Volatile private var initialized = false
    @Volatile private var lastScheduledStartAlarmTimeMs: Long = 0L

    private val mainHandler: Handler? by lazy {
        runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    }
    private val sessionExpiredRunnable = Runnable {
        Log.i(TAG, "Killswitch session transition / expiration check on Main thread.")
        refreshEvaluation(try { FocusApplication.instance } catch (_: Exception) { null })
    }
    private val breakExpiredRunnable = Runnable {
        Log.i(TAG, "Killswitch 10-minute emergency break expired on Main thread.")
        onBreakExpired()
    }
    private val scheduleStartRunnable = Runnable {
        Log.i(TAG, "Killswitch scheduled start boundary reached on Main thread.")
        val ctx = try { FocusApplication.instance } catch (_: Exception) { null }
        refreshEvaluation(ctx)
        if (ctx != null && isKillswitchActive(ctx) && !isEmergencyBreakActive(ctx)) {
            FocusAccessibilityService.instance?.handleKillswitchBreakExpired()
        }
    }

    private val _isKillswitchActiveFlow = MutableStateFlow(false)
    val isKillswitchActiveFlow: StateFlow<Boolean> = _isKillswitchActiveFlow.asStateFlow()

    private val _isEmergencyBreakActiveFlow = MutableStateFlow(false)
    val isEmergencyBreakActiveFlow: StateFlow<Boolean> = _isEmergencyBreakActiveFlow.asStateFlow()

    private val _killswitchEndTimeFlow = MutableStateFlow(0L)
    val killswitchEndTimeFlow: StateFlow<Long> = _killswitchEndTimeFlow.asStateFlow()

    private val _breakEndTimeFlow = MutableStateFlow(0L)
    val breakEndTimeFlow: StateFlow<Long> = _breakEndTimeFlow.asStateFlow()

    private val _breakUsedFlow = MutableStateFlow(false)
    val breakUsedFlow: StateFlow<Boolean> = _breakUsedFlow.asStateFlow()

    private val _schedulesFlow = MutableStateFlow<List<KillswitchSchedule>>(emptyList())
    val schedulesFlow: StateFlow<List<KillswitchSchedule>> = _schedulesFlow.asStateFlow()

    private val _breakStatusFlow = MutableStateFlow(KillswitchBreakStatus())
    val breakStatusFlow: StateFlow<KillswitchBreakStatus> = _breakStatusFlow.asStateFlow()

    private var cachedLauncherPackage: String? = null

    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        synchronized(stateLock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            schedulesList = parseSchedules(prefs.getString(KEY_SCHEDULES_JSON, null))
            _schedulesFlow.value = schedulesList

            manualStartTime = prefs.getLong(KEY_MANUAL_START_TIME, 0L)
            killswitchEndTime = prefs.getLong(KEY_END_TIME, 0L)
            killswitchEndElapsed = prefs.getLong(KEY_END_ELAPSED, 0L)

            activeSessionId = prefs.getString(KEY_ACTIVE_SESSION_ID, "") ?: ""
            activeStartTime = prefs.getLong(KEY_ACTIVE_START_TIME, 0L)
            activeEndTime = prefs.getLong(KEY_ACTIVE_END_TIME, 0L)
            activeIsScheduled = prefs.getBoolean(KEY_ACTIVE_IS_SCHEDULED, false)
            activeScheduleName = prefs.getString(KEY_ACTIVE_SCHEDULE_NAME, null)
            lastUsedWindowIndex = prefs.getInt(KEY_LAST_USED_WINDOW_INDEX, -1)

            killswitchBreakUsed = prefs.getBoolean(KEY_BREAK_USED, false)
            killswitchBreakEndTime = prefs.getLong(KEY_BREAK_END_TIME, 0L)
            killswitchBreakEndElapsed = prefs.getLong(KEY_BREAK_END_ELAPSED, 0L)

            // Backfill legacy manual sessions that only wrote KEY_END_TIME
            if (killswitchEndTime > 0L && activeEndTime <= 0L) {
                activeEndTime = killswitchEndTime
                if (activeStartTime <= 0L) {
                    activeStartTime = if (manualStartTime > 0L) manualStartTime else TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
                    manualStartTime = activeStartTime
                }
                if (activeSessionId.isBlank()) {
                    activeSessionId = "manual_$activeStartTime"
                }
                if (killswitchBreakUsed && lastUsedWindowIndex < 0) {
                    lastUsedWindowIndex = 0
                }
            }

            initialized = true
            lastScheduledStartAlarmTimeMs = 0L

            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
            val tz = TimeIntegrityManager.getTrueTimeZone(appCtx)
            evaluateLocked(appCtx, prefs, now, tz, recomputeBoundsOnRuleEdit = false)
        }
    }

    /**
     * Fast check for AccessibilityService, ForegroundService, and UI.
     * Evaluates both active manual sessions and active scheduled Killswitch windows against
     * tamper-proof Hardware True Time. Never performs disk writes on steady-state ticks.
     */
    fun isKillswitchActive(context: Context? = null): Boolean {
        val ctx = context?.applicationContext ?: try { FocusApplication.instance } catch (_: Exception) { null }
        if (!initialized && ctx != null) {
            init(ctx)
        }
        synchronized(stateLock) {
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(ctx)
            val tz = TimeIntegrityManager.getTrueTimeZone(ctx)
            val prefs = ctx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return evaluateLocked(ctx, prefs, now, tz, recomputeBoundsOnRuleEdit = false)
        }
    }

    fun refreshEvaluation(context: Context? = null) {
        isKillswitchActive(context)
    }

    /**
     * Fast check for emergency break during an active Killswitch lockdown.
     */
    fun isEmergencyBreakActive(context: Context? = null): Boolean {
        if (!isKillswitchActive(context)) return false
        val ctx = context?.applicationContext ?: try { FocusApplication.instance } catch (_: Exception) { null }
        synchronized(stateLock) {
            val breakEnd = killswitchBreakEndTime
            if (breakEnd <= 0L) return false
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(ctx)
            val active = now < breakEnd
            if (!active) {
                clearExpiredBreakLocked(ctx, ctx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), notifyAccessibility = true)
                return false
            }
            return true
        }
    }

    fun isBreakUsed(): Boolean {
        synchronized(stateLock) {
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(null)
            val status = computeBreakStatusLocked(now)
            return status.isActive && !status.canStartBreakNow
        }
    }

    fun getKillswitchEndTime(): Long = activeEndTime

    fun getBreakEndTime(): Long = killswitchBreakEndTime

    fun getSchedules(): List<KillswitchSchedule> = schedulesList

    fun getBreakStatus(context: Context? = null, nowTrueMsOverride: Long? = null): KillswitchBreakStatus {
        val ctx = context?.applicationContext ?: try { FocusApplication.instance } catch (_: Exception) { null }
        if (!initialized && ctx != null) {
            init(ctx)
        }
        synchronized(stateLock) {
            val now = nowTrueMsOverride ?: TimeIntegrityManager.getTrustedCurrentTimeMillis(ctx)
            return computeBreakStatusLocked(now)
        }
    }

    /**
     * Starts or extends a manual full-phone lockdown session for [durationMinutes].
     * Overlap protection: If an active manual or scheduled Killswitch ends later, enforces
     * whichever ends later without shortening or resetting used break windows.
     */
    fun startKillswitch(context: Context, durationMinutes: Int) {
        val appCtx = context.applicationContext ?: context
        if (!initialized) {
            init(appCtx)
        }
        synchronized(stateLock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
            val nowElapsed = SystemClock.elapsedRealtime()
            val tz = TimeIntegrityManager.getTrueTimeZone(appCtx)
            val durationMs = durationMinutes.coerceIn(1, 1440) * 60_000L
            val candidateManualEnd = now + durationMs

            if (killswitchEndTime <= now) {
                manualStartTime = now
            } else if (manualStartTime <= 0L) {
                manualStartTime = now
            }
            if (candidateManualEnd > killswitchEndTime) {
                killswitchEndTime = candidateManualEnd
                killswitchEndElapsed = nowElapsed + durationMs
            }

            // Persist manual window immediately so evaluateLocked merges overlap cleanly
            prefs.edit()
                .putLong(KEY_MANUAL_START_TIME, manualStartTime)
                .putLong(KEY_END_TIME, killswitchEndTime)
                .putLong(KEY_END_ELAPSED, killswitchEndElapsed)
                .apply()

            evaluateLocked(appCtx, prefs, now, tz, recomputeBoundsOnRuleEdit = false)
        }

        try {
            val app = appCtx as? FocusApplication
            app?.backupManager?.backupToCloudAsync(appCtx)
        } catch (_: Exception) {}
    }

    /**
     * Saves (adds or updates) a recurring/overnight Killswitch schedule.
     * Persists immediately to SharedPreferences (triggering debounced cloud backup).
     */
    fun saveSchedule(context: Context, schedule: KillswitchSchedule) {
        val appCtx = context.applicationContext ?: context
        if (!initialized) {
            init(appCtx)
        }
        synchronized(stateLock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
            val tz = TimeIntegrityManager.getTrueTimeZone(appCtx)

            val updatedList = if (schedule.id == 0L) {
                val nextId = generateUniqueScheduleId(schedulesList, now)
                schedulesList + schedule.copy(
                    id = nextId,
                    createdAt = if (schedule.createdAt > 0L) schedule.createdAt else now
                )
            } else {
                val existingIndex = schedulesList.indexOfFirst { it.id == schedule.id }
                if (existingIndex >= 0) {
                    schedulesList.toMutableList().apply { set(existingIndex, schedule) }
                } else {
                    schedulesList + schedule
                }
            }

            schedulesList = updatedList
            _schedulesFlow.value = updatedList
            prefs.edit()
                .putString(KEY_SCHEDULES_JSON, serializeSchedules(updatedList))
                .apply()

            lastScheduledStartAlarmTimeMs = 0L
            evaluateLocked(appCtx, prefs, now, tz, recomputeBoundsOnRuleEdit = true)
        }

        try {
            val app = appCtx as? FocusApplication
            app?.backupManager?.backupToCloudAsync(appCtx)
        } catch (_: Exception) {}
    }

    fun toggleSchedule(context: Context, scheduleId: Long, enabled: Boolean) {
        val current = schedulesList.firstOrNull { it.id == scheduleId } ?: return
        if (current.isEnabled == enabled) return
        saveSchedule(context, current.copy(isEnabled = enabled))
    }

    fun deleteSchedule(context: Context, scheduleId: Long) {
        val appCtx = context.applicationContext ?: context
        if (!initialized) {
            init(appCtx)
        }
        synchronized(stateLock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
            val tz = TimeIntegrityManager.getTrueTimeZone(appCtx)

            val updatedList = schedulesList.filterNot { it.id == scheduleId }
            if (updatedList.size == schedulesList.size) return

            schedulesList = updatedList
            _schedulesFlow.value = updatedList
            prefs.edit()
                .putString(KEY_SCHEDULES_JSON, serializeSchedules(updatedList))
                .apply()

            lastScheduledStartAlarmTimeMs = 0L
            evaluateLocked(appCtx, prefs, now, tz, recomputeBoundsOnRuleEdit = true)
        }

        try {
            val app = appCtx as? FocusApplication
            app?.backupManager?.backupToCloudAsync(appCtx)
        } catch (_: Exception) {}
    }

    /**
     * Unlocks a 10-minute emergency break inside the current fixed 90-minute window.
     * Strict 1-break-per-90m-window rule:
     * Eligible ONLY when Killswitch is active, no break is currently active, AND
     * [lastUsedWindowIndex] < [currentWindowIndex]. Never stacks unused breaks.
     */
    fun startEmergencyBreak(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (!initialized) {
            init(appCtx)
        }
        var started = false
        synchronized(stateLock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(appCtx)
            val tz = TimeIntegrityManager.getTrueTimeZone(appCtx)
            val nowElapsed = SystemClock.elapsedRealtime()

            val active = evaluateLocked(appCtx, prefs, now, tz, recomputeBoundsOnRuleEdit = false)
            if (!active) return false

            val status = computeBreakStatusLocked(now)
            if (!status.canStartBreakNow) {
                return false
            }

            val breakEnd = minOf(now + BREAK_DURATION_MS, activeEndTime)
            if (breakEnd <= now) return false
            val breakLenMs = (breakEnd - now).coerceAtLeast(1L)

            lastUsedWindowIndex = status.currentWindowIndex
            killswitchBreakUsed = true
            killswitchBreakEndTime = breakEnd
            killswitchBreakEndElapsed = nowElapsed + breakLenMs

            prefs.edit()
                .putInt(KEY_LAST_USED_WINDOW_INDEX, lastUsedWindowIndex)
                .putBoolean(KEY_BREAK_USED, true)
                .putLong(KEY_BREAK_END_TIME, killswitchBreakEndTime)
                .putLong(KEY_BREAK_END_ELAPSED, killswitchBreakEndElapsed)
                .apply()

            publishBreakAndSessionFlowsLocked(now)

            mainHandler?.removeCallbacks(breakExpiredRunnable)
            mainHandler?.postDelayed(breakExpiredRunnable, breakLenMs)

            scheduleAlarmFallback(
                appCtx,
                KillswitchReceiver.ACTION_BREAK_EXPIRED,
                killswitchBreakEndElapsed,
                REQ_CODE_BREAK
            )
            started = true
        }

        if (started) {
            try {
                val app = appCtx as? FocusApplication
                app?.backupManager?.backupToCloudAsync(appCtx)
            } catch (_: Exception) {}
        }
        return started
    }

    /**
     * Ends the emergency break early and immediately re-locks the phone.
     */
    fun endEmergencyBreakEarly(context: Context) {
        onBreakExpired(context)
    }

    fun onBreakExpired(context: Context? = null) {
        val ctx = context?.applicationContext ?: try { FocusApplication.instance } catch (_: Exception) { null }
        synchronized(stateLock) {
            val prefs = ctx?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            clearExpiredBreakLocked(ctx, prefs, notifyAccessibility = true)
            val now = TimeIntegrityManager.getTrustedCurrentTimeMillis(ctx)
            publishBreakAndSessionFlowsLocked(now)
        }
    }

    fun onKillswitchExpired(context: Context? = null) {
        refreshEvaluation(context)
    }

    fun onScheduleStartAlarm(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (!initialized) {
            init(appCtx)
        } else {
            refreshEvaluation(appCtx)
        }
        if (isKillswitchActive(appCtx) && !isEmergencyBreakActive(appCtx)) {
            FocusAccessibilityService.instance?.handleKillswitchBreakExpired()
        }
    }

    /**
     * Evaluates effective manual + scheduled lockdown bounds against [nowTrueMs] & [timeZone].
     * Writes to SharedPreferences ONLY when persisted session bounds genuinely change.
     */
    private fun evaluateLocked(
        ctx: Context?,
        prefs: SharedPreferences?,
        nowTrueMs: Long,
        timeZone: TimeZone,
        recomputeBoundsOnRuleEdit: Boolean
    ): Boolean {
        val manualActive = killswitchEndTime > nowTrueMs
        val activeWindows = evaluateActiveScheduleWindows(schedulesList, nowTrueMs, timeZone)
        val anyActive = manualActive || activeWindows.isNotEmpty()

        if (!anyActive) {
            val hadSessionState = activeEndTime > 0L ||
                activeStartTime > 0L ||
                activeSessionId.isNotEmpty() ||
                killswitchBreakEndTime > 0L ||
                killswitchEndTime > 0L ||
                lastUsedWindowIndex != -1

            if (hadSessionState) {
                resetActiveSessionLocked(ctx, prefs)
            } else {
                publishBreakAndSessionFlowsLocked(nowTrueMs)
            }
            scheduleNextScheduleStartLocked(ctx, nowTrueMs, timeZone)
            return false
        }

        // Lockdown IS active from manual and/or schedule(s)
        val candidateEnds = mutableListOf<Long>()
        val candidateStarts = mutableListOf<Long>()
        if (manualActive) {
            candidateEnds.add(killswitchEndTime)
            candidateStarts.add(if (manualStartTime > 0L) manualStartTime else nowTrueMs)
        }
        for (win in activeWindows) {
            candidateEnds.add(win.endTrueTimeMs)
            candidateStarts.add(win.startTrueTimeMs)
        }

        val computedEnd = candidateEnds.max()
        val earliestCurrentStart = candidateStarts.min()
        val primaryWindow = activeWindows.maxByOrNull { it.endTrueTimeMs }

        val wasAlreadyContinuousSession =
            activeStartTime > 0L &&
                activeSessionId.isNotEmpty() &&
                activeEndTime > nowTrueMs

        val newStart: Long
        val newEnd: Long
        val newSessionId: String
        val newLastUsedWindowIndex: Int
        val newBreakEnd: Long
        val newBreakEndElapsed: Long

        if (wasAlreadyContinuousSession) {
            newStart = minOf(activeStartTime, earliestCurrentStart)
            // Never shorten an active session unless user explicitly edited/deleted/disabled a schedule
            newEnd = if (recomputeBoundsOnRuleEdit) computedEnd else maxOf(activeEndTime, computedEnd)
            newSessionId = activeSessionId
            newLastUsedWindowIndex = lastUsedWindowIndex
            newBreakEnd = if (killswitchBreakEndTime > nowTrueMs) minOf(killswitchBreakEndTime, newEnd) else 0L
            newBreakEndElapsed = if (newBreakEnd > nowTrueMs) killswitchBreakEndElapsed else 0L
        } else {
            val candidateSessionId = buildSessionId(manualStartTime.takeIf { manualActive }, activeWindows)
            val isResumingSamePersistedSession =
                activeSessionId.isNotBlank() &&
                    activeSessionId == candidateSessionId &&
                    activeEndTime > nowTrueMs

            newStart = if (isResumingSamePersistedSession && activeStartTime > 0L) {
                minOf(activeStartTime, earliestCurrentStart)
            } else {
                earliestCurrentStart
            }
            newEnd = computedEnd
            newSessionId = candidateSessionId
            newLastUsedWindowIndex = if (isResumingSamePersistedSession) lastUsedWindowIndex else -1
            newBreakEnd = if (isResumingSamePersistedSession && killswitchBreakEndTime > nowTrueMs) {
                minOf(killswitchBreakEndTime, newEnd)
            } else {
                0L
            }
            newBreakEndElapsed = if (newBreakEnd > nowTrueMs) killswitchBreakEndElapsed else 0L
        }

        val newIsScheduled = activeWindows.isNotEmpty() && (!manualActive || (primaryWindow != null && primaryWindow.endTrueTimeMs >= killswitchEndTime))
        val newScheduleName = primaryWindow?.schedule?.name

        val breakJustExpired = killswitchBreakEndTime > 0L && newBreakEnd == 0L
        val sessionChanged =
            newSessionId != activeSessionId ||
                newStart != activeStartTime ||
                newEnd != activeEndTime ||
                newIsScheduled != activeIsScheduled ||
                newScheduleName != activeScheduleName ||
                newLastUsedWindowIndex != lastUsedWindowIndex ||
                newBreakEnd != killswitchBreakEndTime ||
                (!manualActive && killswitchEndTime != 0L)

        activeSessionId = newSessionId
        activeStartTime = newStart
        activeEndTime = newEnd
        activeIsScheduled = newIsScheduled
        activeScheduleName = newScheduleName
        lastUsedWindowIndex = newLastUsedWindowIndex
        killswitchBreakEndTime = newBreakEnd
        killswitchBreakEndElapsed = newBreakEndElapsed
        if (!manualActive && killswitchEndTime != 0L) {
            manualStartTime = 0L
            killswitchEndTime = 0L
            killswitchEndElapsed = 0L
        }

        if (sessionChanged) {
            prefs?.edit()
                ?.putLong(KEY_MANUAL_START_TIME, manualStartTime)
                ?.putLong(KEY_END_TIME, killswitchEndTime)
                ?.putLong(KEY_END_ELAPSED, killswitchEndElapsed)
                ?.putString(KEY_ACTIVE_SESSION_ID, activeSessionId)
                ?.putLong(KEY_ACTIVE_START_TIME, activeStartTime)
                ?.putLong(KEY_ACTIVE_END_TIME, activeEndTime)
                ?.putBoolean(KEY_ACTIVE_IS_SCHEDULED, activeIsScheduled)
                ?.putString(KEY_ACTIVE_SCHEDULE_NAME, activeScheduleName)
                ?.putInt(KEY_LAST_USED_WINDOW_INDEX, lastUsedWindowIndex)
                ?.putBoolean(KEY_BREAK_USED, lastUsedWindowIndex >= 0)
                ?.putLong(KEY_BREAK_END_TIME, killswitchBreakEndTime)
                ?.putLong(KEY_BREAK_END_ELAPSED, killswitchBreakEndElapsed)
                ?.apply()

            scheduleActiveTimersLocked(ctx, nowTrueMs)
        }

        if (breakJustExpired) {
            mainHandler?.removeCallbacks(breakExpiredRunnable)
            if (ctx != null) {
                cancelAlarmFallback(ctx, KillswitchReceiver.ACTION_BREAK_EXPIRED, REQ_CODE_BREAK)
            }
            FocusAccessibilityService.instance?.handleKillswitchBreakExpired()
        }

        publishBreakAndSessionFlowsLocked(nowTrueMs)
        scheduleNextScheduleStartLocked(ctx, nowTrueMs, timeZone)
        return true
    }

    private fun clearExpiredBreakLocked(
        ctx: Context?,
        prefs: SharedPreferences?,
        notifyAccessibility: Boolean
    ) {
        val wasBreakSet = killswitchBreakEndTime != 0L || _isEmergencyBreakActiveFlow.value
        mainHandler?.removeCallbacks(breakExpiredRunnable)
        killswitchBreakEndTime = 0L
        killswitchBreakEndElapsed = 0L
        _isEmergencyBreakActiveFlow.value = false
        _breakEndTimeFlow.value = 0L

        if (wasBreakSet) {
            prefs?.edit()
                ?.putLong(KEY_BREAK_END_TIME, 0L)
                ?.putLong(KEY_BREAK_END_ELAPSED, 0L)
                ?.apply()
            if (ctx != null) {
                cancelAlarmFallback(ctx, KillswitchReceiver.ACTION_BREAK_EXPIRED, REQ_CODE_BREAK)
            }
            if (notifyAccessibility) {
                FocusAccessibilityService.instance?.handleKillswitchBreakExpired()
            }
        }
    }

    private fun resetActiveSessionLocked(ctx: Context?, prefs: SharedPreferences?) {
        mainHandler?.removeCallbacks(sessionExpiredRunnable)
        mainHandler?.removeCallbacks(breakExpiredRunnable)

        manualStartTime = 0L
        killswitchEndTime = 0L
        killswitchEndElapsed = 0L
        activeSessionId = ""
        activeStartTime = 0L
        activeEndTime = 0L
        activeIsScheduled = false
        activeScheduleName = null
        lastUsedWindowIndex = -1
        killswitchBreakUsed = false
        killswitchBreakEndTime = 0L
        killswitchBreakEndElapsed = 0L

        prefs?.edit()
            ?.putLong(KEY_MANUAL_START_TIME, 0L)
            ?.putLong(KEY_END_TIME, 0L)
            ?.putLong(KEY_END_ELAPSED, 0L)
            ?.putString(KEY_ACTIVE_SESSION_ID, "")
            ?.putLong(KEY_ACTIVE_START_TIME, 0L)
            ?.putLong(KEY_ACTIVE_END_TIME, 0L)
            ?.putBoolean(KEY_ACTIVE_IS_SCHEDULED, false)
            ?.remove(KEY_ACTIVE_SCHEDULE_NAME)
            ?.putInt(KEY_LAST_USED_WINDOW_INDEX, -1)
            ?.putBoolean(KEY_BREAK_USED, false)
            ?.putLong(KEY_BREAK_END_TIME, 0L)
            ?.putLong(KEY_BREAK_END_ELAPSED, 0L)
            ?.apply()

        if (ctx != null) {
            cancelAlarmFallback(ctx, KillswitchReceiver.ACTION_SESSION_EXPIRED, REQ_CODE_SESSION)
            cancelAlarmFallback(ctx, KillswitchReceiver.ACTION_BREAK_EXPIRED, REQ_CODE_BREAK)
        }

        _isKillswitchActiveFlow.value = false
        _isEmergencyBreakActiveFlow.value = false
        _killswitchEndTimeFlow.value = 0L
        _breakEndTimeFlow.value = 0L
        _breakUsedFlow.value = false
        _breakStatusFlow.value = KillswitchBreakStatus(isActive = false)
    }

    private fun publishBreakAndSessionFlowsLocked(nowTrueMs: Long) {
        val status = computeBreakStatusLocked(nowTrueMs)
        _isKillswitchActiveFlow.value = status.isActive
        _isEmergencyBreakActiveFlow.value = status.isBreakActive
        _killswitchEndTimeFlow.value = if (status.isActive) status.sessionEndTrueTimeMs else 0L
        _breakEndTimeFlow.value = if (status.isBreakActive) status.breakEndTrueTimeMs else 0L
        _breakUsedFlow.value = status.isActive && !status.canStartBreakNow
        _breakStatusFlow.value = status
    }

    private fun computeBreakStatusLocked(nowTrueMs: Long): KillswitchBreakStatus {
        return computeBreakStatus(
            isActive = activeEndTime > nowTrueMs && activeStartTime > 0L,
            isScheduled = activeIsScheduled,
            activeScheduleName = activeScheduleName,
            sessionStartTrueTimeMs = activeStartTime,
            sessionEndTrueTimeMs = activeEndTime,
            breakEndTrueTimeMs = killswitchBreakEndTime,
            lastUsedWindowIndex = lastUsedWindowIndex,
            nowTrueTimeMs = nowTrueMs
        )
    }

    private fun scheduleActiveTimersLocked(ctx: Context?, nowTrueMs: Long) {
        val remainingMs = (activeEndTime - nowTrueMs).coerceAtLeast(1L)
        mainHandler?.removeCallbacks(sessionExpiredRunnable)
        mainHandler?.postDelayed(sessionExpiredRunnable, remainingMs)

        if (ctx != null) {
            val triggerElapsed = SystemClock.elapsedRealtime() + remainingMs
            scheduleAlarmFallback(
                ctx,
                KillswitchReceiver.ACTION_SESSION_EXPIRED,
                triggerElapsed,
                REQ_CODE_SESSION
            )
        }

        if (killswitchBreakEndTime > nowTrueMs) {
            val remainingBreakMs = (killswitchBreakEndTime - nowTrueMs).coerceAtLeast(1L)
            mainHandler?.removeCallbacks(breakExpiredRunnable)
            mainHandler?.postDelayed(breakExpiredRunnable, remainingBreakMs)
            if (ctx != null) {
                val breakTriggerElapsed = SystemClock.elapsedRealtime() + remainingBreakMs
                scheduleAlarmFallback(
                    ctx,
                    KillswitchReceiver.ACTION_BREAK_EXPIRED,
                    breakTriggerElapsed,
                    REQ_CODE_BREAK
                )
            }
        }
    }

    private fun scheduleNextScheduleStartLocked(ctx: Context?, nowTrueMs: Long, timeZone: TimeZone) {
        val next = getNextScheduleOccurrence(schedulesList, nowTrueMs, timeZone)
        if (next == null) {
            if (lastScheduledStartAlarmTimeMs != 0L) {
                lastScheduledStartAlarmTimeMs = 0L
                mainHandler?.removeCallbacks(scheduleStartRunnable)
                if (ctx != null) {
                    cancelAlarmFallback(ctx, KillswitchReceiver.ACTION_SCHEDULE_START, REQ_CODE_SCHEDULE_START)
                }
            }
            return
        }
        if (lastScheduledStartAlarmTimeMs == next.startTrueTimeMs) {
            return
        }
        lastScheduledStartAlarmTimeMs = next.startTrueTimeMs
        val delayMs = (next.startTrueTimeMs - nowTrueMs).coerceAtLeast(1L)
        mainHandler?.removeCallbacks(scheduleStartRunnable)
        mainHandler?.postDelayed(scheduleStartRunnable, delayMs)

        if (ctx != null) {
            val triggerElapsed = SystemClock.elapsedRealtime() + delayMs
            scheduleAlarmFallback(
                ctx,
                KillswitchReceiver.ACTION_SCHEDULE_START,
                triggerElapsed,
                REQ_CODE_SCHEDULE_START
            )
        }
    }

    private fun buildSessionId(
        activeManualStart: Long?,
        activeWindows: List<ActiveScheduleWindow>
    ): String {
        val parts = mutableListOf<String>()
        if (activeManualStart != null && activeManualStart > 0L) {
            parts.add("manual_$activeManualStart")
        }
        activeWindows.sortedBy { it.schedule.id }.forEach { w ->
            parts.add("schedule_${w.schedule.id}_${w.startDateKey}")
        }
        return parts.joinToString("+").ifEmpty { "manual_active" }
    }

    private fun generateUniqueScheduleId(existing: List<KillswitchSchedule>, nowMs: Long): Long {
        val usedIds = existing.map { it.id }.toSet()
        var candidate = nowMs.coerceAtLeast(1L)
        while (usedIds.contains(candidate)) {
            candidate++
        }
        return candidate
    }

    // ------------------------------------------------------------------------
    // Pure, Deterministic, Unit-Testable Schedule & 90-Minute Break Algorithms
    // ------------------------------------------------------------------------

    fun computeBreakStatus(
        isActive: Boolean,
        isScheduled: Boolean,
        activeScheduleName: String?,
        sessionStartTrueTimeMs: Long,
        sessionEndTrueTimeMs: Long,
        breakEndTrueTimeMs: Long,
        lastUsedWindowIndex: Int,
        nowTrueTimeMs: Long
    ): KillswitchBreakStatus {
        if (!isActive || sessionEndTrueTimeMs <= nowTrueTimeMs || sessionStartTrueTimeMs <= 0L) {
            return KillswitchBreakStatus(isActive = false)
        }
        val effectiveStart = minOf(sessionStartTrueTimeMs, nowTrueTimeMs)
        val totalDurationMs = (sessionEndTrueTimeMs - effectiveStart).coerceAtLeast(1L)
        val totalDurationMinutes = ceil(totalDurationMs / 60_000.0).toInt().coerceAtLeast(1)
        val totalWindows = ceil(totalDurationMinutes / 90.0).toInt().coerceAtLeast(1)

        val elapsedMs = (nowTrueTimeMs - effectiveStart).coerceAtLeast(0L)
        val currentWindowIndex = (elapsedMs / WINDOW_DURATION_MS).toInt().coerceIn(0, totalWindows - 1)
        val nextWindowStartTrueTimeMs = effectiveStart + ((currentWindowIndex + 1L) * WINDOW_DURATION_MS)
        val isBreakNow = breakEndTrueTimeMs > nowTrueTimeMs
        val canStartBreakNow = !isBreakNow && (lastUsedWindowIndex < currentWindowIndex)
        val hasNextWindowBeforeEnd =
            (currentWindowIndex + 1 < totalWindows) && (nextWindowStartTrueTimeMs < sessionEndTrueTimeMs)

        return KillswitchBreakStatus(
            isActive = true,
            isBreakActive = isBreakNow,
            isScheduled = isScheduled,
            activeScheduleName = activeScheduleName,
            sessionStartTrueTimeMs = effectiveStart,
            sessionEndTrueTimeMs = sessionEndTrueTimeMs,
            breakEndTrueTimeMs = if (isBreakNow) breakEndTrueTimeMs else 0L,
            totalDurationMinutes = totalDurationMinutes,
            totalWindows = totalWindows,
            currentWindowIndex = currentWindowIndex,
            lastUsedWindowIndex = lastUsedWindowIndex,
            nextWindowStartTrueTimeMs = nextWindowStartTrueTimeMs,
            canStartBreakNow = canStartBreakNow,
            hasNextWindowBeforeEnd = hasNextWindowBeforeEnd
        )
    }

    fun isScheduleOvernight(startHour: Int, startMinute: Int, endHour: Int, endMinute: Int): Boolean {
        val startTotal = startHour * 60 + startMinute
        val endTotal = endHour * 60 + endMinute
        return endTotal <= startTotal
    }

    fun computeScheduleDurationMinutes(
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int
    ): Int {
        val startTotal = startHour * 60 + startMinute
        val endTotal = endHour * 60 + endMinute
        return if (endTotal <= startTotal) {
            (24 * 60 - startTotal) + endTotal
        } else {
            endTotal - startTotal
        }
    }

    fun computeScheduleDurationMinutes(schedule: KillswitchSchedule): Int {
        return computeScheduleDurationMinutes(
            schedule.startHour,
            schedule.startMinute,
            schedule.endHour,
            schedule.endMinute
        )
    }

    fun computeBreakWindowsForDurationMinutes(durationMinutes: Int): Int {
        return ceil(durationMinutes.coerceAtLeast(1) / 90.0).toInt().coerceAtLeast(1)
    }

    /**
     * Returns true if editing [oldSchedule] -> [newSchedule] loosens restrictions and therefore
     * must require the Strict Mode passphrase:
     * - Toggling an active/enabled schedule OFF
     * - Removing any previously selected day of the week
     * - Shortening the schedule's duration
     * - Editing an active schedule so it would no longer cover its current remaining window
     */
    fun isScheduleChangeLoosening(
        oldSchedule: KillswitchSchedule?,
        newSchedule: KillswitchSchedule,
        nowTrueMs: Long? = null,
        timeZone: TimeZone? = null
    ): Boolean {
        if (oldSchedule == null) return false
        if (oldSchedule.isEnabled && !newSchedule.isEnabled) return true
        if ((oldSchedule.daysOfWeek - newSchedule.daysOfWeek).isNotEmpty()) return true
        if (computeScheduleDurationMinutes(newSchedule) < computeScheduleDurationMinutes(oldSchedule)) {
            return true
        }
        if (oldSchedule.isEnabled && nowTrueMs != null && timeZone != null) {
            val activeOld = evaluateActiveScheduleWindows(listOf(oldSchedule), nowTrueMs, timeZone).firstOrNull()
            if (activeOld != null) {
                val activeNew = evaluateActiveScheduleWindows(listOf(newSchedule), nowTrueMs, timeZone).firstOrNull()
                if (activeNew == null || activeNew.endTrueTimeMs < activeOld.endTrueTimeMs) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Evaluates all enabled Killswitch schedules at [nowTrueMs] in [timeZone].
     * Properly handles overnight schedules (e.g. 22:30 – 06:30) by checking both:
     * - Today's selected day starting at [startTime] today until [endTime] tomorrow.
     * - Yesterday's selected day starting at [startTime] yesterday until [endTime] today.
     */
    fun evaluateActiveScheduleWindows(
        schedules: List<KillswitchSchedule>,
        nowTrueMs: Long,
        timeZone: TimeZone
    ): List<ActiveScheduleWindow> {
        if (schedules.isEmpty()) return emptyList()

        val todayCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowTrueMs }
        val todayDayOfWeek = todayCal.get(Calendar.DAY_OF_WEEK)

        val yesterdayCal = (todayCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val yesterdayDayOfWeek = yesterdayCal.get(Calendar.DAY_OF_WEEK)

        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            this.timeZone = timeZone
        }

        val active = mutableListOf<ActiveScheduleWindow>()

        for (schedule in schedules) {
            if (!schedule.isEnabled || schedule.daysOfWeek.isEmpty()) continue
            val overnight = isScheduleOvernight(
                schedule.startHour,
                schedule.startMinute,
                schedule.endHour,
                schedule.endMinute
            )

            if (!overnight) {
                if (schedule.daysOfWeek.contains(todayDayOfWeek)) {
                    val startCal = calendarAtTime(todayCal, schedule.startHour, schedule.startMinute)
                    val endCal = calendarAtTime(todayCal, schedule.endHour, schedule.endMinute)
                    if (nowTrueMs >= startCal.timeInMillis && nowTrueMs < endCal.timeInMillis) {
                        active.add(
                            ActiveScheduleWindow(
                                schedule = schedule,
                                startTrueTimeMs = startCal.timeInMillis,
                                endTrueTimeMs = endCal.timeInMillis,
                                startDateKey = dateFmt.format(startCal.time)
                            )
                        )
                    }
                }
            } else {
                var matched = false
                // 1. Window that started today and ends tomorrow
                if (schedule.daysOfWeek.contains(todayDayOfWeek)) {
                    val startCal = calendarAtTime(todayCal, schedule.startHour, schedule.startMinute)
                    val endCal = calendarAtTime(todayCal, schedule.endHour, schedule.endMinute).apply {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }
                    if (nowTrueMs >= startCal.timeInMillis && nowTrueMs < endCal.timeInMillis) {
                        active.add(
                            ActiveScheduleWindow(
                                schedule = schedule,
                                startTrueTimeMs = startCal.timeInMillis,
                                endTrueTimeMs = endCal.timeInMillis,
                                startDateKey = dateFmt.format(startCal.time)
                            )
                        )
                        matched = true
                    }
                }
                // 2. Window that started yesterday and ends today after midnight
                if (!matched && schedule.daysOfWeek.contains(yesterdayDayOfWeek)) {
                    val startCal = calendarAtTime(yesterdayCal, schedule.startHour, schedule.startMinute)
                    val endCal = calendarAtTime(todayCal, schedule.endHour, schedule.endMinute)
                    if (nowTrueMs >= startCal.timeInMillis && nowTrueMs < endCal.timeInMillis) {
                        active.add(
                            ActiveScheduleWindow(
                                schedule = schedule,
                                startTrueTimeMs = startCal.timeInMillis,
                                endTrueTimeMs = endCal.timeInMillis,
                                startDateKey = dateFmt.format(startCal.time)
                            )
                        )
                    }
                }
            }
        }
        return active
    }

    /**
     * Finds the soonest upcoming enabled schedule start strictly after [nowTrueMs] in [timeZone].
     */
    fun getNextScheduleOccurrence(
        schedules: List<KillswitchSchedule>,
        nowTrueMs: Long,
        timeZone: TimeZone
    ): NextScheduleOccurrence? {
        if (schedules.isEmpty()) return null
        val baseCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowTrueMs }
        var earliest: NextScheduleOccurrence? = null

        for (dayOffset in 0..7) {
            val dayCal = (baseCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, dayOffset) }
            val dayOfWeek = dayCal.get(Calendar.DAY_OF_WEEK)

            for (schedule in schedules) {
                if (!schedule.isEnabled || !schedule.daysOfWeek.contains(dayOfWeek)) continue
                val startCal = calendarAtTime(dayCal, schedule.startHour, schedule.startMinute)
                val startMs = startCal.timeInMillis
                if (startMs <= nowTrueMs) continue

                val endCal = calendarAtTime(dayCal, schedule.endHour, schedule.endMinute)
                if (isScheduleOvernight(schedule.startHour, schedule.startMinute, schedule.endHour, schedule.endMinute)) {
                    endCal.add(Calendar.DAY_OF_YEAR, 1)
                }

                if (earliest == null || startMs < earliest.startTrueTimeMs) {
                    earliest = NextScheduleOccurrence(
                        schedule = schedule,
                        startTrueTimeMs = startMs,
                        endTrueTimeMs = endCal.timeInMillis
                    )
                }
            }
            if (earliest != null) break
        }
        return earliest
    }

    private fun calendarAtTime(dayBase: Calendar, hour: Int, minute: Int): Calendar {
        return (dayBase.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    }

    fun serializeSchedules(schedules: List<KillswitchSchedule>): String {
        val arr = JSONArray()
        for (s in schedules) {
            val daysArr = JSONArray()
            s.daysOfWeek.sorted().forEach { daysArr.put(it) }
            val obj = JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("startHour", s.startHour)
                put("startMinute", s.startMinute)
                put("endHour", s.endHour)
                put("endMinute", s.endMinute)
                put("daysOfWeek", daysArr)
                put("isEnabled", s.isEnabled)
                put("createdAt", s.createdAt)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun parseSchedules(json: String?): List<KillswitchSchedule> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val result = mutableListOf<KillswitchSchedule>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val daysSet = mutableSetOf<Int>()
                val daysArr = obj.optJSONArray("daysOfWeek")
                if (daysArr != null) {
                    for (j in 0 until daysArr.length()) {
                        val d = daysArr.optInt(j, -1)
                        if (d in Calendar.SUNDAY..Calendar.SATURDAY) {
                            daysSet.add(d)
                        }
                    }
                }
                result.add(
                    KillswitchSchedule(
                        id = obj.optLong("id", i + 1L),
                        name = obj.optString("name", "Scheduled Lockdown").ifBlank { "Scheduled Lockdown" },
                        startHour = obj.optInt("startHour", 22).coerceIn(0, 23),
                        startMinute = obj.optInt("startMinute", 0).coerceIn(0, 59),
                        endHour = obj.optInt("endHour", 6).coerceIn(0, 23),
                        endMinute = obj.optInt("endMinute", 0).coerceIn(0, 59),
                        daysOfWeek = daysSet,
                        isEnabled = obj.optBoolean("isEnabled", true),
                        createdAt = obj.optLong("createdAt", 0L)
                    )
                )
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse Killswitch schedules JSON", e)
            emptyList()
        }
    }

    /**
     * Checks if a package is allowed to run while Killswitch is engaged.
     * Allowed:
     * 1. Focus Lock itself
     * 2. System UI
     * 3. Default Home Launcher
     * 4. Phone / Dialer / Emergency calls
     */
    fun isAllowedKillswitchPackage(context: Context, pkgName: String?): Boolean {
        if (pkgName.isNullOrEmpty()) return true
        val appPkg = context.packageName
        if (pkgName == appPkg || pkgName == "com.aistudio.focuslock.fclk") return true
        if (pkgName == "com.android.systemui") return true

        if (isHomeLauncherPackage(context, pkgName)) return true
        if (isDialerOrEmergencyPackage(context, pkgName)) return true

        return false
    }

    private fun isHomeLauncherPackage(context: Context, pkgName: String): Boolean {
        if (cachedLauncherPackage == pkgName) return true
        if (pkgName.contains("launcher", ignoreCase = true) ||
            pkgName.contains("home", ignoreCase = true) ||
            pkgName == "com.google.android.apps.nexuslauncher" ||
            pkgName == "com.sec.android.app.launcher"
        ) {
            return true
        }
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            val launcherPkg = resolveInfo?.activityInfo?.packageName
            if (launcherPkg != null) {
                cachedLauncherPackage = launcherPkg
                if (launcherPkg == pkgName) return true
            }
        } catch (_: Exception) {}
        return false
    }

    private fun isDialerOrEmergencyPackage(context: Context, pkgName: String): Boolean {
        val dialerPackages = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone",
            "com.android.emergency",
            "com.samsung.android.dialer",
            "com.samsung.android.app.telephonyui"
        )
        if (dialerPackages.contains(pkgName)) return true
        if (pkgName.contains("dialer", ignoreCase = true) || pkgName.contains("incallui", ignoreCase = true)) {
            return true
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                val defaultDialer = telecomManager?.defaultDialerPackage
                if (defaultDialer != null && defaultDialer == pkgName) return true
            }
        } catch (_: Exception) {}
        return false
    }

    private fun scheduleAlarmFallback(
        context: Context,
        action: String,
        triggerAtElapsedRealtime: Long,
        requestCode: Int
    ) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, KillswitchReceiver::class.java).apply {
                this.action = action
            }
            val pi = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedRealtime, pi)
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedRealtime, pi)
                    }
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedRealtime, pi)
                }
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedRealtime, pi)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule alarm fallback for Killswitch action: $action", e)
        }
    }

    private fun cancelAlarmFallback(context: Context, action: String, requestCode: Int) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, KillswitchReceiver::class.java).apply {
                this.action = action
            }
            val pi = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
            }
        } catch (_: Exception) {}
    }
}
