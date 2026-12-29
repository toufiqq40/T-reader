package com.treader.pdf.pdf

import android.content.Context
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CachedPdfIndex(
    val pageCount: Int,
    val tocTree: List<TocNode>,
    val wordsByPage: Map<Int, List<WordToken>>
)

object PdfIndexCache {

    private fun indexFile(context: Context, fileHash: String): File {
        val dir = File(context.filesDir, "index_cache").apply { mkdirs() }
        return File(dir, "$fileHash.v2.json")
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
            val pageCount = root.optInt("pageCount", 0)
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
            CachedPdfIndex(pageCount, toc, wordsMap)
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
        wordsByPage: Map<Int, List<WordToken>>
    ) = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject()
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
            val target = indexFile(context, fileHash)
            val tmp = File(target.path + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            tmp.renameTo(target)
        } catch (_: Exception) {
            // Silently ignore disk write issues; app still works normally
        } catch (_: OutOfMemoryError) {
            // Too large to cache; it will be indexed again next time
        }
    }

    private fun round4(v: Float): Double = kotlin.math.round(v * 10000.0) / 10000.0

    private fun serializeTocArray(nodes: List<TocNode>): JSONArray {
        val arr = JSONArray()
        for (n in nodes) {
            val o = JSONObject()
            o.put("t", n.title)
            o.put("p", n.pageIndex)
            o.put("d", n.depth)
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
                    isExpanded = false
                )
            )
        }
        return list
    }
}
