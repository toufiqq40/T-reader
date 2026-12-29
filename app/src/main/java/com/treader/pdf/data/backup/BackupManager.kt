package com.treader.pdf.data.backup

import android.content.Context
import android.net.Uri
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.data.db.PdfDocumentEntity
import com.treader.pdf.data.repository.PdfRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupResult(val docs: Int, val bookmarks: Int, val annotations: Int)

object BackupManager {

    suspend fun exportToUri(context: Context, uri: Uri, repo: PdfRepository): BackupResult =
        withContext(Dispatchers.IO) {
            val docs = repo.getAllDocuments()
            val bookmarks = repo.getAllBookmarks()
            val annotations = repo.getAllAnnotations()

            val root = JSONObject().apply {
                put("app", "T-reader")
                put("version", 2)
                put("exportedAt", System.currentTimeMillis())

                put("documents", JSONArray().apply {
                    docs.forEach { d ->
                        put(JSONObject().apply {
                            put("fileHash", d.fileHash)
                            put("displayName", d.displayName)
                            put("lastUri", d.lastUri)
                            put("fileSize", d.fileSize)
                            put("pageCount", d.pageCount)
                            put("lastPage", d.lastPage)
                            put("isStarred", d.isStarred)
                            put("lastOpenedAt", d.lastOpenedAt)
                            put("isHidden", d.isHidden)
                        })
                    }
                })

                put("bookmarks", JSONArray().apply {
                    bookmarks.forEach { b ->
                        put(JSONObject().apply {
                            put("fileHash", b.fileHash)
                            put("pageIndex", b.pageIndex)
                            put("label", b.label)
                            put("createdAt", b.createdAt)
                        })
                    }
                })

                put("annotations", JSONArray().apply {
                    annotations.forEach { a ->
                        put(JSONObject().apply {
                            put("fileHash", a.fileHash)
                            put("pageIndex", a.pageIndex)
                            put("left", a.left.toDouble())
                            put("top", a.top.toDouble())
                            put("right", a.right.toDouble())
                            put("bottom", a.bottom.toDouble())
                            put("colorHex", a.colorHex)
                            put("snippet", a.snippet)
                            put("note", a.note)
                            put("isStickyNote", a.isStickyNote)
                            put("createdAt", a.createdAt)
                        })
                    }
                })
            }

            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(root.toString(2).toByteArray(Charsets.UTF_8))
            } ?: error("Cannot write backup file")

