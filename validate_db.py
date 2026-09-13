#!/usr/bin/env python3
"""Invariant checks for dictionary.db.

Run after any parse, merge or cleanup. Exit code 0 = no regressions.

Three severities:
  FAIL  an invariant is broken. Blocks.
  WARN  a known defect. Baselined below — fails only if it gets WORSE.
  INFO  coverage metric, reported but never fails.

The WARN baselines are the measured state after the three-source merge.
When a cleanup fixes a defect, lower its baseline in the same commit so the
fix cannot silently regress later.
"""

import sqlite3
import sys
from pathlib import Path

from normalize import normalize_headword

DB = Path(__file__).parent / "dictionary.db"

# Known defects, measured after ALL THREE sources merged.
# Lower these as cleanups land. See Claude.md "Known defects".
#
# Do not baseline a number taken mid-pipeline: the first version of this file
# used Langenscheidt-only figures and reported two false regressions once PONS
# had added its rows.
BASELINE = {
    "dead_keys": 595,        # defect 2 fixed; remainder are multiword lemmas
    "dup_norm_entries": 2466,   # collapsed by the OCR repairs + PONS re-merge
    "homonym_flagged": 1231,    # superseded as a signal by is_true_homonym
    "junk_visible": 0,          # junk still visible after cleanup; must stay 0
    "empty_entries": 8,         # entries with no senses, phrases or relations
    "pos_null": 4480,         # entries with no part_of_speech
}

# A headword is junk if it is malformed, NOT merely unusual. Multiword lemmas
# ("Alma Mater", "Buß- und Bettag") and affix entries ("-fähig", "-Spender")
# are legitimate lexicography — an earlier `headword LIKE '% %'` test flagged
# all of them and would have had a cleanup delete real entries.
#
# Keep identical to JUNK_SQL in phase2_cleanup.py. The check below measures
# junk that is still VISIBLE (not suppressed), so if the two ever drift, this
# reports a nonzero count rather than silently disagreeing.
JUNK_SQL = """
    headword GLOB '[^A-Za-zÄÖÜäöüß-]*'      -- leading quote, digit, bullet
 OR headword LIKE '% ID %'                   -- OCR sense-marker leak
 OR headword LIKE '% B %'
 OR headword LIKE '%vERB%' OR headword LIKE '%ADJEKTIV%'
 OR headword LIKE '%->%' OR headword LIKE '%→%'   -- OCR'd cross-reference arrow
 OR length(headword) > 30
"""

# Tapping any of these must land on the named headword. Golden set for Rule 2.
RULE2_GOLDEN = [
    ("lief", "laufen"),
    ("ging", "gehen"),
    ("häuser", "haus"),
    ("abbrannte", "abbrennen"),
    ("begünstigst", "begünstigen"),
    ("gelaufen", "laufen"),
    ("läuft", "laufen"),
    # Separable verbs recovered by phase2_cleanup defect 2. These were dead
    # before it ran — they lock the fix in place.
    ("abbekam", "abbekommen"),
    ("abebbte", "abebben"),
    ("aberkannte", "aberkennen"),
]

results = []


def record(sev, name, detail):
    results.append((sev, name, detail))


def check_integrity(db):
    if (r := db.execute("PRAGMA integrity_check").fetchone()[0]) != "ok":
        record("FAIL", "integrity_check", r)
    if fk := db.execute("PRAGMA foreign_key_check").fetchall():
        record("FAIL", "foreign_key_check", f"{len(fk)} violations")


def check_shippable(db, shipping):
    """The DB ships as a single Android asset file.

    WAL is the right mode while parsing and cleaning; it is wrong for an
    asset, because the -wal sidecar holds committed pages that a single-file
    copy silently drops. Only enforced under --shipping.
    """
    mode = db.execute("PRAGMA journal_mode").fetchone()[0]
    if mode.lower() == "wal":
        record(
            "FAIL" if shipping else "WARN",
            "journal_mode",
            "WAL — before packaging run: PRAGMA wal_checkpoint(TRUNCATE); "
            "PRAGMA journal_mode=DELETE; VACUUM;",
        )


def check_normalization(db):
    """Every stored key must equal normalize_headword() of its source text.

    If this drifts, merges silently stop matching — the failure mode is a
    successful-looking run that joins nothing.
    """
    bad_e = sum(
        1
        for hw, norm in db.execute("SELECT headword, headword_norm FROM entries")
        if normalize_headword(hw) != norm
    )
    if bad_e:
        record("FAIL", "entries.headword_norm", f"{bad_e} rows disagree with normalize_headword()")

    bad_w = sum(
        1
        for form, norm in db.execute("SELECT form, form_norm FROM word_forms")
        if normalize_headword(form) != norm
    )
    if bad_w:
        record("FAIL", "word_forms.form_norm", f"{bad_w} rows disagree with normalize_headword()")


def check_rule2(db):
    """Rule 2: tapping an inflected form must reach its headword."""
    for form, want in RULE2_GOLDEN:
        hits = [
            r[0]
            for r in db.execute(
                "SELECT e.headword_norm FROM word_forms wf "
                "JOIN entries e ON e.id = wf.entry_id WHERE wf.form_norm = ?",
                (form,),
            )
        ]
        if want not in hits:
            record("FAIL", f"rule2:{form}", f"expected {want!r}, got {hits[:5] or 'nothing'}")


def check_phrase_columns(db):
    """meaning = what the phrase means (idioms). sense_context = which sense
    it illustrates (collocations). Keeping these apart is what stops `phrases`
    repeating the homonym_index overloading mistake."""
    n = db.execute(
        "SELECT COUNT(*) FROM phrases WHERE phrase_type='collocation' AND meaning IS NOT NULL"
    ).fetchone()[0]
    if n:
        record("FAIL", "phrases.meaning", f"{n} collocations carry a meaning (belongs in sense_context)")

    n = db.execute(
        "SELECT COUNT(*) FROM phrases WHERE phrase_type='idiom' AND sense_context IS NOT NULL"
    ).fetchone()[0]
    if n:
        record("FAIL", "phrases.sense_context", f"{n} idioms carry a sense_context")


