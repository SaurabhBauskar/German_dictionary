package com.langenscheidt.deen.dictionary

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.Sense
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import com.langenscheidt.deen.model.normalizeHeadword

/** One search row: a spelling, expanding to each distinct entry. Decision 3. */
data class SearchGroup(val headwordNorm: String, val entries: List<Entry>)

/**
 * Read-only access to dictionary.db over raw androidx.sqlite. Decision 2.
 *
 * Every query goes through the ADR-003 views, never the raw tables, so the
 * suppressed-headword and grammar-header filters cannot be forgotten here.
 *
 * Not thread-safe by itself: an SQLiteConnection is a single connection, so
 * each call is serialized on it. The app calls this from Dispatchers.IO.
 */
class DictionaryDataSource private constructor(
    private val conn: SQLiteConnection,
) : AutoCloseable {

    companion object {
        /**
         * Opens the file SQLITE_OPEN_READONLY. Decision 2 says the dictionary
         * is "never written at runtime"; this makes that a property of the
         * connection rather than a convention. (Room failed it: it inserts
         * room_master_table on first open.)
         */
        fun openReadOnly(path: String): DictionaryDataSource =
            DictionaryDataSource(BundledSQLiteDriver().open(path, SQLITE_OPEN_READONLY))

        private const val ENTRY_COLUMNS =
            "e.id, e.headword, e.headword_norm, e.homonym_index, e.source," +
                " e.part_of_speech, e.gender, e.is_core_vocab, e.is_true_homonym"
        private const val ENTRY_COLUMN_COUNT = 9

        /** Search over-fetches before grouping collapses rows. ADR-002. */
        private const val OVER_FETCH = 3

        private val FTS_TOKEN = Regex("[\\p{L}\\p{N}]+")
    }

    private val lock = Any()

    override fun close() = synchronized(lock) { conn.close() }

    // -- entries and senses ------------------------------------------------

    /** Null for an unknown id AND for a suppressed one: the view hides it. */
    fun entry(id: Long): Entry? = synchronized(lock) {
        conn.prepare("SELECT $ENTRY_COLUMNS FROM searchable_entries e WHERE e.id = ?").use { st ->
            st.bindLong(1, id)
            if (st.step()) st.readEntry() else null
        }
    }

    /**
     * Visible senses, Langenscheidt's block first and then PONS's. PONS
     * numbering restarts at 1 within its block - Decision 1 - so [Sense.source]
     * is the separator, not the number. Grammar headers are already gone:
     * this reads display_senses.
     */
    fun senses(entryId: Long): List<Sense> = synchronized(lock) {
        conn.prepare(
            "SELECT sense_number, definition, examples, usage_label, source FROM display_senses" +
                " WHERE entry_id = ?" +
                " ORDER BY CASE source WHEN 'langenscheidt' THEN 0 ELSE 1 END, sense_number, id"
        ).use { st ->
            st.bindLong(1, entryId)
            buildList {
                while (st.step()) {
                    add(
                        Sense(
                            number = st.getInt(0),
                            definition = GermanText(st.getText(1)),
                            examples = st.textOrNull(2)?.let(::GermanText),
                            usageLabel = st.textOrNull(3),
                            source = Source.of(st.getText(4)),
                        )
                    )
                }
            }
        }
    }

    // -- Rule 2: tapped word -> entries -----------------------------------

    /**
     * Every entry a tapped [token] can mean, best first. Never a single answer:
     * 'ging' reaches 82 entries, and the UI shows a disambiguation sheet rather
     * than guessing. Ranking, most significant first:
     *
     *  1. The token's capitalisation matches the stored FORM's. German
     *     capitalises nouns, and normalization throws that away, so it is the
     *     cheapest strong signal there is: "Ehe" -> marriage, "ehe" -> the
     *     conjunction. Compared against the form, not the headword - comparing
     *     against the headword ranked the nouns Weggehen and Vorgehen above
     *     gehen for a sentence-initial "Ging".
     *  2. Core vocabulary first. This is also what handles Langenscheidt's
     *     cross-reference stubs: 'lief', 'ging', 'gelaufen' are headword
     *     entries whose whole content is "Praeteritum ... -> laufen", they are
     *     not core vocabulary, and the verbs they point at are.
     *  3. Headword before inflection before spelling variant.
     *  4. Shorter headword first - what lifts laufen above durcheinanderlaufen.
     *  5. Langenscheidt (the anchor) before PONS; then id, for determinism.
     *
     * DELIBERATELY ABSENT: a rule demoting no-POS headword matches that are
     * also an inflection of another entry. It was built, measured across the
     * whole dictionary, and removed. It changed 422 lowercase lookups: 96 for
     * the better (pure pointers such as 'gebacken' -> backen) and 326 for the
     * worse, because Langenscheidt lists participial adjectives the same way -
     * 'angebracht' (appropriate) went to anbringen (attach), 'abgesehen'
     * (apart from) to absehen, 'acht' (eight) to achthaben. Without it, the
     * worst case is a tap landing on a stub that says "-> backen", one tap
     * from the answer. With it, the worst case is the wrong meaning shown
     * first. `participialAdjectivesKeepTheirOwnMeaning` pins this.
     */
    fun resolve(token: String): List<Entry> = synchronized(lock) {
        val key = normalizeHeadword(token)
        if (key.isEmpty()) return emptyList()

        data class Row(val entry: Entry, val formType: String, val form: String)

        val rows = conn.prepare(
            "SELECT $ENTRY_COLUMNS, r.form_type, r.form FROM resolvable_forms r" +
                " JOIN searchable_entries e ON e.id = r.entry_id WHERE r.form_norm = ?"
        ).use { st ->
            st.bindText(1, key)
            buildList {
                while (st.step()) {
                    add(Row(st.readEntry(), st.getText(ENTRY_COLUMN_COUNT), st.getText(ENTRY_COLUMN_COUNT + 1)))
                }
            }
        }
        if (rows.isEmpty()) return emptyList()

        val tokenUpper = token.firstOrNull { it.isLetter() }?.isUpperCase()

        fun rankOf(row: Row): Rank {
            val formInitial = row.form.firstOrNull { it.isLetter() }
            val caseMatches = tokenUpper == null || formInitial == null ||
                formInitial.isUpperCase() == tokenUpper
            return Rank(
                caseMismatch = if (caseMatches) 0 else 1,
                notCore = if (row.entry.isCoreVocab) 0 else 1,
                formType = FORM_TYPE_ORDER[row.formType] ?: 3,
                length = row.entry.headwordNorm.length,
                notAnchor = if (row.entry.key.source == Source.LANGENSCHEIDT) 0 else 1,
                id = row.entry.id,
            )
        }

        // An entry can match through several form rows ('bekam' reaches
        // bekommen twice); keep each entry once, at its best rank.
        rows.groupBy { it.entry.id }
            .map { (_, forms) -> forms.minWith(compareBy(::rankOf)).let { it.entry to rankOf(it) } }
            .sortedBy { it.second }
            .map { it.first }
    }

    // -- search ------------------------------------------------------------

    /**
     * Search-as-you-type, grouped by spelling. Two lanes, merged in Kotlin.
     *
     * Headword lane: an indexed range scan on headword_norm, exact match
     * first. It exists because Decision 4's bm25 weights do not survive the
     * PREFIX query search-as-you-type needs: under "haus"* bm25 does not put
     * Haus in its top 6, so no re-ranking of its output could recover it.
     *
     * FTS lane: entries_fts ranked by weighted bm25, for words that appear
     * only in definitions. It runs as its own query, never joined or grouped,
     * because bm25() requires entries_fts to be the direct FROM source of its
     * query block. ADR-002.
     */
    fun search(query: String, limit: Int): List<SearchGroup> = synchronized(lock) {
        val ranked = LinkedHashMap<Long, Entry>()
        headwordLane(normalizeHeadword(query), limit * OVER_FETCH).forEach { ranked.putIfAbsent(it.id, it) }
        ftsLane(query, limit * OVER_FETCH).forEach { ranked.putIfAbsent(it.id, it) }

        ranked.values
            .groupBy { it.headwordNorm } // LinkedHashMap underneath: rank order is kept
            .map { (norm, entries) -> SearchGroup(norm, entries) }
            .take(limit)
    }

    private fun headwordLane(key: String, max: Int): List<Entry> {
        if (key.isEmpty()) return emptyList()
        // [key, key + U+FFFF) is the prefix range; it uses idx_entries_norm.
        // Never LIKE: SQLite cannot use the index for LIKE, measured 100x slower.
        return conn.prepare(
            "SELECT $ENTRY_COLUMNS FROM searchable_entries e" +
                " WHERE e.headword_norm >= ? AND e.headword_norm < ?" +
                " ORDER BY (e.headword_norm = ?) DESC, e.is_core_vocab DESC," +
                " length(e.headword_norm), e.headword_norm," +
                " CASE e.source WHEN 'langenscheidt' THEN 0 ELSE 1 END, e.id" +
                " LIMIT ?"
        ).use { st ->
            st.bindText(1, key)
            st.bindText(2, key + Char(0xFFFF))
            st.bindText(3, key)
            st.bindLong(4, max.toLong())
            buildList { while (st.step()) add(st.readEntry()) }
        }
    }

    private fun ftsLane(query: String, max: Int): List<Entry> {
        // User input reaches FTS5 MATCH, which has its own syntax. Keep only
        // runs of letters and digits and quote each one, so operators, quotes
        // and punctuation become inert. Each term is a prefix match.
        val terms = FTS_TOKEN.findAll(query).map { "\"${it.value}\"*" }.toList()
        if (terms.isEmpty()) return emptyList()

        val ids = conn.prepare(
            "SELECT rowid FROM entries_fts WHERE entries_fts MATCH ?" +
                " ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0) LIMIT ?"
        ).use { st ->
            st.bindText(1, terms.joinToString(" "))
            st.bindLong(2, max.toLong())
            buildList { while (st.step()) add(st.getLong(0)) }
        }
        if (ids.isEmpty()) return emptyList()

        val byId = conn.prepare(
            "SELECT $ENTRY_COLUMNS FROM searchable_entries e" +
                " WHERE e.id IN (${ids.joinToString(",") { "?" }})"
        ).use { st ->
            ids.forEachIndexed { i, id -> st.bindLong(i + 1, id) }
            buildMap { while (st.step()) st.readEntry().let { put(it.id, it) } }
        }
        return ids.mapNotNull(byId::get) // restore bm25 order
    }
}

