# German Dictionary App — Project Memory

## What This Is
Personal offline German dictionary Android app for Samsung Galaxy S25 Ultra (Android 14).
Built from three monolingual German PDF dictionaries.

## The Three Sources
| File | Pages | Size | Method | Layout |
|---|---|---|---|---|
| Langenscheidt GWB DaF | 1,350 | 147MB | pdfplumber + OCR cleanup | 2 cols; A–Z body is pages **41–1326** only |
| PONS GWB DaF | 2,509 | 15.5MB | PyMuPDF fitz | single col; body from page 78 |
| Duden Stilwörterbuch | 435 | 80MB | pdfplumber | **4 cols/page** — see note |

## Tech Stack
Python parsing → SQLite (dictionary.db) → Android (Kotlin, Compose, Room, Hilt)
Package: com.langenscheidt.deen | Min SDK 26 | Target SDK 35

## The Three Rules That Cannot Be Broken
1. GermanWordText composable — every German word anywhere is tappable
2. Word forms index — tapping "lief" must navigate to "laufen"
3. Back stack — unlimited depth, always unwinds correctly

## Duden layout (the documented x<340 rule was WRONG)
Each PDF page = TWO printed book pages side by side, each with 2 text columns.
4 columns per PDF page at roughly x0 = 27 / 183 / 369 / 525. x=340 is only the
gutter between the two book pages — splitting there interleaves two scrambled
streams.

## Column detection rule (all sources)
Never hard-code column x-coordinates or font sizes. Scan skew moves columns by
up to 25pt, and fonts/sizes change partway through a book. Derive splits from
each page's own x0 histogram; test sizes against that page's modal body size.
A run of zero-yield pages means this broke, not that the pages are blank.
This rule exists because a hard-coded constant silently cost ~30% of
Langenscheidt while the parse still reported success.

## Merge Strategy
Langenscheidt = anchor. PONS enriches synonyms/antonyms/valency/syllabification
and adds PONS-only entries. Duden enriches collocations/idioms and creates no
entries. Homonyms → always separate entries, never merged.

`normalize.py` / `normalize_headword()` is the load-bearing contract: all three
parsers import it so `headword_norm` is byte-identical across sources. A change
there invalidates every merge. Source-specific cleanup goes in that parser's
own preprocessing, never in the shared function.

---

## Current Build Phase

Phase 0: Environment setup — DONE (`.venv`)
Phase 1: PDF parsing — DONE
Phase 2: Database verification + cleanup — DONE

**Phase 3: Android foundation (Room, Hilt, Navigation) ← YOU ARE HERE**

### Current DB state (validated, `validate_db.py` exits 0)
58,793 entries (32,224 Langenscheidt + 26,569 PONS)
80,716 senses | 160,001 word_forms | 9,540 relations
103,865 phrases (87,579 collocation / 12,088 valency / 4,198 idiom)
5,118 core-vocab | 1,142 flagged `is_true_homonym`

### Resume here — next steps in order
1. **Finish the Android SDK install.** Studio installs Android 17 by default;
   the project targets **API 35**, so add it in SDK Manager. Skip the emulator
   — deploy to the real S25 Ultra over USB.
2. **Room/FTS5 spike — the last unknown that could force a rework.** A minimal
   app that opens the 58MB pre-built DB as an asset and runs one FTS query.
   Two questions: does Room's schema validator tolerate the undeclared FTS
   shadow tables, and does the device's SQLite have FTS5 compiled in (it is a
   compile-time option, not guaranteed). Answer these BEFORE writing entities,
   DAOs and Hilt modules.
3. Phase 3 proper, then Phase 4 (`GermanWordText`).

### What the re-parse round fixed
- **defect 1** Duden absorption 4.37% → 3.47%. `Öl ins Feuer gießen` was filed
  under `Oktober` and `gut`'s collocations under `Guss`; both corrected. Three
  causes were found, not one — the largest was `(in der Wendung)` idiom-only
  entries printed without a colon (262 found, 236 recovered).
- **defect 2** separable-verb dead keys. `bekam ab` normalized to `bekamab`,
  a string in no German text. Both real surface forms now emitted.
- **defect 3** `is_true_homonym` column added and populated.
- **defect 4** 1,697 OCR headword repairs at parse time (y→u, j→i, p→o, g→o,
  q→g, e→c). Match rate 45.0% → 48.1%; duplicates 5,581 → 2,466.
- **defect 5** PONS definition/example split — 4,839 senses, ~97-99% precision,
  ~75-80% recall. Declines to split when unsure, so a non-split is an honest
  run-together field, never a fabricated boundary.
