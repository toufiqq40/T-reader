package com.treader.pdf

import android.util.Log

/**
 * Tiny logging facade: silent in release builds, verbose in debug builds.
 * Wired into failure paths that used to swallow exceptions silently (backup
 * import skips, fingerprint fallbacks, document open/conversion errors) so
 * real-world failures can be diagnosed from logcat while developing.
 */
object TLog {
    @Volatile var enabled: Boolean = false

    fun d(tag: String, message: String) {
        if (enabled) Log.d(tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (enabled) Log.w(tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (enabled) Log.e(tag, message, throwable)
    }
}
