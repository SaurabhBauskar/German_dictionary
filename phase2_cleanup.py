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

NEVER DELETES. Every change here is an added row or a flag, so --revert is
exact. Deleting would be irreversible without a full re-parse, and re-parsing
the anchor cascade-deletes ~130k rows of PONS/Duden enrichment.
"""

import sqlite3
import sys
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
 OR length(headword) > 30
"""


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
    reindex_fts(db)

    if skipped:
        Path("phase2_skipped_forms.log").write_text("\n".join(sorted(set(skipped))))
        print(f"  {len(set(skipped))} unhandled multiword forms -> phase2_skipped_forms.log")

    db.close()
    print("\ndone — run validate_db.py to confirm no regressions")
    return 0


if __name__ == "__main__":
    sys.exit(main())
