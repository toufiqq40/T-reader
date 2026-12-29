package com.treader.pdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Pure render-width math (kept Android-free so it can be unit-tested on the JVM). */
object RenderSizing {
    /**
     * Returns a bitmap width which is sharp at [scale], quantised to 256px steps. The
     * calculation is deliberately defensive: malformed sizes/scale values and small thumbnail
     * caps must never result in a negative bitmap or an illegal coerceIn range.
     */
    fun widthFor(baseWidth: Int, scale: Float, maxWidth: Int): Int {
        val cap = maxWidth.coerceAtLeast(1)
        // Page layouts have a 360px floor; thumbnail callers use their own render path and can
        // still request smaller widths through PdfRenderEngine.renderThumbnail.
        val base = baseWidth.coerceAtLeast(360).coerceAtMost(cap)
        val safeScale = if (scale.isFinite() && scale > 1.05f) scale else 1f
        if (safeScale <= 1.05f) return base

        val raw = base.toDouble() * safeScale.toDouble()
        if (!raw.isFinite() || raw >= cap) return cap
        val quantised = (((raw + 255.0) / 256.0).toLong() * 256L).coerceAtMost(cap.toLong())
        return quantised.coerceIn(base.toLong(), cap.toLong()).toInt()
    }
}

/**
 * Owns one Android [PdfRenderer]. Android permits only one open page at a time, so all page
 * and thumbnail renders share a mutex. Bitmaps are cached independently from the native
 * renderer and are never recycled while a view may still be drawing them.
 */
