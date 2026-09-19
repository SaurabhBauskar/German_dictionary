#!/usr/bin/env python3
"""Phase 2 cleanup — the defects fixable by transforming dictionary.db.

Usage:
    python phase2_cleanup.py            # apply
    python phase2_cleanup.py --restart  # revert, then apply
    python phase2_cleanup.py --revert   # revert only

SCOPE. This script only fixes what a transformation *can* fix. Four of the
seven known defects cannot be, and are not attempted here:

  defect 1  Duden headword absorption — the content is already merged into the
            wrong parent entry; which phrase belonged to the absorbed headword
            is not recoverable. Needs a Duden re-parse with an I-for-l repair
            applied before the sort key is computed.
  defect 3  homonym_index overloading — the ¹²³ superscripts were stripped at
            parse time and never persisted, so nothing in the DB distinguishes
            a real homonym from a bumped duplicate. Needs a Langenscheidt
            re-parse that writes the distinction to a column.
  defect 5  PONS sense segmentation — the source has no styling separating
            definition from example. Needs a PONS re-parse, if it is solvable
            at all.
  defect 7  is_core_vocab under-detection — the ★ glyph is only in the PDF.

  defect 4  OCR headword repairs are deliberately excluded too. Rewriting a
            headword changes its headword_norm, which can collide with an
            existing entry — so it is a parse-time fix paired with a merge,
            not a standalone UPDATE.

NEVER DELETES. Almost every change here is an added row or a flag, so --revert
is exact. Deleting would be irreversible without a full re-parse, and
re-parsing the anchor cascade-deletes ~130k rows of PONS/Duden enrichment.

The ADR-003 views and the ADR-001 meta table are structure rather than
cleanup output, so --revert leaves them in place; dropping them would break
the app instead of restoring a pre-cleanup state.

ONE EXCEPTION, be aware of it: fix_hyphen_breaks() rewrites sense text in
place, and --revert does NOT undo it. It is safe to re-run (rejoining an
already-joined word is a no-op) and the original text is recoverable by
re-parsing Langenscheidt, but it is not reversible from inside this script.
That fix belongs in parse_langenscheidt.py; it lives here because putting it
there would cost the full 45-minute re-parse chain for a text substitution.
Move it into the parser during the next round that re-parses the anchor.
"""

import hashlib
import re
import sqlite3
import sys
from datetime import datetime, timezone
from pathlib import Path

from normalize import normalize_headword

DB = Path(__file__).parent / "dictionary.db"

# Rows this script synthesizes are tagged with this source so --revert is a
# single DELETE and so they are never mistaken for parsed source data.
CLEANUP = "cleanup"

# German separable verb prefixes. A two-token inflected form whose second
# token is one of these is a separable verb in main-clause order
# ("ich bekam es ab") and needs both surface forms emitted.
SEPARABLE_PREFIXES = {
    "ab", "an", "auf", "aus", "bei", "dar", "davon", "dazu", "durch", "ein",
    "empor", "entgegen", "entlang", "fest", "fort", "gegenüber", "gleich",
    "her", "herab", "heran", "herauf", "heraus", "herbei", "herein",
    "herüber", "herum", "herunter", "hervor", "hin", "hinab", "hinauf",
    "hinaus", "hinein", "hinter", "hinunter", "hinweg", "hinzu", "los",
    "mit", "nach", "nieder", "statt", "teil", "über", "um", "unter", "voll",
    "vor", "voran", "vorbei", "vorüber", "weg", "weiter", "wider", "wieder",
    "zu", "zurecht", "zurück", "zusammen", "zwischen",
}

# Malformed headwords. Kept in sync with validate_db.py JUNK_SQL.
# Affix entries ("-fähig") and multiword lemmas ("Alma Mater") are NOT junk.
JUNK_SQL = """
    headword GLOB '[^A-Za-zÄÖÜäöüß-]*'
 OR headword LIKE '% ID %'
 OR headword LIKE '% B %'
 OR headword LIKE '%vERB%' OR headword LIKE '%ADJEKTIV%'
 OR headword LIKE '%->%' OR headword LIKE '%→%'   -- OCR'd cross-reference arrow
 OR length(headword) > 30
"""

# A hyphen+space before one of these is a coordinated compound, not a broken
# line: "eine Gewürz- und Heilpflanze" must never become "Gewürzund".
COORDINATORS = {"und", "oder", "bzw.", "bzw", "sowie", "wie", "aber", "sondern"}

