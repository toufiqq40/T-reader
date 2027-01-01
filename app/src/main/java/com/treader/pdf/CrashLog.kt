package com.treader.pdf

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Records the stack trace of an uncaught crash in a file the app owns, so a crash can be
 * read (and copied) on the next launch instead of the app just vanishing. The text never
 * leaves the device unless the user copies it out by hand.
 */
object CrashLog {

    private const val FILE_NAME = "last_crash.txt"
    private const val MAX_CHARS = 40_000

    @Volatile
    private var installed = false

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** Installs the handler once, chaining to whatever handler was already in place. */
    fun install(app: Application) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, error, thread)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Builds the report, stores it, and returns the text so it can be shown at once. */
    fun record(context: Context, error: Throwable, thread: Thread = Thread.currentThread()): String {
        val text = describe(thread, error)
        try {
            file(context).writeText(text)
        } catch (_: Throwable) {
            // Never let the recorder mask the real crash.
        }
        return text
    }

    /** The last recorded crash, or null when nothing has crashed since the last clear. */
    fun last(context: Context): String? = try {
        val f = file(context)
        if (f.isFile && f.length() > 0) f.readText().take(MAX_CHARS) else null
    } catch (_: Throwable) {
        null
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (_: Throwable) {
        }
    }

    private fun describe(thread: Thread, error: Throwable): String {
        val stack = StringWriter().also { sw -> PrintWriter(sw).use { error.printStackTrace(it) } }
        return buildString {
            append("T-reader crash report\n")
            append("time: ").append(System.currentTimeMillis()).append('\n')
            append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append("android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("thread: ").append(thread.name).append("\n\n")
            append(stack.toString())
        }.take(MAX_CHARS)
    }
}