def check_fts(db):
    """Suppressed entries are deliberately excluded from the search index."""
    cols = {r[1] for r in db.execute("PRAGMA table_info(entries)")}
    where = " WHERE is_suppressed = 0" if "is_suppressed" in cols else ""
    searchable = db.execute(f"SELECT COUNT(*) FROM entries{where}").fetchone()[0]
    fts = db.execute("SELECT COUNT(*) FROM entries_fts").fetchone()[0]
    if searchable != fts:
        record("FAIL", "entries_fts", f"{fts} indexed vs {searchable} searchable — re-index needed")


def check_baselined(db):
    """Known defects. Fail only on regression past the recorded baseline."""
    counts = {
        # A two-token form is dead only if its joined surface form
        # (prefix + base, e.g. "bekam ab" -> "abbekam") is missing for that
        # entry. Counting every spaced form instead would keep flagging
        # multiword lemmas like "Alma Mater", which are correct as they stand.
        "dead_keys": (
            "SELECT COUNT(*) FROM word_forms w"
            " WHERE w.form LIKE '% %' AND w.form NOT LIKE '% % %'"
            "   AND w.source != 'cleanup'"
            "   AND NOT EXISTS ("
            "     SELECT 1 FROM word_forms x WHERE x.entry_id = w.entry_id"
            "       AND x.form = substr(w.form, instr(w.form,' ')+1)"
            "                 || substr(w.form, 1, instr(w.form,' ')-1))"
        ),
        "dup_norm_entries": (
            "SELECT COUNT(*) FROM entries WHERE headword_norm IN "
            "(SELECT headword_norm FROM entries GROUP BY headword_norm HAVING COUNT(*)>1)"
        ),
        "homonym_flagged": "SELECT COUNT(*) FROM entries WHERE homonym_index > 0",
        # Junk still VISIBLE to the user. Should be 0 once phase2_cleanup has
        # run. A nonzero value means either the cleanup was not re-run after a
        # parse (PONS --restart resets is_suppressed on its rows) or the two
        # copies of JUNK_SQL have drifted apart.
        "junk_visible": (
            "SELECT COUNT(*) FROM entries WHERE is_suppressed = 0"
            f" AND ({JUNK_SQL})"
        ),
        "empty_entries": (
            "SELECT COUNT(*) FROM entries e WHERE"
            " NOT EXISTS(SELECT 1 FROM senses s WHERE s.entry_id=e.id)"
            " AND NOT EXISTS(SELECT 1 FROM phrases p WHERE p.entry_id=e.id)"
            " AND NOT EXISTS(SELECT 1 FROM relations r WHERE r.entry_id=e.id)"
        ),
        "pos_null": "SELECT COUNT(*) FROM entries WHERE part_of_speech IS NULL OR part_of_speech=''",
    }
    for name, sql in counts.items():
        got = db.execute(sql).fetchone()[0]
        base = BASELINE[name]
        if got > base:
            record("FAIL", name, f"{got} — REGRESSED from baseline {base}")
        elif got < base:
            record("INFO", name, f"{got} — improved from {base}, lower the baseline")
        else:
            record("WARN", name, f"{got} (known defect, at baseline)")


def check_coverage(db):
    for label, sql in {
        "entries": "SELECT COUNT(*) FROM entries",
        "senses": "SELECT COUNT(*) FROM senses",
        "word_forms": "SELECT COUNT(*) FROM word_forms",
        "phrases": "SELECT COUNT(*) FROM phrases",
        "relations": "SELECT COUNT(*) FROM relations",
        "core_vocab": "SELECT COUNT(*) FROM entries WHERE is_core_vocab=1",
    }.items():
        record("INFO", label, db.execute(sql).fetchone()[0])

    # Langenscheidt prints ~5,500 stars; we detect fewer. Phase 6 flashcards
    # would study exactly this set, so under-detection silently shrinks it.
    core = db.execute("SELECT COUNT(*) FROM entries WHERE is_core_vocab=1").fetchone()[0]
    if core < 5000:
        record("WARN", "core_vocab_gap", f"{core} detected vs ~5,500 starred in the source")

    # Legitimate lexicography, but not tappable words — the UI should not
    # offer them as search results. Counted, never failed.
    affix = db.execute(
        "SELECT COUNT(*) FROM entries WHERE headword LIKE '-%' OR headword LIKE '%-'"
    ).fetchone()[0]
    record("INFO", "affix_entries", f"{affix} (legitimate, but not tappable)")


def main():
    shipping = "--shipping" in sys.argv
    if not DB.exists():
        print(f"FAIL  dictionary.db not found at {DB}")
        return 1

    db = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    db.execute("PRAGMA foreign_keys=ON")

    check_shippable(db, shipping)

    for fn in (
        check_integrity,
        check_normalization,
        check_rule2,
        check_phrase_columns,
        check_fts,
        check_baselined,
        check_coverage,
    ):
        fn(db)
    db.close()

    order = {"FAIL": 0, "WARN": 1, "INFO": 2}
    for sev, name, detail in sorted(results, key=lambda r: order[r[0]]):
        print(f"{sev:5} {name:22} {detail}")

    fails = sum(1 for s, _, _ in results if s == "FAIL")
    warns = sum(1 for s, _, _ in results if s == "WARN")
    print(f"\n{fails} fail, {warns} warn (known defects), "
          f"{len(results) - fails - warns} info")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
