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
        TLog.enabled = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        preferences = AppPreferences(this)
        preferences.applyTheme()
        val db = TReaderDatabase.getInstance(this)
        repository = PdfRepository(db.documentDao(), db.bookmarkDao(), db.annotationDao())
    }
}
