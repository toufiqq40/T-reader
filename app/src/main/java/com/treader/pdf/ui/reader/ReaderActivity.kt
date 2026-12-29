package com.treader.pdf.ui.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.databinding.ActivityReaderBinding
import com.treader.pdf.office.OfficeConverter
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
    private var currentZoomPct = 100
    private var activeColorHex = "#FFEA00"
    private var opacityPct = 60
    private var barsVisible = true

    private var highlightActive = false
    private var commentModeActive = false
    private var isDraggingPagePill = false
    private var findJob: Job? = null

    // Page pill: fully visible while interacting, then after ~2s idle it slides mostly
    // off-screen leaving a faint peek tab. The peek is still tappable: a tap opens the
    // Go-to-page box instead of scrubbing (a drag beyond touch slop still scrubs).
    private var pillPeeking = false
    private var goDialog: AlertDialog? = null
    private var thumbStripAdapter: ThumbStripAdapter? = null
    private val thumbWidthPx = 220
    private var docsAdapter: DocsThumbAdapter? = null
    private val docsThumbWidthPx = 360
    private val hidePagePillRunnable = Runnable { hidePagePill() }

    private var pendingCommentPos: Triple<Int, Float, Float>? = null
    private var pendingSnippet: String = ""

    private var selPageIdx: Int = -1
    private var selText: String = ""
    private var selLineRects: List<RectF> = emptyList()
    private var selNoteAnchor: Pair<Float, Float> = 0.85f to 0.2f
    // Top-centre of the first selected line (normalized), used to anchor the floating popup
    private var selAnchorNorm: Pair<Float, Float>? = null
    private var selectionDragInProgress = false
    private val selBarPositionRunnable = Runnable { layoutSelectionBar() }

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

    override fun onBackPressed() {
        if (binding.docsView.visibility == View.VISIBLE) {
            hideDocsView()
            return
        }
        super.onBackPressed()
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
            showPagePill()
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
            Toast.makeText(this, "No document file provided", Toast.LENGTH_SHORT).show()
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
        binding.tvPagePill.removeCallbacks(hidePagePillRunnable)
    }

    private fun loadPdf(uri: Uri) {
        releaseDocument()
        binding.loadingOverlay.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            var opened: PdfRenderEngine? = null
            try {
                val (hash, size) = FileHasher.computeFingerprint(this@ReaderActivity, uri)
                val officeKind = OfficeConverter.kindOf(this@ReaderActivity, uri)
                val effectiveUri = if (officeKind == null) {
                    uri
                } else {
                    binding.tvLoadingText.text = "Converting document…"
                    val converted = OfficeConverter.ensureConvertedPdf(
                        this@ReaderActivity, uri, hash, officeKind
                    ) ?: error("Could not convert this document")
                    binding.tvLoadingText.text = "Opening…"
                    Uri.fromFile(converted)
                }
                opened = PdfRenderEngine.open(this@ReaderActivity, effectiveUri)
                val engine = opened ?: error("Cannot open document")
                renderEngine = engine
                fileHash = hash

                val displayName = resolveDisplayName(uri)
                docDisplayName = displayName.removeSuffix(".pdf").removeSuffix(".PDF")
                    .removeSuffix(".docx").removeSuffix(".DOCX")
                    .removeSuffix(".pptx").removeSuffix(".PPTX")

                val doc = repo.registerOpenedDocument(
                    hash = hash,
                    displayName = displayName,
                    uri = uri.toString(),
                    fileSize = size,
                    pageCount = engine.pageCount
                )
                isStarred = doc.isStarred
                val dateStr = SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(doc.lastOpenedAt))
                docMeta = "${OfficeConverter.labelFor(officeKind)} • $dateStr"

                val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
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
                        selAnchorNorm = lines.firstOrNull()?.let { ((it.left + it.right) / 2f) to it.top }
                        showSelectionBar()
                    },
                    onSelectionCleared = { clearActiveSelection() },
                    onCommentPlaced = { pageIdx, nx, ny -> beginCommentInput(pageIdx, nx, ny) },
                    onCommentMoved = { ann, nx, ny ->
                        lifecycleScope.launch {
                            repo.updateAnnotation(
                                ann.copy(
                                    left = nx, top = ny,
                                    right = (nx + 0.05f).coerceAtMost(1f),
                                    bottom = (ny + 0.05f).coerceAtMost(1f)
                                )
                            )
                        }
                    },
                    onPendingNoteMoved = { pageIdx, nx, ny ->
                        pendingCommentPos = Triple(pageIdx, nx, ny)
                    },
                    onAnnotationTapped = { ann -> showAnnotationDialog(ann) },
                    onSingleTapCanvas = { toggleBars() },
                    onLinkTap = { pageIdx, nx, ny -> followLink(pageIdx, nx, ny) },
                    zoomScale = { binding.zoomLayout.scaleFactor },
                    onSelectionDragStateChanged = { dragging ->
                        selectionDragInProgress = dragging
                        if (dragging) hideSelectionBar() else showSelectionBar()
                    }
                ).also { it.readingMode = readingMode }

                pageAdapter = adapter
                binding.rvPages.layoutManager = LinearLayoutManager(this@ReaderActivity)
                binding.rvPages.itemAnimator = null
                binding.rvPages.setItemViewCacheSize(4)
                binding.rvPages.adapter = adapter

                currentPage = doc.lastPage.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
                binding.rvPages.scrollToPosition(currentPage)
                binding.tvPagePill.post {
                    updatePagePillPosition(currentPage, false)
                    showPagePill()
                }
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
                launch { PdfRenderEngine.renderThumbnailIfNeeded(this@ReaderActivity, effectiveUri, hash) }

                // Load persistent cached index instantly OR index once in background with circular % ring!
                launch {
                    try {
                        loadOrBuildIndex(effectiveUri, hash)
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
        Toast.makeText(this, "Could not open document: $message", Toast.LENGTH_LONG).show()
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
        binding.btnDocsClose.setOnClickListener { hideDocsView() }

        binding.zoomLayout.isRecyclerScrolling = {
            binding.rvPages.scrollState != RecyclerView.SCROLL_STATE_IDLE
        }
        binding.zoomLayout.onZoomChanged = { scale ->
            currentZoomPct = (scale * 100).toInt()
            pokePagePill()
            if (selPageIdx >= 0) positionSelectionBar()
        }
        // Any pan/pinch/fling movement shows the page pill immediately
        binding.zoomLayout.onUserInteracted = { pokePagePill() }
        binding.zoomLayout.onZoomSettled = { scale ->
            pageAdapter?.updateZoomResolution(scale)
        }
        binding.zoomLayout.onVerticalOverflow = { dy ->
            binding.rvPages.scrollBy(0, dy)
        }
        binding.zoomLayout.onVerticalFling = { vy ->
            binding.rvPages.fling(0, vy)
        }

        binding.rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) pokePagePill()
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !isDraggingPagePill) schedulePagePillHide()
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!isDraggingPagePill) pokePagePill()
                if (isDraggingPagePill) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val pos = currentVisiblePage(rv, lm, dy)
                if (pos >= 0) {
                    val pageChanged = pos != currentPage
                    currentPage = pos
                    updatePagePillPosition(pos, false)
                    updateBookmarkIcon()
                    if (pageChanged) showPagePill()
                    if (selPageIdx >= 0) positionSelectionBar()
                }
            }
        })

        // Right-edge page number pill: tap opens the Go-to-page box; dragging it scrubs
        // through pages. It auto-hides (peek tab) after 2s idle — see showPagePill().
        val pillTouchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var pillDownRawY = 0f
        var pillDownTime = 0L
        var pillStartTranslationY = 0f
        var pillScrubbing = false
        binding.tvPagePill.setOnTouchListener { v, ev ->
            val total = renderEngine?.pageCount ?: 1
            val margin = (v.layoutParams as ViewGroup.MarginLayoutParams).topMargin
            val travel = (binding.canvasContainer.height - v.height - 2 * margin).coerceAtLeast(1)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingPagePill = true
                    pillScrubbing = false
                    pillDownRawY = ev.rawY
                    pillDownTime = ev.eventTime
                    // Expand the peek tab instantly and show the "current / total" form
                    binding.tvPagePill.removeCallbacks(hidePagePillRunnable)
                    pillPeeking = false
                    v.animate().cancel()
                    v.alpha = 1f
                    v.translationX = 0f
                    updatePagePillPosition(currentPage, true)
                    pillStartTranslationY = v.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dyRaw = ev.rawY - pillDownRawY
                    if (!pillScrubbing && kotlin.math.abs(dyRaw) > pillTouchSlop) pillScrubbing = true
                    if (pillScrubbing) {
                        // Move relative to the grab point (the old code snapped the pill
                        // centre to the finger on the first move).
                        val y = (pillStartTranslationY + dyRaw).coerceIn(0f, travel.toFloat())
                        v.translationY = y
                        val target = (y / travel * (total - 1)).roundToInt().coerceIn(0, (total - 1).coerceAtLeast(0))
                        if (binding.tvPagePill.text.toString() != "${target + 1} / $total") {
                            // keep the expanded "x / total" form while scrubbing
                            binding.tvPagePill.text = "${target + 1} / $total"
                        }
                        if (target != currentPage) {
                            currentPage = target
                            (binding.rvPages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(target, 0)
                            updateBookmarkIcon()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingPagePill = false
                    val wasTap = !pillScrubbing &&
                        ev.actionMasked == MotionEvent.ACTION_UP &&
                        ev.eventTime - pillDownTime < 500L &&
                        kotlin.math.abs(ev.rawY - pillDownRawY) <= pillTouchSlop
                    updatePagePillPosition(currentPage, false)
                    if (wasTap) {
                        // Tap (even on the peek tab): open the Go-to-page box. The hide
                        // timer restarts when the dialog is dismissed.
                        showJumpToPageDialog()
                    } else {
                        schedulePagePillHide()
                    }
                    true
                }
                else -> false
            }
        }

        var lastCanvasWidth = 0
        binding.canvasContainer.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l
            if (w > 0 && lastCanvasWidth != 0 && kotlin.math.abs(w - lastCanvasWidth) > 2) {
                // Post: notifying the adapter from inside a layout pass is asking for trouble.
                binding.rvPages.post {
                    pageAdapter?.refreshForSize()
                    updatePagePillPosition(currentPage, false)
                    if (selPageIdx >= 0) positionSelectionBar()
                }
            }
            if (w > 0) lastCanvasWidth = w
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
                val rows = lines.map { lr ->
                    AnnotationEntity(
                        fileHash = fileHash,
                        pageIndex = page,
                        left = lr.left, top = lr.top, right = lr.right, bottom = lr.bottom,
                        colorHex = activeColorHex,
                        snippet = snippet,
                        createdAt = createdAt
                    )
                }
                lifecycleScope.launch {
                    repo.insertAnnotations(rows)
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
        binding.btnSelCloseIcon.setOnClickListener { clearActiveSelection() }
        binding.btnSelHighlightIcon.setOnClickListener { binding.btnSelHighlight.performClick() }
        binding.btnSelCopyIcon.setOnClickListener { binding.btnSelCopy.performClick() }
        binding.btnSelNoteIcon.setOnClickListener { binding.btnSelNote.performClick() }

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
            selAnchorNorm = words[bestIdx].rect.centerX() to words[bestIdx].rect.top
            pageAdapter?.setWordSelection(pageIndex, words, bestIdx, bestIdx)
            showSelectionBar()
        }
    }

    private fun clearActiveSelection() {
        selPageIdx = -1
        selText = ""
        selLineRects = emptyList()
        selAnchorNorm = null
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

    /** Any scroll/pan/zoom movement: show the pill right away, push its hide timer out. */
    private fun pokePagePill() {
        if (pillPeeking) showPagePill() else schedulePagePillHide()
    }

    /** Shows the page pill fully and (re)starts its 2-second auto-hide timer. */
    private fun showPagePill() {
        val pill = binding.tvPagePill
        pill.removeCallbacks(hidePagePillRunnable)
        if (!pillPeeking) {
            // Already fully visible (or already animating back): just push the timer out.
            schedulePagePillHide()
            return
        }
        pillPeeking = false
        pill.visibility = View.VISIBLE
        pill.elevation = 6f * resources.displayMetrics.density
        pill.animate().alpha(1f).translationX(0f).setDuration(180L).start()
        schedulePagePillHide()
    }

    private fun schedulePagePillHide() {
        if (!::binding.isInitialized) return
        val pill = binding.tvPagePill
        pill.removeCallbacks(hidePagePillRunnable)
        pill.postDelayed(hidePagePillRunnable, 2000L)
    }

    /** Fades the pill out completely — no alpha ghost, no elevation shadow left behind. */
    private fun hidePagePill() {
        val pill = binding.tvPagePill
        pillPeeking = true
        pill.elevation = 0f
        val peekShift = (pill.width * 0.55f).coerceAtLeast(0f)
        pill.animate().alpha(0f).translationX(peekShift).setDuration(220L)
            .withEndAction { if (pillPeeking) pill.visibility = View.INVISIBLE }
            .start()
    }

    // ---- Floating selection popup (anchored above the selected text, Acrobat-style) ----

    private fun showSelectionBar() {
        if (selectionDragInProgress || selPageIdx < 0 || selLineRects.isEmpty()) return
        binding.selectionActionBar.visibility = View.VISIBLE
        positionSelectionBar()
    }

    private fun hideSelectionBar() {
        binding.selectionActionBar.visibility = View.GONE
    }

    /**
     * Schedules popup placement on the next frame (coalesced: repeated calls, e.g. during
     * scroll/zoom, replace the pending placement instead of piling up).
     */
    private fun positionSelectionBar() {
        if (selectionDragInProgress || selPageIdx < 0 || selAnchorNorm == null) return
        val bar = binding.selectionActionBar
        bar.removeCallbacks(selBarPositionRunnable)
        bar.post(selBarPositionRunnable)
    }

    /** Places the popup just above the first selected line, or below it if there is no room. */
    private fun layoutSelectionBar() {
        if (selectionDragInProgress || selPageIdx < 0) return
        val anchor = selAnchorNorm ?: return
        val bar = binding.selectionActionBar
        val screen = pageAdapter?.selectionAnchorScreen(selPageIdx, anchor.first, anchor.second)
        if (screen == null) {
            // Selection page scrolled off / recycled: hide until it is attached again
            // (the scroll listener repositions when it returns).
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val bw = bar.width
        val bh = bar.height
        if (bw <= 0 || bh <= 0) {
            bar.post(selBarPositionRunnable)
            return
        }
        val containerLoc = IntArray(2)
        binding.canvasContainer.getLocationOnScreen(containerLoc)
        val dp = resources.displayMetrics.density
        val anchorRelX = screen.first - containerLoc[0]
        val anchorRelY = screen.second - containerLoc[1]
        val maxX = (binding.canvasContainer.width - bw - 8f * dp).coerceAtLeast(8f * dp)
        bar.translationX = (anchorRelX - bw / 2f).coerceIn(8f * dp, maxX)
        var y = anchorRelY - bh - 18f * dp
        if (y < 8f * dp) y = anchorRelY + 30f * dp
        val maxY = (binding.canvasContainer.height - bh - 8f * dp).coerceAtLeast(8f * dp)
        bar.translationY = y.coerceIn(8f * dp, maxY)
    }

    private fun updatePagePillPosition(pageIndex: Int, expanded: Boolean) {
        val total = renderEngine?.pageCount ?: 1
        val newText = if (expanded) "${pageIndex + 1} / $total" else "${pageIndex + 1}"
        if (binding.tvPagePill.text.toString() != newText) binding.tvPagePill.text = newText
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
                        right = (pos.second + 0.05f).coerceAtMost(1f),
                        bottom = (pos.third + 0.05f).coerceAtMost(1f),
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

    override val sheetZoomPercent: Int get() = currentZoomPct

    override fun resetZoom() {
        binding.zoomLayout.resetZoom()
    }

    override fun showViewSettings() = showReadingModeDialog()
    override fun showThumbnails() = showDocsView()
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

    // ---- Go-to-page (Adobe-style dialog + thumbnail strip) ----

    private fun showJumpToPageDialog() {
        val total = renderEngine?.pageCount ?: return
        if (total <= 0) return
        val view = layoutInflater.inflate(R.layout.dialog_go_to_page, null)
        val input = view.findViewById<EditText>(R.id.etGoPage)
        view.findViewById<TextView>(R.id.tvGoRange).text = "1 - $total"
        input.setText((currentPage + 1).toString())
        input.setSelection(input.text.length)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        goDialog = dialog
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun go() {
            val page = input.text.toString().trim().toIntOrNull()
            if (page == null || page !in 1..total) {
                input.error = "Enter a page between 1 and $total"
                return
            }
            dialog.dismiss()
            jumpToPage(page - 1)
            showPagePill()
        }
        view.findViewById<View>(R.id.btnGoOk).setOnClickListener { go() }
        view.findViewById<View>(R.id.btnGoCancel).setOnClickListener { dialog.dismiss() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                go()
                true
            } else false
        }
        dialog.setOnDismissListener {
            goDialog = null
            hideThumbStrip()
            schedulePagePillHide()
        }
        showThumbStrip(total)
        dialog.show()
        input.post {
            input.requestFocus()
            input.selectAll()
            showKeyboard(input)
        }
    }

    /** Slides in the Adobe-style thumbnail rail under the top bar, centred on the page. */
    private fun showThumbStrip(total: Int) {
        val rv = binding.rvThumbStrip
        if (thumbStripAdapter == null || thumbStripAdapter?.pageCount != total) {
            rv.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            thumbStripAdapter = ThumbStripAdapter(total)
            rv.adapter = thumbStripAdapter
        }
        rv.visibility = View.VISIBLE
        rv.post {
            val lm = rv.layoutManager as? LinearLayoutManager ?: return@post
            val itemW = (78 * resources.displayMetrics.density).toInt()
            lm.scrollToPositionWithOffset(currentPage, (rv.width - itemW) / 2)
        }
    }

    private fun hideThumbStrip() {
        binding.rvThumbStrip.visibility = View.GONE
    }

    /** Opens the docs (page thumbnails) grid over the canvas, centred on the page. */
    private fun showDocsView() {
        val total = renderEngine?.pageCount ?: return
        if (total <= 0) return
        goDialog?.dismiss()
        hideThumbStrip()
        binding.tvDocsTitle.text = docDisplayName
        binding.tvDocsMeta.text = "$total pages"
        val rv = binding.rvDocs
        binding.docsView.visibility = View.VISIBLE
        rv.post {
            val span = (rv.width.coerceAtLeast(1) / (140 * resources.displayMetrics.density).toInt())
                .coerceIn(2, 6)
            rv.layoutManager = GridLayoutManager(this@ReaderActivity, span)
            if (docsAdapter == null || docsAdapter?.pageCount != total) {
                docsAdapter = DocsThumbAdapter(total)
                rv.adapter = docsAdapter
            }
            rv.scrollToPosition(currentPage)
        }
    }

    private fun hideDocsView() {
        binding.docsView.visibility = View.GONE
    }

    /** Lazily rendered page thumbnails for the jump strip; tap a page to jump to it. */
    private inner class ThumbStripAdapter(val pageCount: Int) :
        RecyclerView.Adapter<ThumbStripAdapter.Holder>() {

        inner class Holder(val iv: ImageView) : RecyclerView.ViewHolder(iv) {
            var job: Job? = null
            var page: Int = -1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val density = parent.resources.displayMetrics.density
            val iv = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    (68 * density).toInt(), (88 * density).toInt()
                ).apply { marginEnd = (10 * density).toInt() }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.WHITE)
                contentDescription = "Page thumbnail"
            }
            val holder = Holder(iv)
            iv.setOnClickListener {
                val page = holder.page
                if (page >= 0) {
                    goDialog?.dismiss() // dismiss listener also hides the strip
                    jumpToPage(page)
                    showPagePill()
                }
            }
            return holder
        }

        override fun getItemCount(): Int = pageCount

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.page = position
            holder.job?.cancel()
            holder.iv.setImageBitmap(null)
            val engine = renderEngine ?: return
            val cached = engine.getCachedBitmap(position, thumbWidthPx)
            if (cached != null) {
                holder.iv.setImageBitmap(cached)
                return
            }
            holder.job = lifecycleScope.launch {
                try {
                    val bmp = engine.renderPage(position, thumbWidthPx)
                    if (holder.page == position) holder.iv.setImageBitmap(bmp)
                } catch (_: Exception) {
                    // Leave the blank placeholder; the page still jumps on tap
                }
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.job?.cancel()
            holder.job = null
        }

    }

    /** Lazily rendered page thumbnails for the docs grid; tap a page to open it there. */
    private inner class DocsThumbAdapter(val pageCount: Int) :
        RecyclerView.Adapter<DocsThumbAdapter.Holder>() {

        inner class Holder(val iv: ImageView) : RecyclerView.ViewHolder(iv) {
            var job: Job? = null
            var page: Int = -1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val density = parent.resources.displayMetrics.density
            val m = (5 * density).toInt()
            val iv = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (118 * density).toInt()
                ).apply { setMargins(m, m, m, m) }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.WHITE)
                contentDescription = "Page thumbnail"
            }
            val holder = Holder(iv)
            iv.setOnClickListener {
                val page = holder.page
                if (page >= 0) {
                    hideDocsView()
                    jumpToPage(page)
                    showPagePill()
                }
            }
            return holder
        }

        override fun getItemCount(): Int = pageCount

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.page = position
            holder.job?.cancel()
            holder.iv.setImageBitmap(null)
            val engine = renderEngine ?: return
            val cached = engine.getCachedBitmap(position, docsThumbWidthPx)
            if (cached != null) {
                holder.iv.setImageBitmap(cached)
                return
            }
            holder.job = lifecycleScope.launch {
                try {
                    val bmp = engine.renderPage(position, docsThumbWidthPx)
                    if (holder.page == position) holder.iv.setImageBitmap(bmp)
                } catch (_: Exception) {
                    // Leave the blank placeholder; tapping still jumps to the page
                }
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.job?.cancel()
            holder.job = null
        }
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
                clipData = ClipData.newUri(contentResolver, "PDF", uri)
            }
            val chooser = Intent.createChooser(shareIntent, "Share PDF")
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(chooser)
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
        if (query.isBlank()) {
            findJob?.cancel()
            searchMatches = emptyList()
            currentMatchIdx = -1
            binding.tvMatchCount.text = ""
            pageAdapter?.setSearchMatches(emptyList(), -1)
            return
        }
        // Cancel the previous search so a slow earlier query cannot overwrite newer results.
        findJob?.cancel()
        findJob = lifecycleScope.launch {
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
        showPagePill()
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
        .trim()
        .replace(Regex("^chapter\\s+(?:[\\d.]+|[a-z]+)\\s*[:\\-.]?\\s*", RegexOption.IGNORE_CASE), "")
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
        if (::binding.isInitialized) {
            binding.tvPagePill.removeCallbacks(hidePagePillRunnable)
            binding.selectionActionBar.removeCallbacks(selBarPositionRunnable)
        }
        findJob?.cancel()
        textEngine?.close()
        renderEngine?.close()
        super.onDestroy()
    }
}
