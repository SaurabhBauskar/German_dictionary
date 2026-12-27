package com.langenscheidt.deen

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import kotlinx.coroutines.flow.Flow

/**
 * A saved word. ADR-001: headword, homonym number and source are the reference.
 * They are never rewritten, so a word lost in one dictionary build is found
 * again if a later build brings it back.
 */
@Entity(
    tableName = "bookmarks",
    indices = [Index("headword", "homonym_index", "source", unique = true)],
)
data class Bookmark(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val headword: String,
    @ColumnInfo(name = "homonym_index") val homonymIndex: Int,
    val source: String,
    /** Only for finding the word again when the exact reference is gone. */
    @ColumnInfo(name = "headword_norm") val headwordNorm: String,
    /** Valid only for the build in [DbState]. Null: that build does not have the word. */
    @ColumnInfo(name = "entry_id_cache") val entryIdCache: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    val key get() = StableKey(headword, homonymIndex, Source.of(source))
}

@Entity(tableName = "db_state")
data class DbState(@PrimaryKey val key: String, val value: String) {
    companion object {
        /** The dictionary build the cached entry ids belong to. */
        const val BUILD_ID = "build_id"

        /** What the last dictionary update did to saved words, until the user has seen it. */
        const val NOTICE = "relink_notice"
    }
}

@Dao
interface UserDao {
    @Query("SELECT * FROM bookmarks ORDER BY created_at DESC, id DESC")
    fun bookmarks(): Flow<List<Bookmark>>

    @Query("SELECT * FROM bookmarks")
    suspend fun allBookmarks(): List<Bookmark>

    @Query("SELECT EXISTS (SELECT 1 FROM bookmarks WHERE entry_id_cache = :entryId)")
    fun isSaved(entryId: Long): Flow<Boolean>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(bookmark: Bookmark)

    /** By entry, not by key: a word that moved is still saved under its old key. */
    @Query("DELETE FROM bookmarks WHERE entry_id_cache = :entryId")
    suspend fun removeEntry(entryId: Long)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun remove(id: Long)

    @Query("UPDATE bookmarks SET entry_id_cache = :entryId WHERE id = :id")
    suspend fun setEntryId(id: Long, entryId: Long?)

    @Query("SELECT value FROM db_state WHERE `key` = :key")
    fun state(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun setState(state: DbState)

    @Query("DELETE FROM db_state WHERE `key` = :key")
    suspend fun clearState(key: String)

    /** All or nothing: a build id stored before its links would make stale ids look valid. */
    @Transaction
    suspend fun applyLinks(buildId: String, links: Map<Long, Long?>, notice: String?) {
        links.forEach { (id, entryId) -> setEntryId(id, entryId) }
        if (notice != null) setState(DbState(DbState.NOTICE, notice))
        setState(DbState(DbState.BUILD_ID, buildId))
    }
}

/**
 * userdata.db: everything the user creates. It cannot be rebuilt, so schema
 * changes need a real migration. Never add a destructive fallback here.
 */
@Database(entities = [Bookmark::class, DbState::class], version = 1)
abstract class UserDatabase : RoomDatabase() {
    abstract fun dao(): UserDao
}