private data class Rank(
    val caseMismatch: Int,
    val notCore: Int,
    val formType: Int,
    val length: Int,
    val notAnchor: Int,
    val id: Long,
) : Comparable<Rank> {
    override fun compareTo(other: Rank): Int = compareValuesBy(
        this, other,
        Rank::caseMismatch, Rank::notCore, Rank::formType,
        Rank::length, Rank::notAnchor, Rank::id,
    )
}

private val FORM_TYPE_ORDER = mapOf(
    "headword" to 0,
    "preterite" to 1, "participle" to 1, "plural" to 1, "genitive" to 1,
    "present_2sg" to 1, "present_3sg" to 1, "comparative" to 1, "superlative" to 1,
    "variant" to 2,
)

private fun SQLiteStatement.textOrNull(i: Int): String? = if (isNull(i)) null else getText(i)

private fun SQLiteStatement.readEntry(): Entry {
    val homonymIndex = getInt(3)
    val source = Source.of(getText(4))
    return Entry(
        id = getLong(0),
        key = StableKey(getText(1), homonymIndex, source),
        headword = GermanText(getText(1)),
        headwordNorm = getText(2),
        partOfSpeech = textOrNull(5),
        gender = textOrNull(6),
        isCoreVocab = getInt(7) != 0,
        isTrueHomonym = if (isNull(8)) null else getInt(8) != 0,
    )
}
