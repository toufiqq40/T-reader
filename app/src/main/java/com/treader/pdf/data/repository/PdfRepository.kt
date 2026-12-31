package com.treader.pdf.data.repository

import com.treader.pdf.data.db.AnnotationDao
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkDao
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.data.db.DocumentDao
import com.treader.pdf.data.db.PdfDocumentEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PdfRepository(
    private val documentDao: DocumentDao,
    private val bookmarkDao: BookmarkDao,
    private val annotationDao: AnnotationDao
) {
    /** Serializes bookmark toggles so a double-tap cannot interleave find/insert. */
    private val bookmarkMutex = Mutex()

    fun observeRecents(): Flow<List<PdfDocumentEntity>> = documentDao.observeAll()
    suspend fun getAllDocuments(): List<PdfDocumentEntity> = documentDao.getAll()
    suspend fun getDocument(hash: String): PdfDocumentEntity? = documentDao.getByHash(hash)

    suspend fun registerOpenedDocument(
        hash: String,
        displayName: String,
        uri: String,
        fileSize: Long,
        pageCount: Int
    ): PdfDocumentEntity {
        val existing = documentDao.getByHash(hash)
        return if (existing != null) {
            val now = System.currentTimeMillis()
            documentDao.updateLocation(hash, uri, displayName, fileSize, pageCount, now)
            // Reflect exactly what was written (the old copy kept the previous open's
            // timestamp/size, so the reader menu showed a stale date).
            existing.copy(
                lastUri = uri, displayName = displayName, fileSize = fileSize,
                pageCount = pageCount, isHidden = false, lastOpenedAt = now
            )
        } else {
            val fresh = PdfDocumentEntity(
                fileHash = hash,
                displayName = displayName,
                lastUri = uri,
                fileSize = fileSize,
                pageCount = pageCount
            )
            documentDao.upsert(fresh)
            fresh
        }
    }

    suspend fun saveProgress(hash: String, pageIndex: Int) {
        documentDao.updateProgress(hash, pageIndex, System.currentTimeMillis())
    }

    suspend fun setStarred(hash: String, starred: Boolean) = documentDao.setStarred(hash, starred)
    suspend fun hideFromRecents(hash: String) = documentDao.hide(hash)
    suspend fun upsertDocumentRaw(doc: PdfDocumentEntity) = documentDao.upsert(doc)

    fun observeBookmarks(hash: String): Flow<List<BookmarkEntity>> = bookmarkDao.observeForDoc(hash)
    suspend fun getAllBookmarks(): List<BookmarkEntity> = bookmarkDao.getAll()

    suspend fun toggleBookmark(hash: String, pageIndex: Int): Boolean = bookmarkMutex.withLock {
        val existing = bookmarkDao.findAtPage(hash, pageIndex)
        if (existing != null) {
            bookmarkDao.deleteById(existing.id)
            false
        } else {
            // IGNORE + unique index: -1 means a racing insert already added it.
            val rowId = bookmarkDao.insert(
                BookmarkEntity(fileHash = hash, pageIndex = pageIndex, label = "Page ${pageIndex + 1}")
            )
            rowId != -1L
        }
    }

    suspend fun insertBookmarks(bookmarks: List<BookmarkEntity>) = bookmarkDao.insertAll(bookmarks)
    suspend fun deleteBookmark(id: Long) = bookmarkDao.deleteById(id)

    fun observeAnnotations(hash: String): Flow<List<AnnotationEntity>> = annotationDao.observeForDoc(hash)
    suspend fun getAllAnnotations(): List<AnnotationEntity> = annotationDao.getAll()
    suspend fun insertAnnotation(annotation: AnnotationEntity): Long = annotationDao.insert(annotation)
    suspend fun insertAnnotations(annotations: List<AnnotationEntity>) = annotationDao.insertAll(annotations)
    suspend fun updateAnnotation(annotation: AnnotationEntity) = annotationDao.update(annotation)
    suspend fun deleteAnnotation(id: Long) = annotationDao.deleteById(id)
    suspend fun deleteAnnotations(ids: List<Long>) {
        if (ids.isNotEmpty()) annotationDao.deleteByIds(ids)
    }
    suspend fun recolorAnnotations(ids: List<Long>, hex: String) {
        if (ids.isNotEmpty()) annotationDao.updateColorByIds(ids, hex)
    }
    /** The note lives on the group's first row; sibling rows are cleared. */
    suspend fun updateHighlightNote(firstId: Long, allIds: List<Long>, note: String) {
        if (allIds.isEmpty()) return
        annotationDao.clearNotesByIds(allIds)
        annotationDao.updateNoteById(firstId, note)
    }
}
