package com.treader.pdf.ui.home

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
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
        val sourceUri = Uri.parse(doc.lastUri)
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "Converting\u2026", Toast.LENGTH_SHORT).show()
            val kind = OfficeConverter.kindOf(this@MainActivity, sourceUri)
            val converted = kind?.let {
                OfficeConverter.ensureConvertedPdf(this@MainActivity, sourceUri, doc.fileHash, it)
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
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        requestHighRefreshRate()
        binding.fabOpenPdf.applyPressSpring()
        binding.btnSearchRecents.applyPressSpring()
        binding.btnSettings.applyPressSpring()

        val repo = app.repository
        maybePromptAllFilesAccess()

        adapter = RecentAdapter(
            onClick = { doc -> openRecentDocument(doc) },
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
                            3 -> lifecycleScope.launch { repo.hideFromRecents(doc.fileHash) }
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
            }
        }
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
            val canRead = withContext(Dispatchers.IO) {
                DocumentVault.existing(this@MainActivity, uri) != null ||
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { true } ?: false
                    }.getOrDefault(false)
            }
            if (canRead) launchReader(uri) else showAccessLostDialog()
        }
    }

    /** The file is no longer reachable: offer the permission that makes it reachable. */
    private fun showAccessLostDialog() {
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.all_files_title)
            .setMessage(R.string.reopen_prompt)
            .setNegativeButton(R.string.all_files_later, null)
        if (!AllFilesAccess.isGranted()) {
            builder.setPositiveButton(R.string.all_files_grant) { _, _ ->
                AllFilesAccess.request(this)
            }
        }
        builder.show()
    }

    /** One-time nudge, so documents opened from other apps stop dying mid-read. */
    private fun maybePromptAllFilesAccess() {
        if (AllFilesAccess.isGranted() || app.preferences.allFilesPromptShown) return
        app.preferences.allFilesPromptShown = true
        AlertDialog.Builder(this)
            .setTitle(R.string.all_files_title)
            .setMessage(R.string.all_files_prompt_message)
            .setPositiveButton(R.string.all_files_grant) { _, _ -> AllFilesAccess.request(this) }
            .setNegativeButton(R.string.all_files_later, null)
            .show()
    }

    private fun startConvertToPdf(doc: PdfDocumentEntity) {
        pendingConvertDoc = doc
        val base = doc.displayName.substringBeforeLast('.', doc.displayName)
        convertPdfLauncher.launch("$base.pdf")
    }

    private fun launchReader(uri: Uri) {
        startActivity(Intent(this, ReaderActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }
}