# Below this length the pre-hyphen fragment is a word-initial syllable
# ("ge-", "ver-", "ab-"), so rejoining is safe. At or above it the fragment is
# usually a complete word and the hyphen may be real ("schwarz- weiß"), so we
# leave it alone. Under-fixing is the correct direction to err here.
MIN_STANDALONE = 4


def add_columns(db):
    """Add flag columns if absent. Additive, so safe to re-run."""
    cols = {r[1] for r in db.execute("PRAGMA table_info(entries)")}
    if "is_suppressed" not in cols:
        db.execute(
            "ALTER TABLE entries ADD COLUMN is_suppressed INTEGER NOT NULL DEFAULT 0"
        )
        print("  added entries.is_suppressed")


def revert(db):
    n = db.execute("DELETE FROM word_forms WHERE source=?", (CLEANUP,)).rowcount
    cols = {r[1] for r in db.execute("PRAGMA table_info(entries)")}
    m = 0
    if "is_suppressed" in cols:
        m = db.execute("UPDATE entries SET is_suppressed=0 WHERE is_suppressed=1").rowcount
    db.commit()
    print(f"reverted: removed {n} cleanup word_forms, cleared {m} suppression flags")


def fix_dead_keys(db):
    """Defect 2 — separable-verb forms no tap can reach.

    Langenscheidt stores the preterite of `abbekommen` as `bekam ab`, which
    normalizes to `bekamab` — a string that occurs in no German text. Both
    real surface forms are emitted instead:
        main clause   "ich bekam es ab"      -> bekam
        subordinate   "weil ich es abbekam"  -> abbekam
    The original row is left in place; it is inert, and removing it would make
    this script destructive for no benefit.
    """
    rows = db.execute(
        "SELECT id, form, entry_id, form_type FROM word_forms "
        "WHERE form LIKE '% %' AND form NOT LIKE '% % %' AND source != ?",
        (CLEANUP,),
    ).fetchall()

    added, skipped = 0, []
    for _id, form, entry_id, form_type in rows:
        base, _, prefix = form.partition(" ")
        if prefix.lower() not in SEPARABLE_PREFIXES:
            skipped.append(form)  # e.g. "laufen lassen" — a verb, not a prefix
            continue
        for surface in (base, prefix + base):
            if not surface.strip():
                continue
            added += db.execute(
                "INSERT OR IGNORE INTO word_forms"
                " (form, form_norm, entry_id, form_type, source) VALUES (?,?,?,?,?)",
                (surface, normalize_headword(surface), entry_id, form_type, CLEANUP),
            ).rowcount
    db.commit()
    print(f"  defect 2: {added} tappable forms added from {len(rows) - len(skipped)} "
          f"separable-verb rows ({len(skipped)} non-prefix forms left alone)")
    return skipped


def suppress_junk(db):
    """Defect 6 — hide malformed headwords from search without deleting them.

    Flagged, not removed: some are salvageable by a later re-parse, and a
    delete here could not be undone without re-running the whole pipeline.
    """
    n = db.execute(f"UPDATE entries SET is_suppressed=1 WHERE {JUNK_SQL}").rowcount
    db.commit()
    print(f"  defect 6: {n} malformed headwords flagged is_suppressed "
          f"(affix entries and multiword lemmas untouched)")


# PONS prints grammar headers ("I. mit OBJ (haben)") in the same run of text
# as definitions, so the sense splitter emits them as senses. They are real
# information but they are not definitions, and on the entry screen they would
# appear as numbered senses beside genuine ones.
#
# Two gates, because a loose pattern would flag short real definitions: the
# WHOLE string must be built from label tokens, AND it must contain at least
# one token that only ever appears in a label (OBJ, a roman numeral, or a
# dotted part-of-speech abbreviation). A bare word like "sein" is not enough.
_LABEL_ONLY = re.compile(
    r"^(?:[IVX]+\.|mit\s+OBJ|ohne\s+OBJ|\+?\s*OBJ|\(?(?:haben|sein)\)?"
    r"|Adj\.|Adv\.|Subst\.|Vb\.|Präp\.|Konj\.|Pron\.|Interj\.|Num\."
    r"|refl\.|unpers\.|intr\.|tr\.|[/,;.\s()])+$",
    re.IGNORECASE,
)
_LABEL_EVIDENCE = re.compile(r"OBJ|^[IVX]+\.|\b(?:Adj|Adv|Subst|Vb|Präp|Konj|Pron)\.")


