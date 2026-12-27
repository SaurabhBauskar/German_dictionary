package com.langenscheidt.deen

import androidx.room.Room
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Saved words must survive a new dictionary, in which every entry id is different. ADR-001. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RelinkBookmarksTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), UserDatabase::class.java).build()
    private val dao = db.dao()

    @After fun close() = db.close()

    private fun entry(id: Long, headword: String, homonymIndex: Int = 0) = Entry(
        id, StableKey(headword, homonymIndex, Source.PONS), GermanText(headword), headword.lowercase(), null, null, false, null,
    )

    private fun save(headword: String, homonymIndex: Int, id: Long) = runBlocking {
        dao.add(Bookmark(0, headword, homonymIndex, "pons", headword.lowercase(), id, createdAt = id))
    }

    /** The lookup itself is DictionaryDataSource.relink, which has its own tests. */
    private fun relinkTo(buildId: String, vararg found: Pair<String, Entry>): String? = runBlocking {
        relink(dao, buildId) { bookmarks -> bookmarks.associateWith { found.toMap()[it.headword] } }
    }

    private fun ids() = runBlocking { dao.allBookmarks().associate { it.headword to it.entryIdCache } }
    private fun notice() = runBlocking { dao.state(DbState.NOTICE).first() }

    @Test
    fun aNewBuildReplacesEveryIdAndReportsWhatMovedOrIsMissing() {
        relinkTo("old")
        save("Hand", 0, 1); save("Atlas", 3, 2); save("abonnjeren", 0, 3)

        // 3 is now a different word, which is why an old id must never survive.
        val log = relinkTo("new", "Hand" to entry(501, "Hand"), "Atlas" to entry(502, "Atlas", 1))

        assertEquals(mapOf("Hand" to 501L, "Atlas" to 502L, "abonnjeren" to null), ids())
        assertEquals("Dictionary updated: 2 of 3 saved words found again, 1 by spelling only, 1 missing.", log)
        assertEquals(log, notice())
        assertTrue(runBlocking { dao.isSaved(501).first() })
    }

    @Test
    fun aMissingWordIsFoundAgainWhenALaterBuildHasIt() {
        save("abonnjeren", 0, 3)
        relinkTo("without")
        assertNull(ids()["abonnjeren"])
        relinkTo("with", "abonnjeren" to entry(9, "abonnjeren"))
        assertEquals(9L, ids()["abonnjeren"])
    }

    @Test
    fun theSameBuildIsNotSearchedTwice() {
        relinkTo("same")
        save("Hand", 0, 1)
        assertNull(relinkTo("same"))
        assertEquals(1L, ids()["Hand"])
    }

    @Test
    fun nothingIsAnnouncedWhenEveryWordIsWhereItWas() {
        save("Hand", 0, 1)
        assertEquals("Dictionary updated: 1 of 1 saved words found again.", relinkTo("new", "Hand" to entry(501, "Hand")))
        assertNull(notice())
    }
}
