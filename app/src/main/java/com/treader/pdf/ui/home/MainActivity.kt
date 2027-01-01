package com.treader.pdf.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.treader.pdf.CrashLog
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.PdfDocumentEntity
import com.treader.pdf.data.store.DocumentVault
import com.treader.pdf.databinding.ActivityMainBinding
import com.treader.pdf.office.OfficeConverter
import com.treader.pdf.ui.animation.SpringSpec
import com.treader.pdf.ui.animation.applyPressSpring
import com.treader.pdf.ui.animation.popIn
import com.treader.pdf.ui.animation.requestHighRefreshRate
import com.treader.pdf.ui.animation.spring
import com.treader.pdf.ui.reader.ReaderActivity
import com.treader.pdf.ui.settings.AllFilesAccess
import com.treader.pdf.ui.settings.SettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app by lazy { application as TReaderApp }
    private lateinit var adapter: RecentAdapter
    private var allRecents: List<PdfDocumentEntity> = emptyList()
    private var showingStarredTab = false
    /** fileHash -> true when a private copy exists (drives the row hint). */
    private var savedCopies: Map<String, Boolean> = emptyMap()

    private val openPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            launchReader(uri)
        }
    }

    private var pendingConvertDoc: PdfDocumentEntity? = null

    // "Convert to PDF": user picks the destination, we convert (using the cached PDF
    // when available) and stream the result into it.
    private val convertPdfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri: Uri? ->
        val doc = pendingConvertDoc
        pendingConvertDoc = null
        if (uri == null || doc == null || doc.lastUri.isBlank()) return@registerForActivityResult
        val storedUri = Uri.parse(doc.lastUri)
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "Converting\u2026", Toast.LENGTH_SHORT).show()
            // Same rule as opening: prefer our own copy, which outlives the sender's grant.
            val sourceUri = withContext(Dispatchers.IO) {
                DocumentVault.existing(this@MainActivity, storedUri)?.let { Uri.fromFile(it) }
            } ?: storedUri
            val kind = runCatching { OfficeConverter.kindOf(this@MainActivity, sourceUri) }.getOrNull()
            val converted = kind?.let {
                runCatching {
                    OfficeConverter.ensureConvertedPdf(this@MainActivity, sourceUri, doc.fileHash, it)
                }.getOrNull()
            }
            val ok = converted != null && withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        converted.inputStream().use { input -> input.copyTo(out) }
                    } ?: return@runCatching false
                    true
                }.getOrDefault(false)
            }
            Toast.makeText(
                this@MainActivity,
                if (ok) "PDF saved" else "Conversion failed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Any failure while building the home screen is shown on screen (and recorded)
        // instead of letting the process die: an app that closes itself on launch tells
        // the user, and us, nothing.
        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
            setUpHome()
        } catch (t: Throwable) {
            showStartupFailure(t)
        }
    }

    private fun setUpHome() {
        requestHighRefreshRate()
        binding.fabOpenPdf.applyPressSpring()
        binding.btnSearchRecents.applyPressSpring()
        binding.btnSettings.applyPressSpring()

        val repo = app.repository

        adapter = RecentAdapter(
            onClick = { doc -> openRecentDocument(doc) },
            hasSavedCopy = { doc -> savedCopies[doc.fileHash] == true },
            onMoreClick = { anchor, doc ->
                PopupMenu(this, anchor).apply {
                    menu.add(0, 1, 0, "Open")
                    menu.add(0, 2, 1, if (doc.isStarred) "Unstar" else "Add to Starred")
                    menu.add(0, 3, 2, "Remove from Recents")
                    val lowerName = doc.displayName.lowercase()
                    if (lowerName.endsWith(".docx") || lowerName.endsWith(".pptx")) {
                        menu.add(0, 4, 3, "Convert to PDF")
                    }
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            1 -> openRecentDocument(doc)
                            2 -> lifecycleScope.launch { repo.setStarred(doc.fileHash, !doc.isStarred) }
                            3 -> lifecycleScope.launch {
                                repo.hideFromRecents(doc.fileHash)
                                if (doc.lastUri.isNotBlank()) {
                                    withContext(Dispatchers.IO) {
                                        DocumentVault.delete(this@MainActivity, Uri.parse(doc.lastUri))
                                    }
                                    savedCopies = savedCopies - doc.fileHash
                                }
                            }
                            4 -> startConvertToPdf(doc)
                        }
                        true
                    }
                }.show()
            }
        )

        binding.rvRecents.layoutManager = LinearLayoutManager(this)
        binding.rvRecents.adapter = adapter

        binding.tabRecent.setOnClickListener { selectTab(false) }
        binding.tabStarred.setOnClickListener { selectTab(true) }

        binding.fabOpenPdf.setOnClickListener { pickPdf() }
        binding.navFiles.setOnClickListener { pickPdf() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // If the previous run died, surface the reason once the window is up: a crash
        // report the user can copy beats the app just closing itself.
        binding.root.post { showCrashReportIfAny() }

        binding.btnSearchRecents.setOnClickListener {
            val showing = binding.searchInputLayout.visibility == View.VISIBLE
            if (showing) {
                binding.searchInputLayout.spring().popOutThenGone(0.94f)
            } else {
                binding.searchInputLayout.visibility = View.VISIBLE
                binding.searchInputLayout.translationY = -14f * resources.displayMetrics.density
                binding.searchInputLayout.spring()
                    .translationYTo(0f, SpringSpec.DEFAULT_SPATIAL)
            }
            if (showing) {
                binding.etSearchRecents.text?.clear()
                filterList("")
            } else {
                binding.etSearchRecents.requestFocus()
            }
        }

        binding.etSearchRecents.addTextChangedListener { editable ->
            filterList(editable?.toString().orEmpty())
        }

        lifecycleScope.launch {
            repo.observeRecents().collect { list ->
                allRecents = list
                filterList(binding.etSearchRecents.text?.toString().orEmpty())
                refreshSavedCopies(list)
            }
        }
    }

    /** Which recents are backed by a private copy, so the rows can say so. */
    private fun refreshSavedCopies(docs: List<PdfDocumentEntity>) {
        if (docs.isEmpty()) {
            savedCopies = emptyMap()
            return
        }
        val snapshot = docs.map { it.fileHash to it.lastUri }
        lifecycleScope.launch {
            val map = withContext(Dispatchers.IO) {
                snapshot.associate { (hash, uriText) ->
                    hash to (uriText.isNotBlank() &&
                        DocumentVault.existing(this@MainActivity, Uri.parse(uriText)) != null)
                }
            }
            savedCopies = map
            if (::adapter.isInitialized && adapter.itemCount > 0) {
                adapter.notifyItemRangeChanged(0, adapter.itemCount)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Opening a document creates its copy (and removing one drops it): re-check.
        if (::adapter.isInitialized && allRecents.isNotEmpty()) refreshSavedCopies(allRecents)
    }

    /**
     * Last-resort screen: shows the exception that stopped the home screen from building,
     * with a Copy button, so the crash is reportable instead of invisible.
     */
    private fun showStartupFailure(t: Throwable) {
        // Prefer whatever failed first (e.g. the application start-up): the exception we
        // are handling here is often just its follow-on effect.
        val earlier = CrashLog.last(this)
        val report = earlier ?: CrashLog.record(this, t)
        CrashLog.clear(this) // already on screen; don't show it again next launch
        val padding = (18 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            text = "Something went wrong while opening T-reader.\n\n" + report
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding, padding, padding, padding)
        }
        val scroller = ScrollView(this).apply { addView(body) }
        try {
            setContentView(scroller)
        } catch (_: Throwable) {
        }
        AlertDialog.Builder(this)
            .setTitle("T-reader closed unexpectedly")
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("T-reader crash", report))
                Toast.makeText(this, "Crash report copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Dismiss", null)
            .setCancelable(false)
            .show()
    }

    private fun selectTab(starred: Boolean) {
        showingStarredTab = starred
        binding.tvTabRecent.setTextColor(getColor(if (!starred) R.color.text_primary else R.color.text_secondary))
        binding.tvTabStarred.setTextColor(getColor(if (starred) R.color.text_primary else R.color.text_secondary))
        binding.indRecent.visibility = if (!starred) View.VISIBLE else View.INVISIBLE
        binding.indStarred.visibility = if (starred) View.VISIBLE else View.INVISIBLE
        // The newly selected tab pops in with a springy settle.
        (if (starred) binding.tabStarred else binding.tabRecent).popIn(0.9f)
        filterList(binding.etSearchRecents.text?.toString().orEmpty())
    }

    private fun pickPdf() {
        openPdfLauncher.launch(arrayOf("application/pdf", OfficeConverter.DOCX_MIME, OfficeConverter.PPTX_MIME))
    }

    private fun filterList(query: String) {
        val base = if (showingStarredTab) allRecents.filter { it.isStarred } else allRecents
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) base else base.filter { it.displayName.lowercase().contains(q) }

        adapter.submitList(filtered)
        binding.tvRecentCount.text = if (filtered.isEmpty()) "" else "${filtered.size}"

        val empty = filtered.isEmpty()
        binding.emptyState.visibility = if (empty) View.VISIBLE else View.GONE
        binding.rvRecents.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            binding.tvEmptyTitle.text = getString(
                if (showingStarredTab) R.string.empty_starred_title else R.string.empty_recent_title
            )
            binding.tvEmptySubtitle.text = getString(
                if (showingStarredTab) R.string.empty_starred_subtitle else R.string.empty_recent_subtitle
            )
        }
    }

    private fun openRecentDocument(doc: PdfDocumentEntity) {
        if (doc.lastUri.isBlank()) {
            Toast.makeText(this, getString(R.string.reopen_prompt), Toast.LENGTH_LONG).show()
            return
        }
        val uri = Uri.parse(doc.lastUri)
        lifecycleScope.launch {
            // Our own copy is the reliable path: the grant we were given when the file was
            // opened has probably expired by now, but the bytes are ours (see DocumentVault).
            val canRead = withContext(Dispatchers.IO) { isReadable(uri) }
            if (canRead) launchReader(uri) else showAccessLostDialog()
        }
    }

    /** True when this app can still read [uri] — from its own copy or from the provider. */
    private fun isReadable(uri: Uri): Boolean =
        DocumentVault.existing(this, uri) != null || runCatching {
            contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)

    /** The file is no longer reachable: offer the permission that makes it reachable. */
    private fun showAccessLostDialog() {
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.all_files_title)
            .setMessage(R.string.access_lost_message)
            .setNegativeButton(R.string.all_files_later, null)
        if (!AllFilesAccess.isGranted()) {
            builder.setPositiveButton(R.string.all_files_grant) { _, _ ->
                AllFilesAccess.request(this)
            }
        }
        builder.show()
    }

    /** Shows the last crash, once, with a Copy action so it can be reported. */
    private fun showCrashReportIfAny() {
        val report = CrashLog.last(this) ?: return
        if (isFinishing) return
        val padding = (18 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            text = report
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding, padding, padding, padding)
        }
        val scroller = ScrollView(this).apply { addView(body) }
        AlertDialog.Builder(this)
            .setTitle("T-reader closed unexpectedly")
            .setView(scroller)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("T-reader crash", report))
                CrashLog.clear(this)
                Toast.makeText(this, "Crash report copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Dismiss") { _, _ -> CrashLog.clear(this) }
            .show()
    }

    private fun startConvertToPdf(doc: PdfDocumentEntity) {
        pendingConvertDoc = doc
        val base = doc.displayName.substringBeforeLast('.', doc.displayName)
        convertPdfLauncher.launch("$base.pdf")
    }

    private fun launchReader(uri: Uri) {
        try {
            // Deliberately NO FLAG_GRANT_READ_URI_PERMISSION here. The reader runs in this
            // same UID, so it can use whatever permission the app holds — while asking the
            // system to forward a grant we no longer hold (a WhatsApp/Chrome file whose
            // grant expired) makes ActivityStarter reject the launch with a
            // SecurityException, which killed the app instead of opening the document.
            startActivity(Intent(this, ReaderActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = uri
            })
        } catch (e: Exception) {
            // The system refused to open it: explain and offer the permission that helps.
            Toast.makeText(this, "Cannot open this document", Toast.LENGTH_SHORT).show()
            showAccessLostDialog()
        }
    }
}
