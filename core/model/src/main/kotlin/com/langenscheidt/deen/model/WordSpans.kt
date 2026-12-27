package com.langenscheidt.deen.model

/**
 * The tappable words of a German text, as index ranges into it. Rule 1.
 *
 * A word is a run of letters, optionally joined by single inner hyphens
 * (E-Mail) - the same characters normalizeHeadword() keeps. Slashes separate:
 * "gegen/in" is two words to a reader. Digits, bullets and punctuation are not
 * words, so they stay plain text.
 */
fun wordSpans(text: String): List<IntRange> = WORD.findAll(text).map { it.range }.toList()

private val WORD = Regex("[\\p{L}\\p{M}]+(?:-[\\p{L}\\p{M}]+)*")
