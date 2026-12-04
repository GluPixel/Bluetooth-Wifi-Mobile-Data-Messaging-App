package com.example.meshchat

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Remembers why the app closed. Android shows nothing useful after a crash, so the stack trace is
 * written to preferences (synchronously: the process is about to die) and shown once on the next
 * start. The newest trace also stays in Profile > Connection log for that run.
 */
object CrashLog {
    private const val PREFS = "mesh_crash"
    private const val KEY_LAST = "last"
    private const val KEY_PENDING = "pending"
    private const val MAX_CHARS = 4000

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var installed = false

    /** The crash from the previous run, or "" if it ended cleanly. */
    val last: String get() = try { prefs?.getString(KEY_LAST, "") ?: "" } catch (_: Throwable) { "" }

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val p = try { ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) } catch (_: Throwable) { null }
        prefs = p
        try { p?.edit()?.remove(KEY_LAST)?.commit() } catch (_: Throwable) { }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record("thread " + thread.name, error)
            if (previous != null) {
                try { previous.uncaughtException(thread, error) } catch (_: Throwable) { }
            } else {
                // No system handler to hand over to: end the process instead of leaving a dead thread behind.
                try { Process.killProcess(Process.myPid()) } catch (_: Throwable) { }
            }
        }
    }

    /** Writes a crash synchronously; safe to call from a thread that is about to die. */
    fun record(where: String, t: Throwable) {
        try {
            val p = prefs ?: return
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val stamp = SimpleDateFormat("MMM d HH:mm:ss", Locale.getDefault()).format(Date())
            val text = ("$stamp  $where\n$sw").take(MAX_CHARS)
            p.edit().putString(KEY_LAST, text).putString(KEY_PENDING, text).commit()
        } catch (_: Throwable) { }
    }

    /** The crash that has not been shown yet: returns it once, then clears it. */
    fun takePending(): String {
        val p = prefs ?: return ""
        return try {
            val s = p.getString(KEY_PENDING, "") ?: ""
            if (s.isNotEmpty()) p.edit().remove(KEY_PENDING).apply()
            s
        } catch (_: Throwable) { "" }
    }
}