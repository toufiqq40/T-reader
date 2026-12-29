package com.treader.pdf.data.repository

import com.treader.pdf.data.db.AnnotationDao
import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkDao
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.data.db.DocumentDao
import com.treader.pdf.data.db.PdfDocumentEntity
import kotlinx.coroutines.flow.Flow

class PdfRepository(
    private val documentDao: DocumentDao,
    private val bookmarkDao: BookmarkDao,
    private val annotationDao: AnnotationDao
) {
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
            documentDao.updateLocation(hash, uri, displayName, System.currentTimeMillis())
            existing.copy(lastUri = uri, displayName = displayName, pageCount = pageCount, isHidden = false)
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
    suspend fun getBookmarks(hash: String): List<BookmarkEntity> = bookmarkDao.getForDoc(hash)
    suspend fun getAllBookmarks(): List<BookmarkEntity> = bookmarkDao.getAll()

    suspend fun toggleBookmark(hash: String, pageIndex: Int): Boolean {
        val existing = bookmarkDao.findAtPage(hash, pageIndex)
        return if (existing != null) {
            bookmarkDao.deleteById(existing.id)
            false
        } else {
            bookmarkDao.insert(BookmarkEntity(fileHash = hash, pageIndex = pageIndex, label = "Page ${pageIndex + 1}"))
            true
        }
    }

    suspend fun insertBookmark(bookmark: BookmarkEntity) = bookmarkDao.insert(bookmark)
    suspend fun insertBookmarks(bookmarks: List<BookmarkEntity>) = bookmarkDao.insertAll(bookmarks)
    suspend fun deleteBookmark(id: Long) = bookmarkDao.deleteById(id)

    fun observeAnnotations(hash: String): Flow<List<AnnotationEntity>> = annotationDao.observeForDoc(hash)
    suspend fun getAnnotations(hash: String): List<AnnotationEntity> = annotationDao.getForDoc(hash)
    suspend fun getAllAnnotations(): List<AnnotationEntity> = annotationDao.getAll()
    suspend fun insertAnnotation(annotation: AnnotationEntity): Long = annotationDao.insert(annotation)
    suspend fun insertAnnotations(annotations: List<AnnotationEntity>) = annotationDao.insertAll(annotations)
    suspend fun updateAnnotation(annotation: AnnotationEntity) = annotationDao.update(annotation)
    suspend fun deleteAnnotation(id: Long) = annotationDao.deleteById(id)
}
