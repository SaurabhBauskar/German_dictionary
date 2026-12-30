package com.langenscheidt.deen

import com.langenscheidt.deen.model.Entry
import com.langenscheidt.deen.model.EntryGrammar
import com.langenscheidt.deen.model.Phrase
import com.langenscheidt.deen.model.PhraseGroup
import com.langenscheidt.deen.model.Sense

/** What a piece of an entry is, which decides how it looks. See [EntryScreen]. */
enum class Role { Number, Label, Pattern, Example, Compound }

/** One paragraph of an entry, set the way the printed dictionary runs its parts together. */
data class EntryLine(val text: String, val roles: List<Pair<IntRange, Role>>)

private class LineBuilder {
    private val text = StringBuilder()
    private val roles = mutableListOf<Pair<IntRange, Role>>()

    fun add(part: String, role: Role? = null) {
        if (role != null && part.isNotEmpty()) roles += (text.length until text.length + part.length) to role
        text.append(part)
    }

    fun addAll(parts: List<String>, role: Role) = parts.forEachIndexed { i, part ->
        if (i > 0) add("; ")
        add(part, role)
    }

    fun build() = EntryLine(text.toString(), roles)
}

/** "1. gesprochen; definition: example; example", with the compounds on a line of their own. */
fun senseLine(sense: Sense): EntryLine {
    val compounds = mutableListOf<String>()
    fun withoutCompounds(part: String) = part.replace(COMPOUNDS) {
        compounds += it.groupValues[1]
        ""
    }.trim()

    val definition = withoutCompounds(sense.definition.raw)
    // The parsers join examples with " | ".
    val examples = sense.examples?.raw.orEmpty().split(" | ").map(::withoutCompounds).filter { it.isNotEmpty() }
    return LineBuilder().apply {
        add("${sense.number}.", Role.Number)
        add(" ")
        sense.usageLabel?.let {
            add(it, Role.Label)
            add("; ")
        }
        add(if (examples.isEmpty()) definition else definition.trimEnd(':', ';', ',', ' '))
        if (examples.isNotEmpty()) {
            add(": ")
            addAll(examples, Role.Example)
        }
        if (compounds.isNotEmpty()) {
            add("\n▸ ")
            add(compounds.joinToString(", "), Role.Compound)
        }
    }.build()
}

/** An idiom or sentence pattern, followed by what it means. */
fun phraseLine(phrase: Phrase): EntryLine = LineBuilder().apply {
    add(phrase.text.raw, Role.Pattern)
    phrase.meaning?.let { add(" ${it.raw}") }
}.build()

/** One meaning of the headword and the phrases that illustrate it, laid out like a sense. */
fun phraseGroupLine(group: PhraseGroup): EntryLine = LineBuilder().apply {
    group.meaning?.let { add("${it.raw.trimEnd(':', ';', ',', ' ')}: ") }
    addAll(group.phrases.map { it.raw }, Role.Example)
}.build()

/** "der; Genitiv Hauses, Plural Häuser" or "Verb; läuft, lief, gelaufen". */
fun headerLine(entry: Entry, grammar: EntryGrammar): String {
    val article = entry.article
    val pos = entry.partOfSpeech?.replaceFirstChar { it.uppercaseChar() }.takeIf { article == null }
    fun forms(type: String) = grammar.forms[type]?.joinToString("/")
    val forms = listOfNotNull(
        forms("genitive")?.let { "Genitiv $it" },
        forms("plural")?.let { "Plural $it" },
        forms("present_3sg"),
        forms("preterite"),
        forms("participle"),
        forms("comparative"),
        forms("superlative"),
    ).joinToString(", ")
    return listOfNotNull(article, pos, forms.ifEmpty { null }).joinToString("; ")
}

/**
 * A ▸ list of single words that ends its part. Anything else after a ▸ is left
 * where it stands, because it may be prose.
 */
private val COMPOUNDS = Regex("\\s*▸\\s*([^\\s,;▸]+(?:[,;]\\s*[^\\s,;▸]+)*)\\s*$")
