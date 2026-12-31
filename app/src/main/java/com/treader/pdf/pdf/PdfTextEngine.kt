package com.treader.pdf.pdf

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import com.treader.pdf.TLog
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitWidthDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination
import java.io.IOException
import java.util.Locale

data class TocNode(
    val title: String,
    val pageIndex: Int,
    val depth: Int,
    val children: List<TocNode> = emptyList(),
    var isExpanded: Boolean = false,
    val top: Float = 0f
)

/** A tappable area in the PDF that leads to another place in it. All values are 0..1. */
data class PageLink(val rect: RectF, val targetPage: Int, val targetTop: Float)

data class SearchMatch(val pageIndex: Int, val rect: RectF, val snippet: String)

/** Word token with full-height normalized bounds (0f..1f) for crisp highlighting & selection */
data class WordToken(val text: String, val rect: RectF)

/** Expands ligature glyphs (\uFB00-\uFB06) so search and copy treat them as plain letters. */
internal fun normalizeLigatures(s: String): String {
    if (s.none { it.code in 0xFB00..0xFB06 }) return s
    val sb = StringBuilder(s.length + 4)
    for (ch in s) {
        when (ch) {
            '\uFB00' -> sb.append("ff")
            '\uFB01' -> sb.append("fi")
            '\uFB02' -> sb.append("fl")
            '\uFB03' -> sb.append("ffi")
            '\uFB04' -> sb.append("ffl")
            '\uFB05', '\uFB06' -> sb.append("st")
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}

class PdfTextEngine(
    private val document: PDDocument? = null,
    preloadedWords: Map<Int, List<WordToken>> = emptyMap(),
    private val cachedPageCount: Int = 0,
    preloadedLinks: Map<Int, List<PageLink>> = emptyMap()
) {

    private val docMutex = Mutex()
    private val linkCache = ConcurrentHashMap<Int, List<PageLink>>(preloadedLinks)

    /** Links of a page if already known; null if they have not been read yet. */
    fun linksIfReady(pageIndex: Int): List<PageLink>? =
        if (document == null) linkCache[pageIndex].orEmpty() else linkCache[pageIndex]

    fun wordsIfReady(pageIndex: Int): List<WordToken> =
        synchronized(wordCache) { wordCache[pageIndex].orEmpty() }

    /** Merges a previously saved partial index into this (document-backed) engine, so the
     *  build can continue from [through] instead of redoing those pages. */
    fun preload(words: Map<Int, List<WordToken>>, links: Map<Int, List<PageLink>>, through: Int) {
        synchronized(wordCache) { wordCache.putAll(words) }
        linkCache.putAll(links)
        if (through > indexedThrough) indexedThrough = through
    }

    fun wordsSnapshot(): Map<Int, List<WordToken>> =
        synchronized(wordCache) { HashMap(wordCache) }

    fun allLinks(): Map<Int, List<PageLink>> = HashMap(linkCache)

    /** Words for one page range only — lets the cache persist incremental segments
     *  without snapshot-copying (and re-serializing) the whole index each checkpoint. */
    fun wordsInRange(fromPage: Int, throughPage: Int): Map<Int, List<WordToken>> =
        synchronized(wordCache) { wordCache.filterKeys { it in fromPage..throughPage } }

    fun linksInRange(fromPage: Int, throughPage: Int): Map<Int, List<PageLink>> =
        linkCache.filterKeys { it in fromPage..throughPage }

    suspend fun getLinksForPage(pageIndex: Int): List<PageLink> = withContext(Dispatchers.IO) {
        linkCache[pageIndex]?.let { return@withContext it }
        val doc = document ?: return@withContext emptyList()
        docMutex.withLock {
            if (closed || pageIndex < 0 || pageIndex >= pageCount) return@withLock emptyList()
            val links = try { readLinks(doc, pageIndex) } catch (_: Exception) { emptyList() }
            linkCache[pageIndex] = links
            links
        }
    }

    private fun readLinks(doc: PDDocument, pageIndex: Int): List<PageLink> {
        val page = doc.getPage(pageIndex)
        val crop = page.cropBox
        val w = crop.width.coerceAtLeast(1f)
        val h = crop.height.coerceAtLeast(1f)
        val rotation = ((page.rotation % 360) + 360) % 360
        return page.annotations.filterIsInstance<PDAnnotationLink>().mapNotNull { link ->
            try {
                val destination = link.destination ?: (link.action as? PDActionGoTo)?.destination
                val target = resolve(doc, destination) ?: return@mapNotNull null
                val area = link.rectangle
                val a = toScreen(area.lowerLeftX - crop.lowerLeftX, crop.upperRightY - area.upperRightY, 0, rotation, w, h)
                val b = toScreen(area.upperRightX - crop.lowerLeftX, crop.upperRightY - area.lowerLeftY, 0, rotation, w, h)
                val rect = RectF(
                    minOf(a.first, b.first), minOf(a.second, b.second),
                    maxOf(a.first, b.first), maxOf(a.second, b.second)
                )
                PageLink(rect, target.first, target.second)
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Page index and height on that page (0 = top) that a destination points to. */
    private fun resolve(doc: PDDocument, destination: PDDestination?): Pair<Int, Float>? {
        val target = when (destination) {
            is PDNamedDestination -> doc.documentCatalog.findNamedDestinationPage(destination)
            is PDPageDestination -> destination
            else -> null
        } ?: return null
        val index = target.retrievePageNumber()
        if (index < 0 || index >= pageCount) return null
        val page = doc.getPage(index)
        val y = when (target) {
            is PDPageXYZDestination -> target.top
            is PDPageFitWidthDestination -> target.top
            else -> -1
        }
        val top = if (y > 0 && page.rotation == 0) {
            ((page.cropBox.upperRightY - y) / page.cropBox.height.coerceAtLeast(1f)).coerceIn(0f, 1f)
        } else 0f
        return index to top
    }
    private val wordCache = HashMap<Int, List<WordToken>>(preloadedWords)

    /** Lowercased page text + word boundaries for [search], cached per page list
     *  instance so repeat queries don't rebuild/lowercase every page again.
     *  Identity-keyed: preload/build replaces the list instance, invalidating it. */
    private class SearchText(
        val words: List<WordToken>,
        val text: String,
        val starts: IntArray,
        val ends: IntArray
    )

    private val searchTextCache = ConcurrentHashMap<Int, SearchText>()
    private var searchTextChars = 0 // guarded by synchronized(searchTextCache)

    private fun searchTextFor(pageIndex: Int, words: List<WordToken>): SearchText {
        searchTextCache[pageIndex]?.let { if (it.words === words) return it }
        val capacity = words.sumOf { it.text.length + 1 }
        val sb = StringBuilder(capacity)
        val starts = IntArray(words.size)
        val ends = IntArray(words.size)
        for (i in words.indices) {
            starts[i] = sb.length
            sb.append(normalizeLigatures(words[i].text).lowercase(Locale.ROOT))
            ends[i] = sb.length
            sb.append(' ')
        }
        val built = SearchText(words, sb.toString(), starts, ends)
        synchronized(searchTextCache) {
            val replaced = searchTextCache.put(pageIndex, built)
            searchTextChars += built.text.length - (replaced?.text?.length ?: 0)
            if (searchTextChars > MAX_SEARCH_CACHE_CHARS) {
                // Bound memory on huge books: drop everything and keep only this page.
                searchTextCache.clear()
                searchTextCache[pageIndex] = built
                searchTextChars = built.text.length
            }
        }
        return built
    }

    /** Highest page index fully indexed (words + links), or -1 when nothing is indexed.
     *  Persisted with the index cache so a session closed mid-build resumes there
     *  instead of restarting from zero. */
    @Volatile var indexedThrough: Int = preloadedWords.keys.maxOrNull() ?: -1

    val pageCount: Int = document?.numberOfPages ?: cachedPageCount
    @Volatile private var closed = false

    suspend fun extractTocTree(): List<TocNode> = withContext(Dispatchers.IO) {
        val doc = document ?: return@withContext emptyList()
        docMutex.withLock {
            if (closed) return@withLock emptyList()
            val visited = HashSet<Any>() // guards against looping outlines
            val outline = doc.documentCatalog.documentOutline ?: return@withLock emptyList()

            fun buildChildren(first: PDOutlineItem?, depth: Int): List<TocNode> {
                val list = mutableListOf<TocNode>()
                var current = first
                while (current != null && visited.add(current.cosObject)) {
                    val exact = try {
                        resolve(doc, current.destination ?: (current.action as? PDActionGoTo)?.destination)
                    } catch (_: Exception) {
                        null
                    }
                    val pageIndex = exact?.first ?: try {
                        val destPage = current.findDestinationPage(doc)
                        if (destPage != null) doc.pages.indexOf(destPage) else -1
                    } catch (_: Exception) {
                        -1
                    }
                    val children = if (depth < 4) buildChildren(current.firstChild, depth + 1) else emptyList()
                    val title = current.title?.trim().orEmpty()
                    if (title.isNotEmpty() && (pageIndex >= 0 || children.isNotEmpty())) {
                        val fallbackPage = if (pageIndex >= 0) pageIndex else children.firstOrNull()?.pageIndex ?: 0
                        list.add(TocNode(title, fallbackPage, depth, children, isExpanded = false, top = exact?.second ?: 0f))
                    }
                    current = current.nextSibling
                }
                return list
            }

            buildChildren(outline.firstChild, 0)
        }
    }

    suspend fun getWordsForPage(pageIndex: Int): List<WordToken> = withContext(Dispatchers.IO) {
        synchronized(wordCache) { wordCache[pageIndex]?.let { return@withContext it } }
        val doc = document ?: return@withContext emptyList()
        if (closed || pageIndex < 0 || pageIndex >= pageCount) return@withContext emptyList()

        docMutex.withLock {
            synchronized(wordCache) { wordCache[pageIndex]?.let { return@withLock it } }
            if (closed) return@withLock emptyList()
            val page = try { doc.getPage(pageIndex) } catch (_: Exception) { return@withLock emptyList() }
            // The renderer shows the crop box, turned by the page's /Rotate value
            val pw = page.cropBox.width.coerceAtLeast(1f)
            val ph = page.cropBox.height.coerceAtLeast(1f)
            val rotation = ((page.rotation % 360) + 360) % 360
            val words = mutableListOf<WordToken>()

            val stripper = object : PDFTextStripper() {
                @Throws(IOException::class)
                override fun writeString(text: String, textPositions: List<TextPosition>) {
                    val sb = StringBuilder()
                    var box: RectF? = null

                    fun flushWord() {
                        val w = normalizeLigatures(sb.toString().trim())
                        val b = box
                        if (w.isNotEmpty() && b != null && b.width() > 0f) {
                            val padded = RectF(
                                (b.left - 0.0015f).coerceIn(0f, 1f),
                                (b.top - 0.001f).coerceIn(0f, 1f),
                                (b.right + 0.0015f).coerceIn(0f, 1f),
                                (b.bottom + 0.001f).coerceIn(0f, 1f)
                            )
                            words.add(WordToken(w, padded))
                        }
                        sb.clear()
                        box = null
                    }

                    for (tp in textPositions) {
                        val ch = tp.unicode.orEmpty()
                        if (ch.isBlank()) {
                            flushWord()
                            continue
                        }
                        val fs = maxOf(tp.fontSizeInPt, tp.heightDir)
                        // Balanced Acrobat-style box (~0.78em up / ~0.24em down = ~1.02em):
                        // hugs the glyphs with a small margin above ascenders and below
                        // descenders. The old 0.90em/0.25em (1.15em) box left ~0.2em of empty
                        // colour above cap height, so highlights looked overheight.
                        val ascender = fs * 0.78f
                        val descender = fs * 0.24f
                        val x0 = tp.xDirAdj
                        val x1 = tp.xDirAdj + tp.widthDirAdj
                        val y0 = tp.yDirAdj - ascender
                        val y1 = tp.yDirAdj + descender
                        val p = toScreen(x0, y0, tp.dir.toInt(), rotation, pw, ph)
                        val q = toScreen(x1, y1, tp.dir.toInt(), rotation, pw, ph)
                        val l = minOf(p.first, q.first).coerceIn(0f, 1f)
                        val t = minOf(p.second, q.second).coerceIn(0f, 1f)
                        val r = maxOf(p.first, q.first).coerceIn(0f, 1f)
                        val b = maxOf(p.second, q.second).coerceIn(0f, 1f)
                        sb.append(ch)
                        val cur = box
                        if (cur == null) box = RectF(l, t, r, b) else cur.union(l, t, r, b)
                    }
                    flushWord()
                }
            }
            stripper.startPage = pageIndex + 1
            stripper.endPage = pageIndex + 1
            try {
                stripper.getText(doc)
            } catch (_: Exception) {
                return@withLock emptyList()
            }

            synchronized(wordCache) { wordCache[pageIndex] = words }
            words
        }
    }

    /**
     * Indexes pages from [startPage] to the end, emitting progress percentages (0..100,
     * always relative to the whole document so a resumed build starts at its saved %).
     * [onCheckpoint] fires at most every ~2 s with the last completed page, letting the
     * caller persist partial progress; [indexedThrough] is updated after every page.
     */
    suspend fun buildFullIndex(
        startPage: Int = 0,
        onCheckpoint: (suspend (Int) -> Unit)? = null,
        onProgress: suspend (Int) -> Unit
    ): Map<Int, List<WordToken>> =
        withContext(Dispatchers.IO) {
            val total = pageCount
            if (total <= 0) {
                onProgress(100)
                return@withContext emptyMap()
            }
            var lastReported = -1
            var lastCheckpointNs = 0L
            for (i in startPage.coerceIn(0, total) until total) {
                ensureActive()
                getWordsForPage(i)
                getLinksForPage(i)
                indexedThrough = i
                val pct = (((i + 1).toFloat() / total.toFloat()) * 100f).toInt().coerceIn(0, 100)
                if (pct != lastReported) {
                    lastReported = pct
                    onProgress(pct)
                }
                if (onCheckpoint != null) {
                    val now = System.nanoTime()
                    if (now - lastCheckpointNs >= 2_000_000_000L) {
                        lastCheckpointNs = now
                        onCheckpoint(i)
                    }
                }
            }
            indexedThrough = total - 1
            synchronized(wordCache) { HashMap(wordCache) }
        }

    /** Fast word-cache search (works immediately from cached JSON without loading PDFBox!). */
    suspend fun search(query: String): List<SearchMatch> = withContext(Dispatchers.IO) {
        val needle = normalizeLigatures(query).trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return@withContext emptyList()
        val matches = mutableListOf<SearchMatch>()
        val total = pageCount

        for (pageIdx in 0 until total) {
            val words = getWordsForPage(pageIdx)
            if (words.isEmpty()) continue
            // Lowercased page text + word boundaries, cached per page (see
            // searchTextFor): repeat queries skip the rebuild entirely.
            val searchText = searchTextFor(pageIdx, words)
            val starts = searchText.starts
            val ends = searchText.ends
            val lower = searchText.text
            var pos = 0
            while (true) {
                val found = lower.indexOf(needle, pos)
                if (found < 0) break
                val end = found + needle.length
                var union: RectF? = null
                var snippetStart = 0
                var snippetEnd = words.lastIndex
                var firstWord = -1
                var lastWord = -1
                // First word whose end is past the match start (ends are monotonic),
                // then only the overlapping words — not a scan of the whole page.
                var lo = 0
                var hi = ends.lastIndex
                var firstCandidate = ends.size
                while (lo <= hi) {
                    val mid = (lo + hi) / 2
                    if (ends[mid] > found) {
                        firstCandidate = mid
                        hi = mid - 1
                    } else {
                        lo = mid + 1
                    }
                }
                for (i in firstCandidate until words.size) {
                    if (starts[i] >= end) break
                    if (firstWord < 0) firstWord = i
                    lastWord = i
                    val r = words[i].rect
                    if (union == null) union = RectF(r) else union.union(r)
                }
                if (union != null && firstWord >= 0) {
                    snippetStart = (firstWord - 3).coerceAtLeast(0)
                    snippetEnd = (lastWord + 4).coerceAtMost(words.lastIndex)
                    val snippet = (snippetStart..snippetEnd).joinToString(" ") { words[it].text }
                    matches.add(SearchMatch(pageIdx, union, snippet))
                }
                pos = end
                if (matches.size >= 300) return@withContext matches
            }
        }
        matches
    }

    suspend fun extractSnippetInRect(pageIndex: Int, normRect: RectF): String = withContext(Dispatchers.IO) {
        val words = getWordsForPage(pageIndex)
        words.filter { normRect.contains(it.rect.centerX(), it.rect.centerY()) }
            .joinToString(" ") { it.text }
            .take(180)
    }

    /** Waits for any running page read before closing the document. */
    fun close() {
        closed = true
        CoroutineScope(Dispatchers.IO).launch {
            docMutex.withLock {
                try { document?.close() } catch (_: Exception) {}
            }
        }
    }

    /** Maps a point from PDFBox's text-upright space to 0..1 coordinates of the displayed page. */
    private fun toScreen(x: Float, y: Float, dir: Int, rotation: Int, w: Float, h: Float): Pair<Float, Float> {
        val (u, v) = when (dir) {
            90 -> y to h - x
            180 -> w - x to h - y
            270 -> w - y to x
            else -> x to y
        }
        val a = u / w
        val b = v / h
        return when (rotation) {
            90 -> 1f - b to a
            180 -> 1f - a to 1f - b
            270 -> b to 1f - a
            else -> a to b
        }
    }

    companion object {
        /** Cap on total cached search-text characters (~16 MB of UTF-16). */
        private const val MAX_SEARCH_CACHE_CHARS = 8 * 1024 * 1024

        @Volatile
        private var pdfBoxInitialized = false

        fun ensurePdfBox(context: Context) {
            if (!pdfBoxInitialized) {
                synchronized(this) {
                    if (!pdfBoxInitialized) {
                        PDFBoxResourceLoader.init(context.applicationContext)
                        pdfBoxInitialized = true
                    }
                }
            }
        }

        fun fromCache(cached: CachedPdfIndex): PdfTextEngine {
            return PdfTextEngine(
                document = null,
                preloadedWords = cached.wordsByPage,
                cachedPageCount = cached.pageCount, preloadedLinks = cached.links)
        }

        suspend fun open(context: Context, uri: Uri): PdfTextEngine? = withContext(Dispatchers.IO) {
            try {
                ensurePdfBox(context)
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    PdfTextEngine(PDDocument.load(stream, MemoryUsageSetting.setupMixed(32L * 1024 * 1024)))
                }
            } catch (e: Exception) {
                TLog.w("PdfTextEngine", "open failed", e)
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }
}
