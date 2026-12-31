package com.treader.pdf.pdf

import android.content.Context
import android.graphics.RectF
import com.treader.pdf.TLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CachedPdfIndex(
    val pageCount: Int,
    val tocTree: List<TocNode>,
    val links: Map<Int, List<PageLink>>,
    val wordsByPage: Map<Int, List<WordToken>>,
    /** Highest page index included in words/links; pageCount-1 when the build finished.
     *  Older cache files (written before resumable indexing) have no field and are
     *  complete by construction, hence the default in load(). */
    val indexedThrough: Int
)

object PdfIndexCache {

    /** Pages per incremental checkpoint segment (see [saveSegment]). */
    const val SEGMENT_PAGES = 64

    private fun indexDir(context: Context): File =
        File(context.filesDir, "index_cache").apply { mkdirs() }

    private fun indexFile(context: Context, fileHash: String): File {
        // v4: word boxes now use true font ascent/descent, so old cached boxes must not be reused
        return File(indexDir(context), "$fileHash.v5.json")
    }

    private fun segmentFile(context: Context, fileHash: String, segmentIndex: Int): File =
        File(indexDir(context), "$fileHash.v5.seg$segmentIndex.json")

    /** All segment files for [fileHash], oldest first (tolerates gaps from a failed write). */
    private fun segmentFiles(context: Context, fileHash: String, minBytes: Long = 10L): List<File> {
        val prefix = "$fileHash.v5.seg"
        return indexDir(context).listFiles()
            ?.filter { it.name.startsWith(prefix) && it.name.endsWith(".json") }
            ?.filter { it.length() > minBytes }
            ?.sortedBy { it.name.removeSurrounding(prefix, ".json").toIntOrNull() ?: Int.MAX_VALUE }
            .orEmpty()
    }

    /** Deletes every cached search index (Settings -> Clear cache). */
    fun clearAll(context: Context) {
        File(context.filesDir, "index_cache").deleteRecursively()
    }

    fun exists(context: Context, fileHash: String): Boolean {
        val f = indexFile(context, fileHash)
        if (f.exists() && f.length() > 10L) return true
        return segmentFiles(context, fileHash).isNotEmpty()
    }

