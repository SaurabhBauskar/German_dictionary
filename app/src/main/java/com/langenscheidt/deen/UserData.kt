package com.langenscheidt.deen

import android.content.Context
import android.database.SQLException
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

/**
 * A saved entry, referenced by the stable key and never by entry id: ids are
 * reassigned on every dictionary rebuild. ADR-001. [headwordNorm] is not part
 * of the key; it finds candidates when a rebuild has changed the entry.
 */
@Entity(
    tableName = "bookmarks",
    indices = [Index(value = ["headword", "homonym_index", "source"], unique = true)],
)
data class Bookmark(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val headword: String,
    @ColumnInfo(name = "homonym_index") val homonymIndex: Int,
    val source: String,
    @ColumnInfo(name = "headword_norm") val headwordNorm: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    val key get() = StableKey(headword, homonymIndex, Source.of(source))

    companion object {
        fun of(entry: Entry, createdAt: Long = System.currentTimeMillis()) = Bookmark(
            headword = entry.key.headword,
            homonymIndex = entry.key.homonymIndex,
            source = entry.key.source.dbValue,
            headwordNorm = entry.headwordNorm,
            createdAt = createdAt,
        )
    }
}

@Dao
abstract class BookmarkDao {
    /** Newest first. */
    @Query("SELECT * FROM bookmarks ORDER BY created_at DESC, id DESC")
    abstract fun all(): Flow<List<Bookmark>>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM bookmarks" +
            " WHERE headword = :headword AND homonym_index = :homonymIndex AND source = :source)"
    )
    abstract fun isSaved(headword: String, homonymIndex: Int, source: String): Flow<Boolean>

    /** Saving an entry twice keeps the first bookmark and its date. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun add(bookmark: Bookmark)

    @Query("DELETE FROM bookmarks WHERE headword = :headword AND homonym_index = :homonymIndex AND source = :source")
    abstract suspend fun remove(headword: String, homonymIndex: Int, source: String)

    @Delete
    abstract suspend fun delete(bookmark: Bookmark)

    /** Points a bookmark the dictionary no longer knows at [entry], keeping its date. */
    @Transaction
    open suspend fun relink(bookmark: Bookmark, entry: Entry) {
        delete(bookmark)
        add(Bookmark.of(entry, bookmark.createdAt))
    }
}

/**
 * Everything the user creates. Separate from the dictionary file, which is
 * replaced on update. Never add fallbackToDestructiveMigration here: a schema
 * change needs a real migration, tested against app/schemas.
 */
@Database(entities = [Bookmark::class], version = 1)
abstract class UserDatabase : RoomDatabase() {
    abstract fun bookmarks(): BookmarkDao
}

/**
 * The bundled driver, because Android's own deletes a database it finds damaged
 * and starts an empty one. That would lose every bookmark without a word.
 */
fun openUserDatabase(context: Context, name: String): UserDatabase =
    Room.databaseBuilder(context, UserDatabase::class.java, name)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()

@Module
@InstallIn(SingletonComponent::class)
object UserDataModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): UserDatabase = openUserDatabase(context, "userdata.db")

    @Provides
    fun bookmarks(database: UserDatabase): BookmarkDao = database.bookmarks()
}

/** Lets the emulator tests reach the app's own database. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface UserDataEntryPoint {
    fun bookmarks(): BookmarkDao
}

/**
 * Runs a write. Returns a message for the user if it failed, which a full phone
 * can cause. The bundled driver throws SQLException itself, not SQLiteException.
 */
suspend fun DiagnosticsLog.savingUserData(write: suspend () -> Unit): String? = try {
    write()
    null
} catch (e: SQLException) {
    error("user data not saved", e)
    "That could not be saved: ${e.message}"
}
