package com.langenscheidt.deen.dictionary

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.normalizeHeadword
import java.io.File
import java.security.MessageDigest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Runs against the PACKAGED dictionary (dist/dictionary.db) - the file that
 * actually ships - on the JVM. No device.
 *
 * Entry ids are never hard-coded here. ADR-001 exists because ids are rowids
 * and are reassigned on every rebuild; a test pinning one would break on the
 * next re-parse without anything actually being wrong.
 */
class DictionaryDataSourceTest {

    companion object {
        private lateinit var file: File
        private var source: DictionaryDataSource? = null

        @BeforeClass
        @JvmStatic
        fun open() {
            val path = System.getProperty("dictionary.packaged")
            assumeTrue("dictionary.packaged not set; skipping", path != null)
            file = File(path!!)
            assumeTrue("no packaged db at $path - run ./package_db.sh; skipping", file.exists())
            source = DictionaryDataSource.openReadOnly(file.absolutePath)
        }

        @AfterClass
        @JvmStatic
        fun close() {
            source?.close()
        }
    }

    private val ds get() = source!!

    /** Raw lookup, only for finding fixtures the data source deliberately hides. */
    private fun scalarLong(sql: String): Long =
        BundledSQLiteDriver().open(file.absolutePath, SQLITE_OPEN_READONLY).use { c ->
            c.prepare(sql).use { st -> st.step(); st.getLong(0) }
        }

    // -- Rule 2: resolve --------------------------------------------------

