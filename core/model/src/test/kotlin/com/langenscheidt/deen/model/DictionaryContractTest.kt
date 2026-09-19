package com.langenscheidt.deen.model

import java.sql.Connection
import java.sql.DriverManager
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Contracts the app's queries depend on, asserted against the real
 * dictionary.db on the JVM -- no device, no emulator.
 *
 * This is the cheapest and highest-value test tier in the project, because the
 * defects this codebase has actually suffered were all data defects: a 30%
 * is_core_vocab gap that survived three reviews, and a stable key that turned
 * out not to be unique. Both would have been caught here in milliseconds.
 *
 * The xerial driver's bundled SQLite includes FTS5, so even the ranking
 * behaviour is testable off-device.
 *
 * Deliberately NOT duplicated here: the seven WARN baselines in validate_db.py.
 * That script is the data gate and owns them. Asserting them twice creates two
 * places to update and a chance for the two to disagree.
 */
class DictionaryContractTest {

    companion object {
        private var conn: Connection? = null

        @BeforeClass
        @JvmStatic
        fun open() {
            val db = dictionaryDb() ?: return
            conn = DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}")
        }

        @AfterClass
        @JvmStatic
        fun close() {
            conn?.close()
            conn = null
        }
    }

    private fun db(): Connection = conn ?: throw AssertionError("no connection")

    private fun scalarLong(sql: String): Long =
        db().createStatement().use { st ->
            st.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) }
        }

    private fun strings(sql: String): List<String> =
        db().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    // -- ADR-001 ------------------------------------------------------------

    @Test
    fun stableKeyIsUnique() {
        // If this ever fails, a bookmark resolves to whichever row comes back
        // first -- the silent-wrong-answer failure ADR-001 exists to remove.
        val dupes = scalarLong(
            "SELECT COUNT(*) FROM (SELECT 1 FROM entries" +
                " GROUP BY headword, homonym_index, source HAVING COUNT(*) > 1)"
        )
        assertEquals("(headword, homonym_index, source) must be unique", 0L, dupes)
    }

    @Test
    fun theRejectedKeyIsStillNotUnique() {
        // A canary, not a requirement. ADR-001 was amended because
        // (headword_norm, source, homonym_index) collides. If this ever
        // reaches 0, the amendment's central argument has evaporated and the
        // ADR should be re-read, not silently relied upon.
        val dupes = scalarLong(
            "SELECT COUNT(*) FROM (SELECT 1 FROM entries" +
                " GROUP BY headword_norm, source, homonym_index HAVING COUNT(*) > 1)"
        )
        assertTrue(
            "headword_norm key collides on $dupes groups; ADR-001's amendment assumes it does",
            dupes > 0,
        )
    }

    @Test
    fun buildIdIsPresent() {
        val n = scalarLong("SELECT COUNT(*) FROM meta WHERE key = 'build_id' AND value <> ''")
        assertEquals("meta.build_id must exist or a rebuild silently orphans user data", 1L, n)
    }

    // -- ADR-003: the views are the app's entry points -----------------------

    @Test
    fun allThreeViewsExist() {
        val views = strings("SELECT name FROM sqlite_master WHERE type = 'view' ORDER BY name")
        assertEquals(
            listOf("display_senses", "resolvable_forms", "searchable_entries"),
            views,
        )
    }

    @Test
    fun searchableEntriesExcludesEverySuppressedRow() {
        val visible = scalarLong("SELECT COUNT(*) FROM searchable_entries")
        val expected = scalarLong("SELECT COUNT(*) FROM entries WHERE is_suppressed = 0")
        assertEquals(expected, visible)
        assertEquals(
            "a suppressed headword reached searchable_entries",
            0L,
            scalarLong("SELECT COUNT(*) FROM searchable_entries WHERE is_suppressed = 1"),
        )
    }

    @Test
    fun displaySensesExcludesEveryGrammarHeader() {
        val visible = scalarLong("SELECT COUNT(*) FROM display_senses")
        val expected = scalarLong("SELECT COUNT(*) FROM senses WHERE is_label = 0")
        assertEquals(expected, visible)
        assertEquals(
            "a grammar header reached display_senses and would render as a definition",
            0L,
            scalarLong("SELECT COUNT(*) FROM display_senses WHERE is_label = 1"),
        )
    }

    @Test
    fun noTapTargetReachesASuppressedEntry() {
        // Rule 2's tap targets. word_forms references entries by id, so it
        // bypasses searchable_entries entirely -- this is the door that view
        // does not cover.
        val leaks = scalarLong(
            "SELECT COUNT(*) FROM resolvable_forms r" +
                " JOIN entries e ON e.id = r.entry_id WHERE e.is_suppressed = 1"
        )
        assertEquals("a tap would land on a malformed headword", 0L, leaks)
    }

    @Test
    fun theFtsIndexCoversExactlyTheSearchableEntries() {
        assertEquals(
            scalarLong("SELECT COUNT(*) FROM searchable_entries"),
            scalarLong("SELECT COUNT(*) FROM entries_fts"),
        )
    }

    // -- Decision 4 and ADR-002: search ranking ------------------------------

    @Test
    fun weightedBm25PutsTheExactHeadwordFirst() {
        // Decision 4. Plain MATCH 'Haus' does not return Haus first -- the
        // definitions column drowns it.
        val top = strings(
            "SELECT e.headword FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid" +
                " WHERE entries_fts MATCH 'Haus'" +
                " ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0) LIMIT 1"
        )
        assertEquals(listOf("Haus"), top)
    }

    @Test
    fun unweightedBm25DoesNotPutItFirst() {
        // The reason Decision 4 exists. If this ever starts passing, the
        // weights are no longer earning their keep and Decision 4 can be
        // re-examined.
        val top = strings(
            "SELECT e.headword FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid" +
                " WHERE entries_fts MATCH 'Haus' ORDER BY bm25(entries_fts) LIMIT 1"
        )
        assertTrue("unweighted bm25 now ranks Haus first; re-read Decision 4", top != listOf("Haus"))
    }

    @Test
    fun groupedBm25StillRaises() {
        // ADR-002's canary. bm25() requires entries_fts to be the direct FROM
        // source of its own query block; a join plus GROUP BY breaks that.
        // If a future SQLite allows it, ADR-002 Option D becomes available and
        // the two-step search should be reconsidered -- deliberately, not by
        // accident.
        val threw = try {
            strings(
                "SELECT e.headword_norm FROM entries_fts JOIN entries e ON e.id = entries_fts.rowid" +
                    " WHERE entries_fts MATCH 'Haus' GROUP BY e.headword_norm" +
                    " ORDER BY min(bm25(entries_fts, 20.0, 20.0, 1.0)) LIMIT 1"
            )
            false
        } catch (_: Exception) {
            true
        }
        assertTrue(
            "grouped bm25 no longer raises. ADR-002's constraint has lifted; re-read it.",
            threw,
        )
    }

    @Test
    fun ftsFoldsDiacritics() {
        // Free umlaut-insensitive search, and the reason Ohr and Öhr are
        // indistinguishable in FTS. Anything needing to tell them apart must
        // go through headword_norm, which preserves umlauts.
        val withUmlaut = scalarLong("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Läufer'")
        val without = scalarLong("SELECT COUNT(*) FROM entries_fts WHERE entries_fts MATCH 'Laufer'")
        assertEquals(withUmlaut, without)
        assertTrue("expected some matches for Läufer", withUmlaut > 0)
    }

    // -- Rule 2 --------------------------------------------------------------

    @Test
    fun everyGoldenFormResolvesToItsHeadword() {
        // Same ten forms as validate_db.py RULE2_GOLDEN. Membership only,
        // matching the Python gate. Ranking is Phase 4's job and is asserted
        // there, against the resolver rather than against the data.
        val golden = listOf(
            "lief" to "laufen",
            "ging" to "gehen",
            "häuser" to "haus",
            "abbrannte" to "abbrennen",
            "begünstigst" to "begünstigen",
            "gelaufen" to "laufen",
            "läuft" to "laufen",
            "abbekam" to "abbekommen",
            "abebbte" to "abebben",
            "aberkannte" to "aberkennen",
        )
        for ((form, want) in golden) {
            val hits = db().prepareStatement(
                "SELECT e.headword_norm FROM resolvable_forms r" +
                    " JOIN entries e ON e.id = r.entry_id WHERE r.form_norm = ?"
            ).use { ps ->
                ps.setString(1, form)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            assertTrue(
                "tapping '$form' must be able to reach '$want'; got ${hits.take(5)}",
                want in hits,
            )
        }
    }

    @Test
    fun theKotlinNormalizerAgreesWithTheGoldenForms() {
        // Ties the port to Rule 2: the resolver will normalize a tapped token
        // with the Kotlin function, so that output must be what is stored.
        for (form in listOf("Lief", "Häuser", "Läuft", "abbekam")) {
            val key = normalizeHeadword(form)
            val n = db().prepareStatement("SELECT COUNT(*) FROM resolvable_forms WHERE form_norm = ?")
                .use { ps ->
                    ps.setString(1, key)
                    ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                }
            assertTrue("normalizeHeadword('$form') = '$key' matches nothing in word_forms", n > 0)
        }
    }
}
