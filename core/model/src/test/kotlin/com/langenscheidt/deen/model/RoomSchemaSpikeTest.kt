package com.langenscheidt.deen.model

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.SkipQueryVerification
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * THE ROOM SPIKE. Decides Room-versus-raw-SQLite for the dictionary.
 *
 * `Claude.md` Decision 2 is explicit that this is a choice, not a pass/fail:
 * "If Room rejects the FTS5 tables, use plain SQLite for the dictionary and
 * Room only for user data -- both paths are fine, so the spike chooses between
 * them rather than passing or failing." This test's job is to produce the
 * evidence for that choice, and to keep producing it if Room is upgraded.
 *
 * WHY THIS RUNS ON THE JVM. Room 2.7+ is Kotlin Multiplatform and runs on
 * plain JVM with androidx.sqlite's bundled driver. Schema validation,
 * `user_version` handling and `TableInfo` comparison are library behaviour and
 * execute the same code paths regardless of target. An earlier claim in this
 * project that the question needed a device was simply wrong.
 *
 * WHAT THIS DOES NOT COVER. `createFromAsset` is Android-only -- it reads out
 * of the APK. Here Room is pointed at the file directly. So this answers "does
 * Room accept this schema", not "does asset extraction unpack 64.69 MiB
 * correctly". Those are separable, and only the first one gates DAO design.
 *
 * The three questions, from `docs/PLAN-phases-3-8.md` section 5.3:
 *   1. Does `@Database(version = 1)` accept an asset whose `user_version` is 1?
 *   2. Do Room's `TableInfo` checks tolerate the four undeclared FTS5 shadow
 *      tables (`entries_fts_data`, `_idx`, `_docsize`, `_config`)?
 *   3. Do the column definitions match exactly, including the NULLABLE
 *      `is_true_homonym`?
 */

// Columns and nullability transcribed from PRAGMA table_info on the live
// database, not from schema.sql -- the two differ in column order, because
// is_suppressed and is_true_homonym were added by ALTER TABLE.
@Entity(
    tableName = "entries",
    indices = [
        Index(value = ["headword_norm"], name = "idx_entries_norm"),
    ],
)
data class EntryRow(
    // Long?, not Long. "id INTEGER PRIMARY KEY" is a rowid alias, and SQLite
    // reports it NULLABLE in PRAGMA table_info -- you may insert NULL and get
    // an auto-assigned value. A non-null Kotlin primary key makes Room expect
    // NOT NULL, and validation fails with exactly one column diff:
    //   id: expected notNull='true', found notNull='false'
    // Fixing it on the entity side is correct; adding NOT NULL to the column
    // would mean recreating the table and a full 45-minute re-parse.
    @PrimaryKey @ColumnInfo(name = "id") val id: Long?,
    @ColumnInfo(name = "headword") val headword: String,
    @ColumnInfo(name = "headword_norm") val headwordNorm: String,
    @ColumnInfo(name = "homonym_index", defaultValue = "0") val homonymIndex: Int,
    @ColumnInfo(name = "part_of_speech") val partOfSpeech: String?,
    @ColumnInfo(name = "gender") val gender: String?,
    @ColumnInfo(name = "pronunciation") val pronunciation: String?,
    @ColumnInfo(name = "syllabification") val syllabification: String?,
    @ColumnInfo(name = "is_core_vocab", defaultValue = "0") val isCoreVocab: Int,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "source_page") val sourcePage: Int?,
    @ColumnInfo(name = "is_suppressed", defaultValue = "0") val isSuppressed: Int,
    // Nullable with no default: added by ALTER TABLE without one. Declaring
    // this as a non-null Int is the mistake the spike is meant to catch.
    @ColumnInfo(name = "is_true_homonym") val isTrueHomonym: Int?,
)

