package com.langenscheidt.deen.model

import java.text.Normalizer

/**
 * Kotlin port of `normalize.py` / `normalize_headword()`.
 *
 * THIS IS A PORT, NOT AN IMPLEMENTATION. The Python version is the source of
 * truth: all three parsers import it, so `entries.headword_norm` and
 * `word_forms.form_norm` in the shipped database were produced by it. If this
 * function and that one ever disagree, every lookup against the database
 * silently starts missing -- the failure mode is a search that returns nothing
 * for a word that is plainly there.
 *
 * That is why the real test is not the eight hand-written cases from the
 * Python file's __main__ block. It is `NormalizeParityTest`, which replays
 * every headword and form out of dictionary.db and asserts this function
 * reproduces the stored value byte for byte.
 *
 * Contract, copied from the Python docstring:
 *   - lowercase (Unicode-aware)
 *   - remove syllabification separators: spaces, middle dots, soft hyphens,
 *     interpuncts, bullets, asterisks, zero-width spaces
 *   - strip the frequency star and other decoration
 *   - strip homonym superscripts
 *   - KEEP umlauts and sharp s exactly as they are (no transliteration)
 */

/**
 * Characters that are pure typography inside a headword and carry no meaning.
 *
 * Written as a codepoint table rather than as character literals, for two
 * reasons. First, these values were read straight out of
 * normalize.py._STRIP_CHARS, and several are visually indistinguishable from
 * one another -- U+2010 hyphen against U+2011 non-breaking hyphen, U+2019
 * against U+0027 apostrophe -- so transcribing glyphs by eye is how a subtle
 * mismatch gets in. Second, Kotlin resolves backslash-u escapes during
 * lexing, even inside comments, so writing them in escape form is its own
 * hazard: the escape for a line feed terminates the line it appears on.
 *
 * Integers avoid both problems. The last row is normalize.py._SUPERSCRIPTS,
 * the homonym markers.
 */
private val STRIP_CHARS: Set<Char> = intArrayOf(
    0x0020, 0x0009, 0x000A, 0x000D, // space, tab, line feed, carriage return
    0x00AD,                         // soft hyphen
    0x00B7,                         // middle dot
    0x2010, 0x2011,                 // hyphen, non-breaking hyphen
    0x2022, 0x2027, 0x2219, 0x22C5, // bullet, hyphenation point, dot operators
    0x200B, 0x200C, 0x200D, 0xFEFF, // zero-width
    0x02C8, 0x02CC,                 // stress marks
    0x002A,                         // asterisk
    0x2605, 0x2606,                 // filled and open star frequency markers
    0x25A0, 0x25A1, 0x25AA, 0x25AB, // square leftovers
    0x00B4, 0x2019, 0x0027, 0x0060, // stray apostrophes and accents
    0x002E,                         // full stop
    0x2013, 0x2014,                 // en dash, em dash
    0x00B9, 0x00B2, 0x00B3,                                 // superscript 1 2 3
    0x2070, 0x2074, 0x2075, 0x2076, 0x2077, 0x2078, 0x2079, // superscript 0 4-9
).map { it.toChar() }.toSet()

/**
 * The Python source is `[^\w\-/...]` under re.UNICODE.
 *
 * Spelled out as explicit Unicode classes rather than reusing \w, because
 * Java's \w is ASCII-only by default. A literal translation would have deleted
 * every umlaut in the dictionary -- the exact opposite of the contract, and a
 * silent one. \p{L}\p{N}_ is what Python's Unicode \w matches; umlauts are
 * already letters, so the Python pattern's explicit mention of them is
 * redundant there and here.
 */
private val DISALLOWED = Regex("[^\\p{L}\\p{N}_/-]")

private val HYPHEN_RUN = Regex("-{2,}")

/**
 * Normalize a headword or an inflected form into a lookup key.
 * Umlauts and sharp s are preserved. Must agree with `normalize_headword()`.
 */
fun normalizeHeadword(text: String?): String {
    if (text.isNullOrEmpty()) return ""

    // Compose decomposed umlauts, so a base letter plus a combining diaeresis
    // and the single precomposed character agree. Must come first: a combining
    // mark is not a letter, so DISALLOWED would otherwise delete it and
    // quietly change the word.
    var s = Normalizer.normalize(text, Normalizer.Form.NFC)

    s = buildString(s.length) { for (c in s) if (c !in STRIP_CHARS) append(c) }

    // Root locale, matching Python's locale-independent str.lower().
    s = s.lowercase()

    s = DISALLOWED.replace(s, "")
    s = HYPHEN_RUN.replace(s, "-")
    return s.trim()
}
