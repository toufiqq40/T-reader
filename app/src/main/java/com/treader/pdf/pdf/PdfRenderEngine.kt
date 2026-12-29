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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class PdfRenderEngine(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    private val defaultAspect: Float
) {
    // Stored once so it stays readable after the renderer is closed
    val pageCount: Int = renderer.pageCount

    private val mutex = Mutex()
    private val aspectCache = ConcurrentHashMap<Int, Float>()
    @Volatile private var closed = false
    private val maxCacheKb = (Runtime.getRuntime().maxMemory() / 1024 / 3).toInt().coerceAtLeast(24576)
    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int = bitmap.byteCount / 1024
    }

    fun getCachedBitmap(pageIndex: Int, targetWidth: Int): Bitmap? {
        val safeWidth = targetWidth.coerceIn(360, MAX_RENDER_WIDTH)
        return cache.get("${pageIndex}_$safeWidth")?.takeIf { !it.isRecycled }
    }

    /** Returns the highest-resolution cached bitmap for this page to prevent blank flashes while zooming. */
    fun getBestCachedBitmap(pageIndex: Int, preferredWidth: Int): Bitmap? {
        getCachedBitmap(pageIndex, preferredWidth)?.let { return it }
        // snapshot() is thread-safe
        return cache.snapshot().entries
            .filter { it.key.startsWith("${pageIndex}_") && !it.value.isRecycled }
            .maxByOrNull { it.value.width }?.value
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

            val page = renderer.openPage(pageIndex)
            try {
                val aspect = page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()
                aspectCache[pageIndex] = aspect
                var width = safeWidth
                var height = (width * aspect).toInt().coerceAtLeast(1)
                // Very tall pages must not exceed Android's bitmap drawing limit
                if (width.toLong() * height > MAX_PIXELS) {
                    val k = kotlin.math.sqrt(MAX_PIXELS.toDouble() / (width.toLong() * height))
                    width = (width * k).toInt().coerceAtLeast(1)
                    height = (height * k).toInt().coerceAtLeast(1)
                }
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                Canvas(bitmap).drawColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                cache.put(key, bitmap)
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
        const val MAX_RENDER_WIDTH = 2880
        private const val MAX_PIXELS = 12_000_000L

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
            } catch (e: Exception) {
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
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    FileOutputStream(outFile).use { fos ->
                                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                                    }
                                    bmp.recycle()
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
        }
    }
}
