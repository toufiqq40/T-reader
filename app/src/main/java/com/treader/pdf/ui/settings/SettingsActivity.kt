package com.treader.pdf.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.StorageAccess
import com.treader.pdf.data.backup.BackupManager
import com.treader.pdf.databinding.ActivitySettingsBinding
import com.treader.pdf.ui.animation.applyPressSpring
import com.treader.pdf.ui.animation.requestHighRefreshRate
import com.treader.pdf.pdf.PdfIndexCache
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.ReadingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val app by lazy { application as TReaderApp }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            lifecycleScope.launch {
                try {
                    val res = BackupManager.exportToUri(this@SettingsActivity, uri, app.repository)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Exported ${res.docs} PDFs, ${res.bookmarks} bookmarks, ${res.annotations} notes",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(this@SettingsActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            lifecycleScope.launch {
                try {
                    val res = BackupManager.importFromUri(this@SettingsActivity, uri, app.repository)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Restored ${res.docs} PDFs, ${res.bookmarks} bookmarks, ${res.annotations} notes",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(this@SettingsActivity, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        requestHighRefreshRate()

        // Tactile press physics on every row.
        listOf(
            binding.btnBack, binding.rowSetDefault, binding.rowAllFiles, binding.rowReadingMode,
            binding.rowAppTheme, binding.rowExportBackup, binding.rowImportBackup,
            binding.rowClearCache
        ).forEach { it.applyPressSpring(0.98f) }

        binding.btnBack.setOnClickListener { finish() }
        refreshLabels()

        binding.rowAllFiles.setOnClickListener {
            if (StorageAccess.requestAllFilesAccess(this)) {
                Toast.makeText(
                    this,
                    "Open the screen, tap the toggle, then come back to grant access.",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshLabels()
        }

        binding.rowSetDefault.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(intent)
                Toast.makeText(
                    this,
                    "Tap 'Open by default' or clear Adobe Acrobat's default first.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Open Android Settings → Apps → T-reader", Toast.LENGTH_LONG).show()
            }
        }

        binding.rowReadingMode.setOnClickListener {
            val modes = ReadingMode.entries
            val labels = modes.map { it.label }.toTypedArray()
            val checked = modes.indexOf(app.preferences.defaultReadingMode).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Default reading mode")
                .setSingleChoiceItems(labels, checked) { dialog, idx ->
                    app.preferences.defaultReadingMode = modes[idx]
                    refreshLabels()
                    dialog.dismiss()
                }
                .show()
        }

        binding.rowAppTheme.setOnClickListener {
            val items = arrayOf("Dark (OLED)", "Light", "Follow system")
            val values = arrayOf(
                AppCompatDelegate.MODE_NIGHT_YES,
                AppCompatDelegate.MODE_NIGHT_NO,
                AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            )
            val checked = values.indexOf(app.preferences.themeMode).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("App theme")
                .setSingleChoiceItems(items, checked) { dialog, idx ->
                    app.preferences.themeMode = values[idx]
                    refreshLabels()
                    dialog.dismiss()
                }
                .show()
        }

        binding.rowExportBackup.setOnClickListener { exportLauncher.launch("T-reader-backup.json") }
        binding.rowImportBackup.setOnClickListener { importLauncher.launch(arrayOf("application/json", "*/*")) }
        binding.rowClearCache.setOnClickListener {
            // deleteRecursively() is disk I/O: keep it off the main thread
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    PdfRenderEngine.clearThumbnailCache(this@SettingsActivity)
                    PdfIndexCache.clearAll(this@SettingsActivity)
                }
                Toast.makeText(this@SettingsActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The All files access toggle lives in a system screen; refresh the label
        // when the user comes back after granting (or not) access.
        refreshLabels()
    }

    private fun refreshLabels() {
        binding.tvReadingModeValue.text = app.preferences.defaultReadingMode.label
        binding.tvThemeValue.text = when (app.preferences.themeMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> "Light"
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> "Follow system"
            else -> "Dark (OLED)"
        }
        binding.tvAllFilesStatus.text =
            getString(
                if (StorageAccess.hasAllFilesAccess(this)) R.string.all_files_granted
                else R.string.all_files_needed
            )
    }
}
