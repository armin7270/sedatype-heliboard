package ir.tipstopnetwork.sedatype.speech

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Previous-process exit forensics (v0.7).
 *
 * The keyboard kept "closing by itself" and static audits could not
 * prove why. Android itself records WHY a process died
 * (ApplicationExitInfo: crash, native crash, low-memory kill, ANR,
 * excessive resource usage…). On every app/IME start we read the
 * recent exits and append the not-yet-recorded ones to ErrLog, so
 * the next bug report carries the actual death certificate instead
 * of a guess.
 *
 * Hard rule: this must NEVER throw — it runs on the IME's onCreate.
 */
object ExitInfo {

    private const val PREFS = "exitinfo"
    private const val KEY_LAST_TS = "last_recorded_ts"
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "REASON_UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "REASON_EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "REASON_SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "REASON_ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ->
            "REASON_INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "REASON_PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
            "REASON_EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "REASON_USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "REASON_USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "REASON_DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "REASON_OTHER"
        else -> "REASON_$reason"
    }

    /**
     * Append every process exit newer than the last recorded one to
     * ErrLog. Dedupe is by exit timestamp kept in SharedPreferences,
     * so app starts and IME starts never double-record the same exit.
     */
    fun recordPreviousExits(context: Context) {
        try {
            if (Build.VERSION.SDK_INT < 30) return
            val appContext = context.applicationContext
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager ?: return
            val exits = runCatching {
                am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
            }.getOrNull() ?: return
            if (exits.isEmpty()) return
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var lastTs = prefs.getLong(KEY_LAST_TS, 0L)
            // Oldest first, so the log reads chronologically.
            for (info in exits.sortedBy { it.timestamp }) {
                if (info.timestamp <= lastTs) continue
                lastTs = info.timestamp
                val msg = "خروج قبلی پردازه: reason=${reasonName(info.reason)} " +
                    "status=${info.status} importance=${info.importance} " +
                    "pss=${info.pss} desc=${info.description ?: "-"} " +
                    "time=${fmt.format(Date(info.timestamp))}"
                ErrLog.log(appContext, "exit", msg)
            }
            prefs.edit().putLong(KEY_LAST_TS, lastTs).apply()
        } catch (_: Throwable) { /* never throw */ }
    }

    /** Own-process PSS in MB, or -1 when unavailable. Never throws. */
    fun pssMb(context: Context): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager ?: return -1
            val info = am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))
                .firstOrNull() ?: return -1
            info.totalPss / 1024
        } catch (_: Throwable) { -1 }
    }

    @Volatile private var baselineLogged = false

    /** One-line own-process memory snapshot (PSS in MB), for ErrLog. */
    fun logMemory(context: Context, where: String) {
        try {
            val pssMb = pssMb(context)
            if (pssMb < 0) return
            // v0.9.10: the FIRST memory reading of each process is
            // also emitted as the process baseline, so cross-session
            // PSS creep is visible at a glance in future logs.
            if (!baselineLogged) {
                baselineLogged = true
                ErrLog.log(context, "mem", "mem baseline: PSS=${pssMb}MB")
            }
            ErrLog.log(context, "mem", "$where: PSS=${pssMb}MB")
        } catch (_: Throwable) { /* never throw */ }
    }

}
