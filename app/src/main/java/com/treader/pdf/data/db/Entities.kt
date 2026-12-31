package com.treader.pdf.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "documents")
data class PdfDocumentEntity(
    @PrimaryKey val fileHash: String,
    val displayName: String,
    val lastUri: String,
    val fileSize: Long,
    val pageCount: Int,
    val lastPage: Int = 0,
    val isStarred: Boolean = false,
    val lastOpenedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val isHidden: Boolean = false
)

@Entity(
    tableName = "bookmarks",
    foreignKeys = [
        ForeignKey(
            entity = PdfDocumentEntity::class,
            parentColumns = ["fileHash"],
            childColumns = ["fileHash"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    // Unique (fileHash, pageIndex): a page can hold at most one bookmark. The composite
    // index also serves fileHash lookups (leftmost prefix), replacing the old plain index.
    indices = [Index(value = ["fileHash", "pageIndex"], unique = true, name = "index_bookmarks_fileHash_pageIndex")]
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileHash: String,
    val pageIndex: Int,
    val label: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "annotations",
    foreignKeys = [
        ForeignKey(
            entity = PdfDocumentEntity::class,
            parentColumns = ["fileHash"],
            childColumns = ["fileHash"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("fileHash"), Index("pageIndex")]
)
data class AnnotationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileHash: String,
    val pageIndex: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val colorHex: String,
    val snippet: String = "",
    val note: String = "",
    val isStickyNote: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)
