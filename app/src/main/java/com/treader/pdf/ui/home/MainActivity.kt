package com.treader.pdf.ui.home

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.PdfDocumentEntity
import com.treader.pdf.databinding.ActivityMainBinding
import com.treader.pdf.office.OfficeConverter
import com.treader.pdf.ui.reader.ReaderActivity
import com.treader.pdf.ui.settings.SettingsActivity
import com.treader.pdf.ui.UiMotion
import com.treader.pdf.ui.UiMotion.requestHighFrameRate
import com.treader.pdf.ui.UiMotion.springAnimate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.requestHighFrameRate()
        binding.rvRecents.requestHighFrameRate()
        binding.rvRecents.itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            addDuration = 280L
            removeDuration = 220L
            moveDuration = 320L
        }

        val repo = (application as TReaderApp).repository

        adapter = RecentAdapter(
            onClick = { doc -> openRecentDocument(doc) },
            onMoreClick = { anchor, doc ->
                PopupMenu(this, anchor).apply {
                    menu.add(0, 1, 0, "Open")
                    menu.add(0, 2, 1, if (doc.isStarred) "Unstar" else "Add to Starred")
                    menu.add(0, 3, 2, "Remove from Recents")
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            1 -> openRecentDocument(doc)
                            2 -> lifecycleScope.launch { repo.setStarred(doc.fileHash, !doc.isStarred) }
                            3 -> lifecycleScope.launch { repo.hideFromRecents(doc.fileHash) }
                        }
                        true
                    }
                }.show()
            }
        )

        binding.rvRecents.layoutManager = LinearLayoutManager(this)
        binding.rvRecents.adapter = adapter
        binding.rvRecents.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                recyclerView.requestHighFrameRate()
            }
        })

        binding.tabRecent.setOnClickListener { selectTab(false) }
        binding.tabStarred.setOnClickListener { selectTab(true) }

        binding.fabOpenPdf.setOnClickListener { pickPdf() }
        binding.navFiles.setOnClickListener { pickPdf() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
            overridePendingTransition(R.anim.reader_open_enter, R.anim.reader_open_exit)
        }

        binding.btnSearchRecents.setOnClickListener {
            val showing = binding.searchInputLayout.visibility == View.VISIBLE
            binding.searchInputLayout.visibility = if (showing) View.GONE else View.VISIBLE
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
        if (showingStarredTab == starred) return
        showingStarredTab = starred
        binding.tvTabRecent.setTextColor(getColor(if (!starred) R.color.text_primary else R.color.text_secondary))
        binding.tvTabStarred.setTextColor(getColor(if (starred) R.color.text_primary else R.color.text_secondary))
        animateTabIndicator(binding.indRecent, !starred)
        animateTabIndicator(binding.indStarred, starred)
        filterList(binding.etSearchRecents.text?.toString().orEmpty())
    }

    private fun animateTabIndicator(indicator: View, selected: Boolean) {
        indicator.animate().cancel()
        indicator.isSelected = selected
        if (selected) {
            indicator.visibility = View.VISIBLE
            indicator.alpha = 0f
            indicator.scaleX = 0.65f
            indicator.springAnimate(320L).alpha(1f).scaleX(1f).start()
        } else if (indicator.visibility == View.VISIBLE) {
            indicator.animate().alpha(0f).scaleX(0.65f)
                .setDuration(160L).setInterpolator(UiMotion.smoothInterpolator)
                .withEndAction {
                    if (!indicator.isSelected) {
                        indicator.visibility = View.INVISIBLE
                        indicator.alpha = 1f
                        indicator.scaleX = 1f
                    }
                }
                .start()
        }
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
            val canRead = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { true } ?: false
                } catch (_: Exception) {
                    false
                }
            }
            if (canRead) launchReader(uri)
            else Toast.makeText(this@MainActivity, getString(R.string.reopen_prompt), Toast.LENGTH_LONG).show()
        }
    }

    private fun launchReader(uri: Uri) {
        startActivity(Intent(this, ReaderActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        overridePendingTransition(R.anim.reader_open_enter, R.anim.reader_open_exit)
    }
}
