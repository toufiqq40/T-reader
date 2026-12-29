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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.databinding.ActivityReaderBinding
import com.treader.pdf.office.OfficeConverter
import com.treader.pdf.pdf.FileHasher
import com.treader.pdf.pdf.PdfAnnotationRenderer
import com.treader.pdf.pdf.PdfIndexCache
import com.treader.pdf.pdf.PdfRenderEngine
import com.treader.pdf.pdf.PdfTextEngine
import com.treader.pdf.pdf.ReadingMode
import com.treader.pdf.pdf.SearchMatch
import com.treader.pdf.pdf.TocNode
import com.treader.pdf.ui.UiMotion
import com.treader.pdf.ui.UiMotion.requestHighFrameRate
import com.treader.pdf.ui.UiMotion.springAnimate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    private var annotationRenderer: PdfAnnotationRenderer? = null
    private var pageAdapter: PdfPageAdapter? = null
    private var pageRenderScope: CoroutineScope? = null
    private var documentScope: CoroutineScope? = null
    private var documentGeneration = 0L
    private var effectivePdfUri: Uri? = null
    private var effectiveOfficeKind: com.treader.pdf.office.OfficeKind? = null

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

    // Page pill: fully visible while interacting, then after ~2s idle it hides
    // completely (alpha 0, elevation cleared, INVISIBLE). A tap opens the
    // Go-to-page box instead of scrubbing (a drag beyond touch slop still scrubs).
    private var pillPeeking = false
    private var goDialog: AlertDialog? = null
    private var thumbStripAdapter: ThumbStripAdapter? = null
    private val thumbWidthPx = 220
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
    private var selectionBarRequested = false
    private var selEndPage = -1
    private var selEndAnchorNorm: Pair<Float, Float>? = null
    // Cross-page handle drag, owned by the activity once a handle grab goes global or a
    // local drag crosses a page edge (the RecyclerView then intercepts the touch stream).
    private var hostDragActive = false
    private var hostTakeoverPending = false
    private var hostDragIsStart = true
    private var hostGrabNormX = 0f
    private var hostGrabNormY = 0f
    private var hostLastRawX = 0f
    private var hostLastRawY = 0f
    private var hostDragListenerAttached = false
    private var hostLastLoupePage = -1
    private var hostLastFocusPage = -1

    /** Safety net: the finger lifted before the takeover steal, so the page view's CANCEL
     *  (not the host) ended the drag. Finalize from the synced global model instead. */
    private val hostStaleEndCheck = Runnable {
        if (hostDragActive && hostTakeoverPending) endHostDrag()
    }

    /** While the finger is held in the top/bottom screen zone, keep scrolling so the
     *  selection can walk across pages (Android-style edge auto-scroll). */
    private val hostEdgeScrollRunnable = object : Runnable {
        override fun run() {
            if (!hostDragActive) return
            val dy = hostEdgeScrollDy()
            if (dy != 0) {
                binding.rvPages.scrollBy(0, dy)
                hostMoveUpdate(hostLastRawX, hostLastRawY)
            }
            binding.rvPages.postDelayed(this, 16L)
        }
    }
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
        binding.root.requestHighFrameRate()
        binding.rvPages.requestHighFrameRate()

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

    override fun finish() {
        super.finish()
        overridePendingTransition(R.anim.reader_close_enter, R.anim.reader_close_exit)
    }

    override fun onPause() {
        super.onPause()
        if (fileHash.isNotEmpty()) {
            val savedHash = fileHash
            val savedPage = currentPage
            app.progressScope.launch { repo.saveProgress(savedHash, savedPage) }
        }
    }

    private fun toggleBars() {
        if (highlightActive || commentModeActive || binding.findBar.visibility == View.VISIBLE || binding.commentInputBar.visibility == View.VISIBLE) {
            return
        }
        barsVisible = !barsVisible
        if (barsVisible) {
            binding.topBar.animate().cancel()
            binding.bottomBar.animate().cancel()
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            showPagePill()
            binding.topBar.springAnimate().alpha(1f).translationY(0f).start()
            binding.bottomBar.springAnimate().alpha(1f).translationY(0f).start()
        } else {
            binding.topBar.animate().cancel()
            binding.bottomBar.animate().cancel()
            binding.topBar.animate().alpha(0f).translationY(-binding.topBar.height.toFloat())
                .setDuration(260L).setInterpolator(UiMotion.smoothInterpolator)
                .withEndAction { if (!barsVisible) binding.topBar.visibility = View.GONE }
                .start()
            binding.bottomBar.animate().alpha(0f).translationY(binding.bottomBar.height.toFloat())
                .setDuration(260L).setInterpolator(UiMotion.smoothInterpolator)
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
        documentGeneration++
        loadJob?.cancel()
        loadJob = null
        documentScope?.cancel()
        documentScope = null
        findJob?.cancel()
        findJob = null
        pageRenderScope?.cancel()
        pageRenderScope = null
        supportFragmentManager.fragments.filterIsInstance<DialogFragment>()
            .forEach { it.dismissAllowingStateLoss() }
        if (pageAdapter != null) {
            clearAllModes()
            binding.findBar.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
        }
        binding.rvPages.adapter = null
        pageAdapter = null
        hideThumbStrip()
        renderEngine?.close()
        renderEngine = null
        textEngine?.close()
        textEngine = null
        annotationRenderer?.close()
        annotationRenderer = null
        effectivePdfUri = null
        effectiveOfficeKind = null
        pendingCommentPos = null
        pendingSnippet = ""
        hostDragActive = false
        hostTakeoverPending = false
        selectionDragInProgress = false
        binding.rvPages.removeCallbacks(hostEdgeScrollRunnable)
        binding.rvPages.removeCallbacks(hostStaleEndCheck)
        selPageIdx = -1
        selText = ""
        selLineRects = emptyList()
        selAnchorNorm = null
        selEndPage = -1
        selEndAnchorNorm = null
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
        val generation = documentGeneration
        pdfUri = uri
        binding.loadingOverlay.animate().cancel()
        binding.loadingOverlay.alpha = 1f
        binding.loadingOverlay.visibility = View.VISIBLE
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        documentScope = scope
        loadJob = scope.launch {
            var opened: PdfRenderEngine? = null
            try {
                val (hash, size) = FileHasher.computeFingerprint(this@ReaderActivity, uri)
                if (generation != documentGeneration) return@launch
                val officeKind = withContext(Dispatchers.IO) {
                    OfficeConverter.kindOf(this@ReaderActivity, uri)
                }
                effectiveOfficeKind = officeKind
                val effectiveUri = if (officeKind == null) {
                    uri
                } else {
                    val converted = OfficeConverter.ensureConvertedPdf(
                        this@ReaderActivity, uri, hash, officeKind
                    ) ?: error("Could not open this document")
                    Uri.fromFile(converted)
                }
                if (generation != documentGeneration) return@launch
                effectivePdfUri = effectiveUri
                opened = PdfRenderEngine.open(this@ReaderActivity, effectiveUri)
                val engine = opened ?: error("Cannot open document")
                if (generation != documentGeneration) {
                    engine.close()
                    return@launch
                }
                renderEngine = engine
                // Converted Office files are new PDFs without annotation appearances. Avoid
                // loading a second PDFBox copy just to scan them for /Annots.
                if (officeKind == null) {
                    val annRenderer = PdfAnnotationRenderer(this@ReaderActivity, effectiveUri)
                    annotationRenderer = annRenderer
                    engine.annotationOverlayProvider = { page, w, h ->
                        annRenderer.renderOverlay(page, w, h)
                    }
                    // The one-time warm-up is scheduled after the first reader layout so it
                    // cannot compete with the initial native page render.
                }
                fileHash = hash

                val displayName = withContext(Dispatchers.IO) { resolveDisplayName(uri) }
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
                // This scope is independent of the completed load job and is explicitly
                // cancelled by releaseDocument when another document is opened.
                val renderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                pageRenderScope = renderScope
                val adapter = PdfPageAdapter(
                    engine = engine,
                    scope = renderScope,
                    baseWidth = screenW,
                    initialOpacityPct = opacityPct,
                    onHighlightCreated = { pageIdx, rect -> createHighlight(pageIdx, rect) },
                    onLongPressSelect = { pageIdx, nx, ny -> startWordSelection(pageIdx, nx, ny) },
                    onSelectionUpdated = { pageIdx, text, lines, pt ->
                        // While the host drags across pages, single-page emits from the page
                        // view that lost the gesture must not clobber the global selection.
                        if (!hostDragActive) {
                            selPageIdx = pageIdx
                            selText = text
                            selLineRects = lines
                            selNoteAnchor = pt
                            selAnchorNorm = lines.firstOrNull()?.let { ((it.left + it.right) / 2f) to it.top }
                            selEndPage = pageIdx
                            selEndAnchorNorm = lines.lastOrNull()?.let { ((it.left + it.right) / 2f) to it.bottom }
                            showSelectionBar()
                        }
                    },
                    onSelectionCleared = { clearActiveSelection() },
                    onCommentPlaced = { pageIdx, nx, ny -> beginCommentInput(pageIdx, nx, ny) },
                    onCommentMoved = { ann, nx, ny ->
                        documentScope?.launch {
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
                        if (!hostDragActive) {
                            selectionDragInProgress = dragging
                            if (dragging) hideSelectionBar() else showSelectionBar()
                        }
                    },
                    onSelectionCrossedEdge = { forward, pageIdx, isStart, fixedIdx, index, gnx, gny, rawX, rawY ->
                        handleSelectionCrossedEdge(forward, pageIdx, isStart, fixedIdx, index, gnx, gny, rawX, rawY)
                    },
                    onGlobalHandleGrab = { pageIdx, isStart, gnx, gny, rawX, rawY ->
                        startHostDragFromGrab(pageIdx, isStart, gnx, gny, rawX, rawY)
                    },
                    onFirstPageContent = {
                        if (generation == documentGeneration) dismissLoadingOverlay(generation)
                    }
                ).also { it.readingMode = readingMode }

                if (generation != documentGeneration) {
                    renderScope.cancel()
                    engine.close()
                    return@launch
                }
                pageAdapter = adapter
                binding.rvPages.layoutManager = LinearLayoutManager(this@ReaderActivity)
                binding.rvPages.itemAnimator = null
                binding.rvPages.setItemViewCacheSize(4)
                binding.rvPages.adapter = adapter
                adapter.wordsProvider = { p -> textEngine?.wordsIfReady(p).orEmpty() }
                adapter.wordReadyProvider = { p -> textEngine?.isWordCacheReady(p) == true }
                attachHostDragListeners()

                currentPage = doc.lastPage.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
                binding.rvPages.scrollToPosition(currentPage)
                binding.tvPagePill.post {
                    updatePagePillPosition(currentPage, false)
                    showPagePill()
                }
                // The adapter callback dismisses this after real content is available. The
                // fallback prevents a damaged first page from leaving an endless spinner.
                scheduleLoadingOverlayFallback(generation)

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
                scheduleBackgroundWork(engine, effectiveUri, hash, generation, annotationRenderer)
            } catch (e: CancellationException) {
                if (renderEngine !== opened) opened?.close()
                throw e
            } catch (e: Exception) {
                if (generation != documentGeneration) {
                    opened?.close()
                    return@launch
                }
                showOpenError(opened, e.message)
            } catch (e: OutOfMemoryError) {
                if (generation != documentGeneration) {
                    opened?.close()
                    return@launch
                }
                showOpenError(opened, "Not enough memory")
            }
        }
    }

    private fun dismissLoadingOverlay(generation: Long) {
        if (generation != documentGeneration) return
        val overlay = binding.loadingOverlay
        if (overlay.visibility != View.VISIBLE) return
        overlay.animate().cancel()
        overlay.animate().alpha(0f).setDuration(180L)
            .setInterpolator(UiMotion.smoothInterpolator)
            .withEndAction {
                if (generation == documentGeneration) {
                    overlay.visibility = View.GONE
                    overlay.alpha = 1f
                }
            }
            .start()
    }

    private fun scheduleLoadingOverlayFallback(generation: Long) {
        binding.rvPages.postDelayed({
            if (generation == documentGeneration &&
                binding.loadingOverlay.visibility == View.VISIBLE &&
                binding.loadingOverlay.alpha >= 1f
            ) {
                dismissLoadingOverlay(generation)
            }
        }, 6000L)
    }

    /** Starts optional work only after the first layout, and never for a stale document. */
    private fun scheduleBackgroundWork(
        engine: PdfRenderEngine,
        uri: Uri,
        hash: String,
        generation: Long,
        annRenderer: PdfAnnotationRenderer?
    ) {
        val scope = documentScope ?: return
        binding.rvPages.postDelayed({
            if (generation != documentGeneration || documentScope !== scope) return@postDelayed

            if (annRenderer != null && annotationRenderer === annRenderer) {
                scope.launch {
                    try {
                        val hasAnnotations = annRenderer.warmUp()
                        if (hasAnnotations && generation == documentGeneration) {
                            // Early renders may have been made before the overlay was ready.
                            // Invalidate only page bitmaps; visible pages keep their current
                            // bitmap while the overlay-aware replacements are rendered.
                            renderEngine?.invalidatePageCache()
                            binding.rvPages.post {
                                if (generation == documentGeneration) pageAdapter?.refreshForSize()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }

            scope.launch {
                try {
                    engine.writeThumbnailIfNeeded(this@ReaderActivity, hash)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

            // Cached indexes are cheap to load; a missing index is built only after the first
            // page has had a chance to render, rather than delaying that page behind PDFBox.
            scope.launch {
                try {
                    loadOrBuildIndex(uri, hash, generation)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    binding.indexProgressGroup.visibility = View.GONE
                } catch (_: OutOfMemoryError) {
                    binding.indexProgressGroup.visibility = View.GONE
                }
            }
        }, 450L)
    }

    private fun showOpenError(opened: PdfRenderEngine?, message: String?) {
        pageRenderScope?.cancel()
        pageRenderScope = null
        if (renderEngine === opened) renderEngine = null
        opened?.close()
        renderEngine?.close()
        renderEngine = null
        annotationRenderer?.close()
        annotationRenderer = null
        binding.loadingOverlay.animate().cancel()
        binding.loadingOverlay.alpha = 1f
        binding.loadingOverlay.visibility = View.GONE
        Toast.makeText(this, "Could not open document: $message", Toast.LENGTH_LONG).show()
        finish()
    }

    private suspend fun loadOrBuildIndex(uri: Uri, hash: String, generation: Long) {
        val engine = renderEngine ?: return
        if (generation != documentGeneration) return
        val cached = PdfIndexCache.load(this, hash)
        if (generation != documentGeneration) return
        if (cached != null && cached.pageCount == engine.pageCount) {
            val cachedEngine = PdfTextEngine.fromCache(cached, this, uri)
            val previous = textEngine
            textEngine = cachedEngine
            tocTree = cached.tocTree
            previous?.close()
            binding.indexProgressGroup.visibility = View.GONE
            return
        }

        // A failed or page-count-mismatched cache must not leave an older engine serving words
        // for this document. The old engine is closed asynchronously by its own mutex.
        val previous = textEngine
        textEngine = null
        previous?.close()

        // First time opening this PDF: show circular % ring in top bar while indexing once.
        if (generation != documentGeneration) return
        binding.progressIndexCircle.progress = 0
        binding.tvIndexPercent.text = "0%"
        binding.indexProgressGroup.alpha = 1f
        binding.indexProgressGroup.visibility = View.VISIBLE

        val te = PdfTextEngine.open(this, uri)
        if (te == null || generation != documentGeneration || te.pageCount != engine.pageCount) {
            te?.close()
            if (generation == documentGeneration) binding.indexProgressGroup.visibility = View.GONE
            return
        }
        textEngine = te

        // A broken outline must not stop text indexing.
        val toc = try {
            te.extractTocTree()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (generation != documentGeneration || textEngine !== te) {
            te.close()
            return
        }
        tocTree = toc

        val wordsMap = te.buildFullIndex { pct ->
            runOnUiThread {
                if (generation == documentGeneration && textEngine === te) {
                    binding.progressIndexCircle.progress = pct
                    binding.tvIndexPercent.text = "$pct%"
                }
            }
        }
        if (generation != documentGeneration || textEngine !== te) {
            te.close()
            return
        }
        PdfIndexCache.save(this, hash, te.pageCount, toc, wordsMap, te.allLinks())
        if (generation != documentGeneration || textEngine !== te) return

        binding.indexProgressGroup.animate()
            .alpha(0f)
            .setDuration(250L)
            .withEndAction {
                if (generation == documentGeneration && textEngine === te) {
                    binding.indexProgressGroup.visibility = View.GONE
                    binding.indexProgressGroup.alpha = 1f
                }
            }
            .start()
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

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
                if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                    rv.requestHighFrameRate()
                    pokePagePill()
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !isDraggingPagePill) schedulePagePillHide()
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                rv.requestHighFrameRate()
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
        // through pages. It hides completely after 2s idle — see showPagePill().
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
                    // Show the full pill instantly in its "current / total" form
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
                        // Tap: open the Go-to-page box. The hide timer restarts
                        // when the dialog is dismissed.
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
            val createdAt = System.currentTimeMillis() // shared by every line/page of one highlight
            val snippet = selText.take(180)
            val rows = pageAdapter?.selectionSlices()?.flatMap { slice ->
                slice.lines.map { lr ->
                    AnnotationEntity(
                        fileHash = fileHash,
                        pageIndex = slice.page,
                        left = lr.left, top = lr.top, right = lr.right, bottom = lr.bottom,
                        colorHex = activeColorHex,
                        snippet = snippet,
                        createdAt = createdAt
                    )
                }
            }.orEmpty().ifEmpty {
                // Fallback for a selection that only exists as single-page fields.
                if (selPageIdx >= 0) {
                    selLineRects.map { lr ->
                        AnnotationEntity(
                            fileHash = fileHash,
                            pageIndex = selPageIdx,
                            left = lr.left, top = lr.top, right = lr.right, bottom = lr.bottom,
                            colorHex = activeColorHex,
                            snippet = snippet,
                            createdAt = createdAt
                        )
                    }
                } else emptyList()
            }
            if (rows.isNotEmpty()) {
                documentScope?.launch {
                    repo.insertAnnotations(rows)
                    Toast.makeText(this@ReaderActivity, "Highlighted", Toast.LENGTH_SHORT).show()
                }
            }
            clearActiveSelection()
        }
        binding.btnSelNote.setOnClickListener {
            val p = if (selEndPage >= 0) selEndPage else selPageIdx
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
        val generation = documentGeneration
        if (te == null) {
            Toast.makeText(this, "Indexing text… try again in a moment", Toast.LENGTH_SHORT).show()
            return
        }
        documentScope?.launch {
            val words = te.getWordsForPage(pageIndex)
            if (generation != documentGeneration) return@launch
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
            selEndPage = pageIndex
            selEndAnchorNorm = words[bestIdx].rect.centerX() to words[bestIdx].rect.bottom
            pageAdapter?.setWordSelection(pageIndex, words, bestIdx, bestIdx)
            showSelectionBar()
            // Warm the neighbouring pages' word caches so a handle drag can cross pages
            // instantly (the full index usually has them already; this covers lazy indexing).
            documentScope?.launch {
                runCatching { te.getWordsForPage(pageIndex - 1) }
                runCatching { te.getWordsForPage(pageIndex + 1) }
            }
        }
    }

    private fun clearActiveSelection() {
        selPageIdx = -1
        selText = ""
        selLineRects = emptyList()
        selAnchorNorm = null
        selEndPage = -1
        selEndAnchorNorm = null
        if (hostDragActive) {
            hostDragActive = false
            hostTakeoverPending = false
            binding.rvPages.removeCallbacks(hostEdgeScrollRunnable)
            binding.rvPages.removeCallbacks(hostStaleEndCheck)
            pageAdapter?.hostDragActive = false
            pageAdapter?.clearExternalLoupes()
            hostLastLoupePage = -1
            selectionDragInProgress = false
        }
        pageAdapter?.clearSelection()
        selectionBarRequested = false
        binding.selectionActionBar.animate().cancel()
        binding.selectionActionBar.visibility = View.GONE
        binding.selectionActionBar.alpha = 1f
        binding.selectionActionBar.scaleX = 1f
        binding.selectionActionBar.scaleY = 1f
    }

    // ---- Cross-page selection handle drag (host-owned) -----------------------------------
    // A handle drag starts in the page view (single-page selection). When the finger target
    // crosses the page's top/bottom edge, this activity steals the touch stream (RecyclerView
    // intercept), auto-scrolls at the screen edges and drives a global multi-page selection
    // in the adapter, so both grips can be dragged from one page to another freely.

    private fun attachHostDragListeners() {
        if (hostDragListenerAttached) return
        hostDragListenerAttached = true
        binding.rvPages.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (hostTakeoverPending && e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1) {
                    hostTakeoverPending = false
                    rv.removeCallbacks(hostStaleEndCheck)
                    return true
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                // Moves after the steal arrive via the touch listener below.
            }

            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })
        binding.rvPages.setOnTouchListener { _, e ->
            if (!hostDragActive) {
                false
            } else {
                hostDragTouch(e)
                true
            }
        }
    }

    private fun handleSelectionCrossedEdge(
        forward: Boolean, page: Int, isStart: Boolean, fixedIdx: Int, index: Int,
        grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float
    ) {
        if (hostDragActive) return
        val adapter = pageAdapter ?: return
        val targetPage = if (forward) page + 1 else page - 1
        val count = renderEngine?.pageCount ?: return
        if (targetPage !in 0 until count) return
        // The local drag state is authoritative up to the crossing: sync the global model.
        adapter.setGlobalSelection(
            PdfPageAdapter.SelPoint(page, fixedIdx),
            PdfPageAdapter.SelPoint(page, index),
            isStart
        )
        beginHostDrag(isStart, grabNormX, grabNormY, rawX, rawY, takeover = true)
        // Load the neighbouring page's words now (cache hit after indexing; ~ms otherwise).
        val te = textEngine
        val generation = documentGeneration
        if (te != null) {
            documentScope?.launch {
                te.getWordsForPage(targetPage)
                if (generation != documentGeneration || pageAdapter !== adapter) return@launch
                adapter.refreshSelectionPage(targetPage)
                if (hostDragActive) hostMoveUpdate(hostLastRawX, hostLastRawY)
            }
        }
    }

    private fun startHostDragFromGrab(page: Int, isStart: Boolean, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float) {
        if (hostDragActive) return
        val adapter = pageAdapter ?: return
        val (startPt, endPt) = adapter.orderedEndpoints() ?: return
        // The grabbed handle is the moving end; the opposite endpoint stays fixed.
        adapter.setGlobalFixed(if (isStart) endPt else startPt)
        beginHostDrag(isStart, grabNormX, grabNormY, rawX, rawY, takeover = false)
    }

    private fun beginHostDrag(isStart: Boolean, grabNormX: Float, grabNormY: Float, rawX: Float, rawY: Float, takeover: Boolean) {
        hostDragActive = true
        hostTakeoverPending = takeover
        hostDragIsStart = isStart
        hostGrabNormX = grabNormX
        hostGrabNormY = grabNormY
        hostLastRawX = rawX
        hostLastRawY = rawY
        hostLastFocusPage = -1
        hostLastLoupePage = -1
        pageAdapter?.hostDragActive = true
        selectionDragInProgress = true
        hideSelectionBar()
        if (takeover) {
            // Let the next MOVE be intercepted by the RecyclerView (it steals the stream from
            // the page view) while keeping ZoomLayout from starting a pan. The false call on
            // the RecyclerView also propagates up, so re-assert the ZoomLayout lock after it.
            binding.rvPages.requestDisallowInterceptTouchEvent(false)
            binding.zoomLayout.requestDisallowInterceptTouchEvent(true)
            binding.rvPages.removeCallbacks(hostStaleEndCheck)
            binding.rvPages.postDelayed(hostStaleEndCheck, 120L)
        } else {
            binding.rvPages.requestDisallowInterceptTouchEvent(true)
        }
        binding.rvPages.removeCallbacks(hostEdgeScrollRunnable)
        binding.rvPages.post(hostEdgeScrollRunnable)
        hostMoveUpdate(rawX, rawY)
    }

    private fun hostDragTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                hostLastRawX = e.rawX
                hostLastRawY = e.rawY
                if (e.pointerCount > 1) {
                    // Pinch takes over: end the drag, keep the selection built so far.
                    endHostDrag()
                    return
                }
                // The page view's CANCEL (sent when we stole the stream) clears ZoomLayout's
                // child-owns-gesture lock; re-assert it so a zoomed pan cannot start.
                binding.zoomLayout.requestDisallowInterceptTouchEvent(true)
                hostMoveUpdate(e.rawX, e.rawY)
            }
            MotionEvent.ACTION_UP -> endHostDrag()
            MotionEvent.ACTION_CANCEL -> endHostDrag()
        }
    }

    private fun hostMoveUpdate(rawX: Float, rawY: Float) {
        val adapter = pageAdapter ?: return
        val hit = adapter.pageViewAtRaw(rawX, rawY) ?: return
        val (page, pv, n) = hit
        val nx = n[0] - hostGrabNormX
        val ny = n[1] - hostGrabNormY
        val words = adapter.wordsProvider(page)
        if (words.isNotEmpty()) {
            val aspect = pv.height.toFloat() / pv.width.coerceAtLeast(1)
            val idx = TextSelection.nearestWord(words, nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f), aspect)
            if (idx >= 0) {
                if (adapter.setGlobalFocusIfChanged(PdfPageAdapter.SelPoint(page, idx))) {
                    binding.rvPages.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
                if (page != hostLastFocusPage) preloadSelectionNeighbors(page)
            }
        } else {
            preloadSelectionNeighbors(page)
        }
        if (hostLastLoupePage >= 0 && hostLastLoupePage != page) {
            adapter.pageViewFor(hostLastLoupePage)?.setExternalLoupe(0f, 0f, false)
        }
        pv.setExternalLoupe(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f), true)
        hostLastLoupePage = page
        hostLastFocusPage = page
    }

    private fun preloadSelectionNeighbors(page: Int) {
        val te = textEngine ?: return
        val adapter = pageAdapter ?: return
        val generation = documentGeneration
        documentScope?.launch {
            try {
                te.getWordsForPage(page)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (generation != documentGeneration || pageAdapter !== adapter) return@launch
            adapter.refreshSelectionPage(page)
            if (hostDragActive) hostMoveUpdate(hostLastRawX, hostLastRawY)
        }
    }

    private fun hostEdgeScrollDy(): Int {
        val rv = binding.rvPages
        if (rv.height <= 0 || rv.width <= 0) return 0
        val loc = IntArray(2)
        rv.getLocationOnScreen(loc)
        val top = loc[1].toFloat()
        val bottom = top + rv.height
        val density = resources.displayMetrics.density
        val zone = 56f * density
        val scale = binding.zoomLayout.scaleFactor.coerceAtLeast(1f)
        fun speed(penetration: Float): Int {
            val maxPx = 26f * density
            val v = (penetration.coerceIn(0f, zone) / zone * maxPx / scale).toInt()
            return maxOf(v, 3)
        }
        return when {
            hostLastRawY > bottom - zone -> speed(hostLastRawY - (bottom - zone))
            hostLastRawY < top + zone -> -speed(top + zone - hostLastRawY)
            else -> 0
        }
    }

    private fun endHostDrag() {
        if (!hostDragActive) return
        hostDragActive = false
        hostTakeoverPending = false
        binding.rvPages.removeCallbacks(hostEdgeScrollRunnable)
        binding.rvPages.removeCallbacks(hostStaleEndCheck)
        pageAdapter?.hostDragActive = false
        pageAdapter?.clearExternalLoupes()
        hostLastLoupePage = -1
        selectionDragInProgress = false
        finalizeSelectionFromModel()
    }

    /** Rebuilds the popup/copy/highlight fields from the adapter's global selection. */
    private fun finalizeSelectionFromModel(retryMissingWords: Boolean = true) {
        val adapter = pageAdapter ?: return
        if (retryMissingWords) {
            val missing = adapter.selectionMissingWordsPage()
            val te = textEngine
            if (missing != null && te != null) {
                val generation = documentGeneration
                documentScope?.launch {
                    te.getWordsForPage(missing)
                    if (generation != documentGeneration || pageAdapter !== adapter) return@launch
                    adapter.refreshSelectionPage(missing)
                    if (!hostDragActive) finalizeSelectionFromModel(retryMissingWords = false)
                }
                return
            }
        }
        val slices = adapter.selectionSlices()
        if (slices.isEmpty()) {
            clearActiveSelection()
            return
        }
        val first = slices.first()
        val last = slices.last()
        selPageIdx = first.page
        selEndPage = last.page
        selText = slices.joinToString("\n") { it.text }
        selLineRects = first.lines
        selAnchorNorm = first.lines.firstOrNull()?.let { ((it.left + it.right) / 2f) to it.top }
        val endWord = last.words.getOrNull(last.endIdx)
        selEndAnchorNorm = endWord?.rect?.let { ((it.left + it.right) / 2f) to it.bottom }
        selNoteAnchor = endWord?.rect?.let { it.right.coerceIn(0.1f, 0.9f) to it.top.coerceIn(0.1f, 0.9f) }
            ?: (0.85f to 0.2f)
        showSelectionBar()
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
        pill.animate().cancel()
        pill.visibility = View.VISIBLE
        pill.elevation = 6f * resources.displayMetrics.density
        pill.springAnimate().alpha(1f).translationX(0f).start()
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
        pill.animate().cancel()
        pill.elevation = 0f
        val peekShift = (pill.width * 0.55f).coerceAtLeast(0f)
        pill.animate().alpha(0f).translationX(peekShift).setDuration(260L)
            .setInterpolator(UiMotion.smoothInterpolator)
            .withEndAction { if (pillPeeking) pill.visibility = View.INVISIBLE }
            .start()
    }

    // ---- Floating selection popup (anchored above the selected text, Acrobat-style) ----

    private fun showSelectionBar() {
        if (selectionDragInProgress || selPageIdx < 0 || selLineRects.isEmpty()) return
        val bar = binding.selectionActionBar
        val wasRequested = selectionBarRequested
        selectionBarRequested = true
        if (!wasRequested || bar.visibility != View.VISIBLE) {
            bar.animate().cancel()
            bar.visibility = View.VISIBLE
            bar.alpha = 0f
            bar.scaleX = 0.92f
            bar.scaleY = 0.92f
            bar.springAnimate(280L).alpha(1f).scaleX(1f).scaleY(1f).start()
        }
        positionSelectionBar()
    }

    private fun hideSelectionBar() {
        val bar = binding.selectionActionBar
        if (!selectionBarRequested && bar.visibility != View.VISIBLE) return
        selectionBarRequested = false
        bar.animate().cancel()
        bar.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f)
            .setDuration(160L).setInterpolator(UiMotion.smoothInterpolator)
            .withEndAction {
                if (!selectionBarRequested) {
                    bar.visibility = View.GONE
                    bar.alpha = 1f
                    bar.scaleX = 1f
                    bar.scaleY = 1f
                }
            }
            .start()
    }

    /**
     * Schedules popup placement on the next frame (coalesced: repeated calls, e.g. during
     * scroll/zoom, replace the pending placement instead of piling up).
     */
    private fun positionSelectionBar() {
        if (!selectionBarRequested || selectionDragInProgress || selPageIdx < 0 || selAnchorNorm == null) return
        val bar = binding.selectionActionBar
        bar.removeCallbacks(selBarPositionRunnable)
        bar.post(selBarPositionRunnable)
    }

    /** Places the popup just above the first selected line, or below it if there is no room. */
    private fun layoutSelectionBar() {
        if (!selectionBarRequested || selectionDragInProgress || selPageIdx < 0) return
        val anchor = selAnchorNorm ?: return
        val bar = binding.selectionActionBar
        val screen = pageAdapter?.selectionAnchorScreen(selPageIdx, anchor.first, anchor.second)
            ?: selEndAnchorNorm?.let { endAnchor ->
                if (selEndPage >= 0) pageAdapter?.selectionAnchorScreen(selEndPage, endAnchor.first, endAnchor.second) else null
            }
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
        val hash = fileHash
        if (text.isNotEmpty() && hash.isNotEmpty()) {
            val label = if (pendingSnippet.isNotBlank()) pendingSnippet else "Comment (Page ${pos.first + 1})"
            val entity = AnnotationEntity(
                fileHash = hash,
                pageIndex = pos.first,
                left = pos.second, top = pos.third,
                right = (pos.second + 0.05f).coerceAtMost(1f),
                bottom = (pos.third + 0.05f).coerceAtMost(1f),
                colorHex = "#FFD60A",
                snippet = label,
                note = text,
                isStickyNote = true
            )
            documentScope?.launch {
                repo.insertAnnotation(entity)
                Toast.makeText(this@ReaderActivity, "Comment saved", Toast.LENGTH_SHORT).show()
            }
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
        val hash = fileHash
        if (hash.isEmpty()) return
        isStarred = !isStarred
        val starred = isStarred
        documentScope?.launch { repo.setStarred(hash, starred) }
    }

    override val sheetZoomPercent: Int get() = currentZoomPct

    override fun resetZoom() {
        binding.zoomLayout.resetZoom()
    }

    override fun showViewSettings() = showReadingModeDialog()
    override fun showPagePicker() = showJumpToPageDialog()
    override fun showIndex(tab: Int) = openIndexSheet(tab)
    override fun showMenu() = openMenuSheet()
    override fun toggleBookmark() = toggleCurrentBookmark()
    override fun goToPage(pageIndex: Int) = jumpToPage(pageIndex)
    override fun goToSection(pageIndex: Int, top: Float) = jumpToPage(pageIndex, top)

    override fun removeBookmark(bookmark: BookmarkEntity) {
        documentScope?.launch { repo.deleteBookmark(bookmark.id) }
    }

    /** All rows of the highlight that contains this annotation. */
    private fun groupOf(id: Long): List<AnnotationEntity> =
        TextSelection.groupHighlights(annotations).firstOrNull { g -> g.any { it.id == id } }.orEmpty()

    override fun removeAnnotation(annotation: AnnotationEntity) {
        val rows = groupOf(annotation.id)
        documentScope?.launch { rows.forEach { repo.deleteAnnotation(it.id) } }
    }

    override fun selectAnnotation(annotation: AnnotationEntity) {
        pageAdapter?.activeAnnotationId = annotation.id
        if (annotation.pageIndex != currentPage) jumpToPage(annotation.pageIndex)
    }

    override fun saveNote(annotation: AnnotationEntity, note: String) {
        val rows = groupOf(annotation.id)
        documentScope?.launch {
            rows.forEachIndexed { i, row -> repo.updateAnnotation(row.copy(note = if (i == 0) note else "")) }
        }
    }

    override fun changeColor(annotation: AnnotationEntity, hex: String) {
        val rows = groupOf(annotation.id)
        documentScope?.launch { rows.forEach { repo.updateAnnotation(it.copy(colorHex = hex)) } }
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
        thumbStripAdapter?.cancelAll()
        thumbStripAdapter = null
        binding.rvThumbStrip.adapter = null
        binding.rvThumbStrip.visibility = View.GONE
    }

    /** Lazily rendered page thumbnails for the jump strip; tap a page to jump to it. */
    private inner class ThumbStripAdapter(val pageCount: Int) :
        RecyclerView.Adapter<ThumbStripAdapter.Holder>() {

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val generation = documentGeneration

        inner class Holder(val iv: ImageView) : RecyclerView.ViewHolder(iv) {
            var job: Job? = null
            var page: Int = -1
        }

        fun cancelAll() = scope.cancel()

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
                if (page >= 0 && generation == documentGeneration) {
                    goDialog?.dismiss()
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
            engine.getCachedThumbnail(position, thumbWidthPx)?.let {
                holder.iv.setImageBitmap(it)
                return
            }
            holder.job = scope.launch {
                try {
                    val bmp = engine.renderThumbnail(position, thumbWidthPx)
                    if (generation == documentGeneration && holder.page == position) {
                        holder.iv.setImageBitmap(bmp)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Leave the blank placeholder; the page still jumps on tap.
                }
            }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.job?.cancel()
            holder.job = null
        }
    }

    private fun toggleCurrentBookmark() {
        val hash = fileHash
        val page = currentPage
        if (hash.isEmpty()) return
        documentScope?.launch {
            val added = repo.toggleBookmark(hash, page)
            Toast.makeText(
                this@ReaderActivity,
                if (added) "Bookmarked Page ${page + 1}" else "Bookmark removed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun shareCurrentPdf() {
        val uri = pdfUri ?: return
        try {
            val (mime, label) = when (effectiveOfficeKind) {
                com.treader.pdf.office.OfficeKind.DOCX -> OfficeConverter.DOCX_MIME to "Word document"
                com.treader.pdf.office.OfficeKind.PPTX -> OfficeConverter.PPTX_MIME to "PowerPoint document"
                null -> "application/pdf" to "PDF"
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newUri(contentResolver, label, uri)
            }
            val chooser = Intent.createChooser(shareIntent, "Share document")
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(chooser)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not share this PDF", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runFind(query: String) {
        val te = textEngine
        val generation = documentGeneration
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
        findJob = documentScope?.launch {
            binding.tvMatchCount.text = "…"
            val results = try {
                te.search(query)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (generation != documentGeneration || textEngine !== te) return@launch
            searchMatches = results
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
        if (searchMatches.isEmpty()) {
            currentMatchIdx = -1
            binding.tvMatchCount.text = "0"
            pageAdapter?.setSearchMatches(emptyList(), -1)
            return
        }
        currentMatchIdx = currentMatchIdx.coerceIn(0, searchMatches.lastIndex)
        binding.tvMatchCount.text = "${currentMatchIdx + 1}/${searchMatches.size}"
        pageAdapter?.setSearchMatches(searchMatches, currentMatchIdx)
        jumpToPage(searchMatches[currentMatchIdx].pageIndex)
    }

    private fun createHighlight(pageIndex: Int, rect: RectF) {
        val hash = fileHash
        val te = textEngine ?: return
        val generation = documentGeneration
        if (hash.isEmpty()) return
        val bounds = RectF(rect)
        val color = activeColorHex
        documentScope?.launch {
            val extracted = te.extractSnippetInRect(pageIndex, bounds)
            if (generation != documentGeneration) return@launch
            repo.insertAnnotation(
                AnnotationEntity(
                    fileHash = hash,
                    pageIndex = pageIndex,
                    left = bounds.left, top = bounds.top, right = bounds.right, bottom = bounds.bottom,
                    colorHex = color,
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
            val generation = documentGeneration
            documentScope?.launch {
                val target = te.getLinksForPage(pageIndex).firstOrNull { it.rect.contains(nx, ny) }
                if (generation == documentGeneration && textEngine === te) {
                    target?.let { jumpToPage(it.targetPage, it.targetTop) }
                }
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
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        } catch (_: Exception) {
            // Some document providers do not implement OpenableColumns; the URI is enough.
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Document.pdf"
    }

    override fun onDestroy() {
        if (::binding.isInitialized) {
            binding.tvPagePill.removeCallbacks(hidePagePillRunnable)
            binding.selectionActionBar.removeCallbacks(selBarPositionRunnable)
        }
        loadJob?.cancel()
        documentScope?.cancel()
        documentScope = null
        findJob?.cancel()
        pageRenderScope?.cancel()
        pageRenderScope = null
        textEngine?.close()
        annotationRenderer?.close()
        annotationRenderer = null
        renderEngine?.close()
        renderEngine = null
        super.onDestroy()
    }
}
