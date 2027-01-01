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
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.treader.pdf.R
import com.treader.pdf.TReaderApp
import com.treader.pdf.CrashLog
import com.treader.pdf.TLog
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.data.store.DocumentVault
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
import com.treader.pdf.ui.home.MainActivity
import com.treader.pdf.ui.animation.SpringSpec
import com.treader.pdf.ui.animation.ViewSpring
import com.treader.pdf.ui.animation.applyPressSpring
import com.treader.pdf.ui.animation.requestHighRefreshRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Must match the FileProvider authority declared in AndroidManifest.xml. */
private const val FILE_PROVIDER_AUTHORITY = "com.treader.pdf.fileprovider"

class ReaderActivity : AppCompatActivity(), ReaderSheetHost {

    private lateinit var binding: ActivityReaderBinding
    private val app by lazy { application as TReaderApp }
    private val repo by lazy { app.repository }

    private var pdfUri: Uri? = null
    /** Uri actually rendered (the cached conversion for Office docs, else [pdfUri]). */
    private var effectivePdfUri: Uri? = null
    /** Converted PDF backing [effectivePdfUri] for Office docs; null for native PDFs. */
    private var convertedPdfFile: File? = null
    private var loadJob: Job? = null
    private var fileHash: String = ""
    private var docDisplayName: String = "Document.pdf"
    private var docMeta: String = "PDF"
    private var isStarred: Boolean = false

    private var renderEngine: PdfRenderEngine? = null
    @Volatile private var textEngine: PdfTextEngine? = null
    private var annotationRenderer: PdfAnnotationRenderer? = null

    // Background indexing state. The build only ever runs while this file is open:
    // onPause flushes a checkpoint and cancels it, onResume continues from there.
    // Closing/reopening the file resumes from the saved percentage, not from zero.
    private var indexJob: Job? = null
    private var indexHash: String = ""
    private var indexEngine: PdfTextEngine? = null
    private var indexComplete = true
    private var pageAdapter: PdfPageAdapter? = null

    private var currentPage = 0
    private var readingMode = ReadingMode.NORMAL
    private var currentZoomPct = 100
    private var activeColorHex = HighlightColors.DEFAULT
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

    // Chrome motion: bars/pill/find-bar/popup ride physics springs (vsync-driven,
    // so they run at the panel's refresh rate — 120 Hz where available).
    private lateinit var topBarSpring: ViewSpring
    private lateinit var bottomBarSpring: ViewSpring
    private lateinit var pillSpring: ViewSpring
    private lateinit var findBarSpring: ViewSpring
    private lateinit var selectionBarSpring: ViewSpring
    private lateinit var paletteSpring: ViewSpring
    private lateinit var hintSpring: ViewSpring
    private lateinit var commentBarSpring: ViewSpring

    /**
     * Spring that carries the page pill along its track while scrolling: a stiff,
     * critically damped follow (no overshoot) so the number glides with the page instead
     * of snapping between positions.
     */
    private val pillTrackSpec = SpringSpec(1100f, 1f)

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
        // A failure while wiring the reader must not take the whole app down with it:
        // record it and fall back to the library.
        try {
            setUpReader()
        } catch (t: Throwable) {
            CrashLog.record(this, t)
            Toast.makeText(this, "Could not open the reader: ${t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            goHome()
        }
    }

