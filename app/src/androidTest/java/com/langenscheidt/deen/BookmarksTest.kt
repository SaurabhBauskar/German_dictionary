package com.langenscheidt.deen

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import dagger.hilt.EntryPoints
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Saving words, through the real app and the debug app's real userdata.db, which this empties. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class BookmarksTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as DictionaryApplication
    private val dao get() = EntryPoints.get(app, UserDataEntryPoint::class.java).bookmarks()

    private fun saved() = runBlocking { dao.all().first() }

    @Before
    @After
    fun empty() = runBlocking { saved().forEach { dao.delete(it) } }

    private fun waitFor(text: String) = compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)

    private fun tap(text: String) {
        waitFor(text)
        compose.onNodeWithText(text).performClick()
    }

    private fun openLaufen() {
        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 60_000)
        compose.onNode(hasSetTextAction()).performTextInput("laufen")
        waitFor("schnell fortbewegen")
        compose.onAllNodes(hasText("laufen") and hasClickAction() and !hasSetTextAction()).onFirst().performClick()
    }

    @Test
    fun aSavedWordIsListedOpensAndCanBeRemovedAndRestored() {
        openLaufen()
        tap("☆ Save")
        waitFor("★ Saved")
        compose.activityRule.scenario.recreate()
        waitFor("★ Saved")
        pressBack()

        tap("Bookmarks")
        waitFor("schnell fortbewegen")
        tap("laufen")
        waitFor("★ Saved")
        pressBack()

        tap("Remove")
        waitFor("No bookmarks yet")
        tap("Undo")
        waitFor("schnell fortbewegen")
        assertEquals(listOf("laufen"), saved().map { it.headword })
    }

    @Test
    fun savingAgainKeepsOneBookmarkAndTappingSavedRemovesIt() {
        openLaufen()
        tap("☆ Save")
        waitFor("★ Saved")
        val first = saved().single()
        runBlocking { dao.add(first.copy(id = 0, createdAt = first.createdAt + 1)) }
        assertEquals(listOf(first), saved())
        tap("★ Saved")
        waitFor("☆ Save")
        assertEquals(emptyList<Bookmark>(), saved())
    }

    /** ADR-001: a reference an update broke is shown, never silently dropped. */
    @Test
    fun wordsADictionaryUpdateChangedAreListedAndCanBeRelinked() {
        fun bookmark(headword: String, norm: String, homonym: Int, at: Long) =
            Bookmark(headword = headword, homonymIndex = homonym, source = "langenscheidt", headwordNorm = norm, createdAt = at)
        runBlocking {
            dao.add(bookmark("laufen", "laufen", 7, at = 100))
            dao.add(bookmark("Gibtsnicht", "gibtsnicht", 0, at = 200))
            dao.add(bookmark("Ehe", "ehe", 0, at = 300))
        }
        // The search screen says so by itself, and its notice leads to the list.
        tap("The dictionary was updated. 2 of 3 saved words need your attention. Tap to see them.")
        waitFor("“Gibtsnicht” is no longer in the dictionary")

        tap("laufen")
        waitFor("1 of 3 saved words")
        val relinked = saved().single { it.headword == "laufen" }
        assertEquals(0, relinked.homonymIndex)
        assertEquals("the date is kept", 100, relinked.createdAt)

        tap("Remove “Gibtsnicht”")
        compose.waitUntilDoesNotExist(hasText("need your attention", substring = true), 10_000)
        assertEquals(setOf("laufen", "Ehe"), saved().map { it.headword }.toSet())

        pressBack()
        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 10_000)
        compose.waitUntilDoesNotExist(hasText("need your attention", substring = true), 10_000)
    }

    /** Android's own driver would delete the file here and carry on with an empty one. */
    @Test
    fun aDamagedFileIsKeptAndEveryFailureIsReported() {
        val file = app.getDatabasePath("damaged-test.db")
        val damaged = ByteArray(4096) { 'x'.code.toByte() }
        file.writeBytes(damaged)
        val db = openUserDatabase(app, file.name)
        try {
            runBlocking {
                assertTrue(runCatching { db.bookmarks().all().first() }.isFailure)
                val bookmark = Bookmark(
                    headword = "laufen", homonymIndex = 0, source = "langenscheidt", headwordNorm = "laufen", createdAt = 1,
                )
                assertNotNull(app.diagnostics.savingUserData { db.bookmarks().add(bookmark) })
            }
            assertArrayEquals(damaged, file.readBytes())
        } finally {
            db.close()
            app.deleteDatabase(file.name)
        }
    }
}
