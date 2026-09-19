package com.langenscheidt.deen.model

import java.io.File
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Does the Kotlin port agree with the Python original?
 *
 * The eight literal cases below are the ones in normalize.py's __main__ block.
 * They are cheap and they document intent, but they are NOT the real test --
 * eight strings would not catch, say, Java's \w being ASCII-only, which would
 * silently delete every umlaut in the dictionary.
 *
 * The real test is [kotlinPortReproducesEveryStoredKey], which replays every
 * headword and every inflected form in dictionary.db. Those stored values were
 * produced by the Python function, so the database itself is the fixture: a
 * quarter of a million real cases, including the OCR wreckage that no
 * hand-written test would think to invent.
 */
class NormalizeParityTest {

    @Test
    fun matchesThePythonFilesOwnExamples() {
        val cases = listOf(
            "aa len" to "aalen",
            "ab ar tig" to "abartig",
            "ab·bren·nen" to "abbrennen",
            "ab*bekommen" to "abbekommen",
            "★ Be schäf ti gung" to "beschäftigung",
            "Straße" to "straße",
            "Häuser" to "häuser",
            "be schei den¹" to "bescheiden",
        )
        for ((input, want) in cases) {
            assertEquals("normalizeHeadword(${quote(input)})", want, normalizeHeadword(input))
        }
    }

    @Test
    fun emptyAndNullAreEmpty() {
        assertEquals("", normalizeHeadword(null))
        assertEquals("", normalizeHeadword(""))
    }

    @Test
    fun umlautsSurviveAndAreNotTransliterated() {
        // Guards the single most likely porting mistake: Java's \w is
        // ASCII-only, so a literal translation of the Python regex deletes
        // every umlaut and turns "häuser" into "huser".
        assertEquals("häuser", normalizeHeadword("Häuser"))
        assertEquals("öl", normalizeHeadword("Öl"))
        assertEquals("über", normalizeHeadword("Über"))
        assertEquals("straße", normalizeHeadword("Straße"))
    }

    @Test
    fun decomposedUmlautEqualsPrecomposed() {
        // NFC must run before the disallowed-character filter, or the
        // combining diaeresis (not a letter) gets deleted and the word changes.
        val precomposed = "Häuser"
        val decomposed = "Häuser"
        assertEquals(normalizeHeadword(precomposed), normalizeHeadword(decomposed))
        assertEquals("häuser", normalizeHeadword(decomposed))
    }

    @Test
    fun hyphenAndSlashAreKept() {
        // normalize.py._ALLOWED_EXTRA = "-/". Affix entries ("-fähig") and
        // slashed lemmas depend on this.
        assertEquals("-fähig", normalizeHeadword("-fähig"))
        assertEquals("ab-", normalizeHeadword("ab-"))
        assertEquals("a/b", normalizeHeadword("a/b"))
        assertEquals("a-b", normalizeHeadword("a--b"))
    }

    /**
     * The one that matters. Every stored key in the shipped database was
     * written by normalize_headword(); this asserts the Kotlin port reproduces
     * all of them exactly.
     */
    @Test
    fun kotlinPortReproducesEveryStoredKey() {
        val db = dictionaryDb() ?: return

        DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { conn ->
            var checked = 0
            val mismatches = mutableListOf<String>()

            for ((table, textCol, keyCol) in listOf(
                Triple("entries", "headword", "headword_norm"),
                Triple("word_forms", "form", "form_norm"),
            )) {
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT $textCol, $keyCol FROM $table").use { rs ->
                        while (rs.next()) {
                            val source = rs.getString(1)
                            val stored = rs.getString(2)
                            val got = normalizeHeadword(source)
                            checked++
                            if (got != stored) {
                                if (mismatches.size < 10) {
                                    mismatches += "$table: ${quote(source)} -> " +
                                        "kotlin=${quote(got)} python=${quote(stored)}"
                                }
                            }
                        }
                    }
                }
            }

            assertTrue(
                "expected to check the whole dictionary, only saw $checked rows",
                checked > 200_000,
            )
            assertTrue(
                "Kotlin port disagrees with normalize.py on ${mismatches.size}+ of " +
                    "$checked rows. Every disagreement is a lookup that will " +
                    "silently miss on device:\n  " + mismatches.joinToString("\n  "),
                mismatches.isEmpty(),
            )
            println("normalize parity: $checked stored keys reproduced exactly")
        }
    }
}

/**
 * Locates the real dictionary.db, or skips the test.
 *
 * Skipping rather than failing is deliberate: the database is 67 MiB, is
 * gitignored, and is regenerated by a 45-minute pipeline. A fresh clone has no
 * copy, and a missing fixture should not look like a broken port.
 */
internal fun dictionaryDb(): File? {
    val path = System.getProperty("dictionary.db") ?: return null.also {
        assumeTrue("dictionary.db path not set by Gradle; skipping", false)
    }
    val f = File(path)
    assumeTrue("dictionary.db not found at $path; skipping", f.exists())
    return f
}

/** Renders a string with its non-obvious characters visible. */
internal fun quote(s: String?): String {
    if (s == null) return "null"
    val body = s.map { c ->
        when {
            c == '\'' -> "\\'"
            c.code in 0x20..0x7E -> c.toString()
            c.code > 0x7E && !c.isLetter() -> "\\u%04X".format(c.code)
            c.code > 0x7E -> c.toString()
            else -> "\\u%04X".format(c.code)
        }
    }.joinToString("")
    return "'$body'"
}
