package com.treader.pdf.data.backup

import android.content.Context
import android.net.Uri
import com.treader.pdf.TLog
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

            // Existing rows are fetched ONCE up front (the old code ran one DB query per
            // document). Entries are parsed tolerantly: the old getString/getInt/getDouble
            // calls threw on the first malformed row and aborted the whole import, losing
            // every valid entry after it. Now bad rows are skipped individually and the
            // result counts what was actually inserted.
            val knownHashes = repo.getAllDocuments().map { it.fileHash }.toMutableSet()
            val bookmarkPages = repo.getAllBookmarks()
                .groupBy({ it.fileHash }, { it.pageIndex }).mapValues { it.value.toMutableSet() }.toMutableMap()
            val existingAnns = repo.getAllAnnotations()
                .groupBy { it.fileHash }.mapValues { it.value.toMutableList() }.toMutableMap()

            var insertedDocs = 0
            var skippedMalformed = 0
            val docsArr = root.optJSONArray("documents") ?: JSONArray()
            for (i in 0 until docsArr.length()) {
                val o = docsArr.optJSONObject(i)
                if (o == null) { skippedMalformed++; continue }
                val hash = o.optString("fileHash")
                if (hash.isBlank()) { skippedMalformed++; continue }
                if (hash in knownHashes) continue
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
                knownHashes.add(hash)
                insertedDocs++
            }

            val bmArr = root.optJSONArray("bookmarks") ?: JSONArray()
            val bookmarksToInsert = mutableListOf<BookmarkEntity>()
            for (i in 0 until bmArr.length()) {
                val o = bmArr.optJSONObject(i)
                if (o == null) { skippedMalformed++; continue }
                val hash = o.optString("fileHash")
                val page = o.optInt("pageIndex", -1)
                if (hash.isBlank() || page < 0) { skippedMalformed++; continue }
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
                val o = anArr.optJSONObject(i)
                if (o == null) { skippedMalformed++; continue }
                val hash = o.optString("fileHash")
                val page = o.optInt("pageIndex", -1)
                if (hash.isBlank() || page < 0) { skippedMalformed++; continue }
                if (hash !in knownHashes) continue
                val lD = o.optDouble("left", Double.NaN)
                val tD = o.optDouble("top", Double.NaN)
                val rD = o.optDouble("right", Double.NaN)
                val bD = o.optDouble("bottom", Double.NaN)
                if (lD.isNaN() || tD.isNaN() || rD.isNaN() || bD.isNaN()) { skippedMalformed++; continue }
                val l = lD.toFloat()
                val t = tD.toFloat()
                val r = rD.toFloat()
                val b = bD.toFloat()
                val created = o.optLong("createdAt", System.currentTimeMillis())
                val sticky = o.optBoolean("isStickyNote", false)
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

            if (skippedMalformed > 0) {
                TLog.w("Backup", "import skipped $skippedMalformed malformed entries")
            }
            BackupResult(insertedDocs, bookmarksToInsert.size, annotationsToInsert.size)
        }
}
