-- German Dictionary schema.
-- Langenscheidt is the anchor; PONS and Duden enrich existing rows.
-- Homonyms (¹²³) are always separate entries, never merged.

PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS entries (
    id                INTEGER PRIMARY KEY,
    headword          TEXT NOT NULL,
    -- headword stripped of syllable dots/spaces, lowercased, umlauts kept.
    -- Lookup key for merging and for the word-forms chain.
    headword_norm     TEXT NOT NULL,
    homonym_index     INTEGER NOT NULL DEFAULT 0,
    -- homonym_index is overloaded on purpose: it is part of the uniqueness
    -- key, so it also absorbs duplicate-key collisions. is_true_homonym says
    -- which of the two a nonzero homonym_index actually is.
    --   1    the source printed a ¹²³ superscript on this headword. A real
    --        homonym; it must stay a separate entry and the UI may show the
    --        index.
    --   0    no superscript. The index was bumped only because
    --        UNIQUE(headword, homonym_index, source) was already taken —
    --        usually the same lemma parsed twice (bold idiom text running on
    --        from a bold headword, or a back-matter panel). NOT a homonym;
    --        nothing downstream should present it as one.
    --   NULL homonym_index = 0, so the question does not arise.
    is_true_homonym   INTEGER,
    part_of_speech    TEXT,
    gender            TEXT,
    pronunciation     TEXT,
    syllabification   TEXT,
    is_core_vocab     INTEGER NOT NULL DEFAULT 0,
    source            TEXT NOT NULL,
    source_page       INTEGER,
    UNIQUE (headword, homonym_index, source)
);

CREATE INDEX IF NOT EXISTS idx_entries_norm ON entries (headword_norm);

CREATE TABLE IF NOT EXISTS senses (
    id           INTEGER PRIMARY KEY,
    entry_id     INTEGER NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    sense_number INTEGER NOT NULL,
    definition   TEXT NOT NULL,
    examples     TEXT,
    usage_label  TEXT,
    source       TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_senses_entry ON senses (entry_id);

-- Rule 2: tapping "lief" must reach "laufen".
-- form_norm is the tap target; entry_id is the destination.
CREATE TABLE IF NOT EXISTS word_forms (
    id         INTEGER PRIMARY KEY,
    form       TEXT NOT NULL,
    form_norm  TEXT NOT NULL,
    entry_id   INTEGER NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    form_type  TEXT NOT NULL,
    source     TEXT NOT NULL,
    UNIQUE (form_norm, entry_id, form_type)
);

CREATE INDEX IF NOT EXISTS idx_word_forms_norm ON word_forms (form_norm);

-- PONS enrichment.
CREATE TABLE IF NOT EXISTS relations (
    id            INTEGER PRIMARY KEY,
    entry_id      INTEGER NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    relation_type TEXT NOT NULL,
    target_word   TEXT NOT NULL,
    source        TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_relations_entry ON relations (entry_id);

-- Duden enrichment.
-- Duden enrichment, plus PONS valency patterns.
-- meaning       = what the phrase itself means (idioms only).
-- sense_context = which sense of the headword the phrase illustrates.
-- These are different things; keep them in separate columns so neither
-- column has to be interpreted differently depending on phrase_type.
CREATE TABLE IF NOT EXISTS phrases (
    id            INTEGER PRIMARY KEY,
    entry_id      INTEGER NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    phrase_type   TEXT NOT NULL,
    text          TEXT NOT NULL,
    meaning       TEXT,
    sense_context TEXT,
    source        TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_phrases_entry ON phrases (entry_id);

-- Rows that could not be attached to an anchor entry. Kept rather than
-- dropped so the merge step can be re-run without re-parsing the PDFs.
CREATE TABLE IF NOT EXISTS unmatched_enrichment (
    id            INTEGER PRIMARY KEY,
    headword      TEXT NOT NULL,
    headword_norm TEXT NOT NULL,
    payload       TEXT NOT NULL,
    source        TEXT NOT NULL
);

CREATE VIRTUAL TABLE IF NOT EXISTS entries_fts USING fts5 (
    headword,
    headword_norm,
    definitions,
    content = ''
);
