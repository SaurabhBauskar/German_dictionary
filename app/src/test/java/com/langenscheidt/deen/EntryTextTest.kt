package com.langenscheidt.deen

import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.EntryGrammar
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.Phrase
import com.langenscheidt.deen.model.PhraseGroup
import com.langenscheidt.deen.model.Sense
import com.langenscheidt.deen.model.Source
import com.langenscheidt.deen.model.StableKey
import org.junit.Assert.assertEquals
import org.junit.Test

/** How the parts of an entry run together. The texts are invented. */
class EntryTextTest {
    private fun sense(definition: String, examples: String? = null, label: String? = null) =
        Sense(1, GermanText(definition), examples?.let(::GermanText), label, Source.LANGENSCHEIDT)

    private fun EntryLine.parts() = roles.map { (range, role) -> role to text.substring(range) }

    @Test
    fun examplesFollowTheirDefinition() {
        val line = senseLine(sense("ein Testwort:", "Das ist eins. | Das auch", "gesprochen"))
        assertEquals("1. gesprochen; ein Testwort: Das ist eins.; Das auch", line.text)
        assertEquals(
            listOf(Role.Number to "1.", Role.Label to "gesprochen", Role.Example to "Das ist eins.", Role.Example to "Das auch"),
            line.parts(),
        )
    }

    @Test
    fun aDefinitionAloneIsUntouched() {
        assertEquals("1. etwas tun; es lassen", senseLine(sense("etwas tun; es lassen")).text)
    }

    @Test
    fun compoundsGetTheirOwnLine() {
        val line = senseLine(sense("ein Test ▸ Testfall, Testlauf", "Der Test läuft ▸ Testende"))
        assertEquals("1. ein Test: Der Test läuft\n▸ Testfall, Testlauf, Testende", line.text)
        assertEquals("Testfall, Testlauf, Testende", line.parts().last().second)
    }

    @Test
    fun proseAfterACompoundMarkStaysWhereItIs() {
        val text = "ein Test ▸ Testfall ist ein Beispiel"
        assertEquals("1. $text", senseLine(sense(text)).text)
    }

    @Test
    fun phrases() {
        assertEquals("auf Probe um zu testen", phraseLine(Phrase(GermanText("auf Probe"), GermanText("um zu testen"))).text)
        val phrases = listOf(GermanText("erstens"), GermanText("zweitens"))
        assertEquals("Reihenfolge: erstens; zweitens", phraseGroupLine(PhraseGroup(GermanText("Reihenfolge"), phrases)).text)
        assertEquals("erstens; zweitens", phraseGroupLine(PhraseGroup(null, phrases)).text)
    }

    @Test
    fun theHeaderShowsArticleOrWordClassAndTheForms() {
        fun entry(pos: String?, gender: String?) =
            Entry(1, StableKey("x", 0, Source.PONS), GermanText("x"), "x", pos, gender, false, null)
        val noun = EntryGrammar(null, mapOf("plural" to listOf("Häuser"), "genitive" to listOf("Hauses")))
        val verb = EntryGrammar(null, mapOf("preterite" to listOf("lief"), "participle" to listOf("gelaufen")))
        assertEquals("das; Genitiv Hauses, Plural Häuser", headerLine(entry("substantiv", "neutrum"), noun))
        assertEquals("Verb; lief, gelaufen", headerLine(entry("verb", null), verb))
        assertEquals("", headerLine(entry(null, null), EntryGrammar(null, emptyMap())))
    }
}
