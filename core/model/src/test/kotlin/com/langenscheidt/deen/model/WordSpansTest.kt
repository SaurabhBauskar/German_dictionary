package com.langenscheidt.deen.model

import org.junit.Assert.assertEquals
import org.junit.Test

class WordSpansTest {
    private fun words(text: String) = wordSpans(text).map { text.substring(it) }

    @Test
    fun umlautsAndEszettStayInsideTheWord() =
        assertEquals(listOf("Füße", "über", "Öl"), words("Füße, über (Öl)."))

    @Test
    fun hyphensJoinButDoNotDangle() =
        assertEquals(listOf("E-Mail", "Gewürz", "und", "Heilpflanze"), words("E-Mail Gewürz- und Heilpflanze"))

    @Test
    fun slashesAndSymbolsSeparate() =
        assertEquals(listOf("gegen", "in", "etwas", "gehen"), words("►gegen/in etwas 13 →gehen"))

    @Test
    fun noWordsIsEmpty() = assertEquals(emptyList<String>(), words("13 ► …"))
}