def flag_label_senses(db):
    """Defect 9 — grammar headers stored as senses.

    Flagged, never deleted: "mit OBJ" genuinely records valency, so the data
    is worth keeping. It just must not render as a definition.
    """
    cols = {r[1] for r in db.execute("PRAGMA table_info(senses)")}
    if "is_label" not in cols:
        db.execute("ALTER TABLE senses ADD COLUMN is_label INTEGER NOT NULL DEFAULT 0")
        print("  added senses.is_label")

    db.execute("UPDATE senses SET is_label = 0")
    flagged = 0
    for sid, definition in db.execute(
        "SELECT id, definition FROM senses WHERE length(definition) < 50"
    ).fetchall():
        d = (definition or "").strip()
        if d and _LABEL_ONLY.match(d) and _LABEL_EVIDENCE.search(d):
            db.execute("UPDATE senses SET is_label = 1 WHERE id = ?", (sid,))
            flagged += 1
    db.commit()
    print(f"  defect 9: {flagged} grammar-header senses flagged is_label "
          f"(kept — they record valency, but must not render as definitions)")


def fix_hyphen_breaks(db):
    """Defect 8 — un-rejoined hyphenated line breaks left inside sense text.

    "jemandem die Hand ge- ben" should read "geben". The project's OCR rules
    require rejoining these, but that was only ever applied to headwords, so
    ~2,000 senses still carry the artifact.

    Three guards, because a naive rejoin corrupts real German:
      1. never join across a coordinator ("Gewürz- und Heilpflanze")
      2. the joined form must exist in ocr_lexicon.txt (PONS digital text)
      3. skip when the pre-hyphen fragment is itself a long word, since the
         hyphen is probably real ("schwarz- weiß")

    NOT reversible by --revert. See the module docstring.
    """
    lex_path = Path(__file__).parent / "ocr_lexicon.txt"
    if not lex_path.exists():
        print("  defect 8: SKIPPED — ocr_lexicon.txt missing, cannot verify joins")
        return
    lexicon = {w.strip().lower() for w in lex_path.read_text().splitlines() if w.strip()}

    pattern = re.compile(r"(\w+)- (\w+)")

    def rejoin(text):
        changed = False

        def sub(m):
            nonlocal changed
            head, tail = m.group(1), m.group(2)
            if tail.lower() in COORDINATORS:
                return m.group(0)
            if len(head) >= MIN_STANDALONE and head.lower() in lexicon:
                return m.group(0)
            if (head + tail).lower() not in lexicon:
                return m.group(0)
            changed = True
            return head + tail

        return pattern.sub(sub, text), changed

    fixed = 0
    for sid, definition in db.execute(
        "SELECT id, definition FROM senses WHERE definition LIKE '%- %'"
    ).fetchall():
        new, changed = rejoin(definition)
        if changed:
            db.execute("UPDATE senses SET definition=? WHERE id=?", (new, sid))
            fixed += 1
    db.commit()
    print(f"  defect 8: {fixed} senses had broken line-hyphens rejoined")


def reindex_fts(db):
    """entries_fts is contentless — a plain DELETE raises OperationalError."""
    db.execute("INSERT INTO entries_fts(entries_fts) VALUES('delete-all')")
    db.execute(
        "INSERT INTO entries_fts(rowid, headword, headword_norm, definitions) "
        "SELECT e.id, e.headword, e.headword_norm, "
        "  COALESCE((SELECT group_concat(s.definition, ' ') FROM senses s "
        "            WHERE s.entry_id = e.id), '') "
        "FROM entries e WHERE e.is_suppressed = 0"
    )
    db.commit()
    n = db.execute("SELECT COUNT(*) FROM entries_fts").fetchone()[0]
    print(f"  FTS re-indexed: {n} searchable entries (suppressed rows excluded)")


# --- ADR-001 / ADR-003 structural objects -----------------------------------
#
# These are not defect fixes; they are the schema objects the app depends on.
# They live here as well as in schema.sql so that a database built before they
# existed gains them without the 45-minute re-parse chain.
#
# --revert deliberately leaves them alone. They are structure, not cleanup
# artifacts, and dropping them would break the app rather than restore a
# pre-cleanup state.

