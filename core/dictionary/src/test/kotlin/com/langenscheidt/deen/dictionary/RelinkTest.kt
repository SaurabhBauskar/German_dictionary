package com.langenscheidt.deen.dictionary

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.langenscheidt.deen.model.Source.LANGENSCHEIDT
import com.langenscheidt.deen.model.Source.PONS
import com.langenscheidt.deen.model.StableKey
import com.langenscheidt.deen.model.normalizeHeadword
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Saved words across a dictionary rebuild. ADR-001. Needs no packaged
 * dictionary: only one real build exists at a time, so each test writes the
 * "rebuilt" one itself, from the real schema.sql.
 */
class RelinkTest {
    @get:Rule val folder = TemporaryFolder()

    private fun rebuilt(vararg keys: StableKey, suppressed: Set<StableKey> = emptySet()): DictionaryDataSource {
        val file = folder.newFile()
        val schema = File(System.getProperty("dictionary.schema")).readText()
            .lines().joinToString("\n") { it.substringBefore("--") }
        BundledSQLiteDriver().open(file.absolutePath).use { db ->
            schema.split(';').filter { it.isNotBlank() }.forEach(db::execSQL)
            db.prepare(
                "INSERT INTO entries (id, headword, headword_norm, homonym_index, source, is_suppressed)" +
                    " VALUES (?, ?, ?, ?, ?, ?)"
            ).use { st ->
                keys.forEachIndexed { i, key ->
                    st.reset()
                    st.bindLong(1, 5_000L + i) // never the id it was saved with
                    st.bindText(2, key.headword)
                    st.bindText(3, normalizeHeadword(key.headword))
                    st.bindLong(4, key.homonymIndex.toLong())
                    st.bindText(5, key.source.dbValue)
                    st.bindLong(6, if (key in suppressed) 1 else 0)
                    st.step()
                }
            }
        }
        return DictionaryDataSource.openReadOnly(file.absolutePath)
    }

    private fun DictionaryDataSource.relinked(key: StableKey) =
        use { it.relink(key, normalizeHeadword(key.headword))?.key }

    @Test
    fun theExactEntryWinsOverOthersWithTheSameSpelling() {
        // S, s. and S. all normalize to "s": the case that ruled out headword_norm as the key.
        val saved = StableKey("S.", 0, LANGENSCHEIDT)
        val others = arrayOf(StableKey("S", 0, LANGENSCHEIDT), StableKey("s.", 0, LANGENSCHEIDT))
        assertEquals(saved, rebuilt(*others, saved).relinked(saved))
    }

    @Test
    fun aRenumberedHomonymIsFoundInTheSameBook() {
        val saved = StableKey("Atlas", 3, PONS)
        val now = StableKey("Atlas", 1, PONS)
        assertEquals(now, rebuilt(StableKey("Atlas", 0, LANGENSCHEIDT), now).relinked(saved))
    }

    @Test
    fun aMovedNounDoesNotBecomeTheOtherWord() {
        val saved = StableKey("Ehe", 0, PONS)
        val noun = StableKey("Ehe", 0, LANGENSCHEIDT)
        assertEquals(noun, rebuilt(StableKey("ehe", 0, PONS), noun).relinked(saved))

        // The print changed too, so only its capital letter still tells them apart.
        val respelled = StableKey("Ehe;", 0, LANGENSCHEIDT)
        assertEquals(respelled, rebuilt(StableKey("ehe", 0, PONS), respelled).relinked(saved))
    }

    @Test
    fun aWordThatIsGoneOrHiddenIsReportedMissing() {
        val saved = StableKey("abonnjeren", 0, LANGENSCHEIDT)
        assertNull(rebuilt(StableKey("abonnieren", 0, LANGENSCHEIDT)).relinked(saved))
        assertNull(rebuilt(saved, suppressed = setOf(saved)).relinked(saved))
    }
}