// The ON DELETE CASCADE in schema.sql is part of the table definition, so it
// is part of what Room validates. Omitting @ForeignKey here produced a second
// failure after the primary-key one was fixed -- columns and indices matched,
// and only foreignKeys differed.
@Entity(
    tableName = "senses",
    foreignKeys = [
        ForeignKey(
            entity = EntryRow::class,
            parentColumns = ["id"],
            childColumns = ["entry_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["entry_id"], name = "idx_senses_entry")],
)
data class SenseRow(
    // Long?, not Long. "id INTEGER PRIMARY KEY" is a rowid alias, and SQLite
    // reports it NULLABLE in PRAGMA table_info -- you may insert NULL and get
    // an auto-assigned value. A non-null Kotlin primary key makes Room expect
    // NOT NULL, and validation fails with exactly one column diff:
    //   id: expected notNull='true', found notNull='false'
    // Fixing it on the entity side is correct; adding NOT NULL to the column
    // would mean recreating the table and a full 45-minute re-parse.
    @PrimaryKey @ColumnInfo(name = "id") val id: Long?,
    @ColumnInfo(name = "entry_id") val entryId: Long,
    @ColumnInfo(name = "sense_number") val senseNumber: Int,
    @ColumnInfo(name = "definition") val definition: String,
    @ColumnInfo(name = "examples") val examples: String?,
    @ColumnInfo(name = "usage_label") val usageLabel: String?,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "is_label", defaultValue = "0") val isLabel: Int,
)

@Entity(
    tableName = "word_forms",
    foreignKeys = [
        ForeignKey(
            entity = EntryRow::class,
            parentColumns = ["id"],
            childColumns = ["entry_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["form_norm"], name = "idx_word_forms_norm")],
)
data class WordFormRow(
    // Long?, not Long. "id INTEGER PRIMARY KEY" is a rowid alias, and SQLite
    // reports it NULLABLE in PRAGMA table_info -- you may insert NULL and get
    // an auto-assigned value. A non-null Kotlin primary key makes Room expect
    // NOT NULL, and validation fails with exactly one column diff:
    //   id: expected notNull='true', found notNull='false'
    // Fixing it on the entity side is correct; adding NOT NULL to the column
    // would mean recreating the table and a full 45-minute re-parse.
    @PrimaryKey @ColumnInfo(name = "id") val id: Long?,
    @ColumnInfo(name = "form") val form: String,
    @ColumnInfo(name = "form_norm") val formNorm: String,
    @ColumnInfo(name = "entry_id") val entryId: Long,
    @ColumnInfo(name = "form_type") val formType: String,
    @ColumnInfo(name = "source") val source: String,
)

// @SkipQueryVerification is the headline finding of this spike, not a
// convenience. Room verifies every @Query at COMPILE time, against a schema it
// reconstructs from the declared entities -- it does not look at the real
// file. Both of the things this project's data layer is built around are
// therefore invisible to it:
//
//   entries_fts        contentless FTS5. Room has @Fts3 and @Fts4 annotations
//                      and NO @Fts5, so this can never be a Room entity.
//   searchable_entries the ADR-003 views. @DatabaseView exists and is tried
//                      separately below.
//
// Without this annotation the queries below do not compile:
//   "There is a problem with the query: [SQLITE_ERROR] ... no such table:
//    searchable_entries"
@Dao
@SkipQueryVerification
interface SpikeDao {
    @Query("SELECT COUNT(*) FROM entries")
    suspend fun countEntries(): Long

    @Query("SELECT COUNT(*) FROM searchable_entries")
    suspend fun countSearchable(): Long

    // The question Room cannot answer with an entity: can a raw query reach
    // the contentless FTS5 table Room knows nothing about?
    @Query(
        "SELECT e.headword FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid" +
            " WHERE entries_fts MATCH :q" +
            " ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0) LIMIT 1"
    )
    suspend fun topHit(q: String): List<String>
}

// FINDING: @DatabaseView CANNOT be used against this asset.
//
// Declaring the ADR-003 views as @DatabaseView does restore compile-time
// verification -- a DAO querying searchable_entries compiled with no
// @SkipQueryVerification. But it cannot open the database. Room's generated
// createAllTables() emits:
//
//   CREATE TABLE IF NOT EXISTS `entries` ...     <- tolerates existing
//   CREATE INDEX IF NOT EXISTS `idx_entries_norm` <- tolerates existing
//   CREATE VIEW `searchable_entries` AS ...       <- NO "IF NOT EXISTS"
//
// so the open fails with: view `searchable_entries` already exists.
//
// Room runs createAllTables on first open because the asset has no
// room_master_table, which Room reads as "this database is new". Tables and
// indices survive that because of IF NOT EXISTS; views do not.
//
// The experiment is removed rather than kept as a failing test, because the
// conclusion is structural, not a bug to be fixed here.

@Database(
    entities = [EntryRow::class, SenseRow::class, WordFormRow::class],
    version = 1,
    exportSchema = false,
)
abstract class DictionarySpikeDb : RoomDatabase() {
    abstract fun dao(): SpikeDao
}

class RoomSchemaSpikeTest {

    /**
     * Room opens the real database on a throwaway copy.
     *
     * A copy, not the original: Room may write (it sets the identity hash in
     * room_master_table on a successful open), and `dictionary.db` is
     * read-only by project rule. The copy also keeps the test idempotent.
     */
    private fun withCopy(block: (File) -> Unit) {
        val source = dictionaryDb() ?: return
        val dir = Files.createTempDirectory("room-spike").toFile()
        val copy = File(dir, "dictionary.db")
        try {
            source.copyTo(copy, overwrite = true)
            block(copy)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun open(file: File): DictionarySpikeDb =
        Room.databaseBuilder<DictionarySpikeDb>(name = file.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .build()

    @Test
    fun roomOpensThePackagedDictionaryAndValidatesItsSchema() {
        withCopy { file ->
            val db = open(file)
            try {
                runBlocking {
                    // Reaching here at all answers questions 1 and 3: Room
                    // accepted user_version = 1 without demanding a migration,
                    // and every declared column matched -- including the
                    // nullable is_true_homonym.
                    assertEquals(58_793L, db.dao().countEntries())
                    println("ROOM SPIKE: schema validated; entries = 58793")
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun roomToleratesTheUndeclaredFtsShadowTables() {
        withCopy { file ->
            val db = open(file)
            try {
                runBlocking {
                    // Question 2. entries_fts and its four shadow tables are
                    // not declared as entities. If Room validated the whole
                    // file rather than only its declared entities, the open
                    // above would already have thrown.
                    val top = db.dao().topHit("Haus")
                    assertEquals(listOf("Haus"), top)
                    println("ROOM SPIKE: FTS5 reachable through Room; bm25 ranks Haus first")
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun roomWritesToTheSupposedlyReadOnlyDictionary() {
        // The finding that decides this spike.
        //
        // Claude.md Decision 2: dictionary.db is "read-only, ships as an APK
        // asset, NEVER WRITTEN AT RUNTIME". Room does not honour that. Because
        // the asset has no room_master_table, Room treats the database as new,
        // runs createAllTables, and INSERTs its identity hash. The file is
        // modified on first open.
        withCopy { file ->
            val before = file.length()
            val db = open(file)
            try {
                runBlocking { db.dao().countEntries() }
            } finally {
                db.close()
            }

            val wrote = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
                c.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE name = 'room_master_table'"
                    ).use { rs -> rs.next(); rs.getLong(1) }
                }
            }
            assertEquals(
                "Room created room_master_table in a database Decision 2 calls read-only",
                1L,
                wrote,
            )
            println(
                "ROOM SPIKE: Room WROTE room_master_table; file ${before} -> ${file.length()} bytes"
            )
        }
    }

    @Test
    fun roomCanQueryTheAdr003Views() {
        withCopy { file ->
            val db = open(file)
            try {
                runBlocking {
                    // Views are not entities either. If Room can read them,
                    // the ADR-003 convention survives a Room data layer.
                    assertEquals(58_359L, db.dao().countSearchable())
                    println("ROOM SPIKE: views queryable; searchable_entries = 58359")
                }
            } finally {
                db.close()
            }
        }
    }
}