    private fun setUpReader() {
        requestHighRefreshRate()

        topBarSpring = ViewSpring(binding.topBar)
        bottomBarSpring = ViewSpring(binding.bottomBar)
        pillSpring = ViewSpring(binding.tvPagePill)
        findBarSpring = ViewSpring(binding.findBar)
        selectionBarSpring = ViewSpring(binding.selectionActionBar)
        paletteSpring = ViewSpring(binding.highlightPalette)
        hintSpring = ViewSpring(binding.tvModeHint)
        commentBarSpring = ViewSpring(binding.commentInputBar)

        // Tactile press physics on every chrome button.
        listOf(
            binding.btnBack, binding.btnDarkMode, binding.btnFind, binding.btnFindClose,
            binding.btnFindNext, binding.btnFindPrev, binding.btnShare, binding.btnMenu,
            binding.toolComment, binding.toolHighlight, binding.toolBookmark, binding.toolToc,
            binding.btnSelCopy, binding.btnSelHighlight, binding.btnSelNote,
            binding.btnSelCopyIcon, binding.btnSelHighlightIcon, binding.btnSelNoteIcon,
            binding.btnSelCloseIcon, binding.btnCommentCancel, binding.btnCommentSend
        ).forEach { it.applyPressSpring() }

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
            lifecycleScope.launch(NonCancellable) { repo.saveProgress(fileHash, savedPage) }
        }
        // Pause indexing with the file: flush a checkpoint now so reopening resumes near
        // this percentage. Nothing indexes in the background while the file is closed.
        indexJob?.cancel()
        indexJob = null
        val building = indexEngine
        if (building != null && !indexComplete && indexHash.isNotEmpty()) {
            val snapHash = indexHash
            val snapToc = tocTree
            lifecycleScope.launch(NonCancellable) {
                runCatching {
                    // Flush only the current (partial) segment, not the whole index.
                    val through = building.indexedThrough
                    if (through >= 0) {
                        val segPages = PdfIndexCache.SEGMENT_PAGES
                        val from = (through / segPages) * segPages
                        PdfIndexCache.saveSegment(
                            this@ReaderActivity, snapHash,
                            segmentIndex = from / segPages,
                            fromPage = from,
                            throughPage = through,
                            pageCount = building.pageCount,
                            tocTree = snapToc,
                            words = building.wordsInRange(from, through),
                            links = building.linksInRange(from, through)
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val te = indexEngine
        if (!indexComplete && te != null && indexHash.isNotEmpty() && indexHash == fileHash &&
            indexJob?.isActive != true
        ) {
            val hash = indexHash
            indexJob = lifecycleScope.launch {
                try {
                    continueIndexing(te, hash)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    binding.indexProgressGroup.visibility = View.GONE
                    indexComplete = true
                } catch (_: OutOfMemoryError) {
                    binding.indexProgressGroup.visibility = View.GONE
                    indexComplete = true
                }
            }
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
            topBarSpring.translationYTo(0f, SpringSpec.DEFAULT_SPATIAL)
            topBarSpring.alphaTo(1f, SpringSpec.DEFAULT_EFFECTS)
            bottomBarSpring.translationYTo(0f, SpringSpec.DEFAULT_SPATIAL)
            bottomBarSpring.alphaTo(1f, SpringSpec.DEFAULT_EFFECTS)
        } else {
            topBarSpring.translationYTo(-binding.topBar.height.toFloat(), SpringSpec.DEFAULT_SPATIAL)
            topBarSpring.alphaTo(0f, SpringSpec.DEFAULT_EFFECTS) {
                if (!barsVisible) binding.topBar.visibility = View.GONE
            }
            bottomBarSpring.translationYTo(binding.bottomBar.height.toFloat(), SpringSpec.DEFAULT_SPATIAL)
            bottomBarSpring.alphaTo(0f, SpringSpec.DEFAULT_EFFECTS) {
                if (!barsVisible) binding.bottomBar.visibility = View.GONE
            }
        }
    }

    private fun handleIntent(incoming: Intent?) {
        val uri = incoming?.data ?: run {
            // Recreated without a document (a task restored without its intent data):
            // go to the library instead of closing the app on the user.
            Toast.makeText(this, "No document file provided", Toast.LENGTH_SHORT).show()
            goHome()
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
        indexJob?.cancel()
        indexJob = null
        indexEngine = null
        indexHash = ""
        indexComplete = true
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
        annotationRenderer?.close()
        annotationRenderer = null
        effectivePdfUri = null
        convertedPdfFile = null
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
                // Snapshot the bytes into our own storage before anything reads them. A
                // content:// grant from Chrome/WhatsApp is temporary: without this copy the
                // document "runs out of session" the moment that app closes.
                val vaulted = DocumentVault.ensureReadable(this@ReaderActivity, uri)
                val readUri = vaulted.uri
                // Acrobat announces this too ("will create a local copy"): it is why the
                // document keeps working after the app that shared it is closed. If no copy
                // could be made, say so now rather than failing mysteriously later.
                val copyNote = when {
                    vaulted.imported -> R.string.copy_saved_toast
                    !vaulted.saved -> R.string.copy_unavailable_toast
                    else -> 0
                }
                if (copyNote != 0) {
                    Toast.makeText(this@ReaderActivity, copyNote, Toast.LENGTH_SHORT).show()
                }
                // Ask the copy first: with the sender gone, only the copy can still say
                // what kind of document this is.
                val officeKind = OfficeConverter.kindOf(this@ReaderActivity, readUri)
                    ?: OfficeConverter.kindOf(this@ReaderActivity, uri)
                // Fingerprinting a large file from a slow provider can take a moment.
                // Native PDFs don't need the hash to open, so the renderer starts now and
                // the hash finishes underneath; Office files need it up front (it names
                // the cached conversion), so those await it before converting.
                val hashDeferred = async { FileHasher.computeFingerprint(this@ReaderActivity, readUri) }
                val effectiveUri = if (officeKind == null) {
                    convertedPdfFile = null
                    readUri
                } else {
                    val (hash, _) = hashDeferred.await()
                    val converted = OfficeConverter.ensureConvertedPdf(
                        this@ReaderActivity, readUri, hash, officeKind
                    ) ?: error("Could not open this document")
                    convertedPdfFile = converted
                    Uri.fromFile(converted)
                }
                effectivePdfUri = effectiveUri
                opened = PdfRenderEngine.open(this@ReaderActivity, effectiveUri)
                val engine = opened ?: error("Cannot open document")
                renderEngine = engine
                val annRenderer = PdfAnnotationRenderer(this@ReaderActivity, effectiveUri)
                annotationRenderer = annRenderer
                engine.annotationOverlayProvider = { page, w, h ->
                    annRenderer.renderOverlay(page, w, h)
                }
                launch {
                    try {
                        annRenderer.warmUp()
                    } catch (_: Exception) {
                    }
                }
                val (hash, size) = hashDeferred.await()
                fileHash = hash

                val displayName = resolveDisplayName(uri, readUri)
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
                    }
                ).also { it.readingMode = readingMode }

                pageAdapter = adapter
                binding.rvPages.layoutManager = LinearLayoutManager(this@ReaderActivity)
                binding.rvPages.itemAnimator = null
                binding.rvPages.setItemViewCacheSize(4)
                binding.rvPages.adapter = adapter
                adapter.wordsProvider = { p -> textEngine?.wordsIfReady(p).orEmpty() }
                attachHostDragListeners()

                currentPage = doc.lastPage.coerceIn(0, (engine.pageCount - 1).coerceAtLeast(0))
                binding.rvPages.scrollToPosition(currentPage)
                adapter.prefetchAround(currentPage)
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
                indexJob = lifecycleScope.launch {
                    try {
                        loadOrBuildIndex(effectiveUri, hash)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        binding.indexProgressGroup.visibility = View.GONE
                        indexComplete = true
                    } catch (_: OutOfMemoryError) {
                        binding.indexProgressGroup.visibility = View.GONE
                        indexComplete = true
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
        TLog.e("Reader", "open failed: $message")
        if (renderEngine !== opened) opened?.close()
        binding.loadingOverlay.visibility = View.GONE
        // The usual cause is a lost temporary grant ("run out of session"). Don't trap the
        // user in a blank reader behind a dialog: say it in one line and go back to the
        // library, where the same file can be re-opened deliberately.
        val accessLost = message?.let {
            it.contains("Permission", true) || it.contains("ENOENT", true) ||
                it.contains("FileNotFound", true) || it.contains("denied", true) ||
                it.contains("descriptor", true)
        } == true
        val text = if (accessLost) getString(R.string.access_lost_toast)
        else "Could not open document: $message"
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        goHome()
    }

    /**
     * Back to the library instead of an empty screen. Closing the reader is only correct
     * when it *is* the whole app task (opened from another app); otherwise the user would
     * see T-reader "exit itself".
     */
    private fun goHome() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
        } catch (_: Exception) {
            // Fall through to finish(); there is nothing else to show.
        }
        finish()
    }

    private suspend fun loadOrBuildIndex(uri: Uri, hash: String) {
        val cached = PdfIndexCache.load(this, hash)
        if (cached != null && cached.pageCount > 0 &&
            cached.indexedThrough >= cached.pageCount - 1
        ) {
            tocTree = cached.tocTree
            textEngine = PdfTextEngine.fromCache(cached)
            indexComplete = true
            binding.indexProgressGroup.visibility = View.GONE
            return
        }

        // No cache yet, or only a partial one from a session closed mid-index: reopen the
        // document, seed it with whatever was already indexed (search/selection work on
        // those pages immediately), then continue building from the saved percentage.
        val te = PdfTextEngine.open(this, uri)
        if (te == null) {
            binding.indexProgressGroup.visibility = View.GONE
            indexComplete = true
            return
        }
        if (cached != null) {
            te.preload(cached.wordsByPage, cached.links, cached.indexedThrough)
        }
        textEngine = te
        indexEngine = te
        indexHash = hash
        indexComplete = false
        tocTree = if (cached != null && cached.tocTree.isNotEmpty()) cached.tocTree else try {
            te.extractTocTree()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        continueIndexing(te, hash)
    }

    /** Builds (or resumes) the search index on [te], checkpointing progress to disk so
     *  closing the file mid-build resumes at this percentage next time. Runs only while
     *  the activity is alive; onPause cancels it, onResume relaunches it. */
    private suspend fun continueIndexing(te: PdfTextEngine, hash: String) {
        val total = te.pageCount
        val resumePct = if (total > 0) {
            (((te.indexedThrough + 1).toFloat() / total) * 100f).toInt().coerceIn(0, 100)
        } else 0
        binding.progressIndexCircle.progress = resumePct
        binding.tvIndexPercent.text = "$resumePct%"
        binding.indexProgressGroup.alpha = 1f
        binding.indexProgressGroup.visibility = View.VISIBLE

        val toc = tocTree
        // Persist fixed [SEGMENT_PAGES]-page segments as they complete instead of
        // re-serializing the whole index at every checkpoint (O(n^2) on big books).
        val segPages = PdfIndexCache.SEGMENT_PAGES
        val startSegFrom = ((te.indexedThrough + 1) / segPages) * segPages
        var nextSegEnd = startSegFrom + segPages - 1
        val wordsMap = te.buildFullIndex(
            startPage = te.indexedThrough + 1,
            onCheckpoint = { through ->
                while (through >= nextSegEnd) {
                    val from = nextSegEnd - segPages + 1
                    PdfIndexCache.saveSegment(
                        this, hash,
                        segmentIndex = from / segPages,
                        fromPage = from,
                        throughPage = nextSegEnd,
                        pageCount = total,
                        tocTree = toc,
                        words = te.wordsInRange(from, nextSegEnd),
                        links = te.linksInRange(from, nextSegEnd)
                    )
                    nextSegEnd += segPages
                }
            }
        ) { pct ->
            runOnUiThread {
                binding.progressIndexCircle.progress = pct
                binding.tvIndexPercent.text = "$pct%"
            }
        }
        PdfIndexCache.save(this, hash, total, toc, wordsMap, te.allLinks(), total - 1)
        indexComplete = true
        if (indexEngine === te) indexEngine = null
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
                if (newState == RecyclerView.SCROLL_STATE_IDLE) pageAdapter?.prefetchAround(currentPage)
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
                    pillSpring.cancelAll()
                    pillSpring.resetAlpha(1f)
                    pillSpring.resetTranslationX(0f)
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
                        // Keep the spring where the finger is, so letting go glides from
                        // here to the nearest page slot instead of jumping back first.
                        pillSpring.resetTranslationY(y)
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
                lifecycleScope.launch {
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
            binding.dotYellow, binding.dotGreen, binding.dotPink, binding.dotBlue
        ).zip(HighlightColors.PALETTE.map { it.first })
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
            topBarSpring.translationYTo(-binding.topBar.height.toFloat(), SpringSpec.DEFAULT_SPATIAL)
            topBarSpring.alphaTo(0f, SpringSpec.DEFAULT_EFFECTS) {
                binding.topBar.visibility = View.GONE
            }
            binding.findBar.visibility = View.VISIBLE
            val findShift = binding.findBar.height.toFloat()
                .let { if (it == 0f) -54f * resources.displayMetrics.density else -it }
            findBarSpring.resetTranslationY(findShift)
            findBarSpring.resetAlpha(0f)
            findBarSpring.translationYTo(0f, SpringSpec.DEFAULT_SPATIAL)
            findBarSpring.alphaTo(1f, SpringSpec.DEFAULT_EFFECTS)
            binding.etFindQuery.requestFocus()
            showKeyboard(binding.etFindQuery)
        }
        binding.btnFindClose.setOnClickListener {
            hideKeyboard(binding.etFindQuery)
            findBarSpring.translationYTo(-binding.findBar.height.toFloat(), SpringSpec.DEFAULT_SPATIAL) {
                binding.findBar.visibility = View.GONE
            }
            findBarSpring.alphaTo(0f, SpringSpec.DEFAULT_EFFECTS)
            binding.topBar.visibility = View.VISIBLE
            topBarSpring.translationYTo(0f, SpringSpec.DEFAULT_SPATIAL)
            topBarSpring.alphaTo(1f, SpringSpec.DEFAULT_EFFECTS)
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
            selEndPage = pageIndex
            selEndAnchorNorm = words[bestIdx].rect.centerX() to words[bestIdx].rect.bottom
            pageAdapter?.setWordSelection(pageIndex, words, bestIdx, bestIdx)
            showSelectionBar()
            // Warm the neighbouring pages' word caches so a handle drag can cross pages
            // instantly (the full index usually has them already; this covers lazy indexing).
            lifecycleScope.launch {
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
        binding.selectionActionBar.visibility = View.GONE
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
        if (te != null) {
            lifecycleScope.launch {
                te.getWordsForPage(targetPage)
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
        lifecycleScope.launch {
            runCatching { te.getWordsForPage(page) }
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
                lifecycleScope.launch {
                    te.getWordsForPage(missing)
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
        pill.visibility = View.VISIBLE
        pill.elevation = 6f * resources.displayMetrics.density
        pillSpring.translationXTo(0f, SpringSpec.DEFAULT_SPATIAL)
        pillSpring.alphaTo(1f, SpringSpec.DEFAULT_EFFECTS)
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
        pillSpring.translationXTo(peekShift, SpringSpec.DEFAULT_SPATIAL)
        pillSpring.alphaTo(0f, SpringSpec.DEFAULT_EFFECTS) {
            if (pillPeeking) pill.visibility = View.INVISIBLE
        }
    }

    // ---- Floating selection popup (anchored above the selected text, Acrobat-style) ----

    private fun showSelectionBar() {
        if (selectionDragInProgress || selPageIdx < 0 || selLineRects.isEmpty()) return
        binding.selectionActionBar.visibility = View.VISIBLE
        positionSelectionBar()
        // Springy pop (posted so the layout pass above has set the pivot first).
        binding.selectionActionBar.post { selectionBarSpring.popIn() }
    }

    private fun hideSelectionBar() {
        selectionBarSpring.popOutThenGone()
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
            ?: selEndAnchorNorm?.let { endAnchor ->
                if (selEndPage >= 0) pageAdapter?.selectionAnchorScreen(selEndPage, endAnchor.first, endAnchor.second) else null
            }
        if (screen == null) {
            // Selection page scrolled off / recycled: hide until it is attached again
            // (the scroll listener repositions when it returns).
            selectionBarSpring.cancelAll()
            bar.scaleX = 1f
            bar.scaleY = 1f
            bar.alpha = 1f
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
        var placedBelow = false
        if (y < 8f * dp) {
            y = anchorRelY + 30f * dp
            placedBelow = true
        }
        val maxY = (binding.canvasContainer.height - bh - 8f * dp).coerceAtLeast(8f * dp)
        bar.translationY = y.coerceIn(8f * dp, maxY)
        // Pop pivot: bottom edge when floating above the text, top edge when below it.
        bar.pivotX = bw / 2f
        bar.pivotY = if (placedBelow) 0f else bh.toFloat()
    }

    private fun updatePagePillPosition(pageIndex: Int, expanded: Boolean) {
        val total = renderEngine?.pageCount ?: 1
        val newText = if (expanded) "${pageIndex + 1} / $total" else "${pageIndex + 1}"
        if (binding.tvPagePill.text.toString() != newText) binding.tvPagePill.text = newText
        // Not laid out yet: the track length is unknown, the next scroll/layout pass fixes it.
        if (binding.canvasContainer.height <= 0 || binding.tvPagePill.height <= 0) return
        val margin = (binding.tvPagePill.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        val target = PagePillGeometry.translationY(
            pageIndex = pageIndex,
            total = total,
            containerHeight = binding.canvasContainer.height,
            pillHeight = binding.tvPagePill.height,
            margin = margin
        )
        if (isDraggingPagePill) {
            // The finger owns the pill mid-scrub: follow it exactly, no lag, no bounce.
            pillSpring.resetTranslationY(target)
        } else {
            // Spring instead of setting translationY: retargeting every scroll frame keeps
            // the pill glued to the scroll position without the per-frame snap that made
            // it look jumpy. Critically damped, so it tracks smoothly and never wobbles.
            pillSpring.translationYTo(target, pillTrackSpec)
        }
    }

    private fun clearAllModes() {
        if (pendingCommentPos != null) cancelCommentInput()
        if (highlightActive) {
            highlightActive = false
            pageAdapter?.highlightMode = false
            paletteSpring.popOutThenGone()
            binding.ivToolHighlight.setColorFilter(getColor(R.color.text_primary))
            binding.tvToolHighlight.setTextColor(getColor(R.color.text_secondary))
        }
        if (commentModeActive) {
            commentModeActive = false
            pageAdapter?.commentPlacementMode = false
            binding.ivToolComment.setColorFilter(getColor(R.color.text_primary))
            binding.tvToolComment.setTextColor(getColor(R.color.text_secondary))
        }
        hintSpring.popOutThenGone()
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
            paletteSpring.popIn()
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
            hintSpring.popIn(0.9f)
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
        hintSpring.popIn(0.9f)
        binding.bottomBar.visibility = View.GONE
        binding.commentInputBar.visibility = View.VISIBLE
        commentBarSpring.popIn(0.92f)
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
                        colorHex = HighlightColors.NOTE_YELLOW,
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
        commentBarSpring.popOutThenGone()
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
        lifecycleScope.launch { repo.deleteAnnotations(rows.map { it.id }) }
    }

    override fun selectAnnotation(annotation: AnnotationEntity) {
        pageAdapter?.activeAnnotationId = annotation.id
        if (annotation.pageIndex != currentPage) jumpToPage(annotation.pageIndex)
    }

    override fun saveNote(annotation: AnnotationEntity, note: String) {
        val rows = groupOf(annotation.id)
        lifecycleScope.launch {
            val firstId = rows.firstOrNull()?.id ?: return@launch
            repo.updateHighlightNote(firstId, rows.map { it.id }, note)
        }
    }

    override fun changeColor(annotation: AnnotationEntity, hex: String) {
        val rows = groupOf(annotation.id)
        lifecycleScope.launch { repo.recolorAnnotations(rows.map { it.id }, hex) }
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

    // ---- Go-to-page (Adobe-style dialog) ----

    private fun showJumpToPageDialog() {
        val total = renderEngine?.pageCount ?: return
        if (total <= 0) return
        val view = layoutInflater.inflate(R.layout.dialog_go_to_page, null)
        val input = view.findViewById<EditText>(R.id.etGoPage)
        view.findViewById<TextView>(R.id.tvGoRange).text = "1 - $total"
        // The box starts EMPTY — the current page is shown as the hint instead — so a tap
        // lands in a blank field and the number can be typed straight away, instead of
        // having to delete the pre-filled one first.
        input.hint = "Page number · now on ${currentPage + 1}"
        input.setText("")
        // Belt and braces: if text ever does appear (IME/paste restore), the first tap on
        // the box clears it before the keyboard focus settles.
        input.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && input.text.isNotEmpty()) {
                input.text.clear()
            }
            false
        }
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
            schedulePagePillHide()
        }
        dialog.show()
        input.post {
            input.requestFocus()
            showKeyboard(input)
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
        val uri = pdfUri ?: effectivePdfUri ?: return
        try {
            // Office documents: share the CONVERTED pdf (via FileProvider), not the
            // original .docx/.pptx bytes mislabelled as application/pdf. Everything else
            // is shared as the document's own URI, exactly as before.
            val shareUri = convertedPdfFile?.let { file ->
                FileProvider.getUriForFile(this, FILE_PROVIDER_AUTHORITY, file)
            } ?: uri
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newUri(contentResolver, "PDF", shareUri)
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

    /**
     * Document name. The provider query is best-effort on purpose: once the app that shared
     * the file is gone, that query throws SecurityException — which used to abort the open
     * even though the private copy was sitting right there. The copy keeps the original
     * file name, so it is the reliable fallback.
     */
    private fun resolveDisplayName(source: Uri, readable: Uri): String {
        runCatching {
            contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                        }
                    }
                }
        }
        return readable.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: source.lastPathSegment?.substringAfterLast('/')
            ?: "Document.pdf"
    }

    override fun onDestroy() {
        if (::binding.isInitialized) {
            binding.tvPagePill.removeCallbacks(hidePagePillRunnable)
            binding.selectionActionBar.removeCallbacks(selBarPositionRunnable)
        }
        findJob?.cancel()
        textEngine?.close()
        renderEngine?.close()
        annotationRenderer?.close()
        super.onDestroy()
    }
}