    suspend fun load(context: Context, fileHash: String): CachedPdfIndex? = withContext(Dispatchers.IO) {
        try {
            var result: CachedPdfIndex? = null
            val f = indexFile(context, fileHash)
            try {
                if (f.exists() && f.length() > 10L) {
                    val root = JSONObject(f.readText(Charsets.UTF_8))
                    val pageCount = root.optInt("pageCount", 0)
                    val toc = parseTocArray(root.optJSONArray("toc") ?: JSONArray())
                    result = CachedPdfIndex(
                        pageCount, toc,
                        parseLinks(root.optJSONObject("links")),
                        parseWords(root.optJSONObject("words")),
                        root.optInt("indexedThrough", pageCount - 1)
                    )
                }
            } catch (e: Exception) {
                // A corrupt main file must not discard salvageable segments below.
                TLog.w("PdfIndexCache", "main index unreadable; falling back to segments", e)
                result = null
            } catch (_: OutOfMemoryError) {
                result = null
            }
            // Merge incremental checkpoint segments (written while indexing was still
            // in progress) over the main file, oldest first. Stop at a coverage gap:
            // merging a later segment would claim pages past the gap as indexed and
            // those pages would never be built on resume.
            val mergedWords = HashMap(result?.wordsByPage ?: emptyMap())
            val mergedLinks = HashMap(result?.links ?: emptyMap())
            var mergedAny = false
            var mergedThrough = result?.indexedThrough ?: -1
            var mergedPageCount = result?.pageCount ?: 0
            var mergedToc = result?.tocTree
            for (seg in segmentFiles(context, fileHash)) {
                try {
                    val root = JSONObject(seg.readText(Charsets.UTF_8))
                    val fromPage = root.optInt("fromPage", -1)
                    if (fromPage > mergedThrough + 1) break
                    mergedWords.putAll(parseWords(root.optJSONObject("words")))
                    mergedLinks.putAll(parseLinks(root.optJSONObject("links")))
                    mergedAny = true
                    val t = root.optInt("indexedThrough", -1)
                    if (t > mergedThrough) mergedThrough = t
                    val pc = root.optInt("pageCount", 0)
                    if (pc > mergedPageCount) mergedPageCount = pc
                    val toc = parseTocArray(root.optJSONArray("toc") ?: JSONArray())
                    if (toc.isNotEmpty()) mergedToc = toc
                } catch (e: Exception) {
                    // One corrupt segment must not discard a valid main index (or the
                    // segments already merged): stop merging and keep what we have.
                    TLog.w("PdfIndexCache", "segment ${seg.name} unreadable; keeping partial index", e)
                    break
                } catch (_: OutOfMemoryError) {
                    break
                }
            }
            if (mergedAny) {
                CachedPdfIndex(
                    mergedPageCount, mergedToc ?: emptyList(),
                    mergedLinks, mergedWords, mergedThrough
                )
            } else {
                result
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    suspend fun save(
        context: Context,
        fileHash: String,
        pageCount: Int,
        tocTree: List<TocNode>,
        wordsByPage: Map<Int, List<WordToken>>,
        links: Map<Int, List<PageLink>>,
        indexedThrough: Int = Int.MAX_VALUE
    ) = withContext(Dispatchers.IO) {
        try {
            val through = indexedThrough.coerceAtMost(pageCount - 1)
            val root = JSONObject()
            root.put("pageCount", pageCount)
            root.put("indexedThrough", through)
            root.put("toc", serializeTocArray(tocTree))
            root.put("words", serializeWords(wordsByPage))
            root.put("links", serializeLinks(links))
            val target = indexFile(context, fileHash)
            // Unique tmp name: a checkpoint save and an onPause flush can overlap.
            val tmp = File(target.path + "." + System.nanoTime() + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            tmp.renameTo(target)
            if (through >= pageCount - 1) {
                // The complete index is on disk; incremental segments are redundant.
                deleteSegments(context, fileHash)
            }
        } catch (e: Exception) {
            TLog.w("PdfIndexCache", "save failed", e)
        } catch (_: OutOfMemoryError) {
            // Too large to cache; it will be indexed again next time
        }
    }

    /**
     * Persists one fixed page-range chunk of a still-building index. Segments are
     * written once per [SEGMENT_PAGES] pages during indexing instead of
     * re-serializing the whole index at every checkpoint — the old whole-file
     * checkpoint made indexing a large book O(n^2) in serialization + disk writes.
     * [load] merges segments over the main file; a completed [save] deletes them.
     */
    suspend fun saveSegment(
        context: Context,
        fileHash: String,
        segmentIndex: Int,
        fromPage: Int,
        throughPage: Int,
        pageCount: Int,
        tocTree: List<TocNode>,
        words: Map<Int, List<WordToken>>,
        links: Map<Int, List<PageLink>>
    ) = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject()
            root.put("pageCount", pageCount)
            root.put("fromPage", fromPage)
            root.put("indexedThrough", throughPage)
            root.put("toc", serializeTocArray(tocTree))
            root.put("words", serializeWords(words))
            root.put("links", serializeLinks(links))
            val target = segmentFile(context, fileHash, segmentIndex)
            val tmp = File(target.path + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            tmp.renameTo(target)
        } catch (e: Exception) {
            TLog.w("PdfIndexCache", "segment save failed", e)
        } catch (_: OutOfMemoryError) {
            // Segment too large to cache; indexing continues in memory regardless.
        }
    }

    private fun deleteSegments(context: Context, fileHash: String) {
        segmentFiles(context, fileHash, minBytes = -1L).forEach { it.delete() }
    }

    private fun parseWords(wordsObj: JSONObject?): Map<Int, List<WordToken>> {
        val wordsMap = HashMap<Int, List<WordToken>>(wordsObj?.length() ?: 0)
        if (wordsObj == null) return wordsMap
        val keys = wordsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val pageIdx = k.toIntOrNull() ?: continue
            val arr = wordsObj.optJSONArray(k) ?: continue
            val list = ArrayList<WordToken>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.length() < 5) continue
                list.add(
                    WordToken(
                        text = item.getString(0),
                        rect = RectF(
                            item.getDouble(1).toFloat(),
                            item.getDouble(2).toFloat(),
                            item.getDouble(3).toFloat(),
                            item.getDouble(4).toFloat()
                        )
                    )
                )
            }
            wordsMap[pageIdx] = list
        }
        return wordsMap
    }

