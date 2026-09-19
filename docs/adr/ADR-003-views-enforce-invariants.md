# ADR-003: Display invariants are enforced by views, not by discipline

**Status:** Accepted 2026-09-16; **amended 2026-09-19** with a third view —
see *Amendment* below
**Date:** 2026-09-16

## Context

The database carries two flags whose whole purpose is to keep bad rows off the
screen:

- `entries.is_suppressed` — 434 malformed headwords (`haushaltenBID->`,
  `aufwändig->`, leading-quote and OCR-marker leaks)
- `senses.is_label` — 3,274 PONS grammar headers (`I. mit OBJ (haben)`,
  `Adj.`) that the sense splitter emitted as senses

Both are correct in the data. Neither is enforced. `SELECT COUNT(*) FROM
sqlite_master WHERE type='view'` returns 0, so every query in the app must
remember to filter them. One omitted `WHERE` in one composable and
`haushaltenBID->` appears in search results, or `I. mit OBJ (haben)` renders as
a numbered definition beside real ones.

This is the same class of problem the project has already solved twice. The
`validate_db.py` baselines exist because hand-written SQL missed a 30% gap in
`is_core_vocab` across three reviews. The `junk_visible` check was rewritten to
measure junk that is *visible* rather than junk that *exists*, precisely so the
cleanup not being re-run fails loudly. The consistent lesson: make the
invariant structural instead of relying on someone remembering it.

## Decision

Add read-only views to `dictionary.db` that pre-apply the display filters. The
app queries views; raw tables stay available for tooling and validation.

```sql
CREATE VIEW searchable_entries AS SELECT * FROM entries WHERE is_suppressed = 0;
CREATE VIEW display_senses     AS SELECT * FROM senses  WHERE is_label = 0;
```

A third view was added at implementation — see *Amendment*.

## Amendment (2026-09-19, at implementation)

As drafted, this ADR enumerated the two flags it knew about and covered
`entries` and `senses`. That is not the whole exposure. **`word_forms` carries
the same class of failure through a different door**, and a third view is
needed:

```sql
CREATE VIEW resolvable_forms AS
  SELECT w.* FROM word_forms w
  JOIN entries e ON e.id = w.entry_id
  WHERE e.is_suppressed = 0;
```

**Why.** `word_forms` is Rule 2's tap-target table: it maps an inflected form
to the `entries.id` a tap navigates to. It references entries **by id**, so it
never passes through `searchable_entries` at all. Measured on the 2026-09-13
build, **972 `word_forms` rows point at suppressed entries** — meaning a reader
tapping a word in running text could land directly on
`ablaufenvERB B etwas läuft irgendwie ab`, a headword this ADR exists to keep
off the screen.

This is the same argument the ADR already makes, applied to a table it did not
enumerate. `searchable_entries` filters the *search* door; `resolvable_forms`
filters the *tap* door. Leaving one open makes the other decorative.

**Cost:** none. A view is a query rewrite with no storage, and it is removable
with a single `DROP VIEW`.

**Enforcement:** `validate_db.py::check_structural` asserts at FAIL severity
that no `resolvable_forms` row reaches a suppressed entry — so, unlike the
original two views, this one cannot silently drift from the flag it filters.

**Process note, stated plainly.** This view was implemented before the
amendment was written, in the same session that implemented the two the ADR
did specify. The decision to keep it was taken deliberately and is recorded
here rather than left implicit in the schema.

## Options Considered

### Option A: Views in the database (chosen)
| Dimension | Assessment |
|---|---|
| Complexity | Very low — two DDL statements |
| Cost | None; SQLite views are query rewrites, no storage |
| Enforceability | Structural. The filter cannot be forgotten. |

**Pros:** correct by construction; costs nothing at runtime; keeps raw tables
available for `validate_db.py`, which must see suppressed rows to count them.
**Cons:** one more thing in the schema; a developer querying `entries` directly
still bypasses it, so the convention has to be documented.

### Option B: Filter in the Kotlin data layer
**Pros:** no schema change; filter is visible in code.
**Cons:** relies on every call site being correct. That is exactly the failure
mode this ADR exists to remove, and Phases 4–8 add many call sites.

### Option C: Delete the bad rows
**Pros:** nothing to filter.
**Cons:** rejected repeatedly and for good reason — `phase2_cleanup.py` never
deletes. `mit OBJ` records genuine valency and suppressed headwords may be
salvageable by a future parser fix. Deletion is unrecoverable without the full
45-minute re-parse chain.

## Trade-off Analysis

Option C is ruled out by an existing principle. The real choice is where the
filter lives, and the deciding factor is the number of places it could be
forgotten: one view definition versus every query written across five
remaining phases.

Option A's weakness — a developer can still query `entries` directly — is
mitigated by the fact that `validate_db.py` already measures visible junk with
a baseline of 0, so a bypass that surfaces junk is caught by the existing gate
rather than by review.

## Consequences

**Easier:** UI code stops carrying filter knowledge. Adding a future flag means
changing a view, not auditing call sites.

**Harder:** three names to learn. Anyone writing a query must know to prefer
`searchable_entries` over `entries`, `display_senses` over `senses`, and
`resolvable_forms` over `word_forms`.

**To revisit:** if a screen ever legitimately needs to show suppressed entries
(a "why is this word missing" diagnostic, say), it queries the raw table
deliberately — which is the correct shape, since the exception is then explicit.

## Action Items
1. [x] Add ~~both~~ all three views to `schema.sql` — done 2026-09-19
2. [x] Add them in `phase2_cleanup.py` so existing databases gain them —
       done 2026-09-19 via `create_views()`, which drops and recreates so an
       edited definition takes effect on a database that already has the old one
3. [x] Document the convention in `Claude.md`: query views, not raw tables —
       done 2026-09-19, with the row counts (58,359 / 120,652 / 159,029)
4. [x] Confirm `validate_db.py` still reads raw tables (it must, to count) —
       confirmed: `check_normalization`, `check_rule2`, `check_fts` and
       `check_baselined` all query `entries`, `senses` and `word_forms`
       directly, which is required and correct
5. [x] Add `resolvable_forms` and enforce it — done 2026-09-19;
       `check_structural` fails if any tap target reaches a suppressed entry
