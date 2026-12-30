package com.langenscheidt.deen.model

/**
 * German prose that must render as tappable words. Rule 1.
 *
 * The data layer returns this, never a bare String, for anything a reader
 * might want to tap: headwords, definitions, examples. GermanWordText (Phase 4)
 * will be the only composable that accepts it, so rendering German as plain,
 * untappable text becomes a compile error rather than a convention someone has
 * to remember. Reaching for `.raw` is the deliberate, greppable exception.
 */
@JvmInline
value class GermanText(val raw: String)

/** Which printed dictionary a row came from. Duden only enriches; it owns no entries or senses. */
enum class Source(val dbValue: String) {
    LANGENSCHEIDT("langenscheidt"),
    PONS("pons");

    companion object {
        fun of(dbValue: String): Source =
            entries.firstOrNull { it.dbValue == dbValue }
                ?: error("unknown source '$dbValue' - the database has a source this app does not know")
    }
}

/**
 * The durable reference to an entry. ADR-001.
 *
 * Unique by construction (it is the UNIQUE constraint on `entries`), and it
 * survives dictionary rebuilds where `entries.id` does not - ids are rowids and
 * the old and current builds share none. User data stores this; an id is only
 * ever a cache.
 */
data class StableKey(val headword: String, val homonymIndex: Int, val source: Source)

data class Entry(
    /** Valid for THIS dictionary build only. Never persist it as a reference. */
    val id: Long,
    val key: StableKey,
    val headword: GermanText,
    val headwordNorm: String,
    val partOfSpeech: String?,
    val gender: String?,
    val isCoreVocab: Boolean,
    /**
     * A heuristic, not provenance: it means "the headword ended in a bare
     * digit", because the OCR layer contains no superscripts at all. Null when
     * homonym_index is 0. Do not present it as authoritative without checking.
     */
    val isTrueHomonym: Boolean?,
)

/** What stands beside the headword. */
data class EntryGrammar(
    /** "lau·fen". Null unless it is the headword with only dots added. */
    val syllables: String?,
    /** Inflected forms by word_forms.form_type, such as "preterite" to ["lief"]. */
    val forms: Map<String, List<String>>,
)

data class Sense(
    /** Restarts at 1 within each source. [source] is the separator, not the number. */
    val number: Int,
    val definition: GermanText,
    val examples: GermanText?,
    val usageLabel: String?,
    val source: Source,
)

/** An idiom or sentence pattern. Only idioms carry a [meaning]. */
data class Phrase(val text: GermanText, val meaning: GermanText?)

/** Collocations that illustrate one meaning of the headword. Null when Duden's meaning is not known. */
data class PhraseGroup(val meaning: GermanText?, val phrases: List<GermanText>)

/** Everything an entry has besides its senses. Any list may be empty. */
data class EntryExtras(
    val synonyms: List<GermanText>,
    val antonyms: List<GermanText>,
    val idioms: List<Phrase>,
    /** Valency frames such as "jmd. merkt etwas an". */
    val patterns: List<Phrase>,
    /** The group without a meaning, if any, comes first. */
    val collocations: List<PhraseGroup>,
) {
    val isEmpty get() = listOf(synonyms, antonyms, idioms, patterns, collocations).all { it.isEmpty() }
}