SCHEMA_VERSION = "1"

VIEWS = {
    # ADR-003, as accepted.
    "searchable_entries":
        "SELECT * FROM entries WHERE is_suppressed = 0",
    "display_senses":
        "SELECT * FROM senses WHERE is_label = 0",
    # Extends ADR-003 to Rule 2's tap targets, which the ADR did not cover:
    # word_forms points at entries by id, so a tap could land on a suppressed
    # headword while bypassing searchable_entries entirely.
    "resolvable_forms":
        "SELECT w.* FROM word_forms w JOIN entries e ON e.id = w.entry_id"
        " WHERE e.is_suppressed = 0",
}


def create_views(db):
    """ADR-003 — make the display filters structural instead of remembered.

    Dropped and recreated rather than CREATE IF NOT EXISTS, so that editing a
    definition above actually takes effect on a database that already has the
    old one. Views hold no data, so this is free and non-destructive.
    """
    for name, body in VIEWS.items():
        db.execute(f"DROP VIEW IF EXISTS {name}")
        db.execute(f"CREATE VIEW {name} AS {body}")
    db.commit()
    counts = {n: db.execute(f"SELECT COUNT(*) FROM {n}").fetchone()[0] for n in VIEWS}
    print("  ADR-003 views: " + ", ".join(f"{n}={c}" for n, c in counts.items()))


def compute_build_id(db):
    """Fingerprint the id -> stable-key mapping.

    ADR-001: userdata.db caches entries.id, which is a rowid and is reassigned
    on every rebuild. The cache is valid exactly as long as every id still maps
    to the same (headword, homonym_index, source) tuple — so that mapping is
    what gets hashed, not the file and not the row counts.

    A content-derived id rather than a timestamp, so that rebuilding identical
    data does NOT needlessly invalidate the user's cached ids. Getting this
    wrong in the safe direction costs one re-resolve; getting it wrong in the
    unsafe direction silently points a bookmark at another word.
    """
    h = hashlib.sha256()
    for row in db.execute(
        "SELECT id, headword, homonym_index, source FROM entries ORDER BY id"
    ):
        h.update(repr(row).encode("utf-8"))
        h.update(b"\x00")
    return h.hexdigest()[:16]


def write_meta(db):
    """ADR-001 — record which build this is, so stale caches can be detected."""
    db.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    previous = dict(db.execute("SELECT key, value FROM meta"))
    build_id = compute_build_id(db)
    for key, value in (
        ("build_id", build_id),
        ("built_at", datetime.now(timezone.utc).isoformat(timespec="seconds")),
        ("schema_version", SCHEMA_VERSION),
    ):
        db.execute(
            "INSERT INTO meta (key, value) VALUES (?, ?)"
            " ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            (key, value),
        )
    db.commit()
    was = previous.get("build_id")
    if was is None:
        print(f"  ADR-001 meta: build_id={build_id} (first write)")
    elif was == build_id:
        print(f"  ADR-001 meta: build_id={build_id} unchanged — cached ids stay valid")
    else:
        print(f"  ADR-001 meta: build_id {was} -> {build_id} — "
              f"userdata.db must re-resolve every cached entry_id")


def main():
    if not DB.exists():
        print(f"dictionary.db not found at {DB}")
        return 1

    db = sqlite3.connect(DB)
    db.execute("PRAGMA foreign_keys=ON")

    add_columns(db)

    if "--revert" in sys.argv:
        revert(db)
        db.close()
        return 0
    if "--restart" in sys.argv:
        revert(db)

    print("applying:")
    skipped = fix_dead_keys(db)
    suppress_junk(db)
    flag_label_senses(db)
    fix_hyphen_breaks(db)
    reindex_fts(db)  # must run last: it indexes the cleaned-up text

    # Structural objects, not defect fixes. Views must come after the
    # flags they filter on exist; meta must come last, because build_id
    # fingerprints the final id -> stable-key mapping.
    create_views(db)
    write_meta(db)

    if skipped:
        Path("phase2_skipped_forms.log").write_text("\n".join(sorted(set(skipped))))
        print(f"  {len(set(skipped))} unhandled multiword forms -> phase2_skipped_forms.log")

    db.close()
    print("\ndone — run validate_db.py to confirm no regressions")
    return 0


if __name__ == "__main__":
    sys.exit(main())
