package com.castellsreader.app

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

const val ST_PENDING = "pending"
const val ST_WORKING = "working"
const val ST_DONE = "done"

@Entity(tableName = "books")
data class ReaderBook(
    @PrimaryKey val id: String,
    val title: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpened: Long = System.currentTimeMillis(),
    val lastChapter: Int = 0,
    /** Capítulo desde el que el usuario está leyendo: el worker traduce primero desde aquí. */
    val priorityIndex: Int = 0,
    val error: String? = null
)

@Entity(
    tableName = "chapters",
    foreignKeys = [ForeignKey(
        entity = ReaderBook::class,
        parentColumns = ["id"],
        childColumns = ["bookId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index(value = ["bookId", "chapterIndex"], unique = true)]
)
data class ReaderChapter(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: String,
    val chapterIndex: Int,
    val title: String,
    val originalText: String,
    val translatedTitle: String? = null,
    val translatedText: String? = null,
    val status: String = ST_PENDING
)

/** Proyecciones ligeras: nunca se leen los textos largos en listados (límite de 2 MB por fila en CursorWindow). */
data class BookSummary(
    val id: String,
    val title: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val lastChapter: Int,
    val error: String?,
    val total: Int,
    val done: Int
)

data class ChapterHead(val chapterIndex: Int, val title: String, val translatedTitle: String?, val status: String)
data class ChapterStatus(val chapterIndex: Int, val status: String)

@Dao
abstract class ReaderDao {
    // No usar REPLACE en libros: con la clave foránea en cascada borraría sus capítulos.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun putBook(book: ReaderBook)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun putChapters(chapters: List<ReaderChapter>)

    @Transaction
    open suspend fun insertBook(book: ReaderBook, chapters: List<ReaderChapter>) {
        putBook(book)
        putChapters(chapters)
    }

    @Query("SELECT * FROM books WHERE id = :id LIMIT 1")
    abstract suspend fun getBook(id: String): ReaderBook?

    @Query("DELETE FROM books WHERE id = :id")
    abstract suspend fun deleteBook(id: String)

    @Query(
        "SELECT b.id AS id, b.title AS title, b.sourceLanguage AS sourceLanguage, b.targetLanguage AS targetLanguage, " +
            "b.lastChapter AS lastChapter, b.error AS error, " +
            "(SELECT COUNT(*) FROM chapters c WHERE c.bookId = b.id) AS total, " +
            "(SELECT COUNT(*) FROM chapters c WHERE c.bookId = b.id AND c.status = 'done') AS done " +
            "FROM books b ORDER BY b.lastOpened DESC"
    )
    abstract fun observeSummaries(): Flow<List<BookSummary>>

    @Query("SELECT chapterIndex, title, translatedTitle, status FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex")
    abstract suspend fun getChapterHeads(bookId: String): List<ChapterHead>

    @Query("SELECT chapterIndex, status FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex")
    abstract fun observeStatuses(bookId: String): Flow<List<ChapterStatus>>

    @Query("SELECT error FROM books WHERE id = :bookId")
    abstract fun observeError(bookId: String): Flow<String?>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND chapterIndex = :index LIMIT 1")
    abstract suspend fun getChapter(bookId: String, index: Int): ReaderChapter?

    @Query("SELECT * FROM chapters WHERE id = :id LIMIT 1")
    abstract suspend fun getChapterById(id: Long): ReaderChapter?

    @Query("SELECT id FROM chapters WHERE bookId = :bookId AND status = 'pending' AND chapterIndex >= :from ORDER BY chapterIndex LIMIT 1")
    abstract suspend fun nextPendingFrom(bookId: String, from: Int): Long?

    @Query("SELECT id FROM chapters WHERE bookId = :bookId AND status = 'pending' ORDER BY chapterIndex LIMIT 1")
    abstract suspend fun nextPendingAny(bookId: String): Long?

    @Query("SELECT DISTINCT b.id FROM books b JOIN chapters c ON c.bookId = b.id WHERE b.error IS NULL AND c.status != 'done'")
    abstract suspend fun booksNeedingWork(): List<String>

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND status != 'done'")
    abstract suspend fun remainingCount(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId AND status = 'pending'")
    abstract suspend fun pendingCount(bookId: String): Int

    @Query("SELECT COUNT(*) FROM chapters WHERE bookId = :bookId")
    abstract suspend fun totalCount(bookId: String): Int

    @Query("UPDATE chapters SET status = 'working' WHERE id = :id AND status = 'pending'")
    abstract suspend fun markWorking(id: Long): Int

    /** Solo guarda si el capítulo sigue "working": así una traducción obsoleta (idioma cambiado) se descarta. */
    @Query(
        "UPDATE chapters SET translatedText = :text, translatedTitle = :title, status = 'done' " +
            "WHERE id = :id AND status = 'working' AND EXISTS (" +
            "SELECT 1 FROM books b WHERE b.id = chapters.bookId AND b.sourceLanguage = :src AND b.targetLanguage = :tgt)"
    )
    abstract suspend fun saveTranslation(id: Long, title: String?, text: String, src: String, tgt: String): Int

    @Query("UPDATE chapters SET status = 'pending' WHERE bookId = :bookId AND status = 'working'")
    abstract suspend fun resetWorking(bookId: String)

    @Query("UPDATE chapters SET status = 'pending', translatedText = NULL, translatedTitle = NULL WHERE bookId = :bookId")
    abstract suspend fun resetAllChapters(bookId: String)

    @Query("UPDATE books SET error = :error WHERE id = :bookId")
    abstract suspend fun setError(bookId: String, error: String?)

    @Query("UPDATE books SET priorityIndex = :index WHERE id = :bookId")
    abstract suspend fun setPriority(bookId: String, index: Int)

    @Query("UPDATE books SET lastChapter = :index, priorityIndex = :index, lastOpened = :now WHERE id = :bookId")
    abstract suspend fun setProgress(bookId: String, index: Int, now: Long)

    @Query("UPDATE books SET lastOpened = :now WHERE id = :bookId")
    abstract suspend fun touch(bookId: String, now: Long)

    @Query("UPDATE books SET sourceLanguage = :src, targetLanguage = :tgt, error = NULL WHERE id = :bookId")
    abstract suspend fun setLanguages(bookId: String, src: String, tgt: String)

    @Transaction
    open suspend fun changeLanguages(bookId: String, src: String, tgt: String) {
        setLanguages(bookId, src, tgt)
        resetAllChapters(bookId)
    }
}

@Database(entities = [ReaderBook::class, ReaderChapter::class], version = 1, exportSchema = false)
abstract class ReaderDatabase : RoomDatabase() {
    abstract fun readerDao(): ReaderDao

    companion object {
        @Volatile private var INSTANCE: ReaderDatabase? = null
        fun get(context: Context): ReaderDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ReaderDatabase::class.java,
                    "castells_reader.db"
                ).build().also { INSTANCE = it }
            }
    }
}
