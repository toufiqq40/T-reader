package com.treader.pdf.ui.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.databinding.ActivityReaderBinding
import com.treader.pdf.pdf.FileHasher
import com.treader.pdf.pdf.PdfIndexCache
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.PdfTextEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.SearchMatch
import com.treader.pdf.pdf.TocNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity(), ReaderSheetHost {

    private lateinit var binding: ActivityReaderBinding
    private val app by lazy { application as TReaderApp }
    private val repo by lazy { app.repository }

    private var pdfUri: Uri? = null
    private var loadJob: Job? = null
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
    private var barsVisible = true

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

        handleIntent(intent)
        setupControls()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        if (fileHash.isNotEmpty()) {
            val savedPage = currentPage
            lifecycleScope.launch { repo.saveProgress(fileHash, savedPage) }
        }
    }

    private fun toggleBars() {
        if (highlightActive || commentModeActive || binding.findBar.visibility == View.VISIBLE || binding.commentInputBar.visibility == View.VISIBLE) {
            return
        }
        barsVisible = !barsVisible
        if (barsVisible) {
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            binding.topBar.animate().alpha(1f).translationY(0f).setDuration(180L).start()
            binding.bottomBar.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else {
            binding.topBar.animate().alpha(0f).translationY(-binding.topBar.height.toFloat()).setDuration(180L)
                .withEndAction { if (!barsVisible) binding.topBar.visibility = View.GONE }
                .start()
            binding.bottomBar.animate().alpha(0f).translationY(binding.bottomBar.height.toFloat()).setDuration(180L)
                .withEndAction { if (!barsVisible) binding.bottomBar.visibility = View.GONE }
                .start()
        }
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

    /** Drops everything belonging to the previously open document. */
    private fun releaseDocument() {
        loadJob?.cancel()
        supportFragmentManager.fragments.filterIsInstance<DialogFragment>()
            .forEach { it.dismissAllowingStateLoss() }
        if (pageAdapter != null) {
            clearAllModes()
            binding.findBar.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
        }
        binding.rvPages.adapter = null
        pageAdapter = null
        renderEngine?.close()
        renderEngine = null
        textEngine?.close()
        textEngine = null
        fileHash = ""
        currentPage = 0
        tocTree = emptyList()
        bookmarks = emptyList()
        annotations = emptyList()
        searchMatches = emptyList()
        currentMatchIdx = -1
        binding.tvMatchCount.text = ""
        binding.indexProgressGroup.visibility = View.GONE
    }

    private fun loadPdf(uri: Uri) {
        releaseDocument()
        binding.loadingOverlay.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            var opened: PdfRenderEngine? = null
            try {
                // coroutineScope lets the catch below handle a failure in either task
                val (hash, size) = coroutineScope {
                    val hashTask = async { FileHasher.computeFingerprint(this@ReaderActivity, uri) }
                    val engineTask = async {
                        PdfRenderEngine.open(this@ReaderActivity, uri).also { opened = it }
                    }
                    engineTask.await()
                    hashTask.await()
                }
                val engine = opened ?: error("Cannot open PDF")
                renderEngine = engine
                fileHash = hash

                val displayName = resolveDisplayName(uri)
                docDisplayName = displayName.removeSuffix(".pdf").removeSuffix(".PDF")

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
                // Cancelled together with loadJob, so old renders never outlive their document
                val renderScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
                val adapter = PdfPageAdapter(
                    engine = engine,
                    scope = renderScope,
                    baseWidth = screenW,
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
                    onCommentMoved = { ann, nx, ny ->
                        lifecycleScope.launch {
                            repo.updateAnnotation(ann.copy(left = nx, top = ny, right = nx + 0.05f, bottom = ny + 0.05f))
                        }
                    },
                    onPendingNoteMoved = { pageIdx, nx, ny ->
                        pendingCommentPos = Triple(pageIdx, nx, ny)
                    },
                    onAnnotationTapped = { ann -> showAnnotationDialog(ann) },
                    onSingleTapCanvas = { toggleBars() },
                    onLinkTap = { pageIdx, nx, ny -> followLink(pageIdx, nx, ny) },
                    zoomScale = { binding.zoomLayout.scaleFactor }
                ).also { it.readingMode = readingMode }

                pageAdapter = adapter
                binding.rvPages.layoutManager = LinearLayoutManager(this@ReaderActivity)
                binding.rvPages.itemAnimator = null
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

                // Load persistent cached index instantly OR index once in background with circular % ring!
                launch {
                    try {
                        loadOrBuildIndex(uri, hash)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        binding.indexProgressGroup.visibility = View.GONE
                    } catch (_: OutOfMemoryError) {
                        binding.indexProgressGroup.visibility = View.GONE
                    }
                }
            } catch (e: CancellationException) {
                if (renderEngine !== opened) opened?.close()
                throw e
            } catch (e: Exception) {
                showOpenError(opened, e.message)
            } catch (e: OutOfMemoryError) {
                showOpenError(opened, "Not enough memory")
            }
        }
    }

    private fun showOpenError(opened: PdfRenderEngine?, message: String?) {
        if (renderEngine !== opened) opened?.close()
        binding.loadingOverlay.visibility = View.GONE
        Toast.makeText(this, "Could not open PDF: $message", Toast.LENGTH_LONG).show()
        finish()
    }

    private suspend fun loadOrBuildIndex(uri: Uri, hash: String) {
        val cached = PdfIndexCache.load(this, hash)
        if (cached != null) {
            tocTree = cached.tocTree
            textEngine = PdfTextEngine.fromCache(cached)
            binding.indexProgressGroup.visibility = View.GONE
            return
        }

        // First time opening this PDF: show circular % ring in top bar while indexing once
        binding.progressIndexCircle.progress = 0
        binding.tvIndexPercent.text = "0%"
        binding.indexProgressGroup.alpha = 1f
        binding.indexProgressGroup.visibility = View.VISIBLE

        val te = PdfTextEngine.open(this, uri)
        if (te == null) {
            binding.indexProgressGroup.visibility = View.GONE
            return
        }
        textEngine = te

        // A broken outline must not stop text indexing
        val toc = try {
            te.extractTocTree()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        tocTree = toc

        val wordsMap = te.buildFullIndex { pct ->
            runOnUiThread {
                binding.progressIndexCircle.progress = pct
                binding.tvIndexPercent.text = "$pct%"
            }
        }
        PdfIndexCache.save(this, hash, te.pageCount, toc, wordsMap, te.allLinks())

        binding.indexProgressGroup.animate()
            .alpha(0f)
            .setDuration(250L)
            .withEndAction {
                binding.indexProgressGroup.visibility = View.GONE
                binding.indexProgressGroup.alpha = 1f
            }
            .start()
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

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
        binding.zoomLayout.onZoomSettled = { scale ->
            pageAdapter?.updateZoomResolution(scale)
        }
        binding.zoomLayout.onVerticalOverflow = { dy ->
            binding.rvPages.scrollBy(0, dy)
        }
        binding.zoomLayout.onVerticalFling = { vy ->
            binding.rvPages.fling(0, vy)
        }
        binding.zoomLayout.onTransform = {
            for (i in 0 until binding.rvPages.childCount) {
                (binding.rvPages.getChildAt(i) as? ViewGroup)?.getChildAt(0)?.invalidate()
            }
        }
        binding.tvZoomReset.setOnClickListener { binding.zoomLayout.resetZoom() }

        binding.rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isDraggingPagePill) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val pos = currentVisiblePage(rv, lm, dy)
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
            val margin = (v.layoutParams as ViewGroup.MarginLayoutParams).topMargin
            val travel = (binding.canvasContainer.height - v.height - 2 * margin).coerceAtLeast(1)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingPagePill = true
                    updatePagePillPosition(currentPage, true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // rawY is a screen coordinate, so compare with the container's screen position
                    val location = IntArray(2)
                    binding.canvasContainer.getLocationOnScreen(location)
                    val y = (ev.rawY - location[1] - margin - v.height / 2f).coerceIn(0f, travel.toFloat())
                    v.translationY = y
                    val target = (y / travel * (total - 1)).roundToInt().coerceIn(0, (total - 1).coerceAtLeast(0))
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
        binding.toolToc.setOnClickListener { openIndexSheet(0) }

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
                val createdAt = System.currentTimeMillis() // shared by all lines of one highlight
                lifecycleScope.launch {
                    for (lr in lines) {
                        repo.insertAnnotation(
                            AnnotationEntity(
                                fileHash = fileHash,
                                pageIndex = page,
                                left = lr.left, top = lr.top, right = lr.right, bottom = lr.bottom,
                                colorHex = activeColorHex,
                                snippet = snippet,
                                createdAt = createdAt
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
        binding.btnCommentCancel.setOnClickListener { clearAllModes() }
        binding.btnCommentSend.setOnClickListener { savePendingComment() }

        // Find bar
        binding.btnFind.setOnClickListener {
            barsVisible = true
            binding.topBar.visibility = View.GONE
            binding.findBar.visibility = View.VISIBLE
            binding.etFindQuery.requestFocus()
            showKeyboard(binding.etFindQuery)
        }
        binding.btnFindClose.setOnClickListener {
            hideKeyboard(binding.etFindQuery)
            binding.findBar.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
            binding.topBar.alpha = 1f
            binding.topBar.translationY = 0f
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
            // Only words close to the finger; a long press on empty paper selects nothing
            val aspect = renderEngine?.getEstimatedAspect(pageIndex) ?: 1.414f
            val bestIdx = TextSelection.nearestWord(words, nx, ny, aspect, maxDistance = 0.06f)
            if (bestIdx < 0) return@launch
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

    /** The page covering most of the screen, not just the first one with a visible sliver. */
    private fun currentVisiblePage(rv: RecyclerView, lm: LinearLayoutManager, dy: Int): Int {
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0) return first
        if (dy > 0 && !rv.canScrollVertically(1)) return last
        var best = first
        var bestPx = 0
        for (i in first..last) {
            val child = lm.findViewByPosition(i) ?: continue
            val px = minOf(child.bottom, rv.height) - maxOf(child.top, 0)
            if (px > bestPx) {
                bestPx = px
                best = i
            }
        }
        return best
    }

    private fun updatePagePillPosition(pageIndex: Int, expanded: Boolean) {
        val total = renderEngine?.pageCount ?: 1
        binding.tvPagePill.text = if (expanded) "${pageIndex + 1} / $total" else "${pageIndex + 1}"
        val containerH = binding.canvasContainer.height
        val pillH = binding.tvPagePill.height
        val margin = (binding.tvPagePill.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        if (containerH > pillH + 2 * margin && total > 1) {
            val frac = pageIndex.toFloat() / (total - 1).toFloat()
            val travel = (containerH - pillH - 2 * margin).toFloat()
            binding.tvPagePill.translationY = frac * travel
        }
    }

    private fun clearAllModes() {
        if (pendingCommentPos != null) cancelCommentInput()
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
            barsVisible = true
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            binding.topBar.alpha = 1f; binding.topBar.translationY = 0f
            binding.bottomBar.alpha = 1f; binding.bottomBar.translationY = 0f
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
            barsVisible = true
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            binding.topBar.alpha = 1f; binding.topBar.translationY = 0f
            binding.bottomBar.alpha = 1f; binding.bottomBar.translationY = 0f
            commentModeActive = true
            pageAdapter?.commentPlacementMode = true
            binding.zoomLayout.interactionLocked = true
            binding.tvModeHint.text = "Tap to place or drag the yellow bubble"
            binding.tvModeHint.visibility = View.VISIBLE
            binding.ivToolComment.setColorFilter(getColor(R.color.accent_blue))
            binding.tvToolComment.setTextColor(getColor(R.color.accent_blue))
        }
    }

    private fun beginCommentInput(pageIndex: Int, nx: Float, ny: Float, snippet: String = "") {
        val alreadyTyping = pendingCommentPos != null
        pendingCommentPos = Triple(pageIndex, nx, ny)
        pendingSnippet = snippet
        pageAdapter?.pendingNote = pendingCommentPos
        binding.tvModeHint.text = "Drag bubble to adjust position"
        binding.tvModeHint.visibility = View.VISIBLE
        binding.bottomBar.visibility = View.GONE
        binding.commentInputBar.visibility = View.VISIBLE
        if (!alreadyTyping) binding.etCommentInput.text?.clear()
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
        binding.bottomBar.alpha = 1f; binding.bottomBar.translationY = 0f
    }

    private fun openMenuSheet() {
        ReaderMenuBottomSheet().show(supportFragmentManager, "menu")
    }

    private fun openIndexSheet(tab: Int) {
        IndexBottomSheet.newInstance(tab).show(supportFragmentManager, "index")
    }

    override val sheetTitle get() = docDisplayName
    override val sheetMeta get() = docMeta
    override val sheetStarred get() = isStarred
    override val sheetPageBookmarked get() = bookmarks.any { it.pageIndex == currentPage }
    override val sheetToc get() = tocTree
    override val sheetBookmarks get() = bookmarks
    override val sheetAnnotations get() = orderedAnnotations()

    override fun toggleStar() {
        isStarred = !isStarred
        val starred = isStarred
        lifecycleScope.launch { repo.setStarred(fileHash, starred) }
    }

    override fun showViewSettings() = showReadingModeDialog()
    override fun showPagePicker() = showJumpToPageDialog()
    override fun showIndex(tab: Int) = openIndexSheet(tab)
    override fun showMenu() = openMenuSheet()
    override fun toggleBookmark() = toggleCurrentBookmark()
    override fun goToPage(pageIndex: Int) = jumpToPage(pageIndex)
    override fun goToSection(pageIndex: Int, top: Float) = jumpToPage(pageIndex, top)

    override fun removeBookmark(bookmark: BookmarkEntity) {
        lifecycleScope.launch { repo.deleteBookmark(bookmark.id) }
    }

    /** All rows of the highlight that contains this annotation. */
    private fun groupOf(id: Long): List<AnnotationEntity> =
        TextSelection.groupHighlights(annotations).firstOrNull { g -> g.any { it.id == id } }.orEmpty()

    override fun removeAnnotation(annotation: AnnotationEntity) {
        val rows = groupOf(annotation.id)
        lifecycleScope.launch { rows.forEach { repo.deleteAnnotation(it.id) } }
    }

    override fun selectAnnotation(annotation: AnnotationEntity) {
        pageAdapter?.activeAnnotationId = annotation.id
        if (annotation.pageIndex != currentPage) jumpToPage(annotation.pageIndex)
    }

    override fun saveNote(annotation: AnnotationEntity, note: String) {
        val rows = groupOf(annotation.id)
        lifecycleScope.launch {
            rows.forEachIndexed { i, row -> repo.updateAnnotation(row.copy(note = if (i == 0) note else "")) }
        }
    }

    override fun changeColor(annotation: AnnotationEntity, hex: String) {
        val rows = groupOf(annotation.id)
        lifecycleScope.launch { rows.forEach { repo.updateAnnotation(it.copy(colorHex = hex)) } }
    }

    override fun annotationSheetClosed() {
        pageAdapter?.activeAnnotationId = -1L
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

    /** One entry per highlight or comment; the first row stands for the whole group. */
    private fun orderedAnnotations(): List<AnnotationEntity> {
        return TextSelection.groupHighlights(annotations)
            .map { g -> g.first().copy(note = g.firstOrNull { it.note.isNotBlank() }?.note.orEmpty()) }
            .sortedWith(compareBy<AnnotationEntity>({ it.pageIndex }, { it.top }, { it.left }))
    }

    private fun showAnnotationDialog(ann: AnnotationEntity) {
        AnnotationDetailBottomSheet.newInstance(groupOf(ann.id).firstOrNull()?.id ?: ann.id).show(supportFragmentManager, "annotation_detail")
    }

    private fun jumpToPage(pageIndex: Int, top: Float = 0f) {
        val max = (renderEngine?.pageCount ?: 1) - 1
        val safe = pageIndex.coerceIn(0, max.coerceAtLeast(0))
        currentPage = safe
        // Scroll so that the wanted height on the page lands near the top of the screen
        val pageHeight = binding.rvPages.width * (renderEngine?.getEstimatedAspect(safe) ?: 1.414f)
        val offset = if (top > 0f) -(top * pageHeight).toInt() + (24 * resources.displayMetrics.density).toInt() else 0
        (binding.rvPages.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(safe, offset.coerceAtMost(0))
        updatePagePillPosition(safe, false)
        updateBookmarkIcon()
    }

    /** Follows a PDF link, or a printed contents line that matches the PDF's outline. */
    private fun followLink(pageIndex: Int, nx: Float, ny: Float): Boolean {
        val te = textEngine ?: return false
        val links = te.linksIfReady(pageIndex)
        if (links == null) {
            // Not indexed yet: read this page now, so the next tap is instant
            lifecycleScope.launch {
                te.getLinksForPage(pageIndex).firstOrNull { it.rect.contains(nx, ny) }
                    ?.let { jumpToPage(it.targetPage, it.targetTop) }
            }
            return false
        }
        val pad = 0.008f
        val link = links.firstOrNull {
            nx >= it.rect.left - pad && nx <= it.rect.right + pad &&
                ny >= it.rect.top - pad / 2 && ny <= it.rect.bottom + pad / 2
        }
        if (link != null) {
            jumpToPage(link.targetPage, link.targetTop)
            return true
        }
        val words = te.wordsIfReady(pageIndex)
        val hit = words.firstOrNull { ny >= it.rect.top && ny <= it.rect.bottom } ?: return false
        val line = words.filter { abs(it.rect.centerY() - hit.rect.centerY()) < hit.rect.height() / 2 }
            .joinToString(" ") { it.text }
        // Contents entries end with a page number
        if (!line.trim().matches(Regex(".*[\\s.\u2026]\\d{1,4}"))) return false
        val wanted = titleKey(line.trim().replace(Regex("[\\s.\u2026]*\\d{1,4}$"), ""))
        if (wanted.length < 4) return false
        val node = findTocNode(tocTree, wanted) ?: return false
        if (node.pageIndex == pageIndex) return false
        jumpToPage(node.pageIndex, node.top)
        return true
    }

    /** Title without numbering, dots or case, for comparing. */
    private fun titleKey(title: String): String = title
        .replace(Regex("^\\s*(chapter\\s+)?[\\d.]+\\s*", RegexOption.IGNORE_CASE), "")
        .filter { it.isLetterOrDigit() }
        .lowercase(Locale.ROOT)

    private fun findTocNode(nodes: List<TocNode>, key: String): TocNode? {
        for (node in nodes) {
            if (titleKey(node.title) == key) return node
            findTocNode(node.children, key)?.let { return it }
        }
        return null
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

    override fun onDestroy() {
        textEngine?.close()
        renderEngine?.close()
        super.onDestroy()
    }
}
