package com.treader.pdf

import android.app.Application
import com.treader.pdf.data.db.TReaderDatabase
import com.treader.pdf.data.prefs.AppPreferences
import com.treader.pdf.data.repository.PdfRepository

class TReaderApp : Application() {

    lateinit var preferences: AppPreferences
        private set

    lateinit var repository: PdfRepository
        private set

    override fun onCreate() {
        super.onCreate()
        // First thing installed: if anything below throws, the reason is kept on disk and
        // shown on the next launch instead of the app silently disappearing.
        CrashLog.install(this)
        try {
            TLog.enabled = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            preferences = AppPreferences(this)
            preferences.applyTheme()
            val db = TReaderDatabase.getInstance(this)
            repository = PdfRepository(db.documentDao(), db.bookmarkDao(), db.annotationDao())
        } catch (t: Throwable) {
            // Keep the process alive so the failure can be shown (and copied) by the first
            // screen instead of the app closing itself on launch.
            CrashLog.record(this, t)
        }
    }
}
