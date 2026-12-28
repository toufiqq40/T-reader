package com.treader.pdf.data.prefs

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.treader.pdf.pdf.ReadingMode

class AppPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("treader_prefs", Context.MODE_PRIVATE)

    var themeMode: Int
        get() = prefs.getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_YES)
        set(value) {
            prefs.edit().putInt(KEY_THEME_MODE, value).apply()
            AppCompatDelegate.setDefaultNightMode(value)
        }

    var defaultReadingMode: ReadingMode
        get() = ReadingMode.fromId(prefs.getInt(KEY_READING_MODE, ReadingMode.NORMAL.id))
        set(value) {
            prefs.edit().putInt(KEY_READING_MODE, value.id).apply()
        }

    var highlightOpacityPct: Int
        get() = prefs.getInt(KEY_HIGHLIGHT_OPACITY, 60).coerceIn(25, 95)
        set(value) {
            prefs.edit().putInt(KEY_HIGHLIGHT_OPACITY, value.coerceIn(25, 95)).apply()
        }

    var autoRotateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ROTATE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_ROTATE, value).apply()
        }

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(themeMode)
    }

    companion object {
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_READING_MODE = "reading_mode"
        private const val KEY_HIGHLIGHT_OPACITY = "highlight_opacity"
        private const val KEY_AUTO_ROTATE = "auto_rotate"
    }
}
