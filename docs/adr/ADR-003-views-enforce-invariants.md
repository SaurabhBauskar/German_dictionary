# ADR-003: Display invariants are enforced by views, not by discipline

**Status:** Accepted 2026-09-16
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

**Harder:** two names to learn. Anyone writing a query must know to prefer
`searchable_entries` over `entries`.

**To revisit:** if a screen ever legitimately needs to show suppressed entries
(a "why is this word missing" diagnostic, say), it queries the raw table
deliberately — which is the correct shape, since the exception is then explicit.

## Action Items
1. [ ] Add both views to `schema.sql`
2. [ ] Add them in `phase2_cleanup.py` so existing databases gain them
3. [ ] Document the convention in `Claude.md`: query views, not raw tables
4. [ ] Confirm `validate_db.py` still reads raw tables (it must, to count)