- **defect 6** 404 malformed headwords flagged `is_suppressed`, excluded from
  FTS. Flagged, never deleted.
- **defect 7** core vocab 3,856 → 5,118. The ★ is OCR'd as `★`, `♦` AND `*`;
  only `★` was being detected, so every `♦` word silently lost its star.

### Known remaining issues (none blocking Phase 3)
- **`is_true_homonym` is a heuristic, not provenance.** The OCR layer contains
  ZERO `¹²³` characters anywhere. All 1,142 come from a trailing-plain-digit
  fallback. The number matches the expected ~433 for Langenscheidt and is far
  better than the overloaded `homonym_index`, but it means "headword ended in
  a bare digit", not "a superscript was observed". Do not present it as
  authoritative in the UI without checking a sample.
- **Anchor defect: `Ohr` vs `Öhr`.** Langenscheidt has no `ohr` row, only two
  `Öhr` (eye of a needle) rows — one is almost certainly a mis-OCR'd `Ohr`
  (ear). 55 ear idioms were being filed under "eye of a needle" until the
  Duden parser started preferring an exact hit in either source over a variant
  hit in the anchor. Worth fixing at the anchor.
- **407 Langenscheidt/PONS duplicate pairs** where PONS prints `Abort¹`/`Abort²`
  but Langenscheidt has one unnumbered entry. Left as-is because the merge
  strategy says homonyms are never merged. Lowering this means changing that
  policy — a decision, not a bug.
- **Residual Duden absorption 3.47%**, two known unfixed causes: headwords
  after a lost period (`; Polemik, die:`) are never generated as candidates,
  and `read_tail` rejects any tail containing a digit (17 cases).
- **Glued idioms**, a few hundred rows, where OCR lost the bullet and two
  idioms merged. Detectable by `)` followed by `(ugs.:)` mid-text — fixable by
  transformation, no re-parse needed.
- `pos_null` 4,480 · `dead_keys` 595 (multiword lemmas, correct as they stand)
  · `empty_entries` 8. None matter until the entry screen exists.

### Re-parse ordering trap
`entries` cascades ON DELETE to senses, word_forms, relations and phrases.
Re-running the Langenscheidt parser destroys ALL PONS and Duden enrichment
attached to anchor entries. Any anchor re-parse therefore forces the full
chain: **Langenscheidt → PONS → Duden → phase2_cleanup → validate_db**
(~45 min). Batch every parser-level fix into one round.

---

## Validation
`.venv/bin/python validate_db.py` — exit 0 = no regressions.
FAIL = broken invariant · WARN = known defect at baseline · INFO = coverage.
Lower a BASELINE in the same commit as the fix, so it cannot silently regress.
`--shipping` adds the WAL check before packaging.

Never baseline a number measured mid-pipeline. The first version used
Langenscheidt-only figures and reported two false regressions once PONS ran.

`phase2_cleanup.py` — idempotent, `--restart` / `--revert`, **never deletes**.
Re-run it after any parser round; it re-emits separable-verb forms, re-applies
`is_suppressed` and re-indexes FTS.

## Android packaging notes (Room itself still UNVERIFIED)
- dictionary.db is ~58MB; the FTS index is only ~6MB of that.
- DB is in **WAL mode**. A single-file asset copy drops the `-wal` sidecar and
  silently loses committed pages. Before packaging:
  `PRAGMA wal_checkpoint(TRUNCATE); PRAGMA journal_mode=DELETE; VACUUM;`
- `entries_fts` is contentless FTS5 and owns 4 shadow tables (_data, _idx,
  _docsize, _config). All must ship together. A plain `DELETE FROM entries_fts`
  raises OperationalError — use `INSERT INTO entries_fts(entries_fts)
  VALUES('delete-all')`. Queries must join `entries_fts.rowid` to `entries.id`.
- Target is one S25 Ultra on Android 14 — test there rather than engineering
  for minSdk 26.

## Backups
`dictionary_pre_reparse.db` — state before the re-parse round. Safe to delete
once Phase 3 is underway. Project is NOT a git repo; consider `git init`.

Phase 4: GermanWordText composable ← BUILD THIS FIRST after Phase 3
Phase 5: Search + Entry Detail screens
Phase 6: Supporting features (Bookmarks, Flashcards, History, Settings)
Phase 7: Progress stats, Backup/Restore, S Pen support
Phase 8: Polish (accessibility, predictive back, performance)
