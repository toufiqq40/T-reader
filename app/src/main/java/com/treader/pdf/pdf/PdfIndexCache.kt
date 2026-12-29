package com.treader.pdf.pdf

import android.content.Context
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class CachedPdfIndex(
    val pageCount: Int,
    val tocTree: List<TocNode>,
    val links: Map<Int, List<PageLink>>,
    val wordsByPage: Map<Int, List<WordToken>>
)

object PdfIndexCache {

    private fun indexFile(context: Context, fileHash: String): File {
        val dir = File(context.filesDir, "index_cache").apply { mkdirs() }
        // Version the schema together with the text geometry. Old caches must be rebuilt rather
        // than silently producing incorrectly positioned selections after an app update.
        return File(dir, "$fileHash.v6.json")
    }

    fun exists(context: Context, fileHash: String): Boolean {
        val f = indexFile(context, fileHash)
        return f.exists() && f.length() > 10L
    }

    suspend fun load(context: Context, fileHash: String): CachedPdfIndex? = withContext(Dispatchers.IO) {
        val f = indexFile(context, fileHash)
        if (!f.exists() || f.length() <= 10L) return@withContext null
        try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            if (!root.has("pageCount")) return@withContext null
            val pageCount = root.getInt("pageCount")
            if (pageCount < 0 || pageCount > 100_000) return@withContext null
            val tocArr = root.optJSONArray("toc") ?: JSONArray()
            val toc = parseTocArray(tocArr)

            val wordsObj = root.optJSONObject("words") ?: JSONObject()
            val wordsMap = HashMap<Int, List<WordToken>>(wordsObj.length())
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
            CachedPdfIndex(pageCount, toc, parseLinks(root.optJSONObject("links")), wordsMap)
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
        links: Map<Int, List<PageLink>>
    ) = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject()
            root.put("version", 6)
            root.put("pageCount", pageCount)
            root.put("toc", serializeTocArray(tocTree))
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
            root.put("words", wordsObj)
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
            root.put("links", linksObj)
            val target = indexFile(context, fileHash)
            val tmp = File(target.path + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: Exception) {
            // Silently ignore disk write issues; app still works normally
        } catch (_: OutOfMemoryError) {
            // Too large to cache; it will be indexed again next time
        }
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
