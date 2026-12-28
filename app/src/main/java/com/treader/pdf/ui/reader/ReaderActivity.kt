package com.treader.pdf.ui.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.databinding.ActivityReaderBinding
import com.treader.pdf.pdf.FileHasher
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.PdfTextEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.SearchMatch
import com.treader.pdf.pdf.TocNode
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private val app by lazy { application as TReaderApp }
    private val repo by lazy { app.repository }

    private var pdfUri: Uri? = null
    private var fileHash: String = ""
    private var docDisplayName: String = "Document.pdf"
    private var docMeta: String = "PDF"
    private var isStarred: Boolean = false

    private var renderEngine: PdfRenderEngine? = null
    private var textEngine: PdfTextEngine? = null
    private var pageAdapter: PdfPageAdapter? = null

    private var currentPage = 0
    private var readingMode = ReadingMode.NORMAL
    private var activeColorHex = "#FFEA00"
    private var opacityPct = 60
    private var autoRotate = true

    private var highlightActive = false
    private var commentModeActive = false
    private var isDraggingPagePill = false

    private var pendingCommentPos: Triple<Int, Float, Float>? = null
    private var pendingSnippet: String = ""

    private var selPageIdx: Int = -1
    private var selText: String = ""
    private var selLineRects: List<RectF> = emptyList()
    private var selNoteAnchor: Pair<Float, Float> = 0.85f to 0.2f

    private var tocTree: List<TocNode> = emptyList()
    private var bookmarks: List<BookmarkEntity> = emptyList()
    private var annotations: List<AnnotationEntity> = emptyList()
    private var searchMatches: List<SearchMatch> = emptyList()
    private var currentMatchIdx = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        readingMode = app.preferences.defaultReadingMode
        opacityPct = app.preferences.highlightOpacityPct
        autoRotate = app.preferences.autoRotateEnabled
        applyOrientation()

        handleIntent(intent)
        setupControls()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun applyOrientation() {
        requestedOrientation = if (autoRotate) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        binding.btnRotate.setColorFilter(
            getColor(if (autoRotate) R.color.accent_blue else R.color.text_primary)
        )
    }

    private fun handleIntent(incoming: Intent?) {
        val uri = incoming?.data ?: run {
            Toast.makeText(this, "No PDF file provided", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        pdfUri = uri
        loadPdf(uri)
    }

    private fun loadPdf(uri: Uri) {
        binding.loadingOverlay.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val displayName = resolveDisplayName(uri)
                docDisplayName = displayName.removeSuffix(".pdf").removeSuffix(".PDF")
                val (hash, size) = FileHasher.computeFingerprint(this@ReaderActivity, uri)
                fileHash = hash

                val engine = PdfRenderEngine.open(this@ReaderActivity, uri)
                renderEngine?.close()
                renderEngine = engine

                val doc = repo.registerOpenedDocument(
                    hash = hash,
                    displayName = displayName,
                    uri = uri.toString(),
                    fileSize = size,
                    pageCount = engine.pageCount
                )
                isStarred = doc.isStarred
                val dateStr = SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(doc.lastOpenedAt))
                docMeta = "PDF • $dateStr"

                val screenW = resources.displayMetrics.widthPixels.coerceIn(720, 1440)
                val adapter = PdfPageAdapter(
                    engine = engine,
                    scope = lifecycleScope,
                    targetWidth = screenW,
                    initialOpacityPct = opacityPct,
                    onHighlightCreated = { pageIdx, rect -> createHighlight(pageIdx, rect) },
                    onLongPressSelect = { pageIdx, nx, ny -> startWordSelection(pageIdx, nx, ny) },
                    onSelectionUpdated = { pageIdx, text, lines, pt ->
                        selPageIdx = pageIdx
                        selText = text
                        selLineRects = lines
                        selNoteAnchor = pt
                        binding.selectionActionBar.visibility = View.VISIBLE
                    },
                    onSelectionCleared = { clearActiveSelection() },
                    onCommentPlaced = { pageIdx, nx, ny -> beginCommentInput(pageIdx, nx, ny) },
                    onAnnotationTapped = { ann -> showAnnotationDialog(ann) }
                ).also { it.readingMode = readingMode }

                pageAdapter = adapter
                binding.rvPages.layoutManager = LinearLayoutManager(this@ReaderActivity)
                binding.rvPages.setItemViewCacheSize(4)
                binding.rvPages.adapter = adapter

                currentPage = doc.lastPage.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
                binding.rvPages.scrollToPosition(currentPage)
                binding.tvPagePill.post { updatePagePillPosition(currentPage, false) }
                binding.loadingOverlay.visibility = View.GONE

                launch {
                    repo.observeBookmarks(hash).collect { list ->
                        bookmarks = list
                        updateBookmarkIcon()
                    }
                }
                launch {
                    repo.observeAnnotations(hash).collect { list ->
                        annotations = list
                        pageAdapter?.setAnnotations(list)
                    }
                }
                launch { PdfRenderEngine.renderThumbnailIfNeeded(this@ReaderActivity, uri, hash) }
                launch {
                    val te = PdfTextEngine.open(this@ReaderActivity, uri)
                    textEngine?.close()
                    textEngine = te
                    if (te != null) tocTree = te.extractTocTree()
                }
            } catch (e: Exception) {
                binding.loadingOverlay.visibility = View.GONE
                Toast.makeText(this@ReaderActivity, "Could not open PDF: ${e.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnRotate.setOnClickListener {
            autoRotate = !autoRotate
            app.preferences.autoRotateEnabled = autoRotate
            applyOrientation()
            Toast.makeText(
                this,
                if (autoRotate) "Auto-rotate ON" else "Rotation locked (Portrait)",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.zoomLayout.isRecyclerScrolling = {
            binding.rvPages.scrollState != RecyclerView.SCROLL_STATE_IDLE
        }
        binding.zoomLayout.onZoomChanged = { scale ->
            if (scale > 1.05f) {
                binding.tvZoomReset.text = "${(scale * 100).toInt()}% ↺"
                binding.tvZoomReset.visibility = View.VISIBLE
            } else {
                binding.tvZoomReset.visibility = View.GONE
            }
        }
        binding.tvZoomReset.setOnClickListener { binding.zoomLayout.resetZoom() }

        binding.rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isDraggingPagePill) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val pos = lm.findFirstVisibleItemPosition()
                if (pos >= 0) {
                    currentPage = pos
                    updatePagePillPosition(pos, false)
                    updateBookmarkIcon()
                }
            }
        })

        // Hold & drag movable right-edge page number pill
        binding.tvPagePill.setOnTouchListener { v, ev ->
            val total = renderEngine?.pageCount ?: 1
            val maxY = (binding.canvasContainer.height - v.height - 24).coerceAtLeast(1)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingPagePill = true
                    updatePagePillPosition(currentPage, true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val newY = (ev.rawY - binding.canvasContainer.top - v.height / 2f)
                        .coerceIn(12f, maxY.toFloat())
                    v.translationY = newY - 12f
                    val frac = ((newY - 12f) / maxY.toFloat()).coerceIn(0f, 1f)
                    val target = (frac * (total - 1)).toInt().coerceIn(0, (total - 1).coerceAtLeast(0))
                    binding.tvPagePill.text = "${target + 1} / $total"
                    if (target != currentPage) {
                        currentPage = target
                        (binding.rvPages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(target, 0)
                        updateBookmarkIcon()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingPagePill = false
                    updatePagePillPosition(currentPage, false)
                    true
                }
                else -> false
            }
        }

        binding.btnDarkMode.setOnClickListener { cycleReadingMode() }
        binding.btnShare.setOnClickListener { shareCurrentPdf() }
        binding.btnMenu.setOnClickListener { openMenuSheet() }

        // Clean 4-button bottom bar
        binding.toolComment.setOnClickListener { toggleCommentPlacementMode() }
        binding.toolHighlight.setOnClickListener { toggleHighlightMode() }
        binding.toolBookmark.setOnClickListener { toggleCurrentBookmark() }
        binding.toolToc.setOnClickListener { openIndexSheet(1) }

        // Long-press text selection floating actions
        binding.btnSelCopy.setOnClickListener {
            if (selText.isNotEmpty()) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PDF Text", selText))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            }
            clearActiveSelection()
        }
        binding.btnSelHighlight.setOnClickListener {
            val page = selPageIdx
            val lines = selLineRects
            val snippet = selText.take(180)
            if (page >= 0 && lines.isNotEmpty()) {
                lifecycleScope.launch {
                    for (lr in lines) {
                        repo.insertAnnotation(
                            AnnotationEntity(
                                fileHash = fileHash,
                                pageIndex = page,
                                left = lr.left, top = lr.top, right = lr.right, bottom = lr.bottom,
                                colorHex = activeColorHex,
                                snippet = snippet
                            )
                        )
                    }
                    Toast.makeText(this@ReaderActivity, "Highlighted", Toast.LENGTH_SHORT).show()
                }
            }
            clearActiveSelection()
        }
        binding.btnSelNote.setOnClickListener {
            val p = selPageIdx
            val anchor = selNoteAnchor
            val snip = selText.take(120)
            clearActiveSelection()
            if (p >= 0) beginCommentInput(p, anchor.first, anchor.second, snip)
        }
        binding.btnSelClose.setOnClickListener { clearActiveSelection() }

        // Highlight colors + opacity slider
        val dots = listOf(
            binding.dotYellow to "#FFEA00",
            binding.dotGreen to "#00E676",
            binding.dotPink to "#FF4081",
            binding.dotBlue to "#00B0FF"
        )
        dots.forEach { (view, hex) ->
            view.setOnClickListener {
                activeColorHex = hex
                pageAdapter?.activeHighlightColorHex = hex
                dots.forEach { (d, _) -> d.scaleX = 1f; d.scaleY = 1f }
                view.scaleX = 1.25f
                view.scaleY = 1.25f
            }
        }
        binding.dotYellow.scaleX = 1.25f
        binding.dotYellow.scaleY = 1.25f

        binding.seekOpacity.progress = (opacityPct - 25).coerceIn(0, 70)
        binding.tvOpacityPct.text = "$opacityPct%"
        binding.seekOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                opacityPct = (25 + progress).coerceIn(25, 95)
                binding.tvOpacityPct.text = "$opacityPct%"
                pageAdapter?.opacityPct = opacityPct
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                app.preferences.highlightOpacityPct = opacityPct
            }
        })

        // Inline comment bar
        binding.btnCommentCancel.setOnClickListener { cancelCommentInput() }
        binding.btnCommentSend.setOnClickListener { savePendingComment() }

        // Find bar
        binding.btnFind.setOnClickListener {
            binding.topBar.visibility = View.GONE
            binding.findBar.visibility = View.VISIBLE
            binding.etFindQuery.requestFocus()
            showKeyboard(binding.etFindQuery)
        }
        binding.btnFindClose.setOnClickListener {
            hideKeyboard(binding.etFindQuery)
            binding.findBar.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
            searchMatches = emptyList()
            currentMatchIdx = -1
            binding.tvMatchCount.text = ""
            pageAdapter?.setSearchMatches(emptyList(), -1)
        }
        binding.etFindQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runFind(binding.etFindQuery.text.toString())
                true
            } else false
        }
        binding.btnFindNext.setOnClickListener { stepMatch(1) }
        binding.btnFindPrev.setOnClickListener { stepMatch(-1) }
    }

    private fun startWordSelection(pageIndex: Int, nx: Float, ny: Float) {
        val te = textEngine
        if (te == null) {
            Toast.makeText(this, "Indexing text… try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val words = te.getWordsForPage(pageIndex)
            if (words.isEmpty()) {
                Toast.makeText(this@ReaderActivity, "No selectable text on this page", Toast.LENGTH_SHORT).show()
                return@launch
            }
            var bestIdx = 0
            var bestDist = Float.MAX_VALUE
            for (i in words.indices) {
                val r = words[i].rect
                val dx = r.centerX() - nx
                val dy = (r.centerY() - ny) * 1.4f
                val d = dx * dx + dy * dy
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            selPageIdx = pageIndex
            selText = words[bestIdx].text
            selLineRects = listOf(RectF(words[bestIdx].rect))
            selNoteAnchor = words[bestIdx].rect.right.coerceIn(0.1f, 0.9f) to words[bestIdx].rect.top.coerceIn(0.1f, 0.9f)
            pageAdapter?.setWordSelection(pageIndex, words, bestIdx, bestIdx)
            binding.selectionActionBar.visibility = View.VISIBLE
        }
    }

    private fun clearActiveSelection() {
        selPageIdx = -1
        selText = ""
        selLineRects = emptyList()
        pageAdapter?.clearSelection()
        binding.selectionActionBar.visibility = View.GONE
    }

    private fun updatePagePillPosition(pageIndex: Int, expanded: Boolean) {
        val total = renderEngine?.pageCount ?: 1
        binding.tvPagePill.text = if (expanded) "${pageIndex + 1} / $total" else "${pageIndex + 1}"
        val containerH = binding.canvasContainer.height
        val pillH = binding.tvPagePill.height
        if (containerH > pillH + 24 && total > 1) {
            val frac = pageIndex.toFloat() / (total - 1).toFloat()
            val travel = (containerH - pillH - 24).toFloat()
            binding.tvPagePill.translationY = frac * travel
        }
    }

    private fun clearAllModes() {
        if (highlightActive) {
            highlightActive = false
            pageAdapter?.highlightMode = false
            binding.highlightPalette.visibility = View.GONE
            binding.ivToolHighlight.setColorFilter(getColor(R.color.text_primary))
            binding.tvToolHighlight.setTextColor(getColor(R.color.text_secondary))
        }
        if (commentModeActive) {
            commentModeActive = false
            pageAdapter?.commentPlacementMode = false
            binding.ivToolComment.setColorFilter(getColor(R.color.text_primary))
            binding.tvToolComment.setTextColor(getColor(R.color.text_secondary))
        }
        binding.tvModeHint.visibility = View.GONE
        binding.zoomLayout.interactionLocked = false
        clearActiveSelection()
    }

    private fun toggleHighlightMode() {
        val enable = !highlightActive
        clearAllModes()
        if (enable) {
            highlightActive = true
            pageAdapter?.highlightMode = true
            binding.zoomLayout.interactionLocked = true
            binding.highlightPalette.visibility = View.VISIBLE
            binding.ivToolHighlight.setColorFilter(getColor(R.color.accent_blue))
            binding.tvToolHighlight.setTextColor(getColor(R.color.accent_blue))
        }
    }

    private fun toggleCommentPlacementMode() {
        val enable = !commentModeActive
        clearAllModes()
        if (enable) {
            commentModeActive = true
            pageAdapter?.commentPlacementMode = true
            binding.zoomLayout.interactionLocked = true
            binding.tvModeHint.text = "Tap anywhere on the page to add comment"
            binding.tvModeHint.visibility = View.VISIBLE
            binding.ivToolComment.setColorFilter(getColor(R.color.accent_blue))
            binding.tvToolComment.setTextColor(getColor(R.color.accent_blue))
        } else {
            cancelCommentInput()
        }
    }

    private fun beginCommentInput(pageIndex: Int, nx: Float, ny: Float, snippet: String = "") {
        pendingCommentPos = Triple(pageIndex, nx, ny)
        pendingSnippet = snippet
        pageAdapter?.pendingNote = pendingCommentPos
        binding.tvModeHint.visibility = View.GONE
        binding.bottomBar.visibility = View.GONE
        binding.commentInputBar.visibility = View.VISIBLE
        binding.etCommentInput.text?.clear()
        binding.etCommentInput.requestFocus()
        showKeyboard(binding.etCommentInput)
    }

    private fun savePendingComment() {
        val pos = pendingCommentPos ?: return
        val text = binding.etCommentInput.text.toString().trim()
        if (text.isNotEmpty() && fileHash.isNotEmpty()) {
            val label = if (pendingSnippet.isNotBlank()) pendingSnippet else "Comment (Page ${pos.first + 1})"
            lifecycleScope.launch {
                repo.insertAnnotation(
                    AnnotationEntity(
                        fileHash = fileHash,
                        pageIndex = pos.first,
                        left = pos.second, top = pos.third,
                        right = pos.second + 0.05f, bottom = pos.third + 0.05f,
                        colorHex = "#FFD60A",
                        snippet = label,
                        note = text,
                        isStickyNote = true
                    )
                )
            }
            Toast.makeText(this, "Comment saved", Toast.LENGTH_SHORT).show()
        }
        cancelCommentInput()
        clearAllModes()
    }

    private fun cancelCommentInput() {
        hideKeyboard(binding.etCommentInput)
        pendingCommentPos = null
        pendingSnippet = ""
        pageAdapter?.pendingNote = null
        binding.commentInputBar.visibility = View.GONE
        binding.bottomBar.visibility = View.VISIBLE
    }

    private fun openMenuSheet() {
        ReaderMenuBottomSheet(
            docTitle = docDisplayName,
            docMeta = docMeta,
            isStarred = isStarred,
            isCurrentPageBookmarked = bookmarks.any { it.pageIndex == currentPage },
            onToggleStar = {
                isStarred = !isStarred
                lifecycleScope.launch { repo.setStarred(fileHash, isStarred) }
            },
            onViewSettings = { showReadingModeDialog() },
            onPages = { showJumpToPageDialog() },
            onBookmarksAndToc = { openIndexSheet(0) },
            onCommentList = { openIndexSheet(2) },
            onToggleBookmark = { toggleCurrentBookmark() }
        ).show(supportFragmentManager, "menu")
    }

    private fun openIndexSheet(tab: Int) {
        IndexBottomSheet(
            initialTab = tab,
            currentPageBookmarked = bookmarks.any { it.pageIndex == currentPage },
            tocTree = tocTree,
            bookmarks = bookmarks,
            annotations = annotations,
            onBackToMenu = { openMenuSheet() },
            onToggleCurrentBookmark = { toggleCurrentBookmark() },
            onJumpToPage = { jumpToPage(it) },
            onDeleteBookmark = { bm -> lifecycleScope.launch { repo.deleteBookmark(bm.id) } },
            onDeleteAnnotation = { ann -> lifecycleScope.launch { repo.deleteAnnotation(ann.id) } }
        ).show(supportFragmentManager, "index")
    }

    private fun cycleReadingMode() {
        readingMode = readingMode.next()
        pageAdapter?.readingMode = readingMode
        Toast.makeText(this, readingMode.label, Toast.LENGTH_SHORT).show()
    }

    private fun showReadingModeDialog() {
        val modes = ReadingMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val checked = modes.indexOf(readingMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("View settings")
            .setSingleChoiceItems(labels, checked) { dialog, idx ->
                readingMode = modes[idx]
                pageAdapter?.readingMode = readingMode
                dialog.dismiss()
            }
            .show()
    }

    private fun showJumpToPageDialog() {
        val total = renderEngine?.pageCount ?: return
        val input = EditText(this).apply {
            hint = "1 – $total"
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Go to page (1 – $total)")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                val p = input.text.toString().toIntOrNull()
                if (p != null) jumpToPage((p - 1).coerceIn(0, total - 1))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleCurrentBookmark() {
        if (fileHash.isEmpty()) return
        lifecycleScope.launch {
            val added = repo.toggleBookmark(fileHash, currentPage)
            Toast.makeText(
                this@ReaderActivity,
                if (added) "Bookmarked Page ${currentPage + 1}" else "Bookmark removed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun shareCurrentPdf() {
        val uri = pdfUri ?: return
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share PDF"))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not share this PDF", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runFind(query: String) {
        val te = textEngine
        if (te == null) {
            Toast.makeText(this, "Indexing document… try again shortly", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            binding.tvMatchCount.text = "…"
            searchMatches = te.search(query)
            if (searchMatches.isEmpty()) {
                currentMatchIdx = -1
                binding.tvMatchCount.text = "0"
                pageAdapter?.setSearchMatches(emptyList(), -1)
            } else {
                currentMatchIdx = 0
                updateSearchDisplay()
            }
        }
    }

    private fun stepMatch(delta: Int) {
        if (searchMatches.isEmpty()) return
        currentMatchIdx = (currentMatchIdx + delta + searchMatches.size) % searchMatches.size
        updateSearchDisplay()
    }

    private fun updateSearchDisplay() {
        binding.tvMatchCount.text = "${currentMatchIdx + 1}/${searchMatches.size}"
        pageAdapter?.setSearchMatches(searchMatches, currentMatchIdx)
        jumpToPage(searchMatches[currentMatchIdx].pageIndex)
    }

    private fun createHighlight(pageIndex: Int, rect: RectF) {
        if (fileHash.isEmpty()) return
        lifecycleScope.launch {
            val extracted = textEngine?.extractSnippetInRect(pageIndex, rect).orEmpty()
            repo.insertAnnotation(
                AnnotationEntity(
                    fileHash = fileHash,
                    pageIndex = pageIndex,
                    left = rect.left, top = rect.top, right = rect.right, bottom = rect.bottom,
                    colorHex = activeColorHex,
                    snippet = extracted
                )
            )
        }
    }

    private fun showAnnotationDialog(ann: AnnotationEntity) {
        val input = EditText(this).apply {
            setText(ann.note)
            hint = "Add or edit comment…"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle(if (ann.snippet.isNotBlank()) ann.snippet.take(60) else "Comment")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                lifecycleScope.launch { repo.updateAnnotation(ann.copy(note = input.text.toString().trim())) }
            }
            .setNeutralButton("Delete") { _, _ ->
                lifecycleScope.launch { repo.deleteAnnotation(ann.id) }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun jumpToPage(pageIndex: Int) {
        val max = (renderEngine?.pageCount ?: 1) - 1
        val safe = pageIndex.coerceIn(0, max.coerceAtLeast(0))
        currentPage = safe
        (binding.rvPages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(safe, 0)
        updatePagePillPosition(safe, false)
        updateBookmarkIcon()
    }

    private fun updateBookmarkIcon() {
        val bookmarked = bookmarks.any { it.pageIndex == currentPage }
        binding.ivToolBookmark.setImageResource(
            if (bookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark_outline
        )
        binding.ivToolBookmark.setColorFilter(
            getColor(if (bookmarked) R.color.accent_blue else R.color.text_primary)
        )
    }

    private fun showKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun resolveDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: "Document.pdf"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Document.pdf"
    }

    override fun onPause() {
        super.onPause()
        if (fileHash.isNotEmpty()) {
            val savedPage = currentPage
            lifecycleScope.launch { repo.saveProgress(fileHash, savedPage) }
        }
    }

    override fun onDestroy() {
        textEngine?.close()
        renderEngine?.close()
        super.onDestroy()
    }
}
