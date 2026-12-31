package com.treader.pdf.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentDao {
    @Query("SELECT * FROM documents WHERE isHidden = 0 ORDER BY lastOpenedAt DESC")
    fun observeAll(): Flow<List<PdfDocumentEntity>>

    @Query("SELECT * FROM documents ORDER BY lastOpenedAt DESC")
    suspend fun getAll(): List<PdfDocumentEntity>

    @Query("SELECT * FROM documents WHERE fileHash = :hash LIMIT 1")
    suspend fun getByHash(hash: String): PdfDocumentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(doc: PdfDocumentEntity)

    @Query("UPDATE documents SET lastPage = :page, lastOpenedAt = :timestamp WHERE fileHash = :hash")
    suspend fun updateProgress(hash: String, page: Int, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE documents SET lastUri = :uri, displayName = :name, fileSize = :fileSize, pageCount = :pageCount, isHidden = 0, lastOpenedAt = :timestamp WHERE fileHash = :hash")
    suspend fun updateLocation(hash: String, uri: String, name: String, fileSize: Long, pageCount: Int, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE documents SET isStarred = :starred WHERE fileHash = :hash")
    suspend fun setStarred(hash: String, starred: Boolean)

    @Query("UPDATE documents SET isHidden = 1 WHERE fileHash = :hash")
    suspend fun hide(hash: String)
}

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM bookmarks WHERE fileHash = :hash ORDER BY pageIndex ASC")
    fun observeForDoc(hash: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks")
    suspend fun getAll(): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks WHERE fileHash = :hash AND pageIndex = :page LIMIT 1")
    suspend fun findAtPage(hash: String, page: Int): BookmarkEntity?

    // IGNORE: the unique (fileHash, pageIndex) index guards against duplicates if two
    // toggles race; REPLACE would silently churn the row id/createdAt instead.
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(bookmark: BookmarkEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(bookmarks: List<BookmarkEntity>)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface AnnotationDao {
    @Query("SELECT * FROM annotations WHERE fileHash = :hash ORDER BY pageIndex ASC, top ASC")
    fun observeForDoc(hash: String): Flow<List<AnnotationEntity>>

    @Query("SELECT * FROM annotations")
    suspend fun getAll(): List<AnnotationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(annotation: AnnotationEntity): Long

    /** One transaction for all lines of a highlight, instead of N inserts / N Flow emissions. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(annotations: List<AnnotationEntity>)

    @Update
    suspend fun update(annotation: AnnotationEntity)

    @Query("DELETE FROM annotations WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Whole-highlight operations in one statement (one transaction, one Flow emission). */
    @Query("DELETE FROM annotations WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("UPDATE annotations SET colorHex = :hex WHERE id IN (:ids)")
    suspend fun updateColorByIds(ids: List<Long>, hex: String)

    @Query("UPDATE annotations SET note = '' WHERE id IN (:ids)")
    suspend fun clearNotesByIds(ids: List<Long>)

    @Query("UPDATE annotations SET note = :note WHERE id = :id")
    suspend fun updateNoteById(id: Long, note: String)
}
