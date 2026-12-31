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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Pure render-width math (kept Android-free so it can be unit-tested on the JVM). */
object RenderSizing {
    /**
     * Bitmap width needed to stay 1:1 sharp at [scale]: the page is shown [scale] times wider
     * than its layout width, so it must be rendered at layoutWidth * scale (quantised to 256px
     * steps so a pinch that settles near a boundary does not re-render twice). The old 3 coarse
     * buckets (1x / 1.85x / 2.5x, capped at 2880px) left a 4x zoom upscaling a 2.5x bitmap,
     * which is exactly what made formulas and diagrams look soft.
     */
    fun widthFor(baseWidth: Int, scale: Float, maxWidth: Int): Int {
        val base = baseWidth.coerceAtLeast(360)
        if (scale <= 1.05f) return base.coerceAtMost(maxWidth)
        val raw = base * scale.coerceAtLeast(1f)
        val quantised = ((raw + 255f) / 256f).toInt() * 256
        return quantised.coerceIn(base, maxWidth)
    }
}

class PdfRenderEngine(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    private val defaultAspect: Float
) {
    // Stored once so it stays readable after the renderer is closed
    val pageCount: Int = renderer.pageCount

    /**
     * Optional overlay (embedded annotation/form appearances) composited over the platform
     * render. Called inside the render lock on [Dispatchers.IO]; the returned bitmap is
     * recycled by the engine. Return null for pages with nothing to overlay.
     */
    var annotationOverlayProvider: (suspend (Int, Int, Int) -> Bitmap?)? = null

    private val mutex = Mutex()
    private val aspectCache = ConcurrentHashMap<Int, Float>()
    @Volatile private var closed = false
    private val maxCacheKb = (Runtime.getRuntime().maxMemory() / 1024 / 3).toInt().coerceAtLeast(24576)
    // Widths currently cached per page, maintained via entryRemoved. The old
    // getBestCachedBitmap() called LruCache.snapshot(), which copies the whole map on
    // every bind/scroll frame just to find one page's fallback bitmap.
    private val widthsByPage = ConcurrentHashMap<Int, MutableSet<Int>>()
    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int = bitmap.byteCount / 1024
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            val sep = key.lastIndexOf('_')
            if (sep > 0) {
                val page = key.substring(0, sep).toIntOrNull()
                val w = key.substring(sep + 1).toIntOrNull()
                if (page != null && w != null) widthsByPage[page]?.remove(w)
            }
        }
    }

    /** Largest single-page bitmap we dare allocate: ~1/8 of heap, at least the old 12MP. */
    private val maxPixels: Long =
        ((Runtime.getRuntime().maxMemory() / 4L) / 8L).coerceIn(12_000_000L, 24_000_000L)

    fun getCachedBitmap(pageIndex: Int, targetWidth: Int): Bitmap? {
        val safeWidth = targetWidth.coerceIn(360, MAX_RENDER_WIDTH)
        return cache.get("${pageIndex}_$safeWidth")?.takeIf { !it.isRecycled }
    }

    /** Returns the highest-resolution cached bitmap for this page to prevent blank flashes while zooming. */
    fun getBestCachedBitmap(pageIndex: Int, preferredWidth: Int): Bitmap? {
        getCachedBitmap(pageIndex, preferredWidth)?.let { return it }
        val widths = widthsByPage[pageIndex] ?: return null
        // Copy only this page's few widths (no whole-cache snapshot), widest first.
        val ordered = synchronized(widths) { widths.sortedDescending() }
        for (w in ordered) {
            cache.get("${pageIndex}_$w")?.takeIf { !it.isRecycled }?.let { return it }
        }
        return null
    }

    fun evictAll() = cache.evictAll()

    fun getEstimatedAspect(pageIndex: Int): Float = aspectCache[pageIndex] ?: defaultAspect

    suspend fun renderPage(pageIndex: Int, targetWidth: Int): Bitmap = withContext(Dispatchers.IO) {
        val safeWidth = targetWidth.coerceIn(360, MAX_RENDER_WIDTH)
        val key = "${pageIndex}_$safeWidth"
        cache.get(key)?.let { if (!it.isRecycled) return@withContext it }

        mutex.withLock {
            if (closed) throw CancellationException("Renderer closed")
            cache.get(key)?.let { if (!it.isRecycled) return@withLock it }
            ensureActive()

            val page = renderer.openPage(pageIndex)
            try {
                val aspect = page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()
                aspectCache[pageIndex] = aspect
                var width = safeWidth
                var height = (width * aspect).toInt().coerceAtLeast(1)
                // Very tall pages must not exceed Android's bitmap drawing limit
                if (width.toLong() * height > maxPixels) {
                    val k = kotlin.math.sqrt(maxPixels.toDouble() / (width.toLong() * height))
                    width = (width * k).toInt().coerceAtLeast(1)
                    height = (height * k).toInt().coerceAtLeast(1)
                }
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).drawColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                annotationOverlayProvider?.let { provider ->
                    try {
                        val overlay = provider(pageIndex, width, height)
                        if (overlay != null) {
                            if (overlay.width != width || overlay.height != height) {
                                val scaled = Bitmap.createScaledBitmap(overlay, width, height, true)
                                Canvas(bitmap).drawBitmap(scaled, 0f, 0f, null)
                                scaled.recycle()
                            } else {
                                Canvas(bitmap).drawBitmap(overlay, 0f, 0f, null)
                            }
                            overlay.recycle()
                        }
                    } catch (_: Exception) {
                        // Overlays are decorative beside the page itself; never fail a render.
                    }
                }
                // Cache under the requested width (even if the pixel cap shrank the bitmap,
                // so repeat requests hit) and record it so getBestCachedBitmap need not
                // snapshot() the whole cache on every bind.
                cache.put(key, bitmap)
                widthsByPage.computeIfAbsent(pageIndex) { Collections.synchronizedSet(HashSet()) }.add(safeWidth)
                bitmap
            } finally {
                page.close()
            }
        }
    }

    /** Waits for any running render to finish before releasing native resources. */
    fun close() {
        closed = true
        CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                cache.evictAll()
                try { renderer.close() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
            }
        }
    }

    companion object {
        // 4096 lets a 4x zoom on a ~1080px screen render near 1:1 instead of upscaling 2880px;
        // the per-page pixel cap (sized from heap) still bounds tall-page bitmaps.
        const val MAX_RENDER_WIDTH = 4096

        suspend fun open(context: Context, uri: Uri): PdfRenderEngine = withContext(Dispatchers.IO) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: error("Cannot open PDF file")
            try {
                val renderer = PdfRenderer(pfd)
                val firstAspect = if (renderer.pageCount > 0) {
                    renderer.openPage(0).use { p ->
                        (p.height.toFloat() / p.width.coerceAtLeast(1).toFloat()).coerceIn(0.6f, 2.2f)
                    }
                } else 1.294f
                PdfRenderEngine(pfd, renderer, firstAspect)
            } catch (e: Throwable) {
                // Throwable (not just Exception): an OOM mid-open must not leak the fd.
                pfd.close()
                throw e
            }
        }

        fun getThumbnailFile(context: Context, fileHash: String): File {
            val dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
            return File(dir, "$fileHash.jpg")
        }

        suspend fun renderThumbnailIfNeeded(context: Context, uri: Uri, fileHash: String): File? =
            withContext(Dispatchers.IO) {
                val outFile = getThumbnailFile(context, fileHash)
                if (outFile.exists() && outFile.length() > 0) return@withContext outFile

                try {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        PdfRenderer(pfd).use { r ->
                            if (r.pageCount > 0) {
                                r.openPage(0).use { page ->
                                    val w = 200
                                    val h = (page.height.toFloat() / page.width.coerceAtLeast(1) * w)
                                        .toInt().coerceIn(1, 800)
                                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    try {
                                        Canvas(bmp).drawColor(Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        FileOutputStream(outFile).use { fos ->
                                            bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                                        }
                                    } finally {
                                        bmp.recycle()
                                    }
                                }
                            }
                        }
                    }
                    outFile.takeIf { it.exists() }
                } catch (_: Exception) {
                    null
                }
            }

        fun clearThumbnailCache(context: Context) {
            File(context.cacheDir, "thumbs").deleteRecursively()
            File(context.cacheDir, "converted").deleteRecursively()
        }
    }
}
