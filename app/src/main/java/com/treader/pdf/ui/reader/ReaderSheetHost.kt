package com.treader.pdf.ui.reader

import com.treader.pdf.data.db.AnnotationEntity
import com.treader.pdf.data.db.BookmarkEntity
import com.treader.pdf.pdf.TocNode

/** What the reader's bottom sheets need from their activity. */
interface ReaderSheetHost {
    val sheetTitle: String
    val sheetMeta: String
    val sheetStarred: Boolean
    val sheetPageBookmarked: Boolean
    val sheetZoomPercent: Int
    val sheetToc: List<TocNode>
    val sheetBookmarks: List<BookmarkEntity>
    val sheetAnnotations: List<AnnotationEntity>

    fun toggleStar()
    fun showViewSettings()
    fun showPagePicker()
    fun showIndex(tab: Int)
    fun showMenu()
    fun toggleBookmark()
    fun resetZoom()
    fun goToPage(pageIndex: Int)
    fun goToSection(pageIndex: Int, top: Float)
    fun removeBookmark(bookmark: BookmarkEntity)
    fun removeAnnotation(annotation: AnnotationEntity)
    fun selectAnnotation(annotation: AnnotationEntity)
    fun saveNote(annotation: AnnotationEntity, note: String)
    fun changeColor(annotation: AnnotationEntity, hex: String)
    fun annotationSheetClosed()
}