            BackupResult(docs.size, bookmarks.size, annotations.size)
        }

    suspend fun importFromUri(context: Context, uri: Uri, repo: PdfRepository): BackupResult =
        withContext(Dispatchers.IO) {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Cannot read backup file")
            val root = JSONObject(raw)

            val docsArr = root.optJSONArray("documents") ?: JSONArray()
            for (i in 0 until docsArr.length()) {
                val o = docsArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                if (repo.getDocument(hash) == null) {
                    repo.upsertDocumentRaw(
                        PdfDocumentEntity(
                            fileHash = hash,
                            displayName = o.optString("displayName", "Document.pdf"),
                            lastUri = o.optString("lastUri", ""),
                            fileSize = o.optLong("fileSize", 0L),
                            pageCount = o.optInt("pageCount", 1),
                            lastPage = o.optInt("lastPage", 0),
                            isStarred = o.optBoolean("isStarred", false),
                            lastOpenedAt = o.optLong("lastOpenedAt", System.currentTimeMillis()),
                            isHidden = o.optBoolean("isHidden", false)
                        )
                    )
                }
            }

            // Fetch existing rows ONCE and batch the inserts: the old loop ran a DB query
            // per bookmark/annotation (O(n^2) on import) plus one transaction per row.
            val knownHashes = repo.getAllDocuments().map { it.fileHash }.toMutableSet()
            val bookmarkPages = repo.getAllBookmarks()
                .groupBy({ it.fileHash }, { it.pageIndex }).mapValues { it.value.toMutableSet() }
            val existingAnns = repo.getAllAnnotations()
                .groupBy { it.fileHash }.mapValues { it.value.toMutableList() }

            val bmArr = root.optJSONArray("bookmarks") ?: JSONArray()
            val bookmarksToInsert = mutableListOf<BookmarkEntity>()
            for (i in 0 until bmArr.length()) {
                val o = bmArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                val page = o.getInt("pageIndex")
                if (hash !in knownHashes) continue
                val pages = bookmarkPages.getOrPut(hash) { mutableSetOf() }
                if (page in pages) continue
                pages.add(page)
                bookmarksToInsert.add(
                    BookmarkEntity(
                        fileHash = hash,
                        pageIndex = page,
                        label = o.optString("label", "Page ${page + 1}"),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
            if (bookmarksToInsert.isNotEmpty()) repo.insertBookmarks(bookmarksToInsert)

            val anArr = root.optJSONArray("annotations") ?: JSONArray()
            val annotationsToInsert = mutableListOf<AnnotationEntity>()
            for (i in 0 until anArr.length()) {
                val o = anArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                val page = o.getInt("pageIndex")
                val created = o.optLong("createdAt", System.currentTimeMillis())
                if (hash !in knownHashes) continue
                val sticky = o.optBoolean("isStickyNote", false)
                val l = o.getDouble("left").toFloat()
                val t = o.getDouble("top").toFloat()
                val r = o.getDouble("right").toFloat()
                val b = o.getDouble("bottom").toFloat()
                val known = existingAnns.getOrPut(hash) { mutableListOf() }
                val duplicate = known.any {
                    it.pageIndex == page && it.createdAt == created && it.isStickyNote == sticky &&
                        (sticky || (kotlin.math.abs(it.left - l) < 0.001f && kotlin.math.abs(it.top - t) < 0.001f &&
                            kotlin.math.abs(it.right - r) < 0.001f && kotlin.math.abs(it.bottom - b) < 0.001f))
                }
                if (!duplicate) {
                    val ann = AnnotationEntity(
                        fileHash = hash,
                        pageIndex = page,
                        left = l, top = t, right = r, bottom = b,
                        colorHex = o.optString("colorHex", "#FFEA00"),
                        snippet = o.optString("snippet", ""),
                        note = o.optString("note", ""),
                        isStickyNote = sticky,
                        createdAt = created
                    )
                    known.add(ann)
                    annotationsToInsert.add(ann)
                }
            }
            if (annotationsToInsert.isNotEmpty()) repo.insertAnnotations(annotationsToInsert)

            BackupResult(docs.size, bookmarks.size, annotations.size)
        }

    suspend fun importFromUri(context: Context, uri: Uri, repo: PdfRepository): BackupResult =
        withContext(Dispatchers.IO) {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Cannot read backup file")
            val root = JSONObject(raw)

            val docsArr = root.optJSONArray("documents") ?: JSONArray()
            for (i in 0 until docsArr.length()) {
                val o = docsArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                if (repo.getDocument(hash) == null) {
                    repo.upsertDocumentRaw(
                        PdfDocumentEntity(
                            fileHash = hash,
                            displayName = o.optString("displayName", "Document.pdf"),
                            lastUri = o.optString("lastUri", ""),
                            fileSize = o.optLong("fileSize", 0L),
                            pageCount = o.optInt("pageCount", 1),
                            lastPage = o.optInt("lastPage", 0),
                            isStarred = o.optBoolean("isStarred", false),
                            lastOpenedAt = o.optLong("lastOpenedAt", System.currentTimeMillis()),
                            isHidden = o.optBoolean("isHidden", false)
                        )
                    )
                }
            }

            val bmArr = root.optJSONArray("bookmarks") ?: JSONArray()
            for (i in 0 until bmArr.length()) {
                val o = bmArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                val page = o.getInt("pageIndex")
                if (repo.getDocument(hash) == null) continue
                if (repo.getBookmarks(hash).none { it.pageIndex == page }) {
                    repo.insertBookmark(
                        BookmarkEntity(
                            fileHash = hash,
                            pageIndex = page,
                            label = o.optString("label", "Page ${page + 1}"),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
            }

            val anArr = root.optJSONArray("annotations") ?: JSONArray()
            for (i in 0 until anArr.length()) {
                val o = anArr.getJSONObject(i)
                val hash = o.getString("fileHash")
                val page = o.getInt("pageIndex")
                val created = o.optLong("createdAt", System.currentTimeMillis())
                if (repo.getDocument(hash) == null) continue
                val sticky = o.optBoolean("isStickyNote", false)
                val l = o.getDouble("left").toFloat()
                val t = o.getDouble("top").toFloat()
                val r = o.getDouble("right").toFloat()
                val b = o.getDouble("bottom").toFloat()
                val duplicate = repo.getAnnotations(hash).any {
                    it.pageIndex == page && it.createdAt == created && it.isStickyNote == sticky &&
                        (sticky || (kotlin.math.abs(it.left - l) < 0.001f && kotlin.math.abs(it.top - t) < 0.001f &&
                            kotlin.math.abs(it.right - r) < 0.001f && kotlin.math.abs(it.bottom - b) < 0.001f))
                }
                if (!duplicate) {
                    repo.insertAnnotation(
                        AnnotationEntity(
                            fileHash = hash,
                            pageIndex = page,
                            left = o.getDouble("left").toFloat(),
                            top = o.getDouble("top").toFloat(),
                            right = o.getDouble("right").toFloat(),
                            bottom = o.getDouble("bottom").toFloat(),
                            colorHex = o.optString("colorHex", "#FFEA00"),
                            snippet = o.optString("snippet", ""),
                            note = o.optString("note", ""),
                            isStickyNote = o.optBoolean("isStickyNote", false),
                            createdAt = created
                        )
                    )
                }
            }

            BackupResult(docsArr.length(), bmArr.length(), anArr.length())
        }
}
