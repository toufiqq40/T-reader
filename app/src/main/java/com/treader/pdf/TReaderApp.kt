package com.treader.pdf

import android.app.Application
import com.treader.pdf.data.db.TReaderDatabase
import com.treader.pdf.data.prefs.AppPreferences
import com.treader.pdf.data.repository.PdfRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class TReaderApp : Application() {

    lateinit var preferences: AppPreferences
        private set

    lateinit var repository: PdfRepository
        private set

    /** Short-lived database writes that must survive an Activity being destroyed. */
    val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        preferences.applyTheme()
        val db = TReaderDatabase.getInstance(this)
        repository = PdfRepository(db.documentDao(), db.bookmarkDao(), db.annotationDao())
    }
}