    private fun serializeWords(wordsByPage: Map<Int, List<WordToken>>): JSONObject {
        val wordsObj = JSONObject()
        for ((pageIdx, words) in wordsByPage) {
            val arr = JSONArray()
            for (w in words) {
                val tuple = JSONArray()
                tuple.put(w.text)
                tuple.put(round4(w.rect.left))
                tuple.put(round4(w.rect.top))
                tuple.put(round4(w.rect.right))
                tuple.put(round4(w.rect.bottom))
                arr.put(tuple)
            }
            wordsObj.put(pageIdx.toString(), arr)
        }
        return wordsObj
    }

    private fun serializeLinks(links: Map<Int, List<PageLink>>): JSONObject {
        val linksObj = JSONObject()
        for ((pageIdx, list) in links) {
            if (list.isEmpty()) continue
            val arr = JSONArray()
            for (l in list) {
                arr.put(
                    JSONArray()
                        .put(round4(l.rect.left)).put(round4(l.rect.top))
                        .put(round4(l.rect.right)).put(round4(l.rect.bottom))
                        .put(l.targetPage).put(round4(l.targetTop))
                )
            }
            linksObj.put(pageIdx.toString(), arr)
        }
        return linksObj
    }

    private fun parseLinks(obj: JSONObject?): Map<Int, List<PageLink>> {
        val map = HashMap<Int, List<PageLink>>()
        if (obj == null) return map
        for (key in obj.keys()) {
            val page = key.toIntOrNull() ?: continue
            val arr = obj.optJSONArray(key) ?: continue
            map[page] = (0 until arr.length()).map { i ->
                val l = arr.getJSONArray(i)
                val rect = RectF(
                    l.getDouble(0).toFloat(), l.getDouble(1).toFloat(),
                    l.getDouble(2).toFloat(), l.getDouble(3).toFloat()
                )
                PageLink(rect, l.getInt(4), l.getDouble(5).toFloat())
            }
        }
        return map
    }

    private fun round4(v: Float): Double = kotlin.math.round(v * 10000.0) / 10000.0

    private fun serializeTocArray(nodes: List<TocNode>): JSONArray {
        val arr = JSONArray()
        for (n in nodes) {
            val o = JSONObject()
            o.put("t", n.title)
            o.put("p", n.pageIndex)
            o.put("d", n.depth)
            o.put("y", n.top.toDouble())
            if (n.children.isNotEmpty()) {
                o.put("c", serializeTocArray(n.children))
            }
            arr.put(o)
        }
        return arr
    }

    private fun parseTocArray(arr: JSONArray): List<TocNode> {
        val list = ArrayList<TocNode>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val children = o.optJSONArray("c")?.let { parseTocArray(it) } ?: emptyList()
            list.add(
                TocNode(
                    title = o.optString("t"),
                    pageIndex = o.optInt("p", 0),
                    depth = o.optInt("d", 0),
                    children = children,
                    isExpanded = false,
                    top = o.optDouble("y", 0.0).toFloat()
                )
            )
        }
        return list
    }
}
