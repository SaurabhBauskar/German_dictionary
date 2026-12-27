package com.langenscheidt.deen

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.LinkAnnotation
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.wordSpans
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The first working lookup, end to end, through the real app and the real dictionary. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class LookupTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val store get() = (compose.activity.application as DictionaryApplication).dictionary

    private fun search(text: String) {
        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 60_000)
        compose.onNode(hasSetTextAction()).performTextInput(text)
    }

    /** A result row, not the search field, which may hold the same text. */
    private fun clickRow(headword: String) =
        compose.onAllNodes(hasText(headword) and hasClickAction() and !hasSetTextAction()).onFirst().performClick()

    private fun waitFor(text: String) =
        compose.waitUntilAtLeastOneExists(hasText(text, substring = true), 10_000)

    @Test
    fun typingLiefOpensLaufenAndBackReturnsToTheSearch() {
        search("lief")
        waitFor("schnell fortbewegen")
        clickRow("laufen")
        waitFor("Laufschuh")
        pressBack()
        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 10_000)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsDisplayed().assertTextContains("lief")
    }

    @Test
    fun aSpellingWithSeveralMeaningsExpands() {
        search("Atlas")
        waitFor("6 entries")
        compose.onNodeWithText("6 entries").performClick()
        waitFor("PONS")
    }

    @Test
    fun nonsenseSaysNothingFound() {
        search("qqxyzz")
        waitFor("Nothing found")
    }

    /** Rule 1, over real definitions rather than invented ones. */
    @Test
    fun everyWordOfARealEntryIsTappable() = runBlocking {
        val senses = store.query { ds -> ds.senses(ds.resolve("laufen").first().id) }
        assertTrue(senses.size > 10)
        for (text in senses.flatMap { listOfNotNull(it.definition, it.examples) }) {
            val links = tappableWords(text) {}.getLinkAnnotations(0, text.raw.length)
            assertTrue(links.all { it.item is LinkAnnotation.Clickable })
            assertEquals(wordSpans(text.raw), links.map { it.start until it.end })
        }
    }

    @Test
    fun idiomsPhrasesAndSynonymsAreShown() {
        search("bald")
        clickRowWhenReady("bald")
        waitFor("Synonyms")
        pressBack()

        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 10_000)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextReplacement("laufen")
        waitFor("schnell fortbewegen")
        clickRow("laufen")
        waitFor("Laufschuh")
        for (text in listOf("Idioms · Duden", "etwas ist vorbei, abgeschlossen, nicht mehr zu ändern", "Sentence patterns · PONS", "Show all 18")) {
            scrollTo(text)
        }
        // Past the first five, so it is only reachable by expanding the section.
        compose.onNodeWithText("Show all 18").performClick()
        scrollTo("etwas läuft wie geschmiert")
        scrollTo("Phrases · Duden")
        // The first meaning is a heading; a later one appears once the section is expanded.
        scrollTo("sich schnell auf den Beinen fortbewegen, rennen")
        val total = "Show all 86"
        scrollTo(total)
        compose.onNodeWithText(total).performClick()
        scrollTo("etwas wird gespielt, gezeigt, vorgeführt")
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    private fun clickRowWhenReady(headword: String) {
        compose.waitUntilAtLeastOneExists(hasText(headword) and hasClickAction() and !hasSetTextAction(), 10_000)
        clickRow(headword)
    }

    @Test
    fun aSavedWordIsListedOpensAndCanBeRemoved() {
        search("laufen")
        waitFor("schnell fortbewegen")
        clickRow("laufen")
        compose.waitUntilAtLeastOneExists(hasText("Save"), 10_000)
        compose.onNodeWithText("Save").performClick()
        waitFor("Remove from saved")
        pressBack()

        compose.waitUntilAtLeastOneExists(hasText("Saved"), 10_000)
        compose.onNodeWithText("Saved").performClick()
        waitFor("Saved words")
        clickRowWhenReady("laufen")
        waitFor("Remove from saved")
        compose.onNodeWithText("Remove from saved").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Save"), 10_000)
        pressBack()
        waitFor("Nothing saved yet")
    }

    /** The stable key travels through the navigation route, where a bare '/' would split it. */
    @Test
    fun aHeadwordContainingASlashOpens() {
        search("Astrologied/e")
        compose.waitUntilAtLeastOneExists(hasText("Astrologied/e;"), 10_000)
        compose.onNodeWithText("Astrologied/e;").performClick()
        waitFor("Back")
        waitFor("Astrologied/e;")
        compose.onNodeWithText("This entry is not in the installed dictionary.").assertDoesNotExist()
    }

    /** Rules 2 and 3: tap from word to word, survive recreation, then unwind every step. */
    @Test
    fun tappedWordsStackUpAndUnwind() {
        search("laufen")
        waitFor("schnell fortbewegen")
        clickRow("laufen")
        val trail = mutableListOf(runBlocking { store.query { it.resolve("laufen").first() } })
        repeat(DEPTH) { step ->
            waitForEntry(trail.last())
            val (word, candidates) = nextTap(trail)
            compose.onNodeWithText(firstSense(trail.last())).performFirstLinkClick { link ->
                firstSense(trail.last()).substring(link.start, link.end) == word
            }
            if (candidates.size > 1) {
                val row = hasClickAction() and hasText(candidates.first().headword.raw) and
                    hasText(grammarLine(candidates.first()))
                compose.waitUntilAtLeastOneExists(row, 10_000)
                compose.onAllNodes(row).onFirst().performClick()
            }
            trail += candidates.first()
            if (step == DEPTH / 2) {
                waitForEntry(trail.last())
                compose.activityRule.scenario.recreate()
            }
        }
        for (entry in trail.reversed()) {
            waitForEntry(entry)
            pressBack()
        }
        compose.waitUntilAtLeastOneExists(hasSetTextAction(), 10_000)
    }

    private fun firstSense(entry: Entry): String = runBlocking {
        store.query { ds -> ds.senses(entry.id).first().let { "${it.number}. ${it.definition.raw}" } }
    }

    private fun waitForEntry(entry: Entry) =
        compose.waitUntilAtLeastOneExists(hasText(firstSense(entry)) and !hasClickAction(), 10_000)

    /** The first word of the open entry that leads somewhere new with a definition to go on from. */
    private fun nextTap(trail: List<Entry>): Pair<String, List<Entry>> {
        val text = firstSense(trail.last())
        return runBlocking {
            store.query { ds ->
                wordSpans(text).map { text.substring(it) }.map { it to ds.resolve(it) }.first { (_, found) ->
                    found.isNotEmpty() && found.first() !in trail &&
                        ds.senses(found.first().id).firstOrNull()?.let { wordSpans(it.definition.raw).size > 3 } == true
                }
            }
        }
    }

    private companion object {
        const val DEPTH = 12
    }
}