    private val golden = listOf(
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

    @Test
    fun everyGoldenFormResolvesWithItsHeadwordRankedFirst() {
        // Strictly stronger than validate_db.py, which checks membership. This
        // is the Phase 4 acceptance criterion: rank 1, not "somewhere in the list".
        for ((form, want) in golden) {
            val got = ds.resolve(form)
            assertTrue("'$form' resolved to nothing", got.isNotEmpty())
            assertEquals("'$form' rank 1; full list ${got.take(4).map { it.headword.raw }}", want, got.first().headwordNorm)
        }
    }

    @Test
    fun goldenFormsStillResolveAtTheStartOfASentence() {
        // "Ging er nach Hause?" - a capitalised verb must not rank the nouns
        // Weggehen and Vorgehen above gehen. That happened when case was
        // compared against the HEADWORD; it is compared against the stored form.
        for ((form, want) in golden) {
            val capitalised = form.replaceFirstChar { it.uppercaseChar() }
            val got = ds.resolve(capitalised)
            assertEquals("'$capitalised' rank 1", want, got.firstOrNull()?.headwordNorm)
        }
    }

    @Test
    fun crossReferenceStubsRankBelowTheVerbTheyPointAt() {
        // Langenscheidt has headword entries for irregular forms whose whole
        // content is "Praeteritum ... -> laufen". Ranking an exact headword
        // first - the rule the plan originally specified - lands the tap on
        // that stub. Core-vocabulary ranking handles it: the stubs are not
        // core vocabulary and the verbs they point at are. Still offered, just
        // not first.
        val lief = ds.resolve("lief").map { it.headword.raw }
        assertEquals("laufen", lief.first())
        assertTrue("the 'lief' stub should still be reachable", "lief" in lief)
        assertEquals("gut", ds.resolve("besser").first().headwordNorm)
    }

    @Test
    fun participialAdjectivesKeepTheirOwnMeaning() {
        // Guards against re-adding the "demote no-POS headword matches" rule,
        // which was built and removed: across the dictionary it improved 96
        // lookups and broke 326. These were among the broken ones. Each is a
        // real word with a meaning distinct from the verb it derives from.
        assertEquals("angebracht", ds.resolve("angebracht").first().headwordNorm) // appropriate, not "attach"
        assertEquals("abgesehen", ds.resolve("abgesehen").first().headwordNorm)   // "apart from"
        assertEquals("acht", ds.resolve("acht").first().headwordNorm)             // eight
    }

    @Test
    fun capitalisationPicksTheNounOrTheOtherWord() {
        // German capitalises nouns, and normalization lowercases - so the case
        // of the tapped token is evidence that would otherwise be thrown away.
        assertEquals("Ehe", ds.resolve("Ehe").first().headword.raw)
        assertEquals("ehe", ds.resolve("ehe").first().headword.raw)
        assertEquals("Laden", ds.resolve("Laden").first().headword.raw)
        assertEquals("laden", ds.resolve("laden").first().headword.raw)
    }

    @Test
    fun resolveReturnsEveryCandidateNotOnlyTheBest() {
        // The return type is a list on purpose: the UI shows a disambiguation
        // sheet rather than guessing. 'ging' is the worst case in the data.
        val ging = ds.resolve("ging")
        assertTrue("expected the full 82-way set for 'ging', got ${ging.size}", ging.size >= 80)
        assertEquals("no entry may appear twice", ging.size, ging.map { it.id }.toSet().size)
    }

    @Test
    fun aTokenReachingOnlySuppressedEntriesResolvesToNothing() {
        // 'abhaengen1vERB' is a form whose only targets are malformed
        // headwords. resolvable_forms (ADR-003) must keep the tap off them.
        assertEquals(emptyList<Any>(), ds.resolve("abhängen1vERB"))
    }

    @Test
    fun unknownAndEmptyTokensResolveToNothing() {
        assertEquals(emptyList<Any>(), ds.resolve("xqzzyqx"))
        assertEquals(emptyList<Any>(), ds.resolve(""))
        assertEquals(emptyList<Any>(), ds.resolve("..."))
    }

    // -- entries and senses ------------------------------------------------

    @Test
    fun entryByIdReturnsTheEntryAndHidesSuppressedOnes() {
        val haus = ds.resolve("Haus").first()
        val again = ds.entry(haus.id)
        assertEquals(haus, again)
        assertEquals(Source.LANGENSCHEIDT, haus.key.source)

        val suppressedId = scalarLong("SELECT id FROM entries WHERE is_suppressed = 1 LIMIT 1")
        assertNull("a suppressed entry must not be loadable", ds.entry(suppressedId))
    }

    @Test
    fun sensesExcludeGrammarHeadersAndPutLangenscheidtFirst() {
        // 'da' carries both sources and two PONS grammar-header senses.
        val da = ds.resolve("da").first { it.key.source == Source.LANGENSCHEIDT }
        val senses = ds.senses(da.id)

        val visible = scalarLong(
            "SELECT COUNT(*) FROM display_senses WHERE entry_id = ${da.id}"
        )
        assertEquals("label senses must be filtered out", visible, senses.size.toLong())

        // Decision 1: both sources render, Langenscheidt's block first, and
        // PONS numbering restarts within its own block.
        val firstPons = senses.indexOfFirst { it.source == Source.PONS }
        assertTrue("expected PONS senses for 'da'", firstPons > 0)
        assertTrue(
            "every Langenscheidt sense must precede every PONS sense",
            senses.take(firstPons).all { it.source == Source.LANGENSCHEIDT } &&
                senses.drop(firstPons).all { it.source == Source.PONS },
        )
    }

    // -- search ------------------------------------------------------------

    @Test
    fun searchPutsTheExactHeadwordFirstEvenForAPrefixQuery() {
        // The reason search has a headword lane at all. Under the PREFIX query
        // that search-as-you-type sends ("haus"*), bm25 does not put Haus in
        // its top 6, and not Tisch for "tisch"* either - Decision 4's weights
        // only hold for exact-term queries.
        for (q in listOf("haus", "Haus", "tisch", "laufen")) {
            val first = ds.search(q, limit = 20).first()
            assertEquals("search('$q') first group", normalizeHeadword(q), first.headwordNorm)
        }
    }

    @Test
    fun searchGroupsDuplicateSpellingsIntoOneRow() {
        // Decision 3. Atlas is one Langenscheidt entry plus five genuine PONS
        // homonyms: one search row, six meanings, Langenscheidt first.
        val groups = ds.search("Atlas", limit = 20)
        val atlas = groups.first()
        assertEquals("atlas", atlas.headwordNorm)
        assertEquals(6, atlas.entries.size)
        assertEquals(Source.LANGENSCHEIDT, atlas.entries.first().key.source)
        assertEquals("each spelling appears once", groups.size, groups.map { it.headwordNorm }.toSet().size)
    }

    @Test
    fun searchFindsWordsThatOnlyAppearInDefinitions() {
        // No headword starts with "gedaechtnisses"; only the FTS lane can find
        // it, through the definition of Amnesie.
        val hits = ds.search("Gedächtnisses", limit = 20).map { it.headwordNorm }
        assertTrue("expected Amnesie via its definition, got $hits", "amnesie" in hits)
    }

    @Test
    fun searchRespectsTheLimitAndNeverReturnsSuppressedEntries() {
        val groups = ds.search("a", limit = 15)
        assertTrue(groups.size <= 15)
        val ids = groups.flatMap { g -> g.entries.map { it.id } }
        assertTrue(ids.all { ds.entry(it) != null })
    }

    @Test
    fun searchTreatsFtsSyntaxAsPlainText() {
        // User input reaches an FTS5 MATCH. Quotes, operators and stray
        // punctuation must not throw or change the query's meaning.
        for (q in listOf("\"", "haus\"", "haus*", "NOT haus", "haus OR -", "(", ")", "^", ":", "''", "   ")) {
            ds.search(q, limit = 5) // must not throw
        }
        assertEquals(emptyList<Any>(), ds.search("", limit = 5))
        assertEquals("haus", ds.search("haus*", limit = 5).first().headwordNorm)
    }

    // -- Decision 2 --------------------------------------------------------

    @Test
    fun usingTheDataSourceNeverModifiesTheFile() {
        // Decision 2: "never written at runtime". Room failed exactly this.
        // The connection is opened SQLITE_OPEN_READONLY; this checks the
        // outcome rather than trusting the flag.
        fun digest() = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
        val before = digest()
        DictionaryDataSource.openReadOnly(file.absolutePath).use { d ->
            d.resolve("ging"); d.search("haus", 20); d.senses(d.resolve("Haus").first().id)
        }
        assertEquals("the dictionary file changed", before, digest())
    }

    // -- the first working lookup -----------------------------------------

    @Test
    fun typingAnInflectedFormFindsItsHeadword() {
        for ((form, headword) in golden) {
            val top = ds.search(form, 20).take(4).map { it.headwordNorm }
            assertTrue("$form -> $headword missing from $top", normalizeHeadword(headword) in top)
        }
    }

    @Test
    fun entryByStableKeyRoundTrips() {
        val entry = ds.resolve("laufen").first()
        assertEquals(entry, ds.entry(entry.key))
        assertNull(ds.entry(entry.key.copy(homonymIndex = 999)))
    }

    @Test
    fun grammarGivesAWordsOwnForms() {
        val laufen = ds.grammar(ds.resolve("laufen").first()).forms
        assertTrue("$laufen", "lief" in laufen["preterite"].orEmpty() && "gelaufen" in laufen["participle"].orEmpty())
        // The conjunction carries the noun's genitive in the data. It must not be shown.
        val ehe = ds.resolve("ehe").first { it.headword.raw == "ehe" }
        assertNull(ds.grammar(ehe).forms["genitive"])
    }

    @Test
    fun infoMatchesThePackagedFile() {
        val info = ds.info()
        assertTrue(info.hasFts5)
        assertEquals(scalarLong("SELECT COUNT(*) FROM entries"), info.totalEntries)
        assertEquals(scalarLong("SELECT COUNT(*) FROM searchable_entries"), info.searchableEntries)
    }

    // -- saved words across a rebuild, ADR-001 -----------------------------

    /** A rebuild reassigns every id. What the user saved must still open the same entry. */
    @Test
    fun savedKeysSurviveARebuildThatChangesEveryId() {
        val saved = listOf("laufen", "Ehe", "ehe", "Bank", "Atlas").flatMap { ds.entriesSpelled(normalizeHeadword(it)) }
        assertTrue(saved.size > 10)
        val rebuilt = File.createTempFile("rebuilt", ".db")
        try {
            file.copyTo(rebuilt, overwrite = true)
            BundledSQLiteDriver().open(rebuilt.absolutePath).use { c ->
                // Ids only: senses and forms are not followed, and not needed here.
                c.prepare("UPDATE entries SET id = id + 1000000").use { it.step() }
                // One saved meaning is renumbered, as re-parsing a homonym can do.
                c.prepare("UPDATE entries SET homonym_index = 9 WHERE headword = 'Bank' AND homonym_index = 2 AND source = 'langenscheidt'").use { it.step() }
            }
            DictionaryDataSource.openReadOnly(rebuilt.absolutePath).use { new ->
                val (found, lost) = saved.partition { new.entry(it.key) != null }
                for (old in found) {
                    val now = new.entry(old.key)!!
                    assertEquals(old.copy(id = old.id + 1_000_000), now)
                    assertNull("the old id must not lead anywhere", new.entry(old.id))
                }
                assertEquals(listOf("Bank" to 2), lost.map { it.key.headword to it.key.homonymIndex })
                val candidates = new.entriesSpelled(lost.single().headwordNorm)
                assertTrue(candidates.any { it.id == lost.single().id + 1_000_000 })
            }
        } finally {
            rebuilt.delete()
        }
    }

    @Test
    fun entriesSpelledHidesSuppressedEntriesAndUnknownWords() {
        assertEquals(emptyList<Any>(), ds.entriesSpelled("gibtsnicht"))
        assertTrue(ds.entriesSpelled("ehe").map { it.key.headword }.containsAll(listOf("ehe", "Ehe")))
        assertEquals(6, ds.entriesSpelled("atlas").size)
    }

    // -- idioms, phrases, synonyms ----------------------------------------

    private fun extrasOf(word: String) = ds.extras(ds.resolve(word).first().id)

    @Test
    fun extrasHoldEachKindSeparately() {
        val laufen = extrasOf("laufen")
        val idiom = laufen.idioms.single { it.text.raw == "etwas ist gelaufen" }
        assertEquals("etwas ist vorbei, abgeschlossen, nicht mehr zu ändern", idiom.meaning?.raw)
        assertTrue(laufen.patterns.any { it.text.raw == "jmdm. läuft die Nase" })
        assertTrue(laufen.collocations.flatMap { it.phrases }.any { it.raw == "der Motor läuft ruhig, rauh, laut, nicht einwandfrei, nicht sauber (ugs.), auf vollen Touren, mit halber Kraft" })

        assertTrue("fast" in extrasOf("bald").synonyms.map { it.raw })
        assertEquals(listOf("Einzelhandel"), extrasOf("Großhandel").antonyms.map { it.raw })
        // Stored as "nahe1" and "nahe2".
        assertEquals(1, extrasOf("fern").antonyms.count { it.raw.startsWith("nahe") })
    }

    /** The parser used to file the last phrase of each meaning under the NEXT one. */
    @Test
    fun phrasesAreGroupedUnderTheMeaningTheyIllustrate() {
        val groups = extrasOf("laufen").collocations
        fun meaningOf(phrase: String) = groups.single { g -> g.phrases.any { it.raw.endsWith(phrase) } }.meaning?.raw
        assertEquals("etwas bewegt sich", meaningOf("ein Schauder lief ihm über die Haut"))
        assertEquals("etwas wird gespielt, gezeigt, vorgeführt", meaningOf("der Film läuft in allen Kinos, seit Freitag, schon in der dritten Woche"))
        assertEquals("one group per meaning", groups.size, groups.map { it.meaning }.distinct().size)

        // "21 Minuten" (of arc) has no printed definition, so it must not follow another group's heading.
        val minute = extrasOf("Minute").collocations
        assertEquals(null, minute.first().meaning)
        assertEquals("Zeitraum von 60 Sekunden", minute[1].meaning?.raw)
        assertTrue(minute.drop(1).none { it.meaning == null })
    }

    /** The screen's section headings name the book, which is only honest while this holds. */
    @Test
    fun everyKindOfExtraComesFromTheBookItsHeadingNames() {
        assertEquals(0, scalarLong("SELECT COUNT(*) FROM phrases WHERE source <> CASE phrase_type WHEN 'valency' THEN 'pons' ELSE 'duden' END"))
        assertEquals(0, scalarLong("SELECT COUNT(*) FROM phrases WHERE phrase_type NOT IN ('idiom', 'collocation', 'valency')"))
        assertEquals(0, scalarLong("SELECT COUNT(*) FROM relations WHERE source <> 'pons' OR relation_type NOT IN ('synonym', 'antonym')"))
    }

    @Test
    fun anEntryWithoutExtrasIsEmpty() = assertTrue(ds.extras(-1).isEmpty)
}