class PdfRenderEngine(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    private val defaultAspect: Float
) {
    val pageCount: Int = renderer.pageCount

    /** Optional annotation/form appearance overlay, composited inside the render lock. */
    var annotationOverlayProvider: (suspend (Int, Int, Int) -> Bitmap?)? = null

    private val mutex = Mutex()
    private val aspectCache = ConcurrentHashMap<Int, Float>()
    @Volatile private var closed = false
    @Volatile private var closeJob: Job? = null

    private val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).coerceAtLeast(1024L)
    private val maxCacheKb = ((heapKb / 4L).coerceIn(8 * 1024L, 64 * 1024L)
        .coerceAtMost((heapKb / 3L).coerceAtLeast(1024L))).toInt()

    // Largest single-page allocation. Keep it below the heap even on low-memory devices.
    private val maxPixels: Long = run {
        val heapBytes = Runtime.getRuntime().maxMemory()
        val desired = (heapBytes / 16L).coerceIn(4_000_000L, 16_000_000L)
        minOf(desired, (heapBytes / 8L).coerceAtLeast(1_000_000L))
    }

    private data class CacheKey(val prefix: String, val page: Int, val width: Int) {
        fun encode(): String = "${prefix}_${page}_$width"
        companion object {
            fun decode(key: String): CacheKey? {
                val parts = key.split('_')
                if (parts.size != 3) return null
                val page = parts[1].toIntOrNull() ?: return null
                val width = parts[2].toIntOrNull() ?: return null
                return CacheKey(parts[0], page, width)
            }
        }
    }

    /* Keys are tracked per page so fallback lookup does not copy the whole LRU on every bind. */
    private val keysByPage = ConcurrentHashMap<Int, MutableSet<String>>()
    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int =
            (bitmap.byteCount / 1024L).coerceAtLeast(1L).toInt()

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            // LruCache also reports replacements. The render path tracks the key again immediately
            // after put(), so untracking here is safe and avoids re-entering get() from inside the
            // LRU's own synchronized bookkeeping.
            CacheKey.decode(key)?.let { decoded -> untrack(decoded.page, key) }
        }
    }

    private fun key(prefix: String, pageIndex: Int, width: Int): String =
        CacheKey(prefix, pageIndex, width).encode()

    private fun track(key: String, pageIndex: Int) {
        keysByPage.compute(pageIndex) { _, current ->
            val keys = current ?: Collections.synchronizedSet(HashSet())
            synchronized(keys) { keys.add(key) }
            keys
        }
    }

    private fun untrack(pageIndex: Int, key: String) {
        // computeIfPresent makes removal of an empty per-page set atomic with respect to track().
        keysByPage.computeIfPresent(pageIndex) { _, keys ->
            synchronized(keys) { keys.remove(key) }
            if (synchronized(keys) { keys.isEmpty() }) null else keys
        }
    }

    private fun cached(key: String): Bitmap? = cache.get(key)?.takeIf { !it.isRecycled }

    fun getCachedBitmap(pageIndex: Int, targetWidth: Int): Bitmap? {
        if (closed || pageIndex !in 0 until pageCount) return null
        val safeWidth = targetWidth.coerceIn(1, MAX_RENDER_WIDTH)
        return cached(key("page", pageIndex, safeWidth))
    }

    fun getCachedThumbnail(pageIndex: Int, targetWidth: Int): Bitmap? {
        if (closed || pageIndex !in 0 until pageCount) return null
        val safeWidth = targetWidth.coerceIn(1, THUMBNAIL_MAX_WIDTH)
        return cached(key("thumb", pageIndex, safeWidth))
    }

    /** Highest-resolution cached bitmap for a page, widest first, without a full-cache snapshot. */
    fun getBestCachedBitmap(pageIndex: Int, preferredWidth: Int): Bitmap? {
        if (closed || pageIndex !in 0 until pageCount) return null
        getCachedBitmap(pageIndex, preferredWidth)?.let { return it }
        val keys = keysByPage[pageIndex] ?: return null
        val ordered = synchronized(keys) {
            keys.mapNotNull { CacheKey.decode(it) }
                .filter { it.prefix == "page" }
                .sortedByDescending { it.width }
                .map { it.encode() }
        }
        for (key in ordered) cached(key)?.let { return it }
        return null
    }

    fun evictAll() {
        cache.evictAll()
        keysByPage.clear()
        aspectCache.clear()
    }

    /** Drops only full-page renders, leaving thumbnails and page geometry intact. */
    suspend fun invalidatePageCache() = withContext(Dispatchers.IO) {
        // Wait for any older render to finish before removing its cache entry. Otherwise that
        // render can reinsert an overlay-less bitmap immediately after this invalidation.
        mutex.withLock {
            val pageKeys = keysByPage.mapNotNull { (_, keys) ->
                synchronized(keys) {
                    keys.mapNotNull { key ->
                        CacheKey.decode(key)?.takeIf { it.prefix == "page" }?.let { key }
                    }
                }
            }.flatten()
            pageKeys.forEach { cache.remove(it) }
        }
    }

    /** Writes the home thumbnail through this engine's serialized renderer. */
    suspend fun writeThumbnailIfNeeded(context: Context, fileHash: String): File? =
        withContext(Dispatchers.IO) {
            val outFile = getThumbnailFile(context, fileHash)
            if (outFile.exists() && outFile.length() > 0L) return@withContext outFile
            val tmp = File(outFile.path + ".tmp")
            try {
                // The engine owns and caches this bitmap; do not recycle it after compression.
                val bitmap = renderThumbnail(0)
                val compressed = FileOutputStream(tmp).use { output ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
                }
                if (!compressed) return@withContext null
                if (!tmp.renameTo(outFile)) {
                    tmp.copyTo(outFile, overwrite = true)
                    tmp.delete()
                }
                outFile.takeIf { it.exists() && it.length() > 0L }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

    fun getEstimatedAspect(pageIndex: Int): Float =
        (aspectCache[pageIndex] ?: defaultAspect).let {
            if (it.isFinite() && it > 0f) it.coerceIn(0.01f, 100f) else 1.294f
        }

    suspend fun renderPage(pageIndex: Int, targetWidth: Int): Bitmap = renderInternal(
        pageIndex, targetWidth, "page", MAX_RENDER_WIDTH, maxPixels
    )

    /** Renders a genuinely small thumbnail; it never allocates a full-page bitmap for the rail. */
    suspend fun renderThumbnail(pageIndex: Int, targetWidth: Int = 220): Bitmap = renderInternal(
        pageIndex, targetWidth, "thumb", THUMBNAIL_MAX_WIDTH, THUMBNAIL_MAX_PIXELS
    )

    private suspend fun renderInternal(
        pageIndex: Int,
        targetWidth: Int,
        prefix: String,
        maxWidth: Int,
        pixelBudget: Long
    ): Bitmap = withContext(Dispatchers.IO) {
        if (closed) throw CancellationException("Renderer closed")
        if (pageIndex !in 0 until pageCount) throw IndexOutOfBoundsException("Invalid page $pageIndex")
        val safeWidth = targetWidth.coerceIn(1, maxWidth)
        val cacheKey = key(prefix, pageIndex, safeWidth)
        cached(cacheKey)?.let { return@withContext it }

        mutex.withLock {
            if (closed) throw CancellationException("Renderer closed")
            ensureActive()
            cached(cacheKey)?.let { return@withLock it }

            val page = renderer.openPage(pageIndex)
            var bitmap: Bitmap? = null
            var installed = false
            try {
                ensureActive()
                val aspect = (page.height.toDouble() / page.width.coerceAtLeast(1).toDouble())
                    .let { if (it.isFinite() && it > 0.0) it.coerceIn(0.01, 100.0) else 1.294 }
                if (prefix == "page") aspectCache[pageIndex] = aspect.toFloat()
                var width = safeWidth
                val requestedHeight = width.toDouble() * aspect
                var height = if (requestedHeight.isFinite() && requestedHeight < Int.MAX_VALUE.toDouble()) {
                    requestedHeight.toInt().coerceAtLeast(1)
                } else Int.MAX_VALUE
                val pixels = width.toLong() * height.toLong()
                val heightBudgetScale = if (height > MAX_RENDER_HEIGHT) {
                    MAX_RENDER_HEIGHT.toDouble() / height.toDouble()
                } else 1.0
                if (pixels > pixelBudget || heightBudgetScale < 1.0) {
                    val pixelScale = if (pixels > pixelBudget) {
                        kotlin.math.sqrt(pixelBudget.toDouble() / pixels.toDouble())
                    } else 1.0
                    val scale = minOf(pixelScale, heightBudgetScale)
                    width = (width * scale).toInt().coerceAtLeast(1)
                    height = (height * scale).toInt().coerceAtLeast(1)
                }
                val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap = created
                Canvas(created).drawColor(Color.WHITE)
                page.render(created, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                ensureActive()

                annotationOverlayProvider?.let { provider ->
                    if (prefix == "page") compositeOverlay(provider, pageIndex, created, width, height)
                }
                cache.put(cacheKey, created)
                // Mark ownership before tracking: if tracking fails, the LRU must not be left
                // holding a bitmap that the failure cleanup recycles.
                installed = true
                track(cacheKey, pageIndex)
                created
            } finally {
                try { page.close() } catch (_: Exception) {}
                if (!installed) bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private suspend fun compositeOverlay(
        provider: suspend (Int, Int, Int) -> Bitmap?,
        pageIndex: Int,
        destination: Bitmap,
        width: Int,
        height: Int
    ) {
        var overlay: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            overlay = provider(pageIndex, width, height) ?: return
            if (overlay.width != width || overlay.height != height) {
                scaled = Bitmap.createScaledBitmap(overlay, width, height, true)
                Canvas(destination).drawBitmap(scaled, 0f, 0f, null)
            } else {
                Canvas(destination).drawBitmap(overlay, 0f, 0f, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A damaged annotation must not make the underlying page unavailable.
        } catch (_: OutOfMemoryError) {
            // The page itself is still useful without its decorative overlay.
        } finally {
            if (scaled != null && scaled !== overlay && !scaled.isRecycled) scaled.recycle()
            if (overlay != null && !overlay.isRecycled) overlay.recycle()
        }
    }

    /** Waits for active renders before releasing native resources. PdfRenderer owns the fd. */
    fun close() {
        if (closed) return
        closed = true
        if (closeJob != null) return
        closeJob = CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                cache.evictAll()
                keysByPage.clear()
                aspectCache.clear()
                try { renderer.close() } catch (_: Exception) {}
                // PdfRenderer.close() closes the ParcelFileDescriptor. Do not close it twice.
            }
        }
    }

    companion object {
        const val MAX_RENDER_WIDTH = 4096
        const val MAX_RENDER_HEIGHT = 8192
        const val THUMBNAIL_MAX_WIDTH = 512
        private const val THUMBNAIL_MAX_PIXELS = 220_000L

        suspend fun open(context: Context, uri: Uri): PdfRenderEngine = withContext(Dispatchers.IO) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: error("Cannot open PDF file")
            var renderer: PdfRenderer? = null
            try {
                val activeRenderer = PdfRenderer(pfd)
                renderer = activeRenderer
                val firstAspect = if (activeRenderer.pageCount > 0) {
                    activeRenderer.openPage(0).use { p ->
                        (p.height.toFloat() / p.width.coerceAtLeast(1).toFloat()).coerceIn(0.05f, 20f)
                    }
                } else 1.294f
                PdfRenderEngine(pfd, activeRenderer, firstAspect)
            } catch (e: Exception) {
                if (renderer != null) {
                    try { renderer.close() } catch (_: Exception) {}
                } else {
                    try { pfd.close() } catch (_: Exception) {}
                }
                throw e
            } catch (e: OutOfMemoryError) {
                if (renderer != null) {
                    try { renderer.close() } catch (_: Exception) {}
                } else {
                    try { pfd.close() } catch (_: Exception) {}
                }
                throw e
            }
        }

        fun getThumbnailFile(context: Context, fileHash: String): File {
            val dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
            return File(dir, "${fileHash.filter { it.isLetterOrDigit() || it == '_' || it == '-' }}.jpg")
        }

        suspend fun renderThumbnailIfNeeded(context: Context, uri: Uri, fileHash: String): File? =
            withContext(Dispatchers.IO) {
                val outFile = getThumbnailFile(context, fileHash)
                if (outFile.exists() && outFile.length() > 0L) return@withContext outFile

                var renderer: PdfRenderer? = null
                var bitmap: Bitmap? = null
                try {
                    val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext null
                    try {
                        val activeRenderer = PdfRenderer(pfd)
                        renderer = activeRenderer
                        if (activeRenderer.pageCount <= 0) return@withContext null
                        activeRenderer.openPage(0).use { page ->
                            val aspect = (page.height.toDouble() / page.width.coerceAtLeast(1).toDouble())
                                .let { if (it.isFinite() && it > 0.0) it else 1.294 }
                            val requestedHeight = 200.0 * aspect
                            val scale = if (requestedHeight > 300.0) 300.0 / requestedHeight else 1.0
                            val width = (200.0 * scale).toInt().coerceAtLeast(1)
                            val height = (requestedHeight * scale).toInt().coerceIn(1, 300)
                            val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            bitmap = created
                            Canvas(created).drawColor(Color.WHITE)
                            page.render(created, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val tmp = File(outFile.path + ".tmp")
                            FileOutputStream(tmp).use { fos ->
                                if (!created.compress(Bitmap.CompressFormat.JPEG, 82, fos)) {
                                    tmp.delete()
                                    return@withContext null
                                }
                            }
                            if (!tmp.renameTo(outFile)) {
                                tmp.copyTo(outFile, overwrite = true)
                                tmp.delete()
                            }
                        }
                        outFile.takeIf { it.exists() && it.length() > 0L }
                    } finally {
                        // PdfRenderer owns a successfully supplied descriptor.
                        if (renderer == null) try { pfd.close() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    null
                } finally {
                    bitmap?.let { if (!it.isRecycled) it.recycle() }
                    try { renderer?.close() } catch (_: Exception) {}
                }
            }

        fun clearThumbnailCache(context: Context) {
            File(context.cacheDir, "thumbs").deleteRecursively()
            File(context.cacheDir, "converted").deleteRecursively()
        }
    }
}
