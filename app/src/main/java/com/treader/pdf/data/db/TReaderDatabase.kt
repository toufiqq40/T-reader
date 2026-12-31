package com.treader.pdf.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PdfDocumentEntity::class, BookmarkEntity::class, AnnotationEntity::class],
    version = 4,
    exportSchema = false
)
abstract class TReaderDatabase : RoomDatabase() {
    abstract fun documentDao(): DocumentDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun annotationDao(): AnnotationDao

    companion object {
        @Volatile
        private var INSTANCE: TReaderDatabase? = null

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE documents ADD COLUMN isHidden INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // The unique (fileHash, pageIndex) index cannot be created while
                // duplicates from the pre-unique era exist: keep the earliest row
                // per (fileHash, pageIndex), drop the old plain index, then create
                // the unique one (same name/shape Room expects from the entity).
                db.execSQL(
                    "DELETE FROM bookmarks WHERE id NOT IN " +
                        "(SELECT MIN(id) FROM bookmarks GROUP BY fileHash, pageIndex)"
                )
                db.execSQL("DROP INDEX IF EXISTS index_bookmarks_fileHash")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_bookmarks_fileHash_pageIndex " +
                        "ON bookmarks (fileHash, pageIndex)"
                )
            }
        }

        fun getInstance(context: Context): TReaderDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    TReaderDatabase::class.java,
                    "treader.db"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
                    // v1 schemas predate exported schemas and cannot be migrated
                    // safely; destructive fallback preserves behaviour for them.
                    .fallbackToDestructiveMigrationFrom(1)
                    .build().also { INSTANCE = it }
            }
        }
    }
}
