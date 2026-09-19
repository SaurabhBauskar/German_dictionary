-- German Dictionary schema.
-- Langenscheidt is the anchor; PONS and Duden enrich existing rows.
-- Homonyms (¹²³) are always separate entries, never merged.
--
-- COLUMN ORDER MATTERS HERE FOR A REASON. is_suppressed, is_true_homonym and
-- is_label are declared LAST in their tables, because in the shipping database
-- they were added by ALTER TABLE in phase2_cleanup.py / parse_langenscheidt.py
-- and therefore sit at the end. Declaring them inline in the middle would give
-- a fresh build a different ordinal layout from the database the app was
-- developed against. Room compares columns by name, not ordinal, so this is
-- belt-and-braces — but a tool that reads by position would silently disagree.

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
    part_of_speech    TEXT,
    gender            TEXT,
    pronunciation     TEXT,
    syllabification   TEXT,
    is_core_vocab     INTEGER NOT NULL DEFAULT 0,
    source            TEXT NOT NULL,
    source_page       INTEGER,
    -- Defect 6. Malformed headwords ("haushaltenBID->", "aufwändig->") are
    -- flagged, never deleted: some are salvageable by a later re-parse, and a
    -- delete is unrecoverable without the full 45-minute chain. Added by
    -- phase2_cleanup.add_columns() on databases built before this column.
    is_suppressed     INTEGER NOT NULL DEFAULT 0,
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
    -- ADR-001: this tuple is the stable key user data references. It is unique
    -- by construction and is served by sqlite_autoindex_entries_1 as a
    -- COVERING index, so the lookup never touches the table.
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
    source       TEXT NOT NULL,
    -- Defect 9. PONS grammar headers ("I. mit OBJ (haben)", "Adj.") that the
    -- sense splitter emitted as senses. Kept because they record real valency,
    -- but they must never render as numbered definitions. Added by
    -- phase2_cleanup.flag_label_senses() on databases built before this column.
    is_label     INTEGER NOT NULL DEFAULT 0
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

-- ADR-001. Identifies this build of the dictionary. userdata.db stores the
-- build_id its cached entry_id values were resolved against; when the two
-- disagree, every cache is nulled and re-resolved from the stable key.
--
-- entries.id is a rowid and is reassigned on every rebuild — measured, the
-- pre-re-parse and current builds share ZERO ids. Without this table that
-- failure is silent: a stale id matches nothing, or matches an unrelated word.
--
-- Written by phase2_cleanup.write_meta(). Keys: build_id, built_at,
-- schema_version.
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE VIRTUAL TABLE IF NOT EXISTS entries_fts USING fts5 (
    headword,
    headword_norm,
    definitions,
    content = ''
);

-- ADR-003: display invariants are enforced by views, not by discipline.
--
-- Both flags below exist solely to keep bad rows off the screen, and neither
-- was enforced — every query in the app had to remember to filter them. One
-- omitted WHERE in one composable and "haushaltenBID->" appears in search, or
-- "I. mit OBJ (haben)" renders as a numbered definition beside real ones.
--
-- THE CONVENTION: application code queries these views. Raw tables stay
-- available for tooling and for validate_db.py, which must see suppressed rows
-- in order to count them.
CREATE VIEW IF NOT EXISTS searchable_entries AS
    SELECT * FROM entries WHERE is_suppressed = 0;

CREATE VIEW IF NOT EXISTS display_senses AS
    SELECT * FROM senses WHERE is_label = 0;

-- Extends ADR-003 to Rule 2's tap targets, which the ADR did not cover.
-- word_forms rows point at entries by id, so a tap can navigate straight onto
-- a suppressed headword while bypassing searchable_entries entirely. Measured
-- on the 2026-09-13 build: 972 such rows.
CREATE VIEW IF NOT EXISTS resolvable_forms AS
    SELECT w.* FROM word_forms w
    JOIN entries e ON e.id = w.entry_id
    WHERE e.is_suppressed = 0;
