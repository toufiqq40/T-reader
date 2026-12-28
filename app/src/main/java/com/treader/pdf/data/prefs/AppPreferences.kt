package com.treader.pdf.data.prefs

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.treader.pdf.pdf.ReadingMode

class AppPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("treader_prefs", Context.MODE_PRIVATE)

    // Default to OLED Dark just like Acrobat Android screenshots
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

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(themeMode)
    }

    companion object {
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_READING_MODE = "reading_mode"
    }
}
