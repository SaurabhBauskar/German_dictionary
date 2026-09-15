# ADR-001: User data references the dictionary by stable key, not entry_id

**Status:** Proposed
**Date:** 2026-09-16
**Supersedes:** the `entry_id` clause of Decision 2 in `Claude.md` (2026-09-13)

## Context

Decision 2 split storage into a read-only `dictionary.db` shipped as an APK
asset and a writable `userdata.db` holding bookmarks, flashcards, history and
progress. It specified that user data "references the dictionary by `entry_id`
only." That clause is wrong.

`entries.id` is `INTEGER PRIMARY KEY` — a rowid. Every parser `--restart`
deletes and re-inserts its rows, so ids are reassigned on every rebuild.
Measured against the pre-re-parse backup:

| headword | before | after |
|---|---|---|
| `Hand` | 11711 | 72246 |
| `laufen` | 16151 | 76697 |
| `Buch` | 4898 | 65416 |

Demonstrated end to end with a two-row `bookmarks` table and `ATTACH`: joined
on `(headword_norm, source, homonym_index)` both bookmarks resolve correctly;
joined on the stored `entry_id` **both resolve to nothing**.

The failure is silent. There is no foreign key across databases, so a stale id
either matches nothing or — worse — matches an unrelated word. Two rebuilds
have already happened in one week, and more are likely (the defect list still
carries residual Duden absorption and the `Ohr`/`Öhr` anchor defect).

## Decision

User data stores `(headword_norm, source, homonym_index)` as the durable
reference, with `entry_id` kept only as a nullable cache. `dictionary.db`
gains a `meta` table carrying a build identifier; when it changes, the app
re-resolves cached ids from the stable key.

## Options Considered

### Option A: Stable tuple + cached id + build version (chosen)
| Dimension | Assessment |
|---|---|
| Complexity | Medium — one extra table, one resolve-on-version-change path |
| Cost | Three extra columns per user row |
| Robustness | Survives rebuilds; failures are detectable, not silent |
| Team familiarity | Ordinary SQL |

**Pros:** rebuilds stop corrupting user data; a reference that fails to resolve
can be reported to the user instead of silently pointing elsewhere; the cached
id keeps the common path a single integer lookup.
**Cons:** the tuple is not perfectly immutable either — the OCR repairs changed
`abonnjeren` to `abonnieren`, which would orphan a bookmark on that word. It
degrades to "not found" rather than to a wrong answer.

### Option B: Keep entry_id, freeze the dictionary
| Dimension | Assessment |
|---|---|
| Complexity | Low |
| Cost | None now, high later |
| Robustness | Correct only while the dictionary is never rebuilt |

**Pros:** simplest possible; fastest joins.
**Cons:** makes the dictionary effectively immutable. The defect list is not
empty, so this trades a known future need for present convenience.

### Option C: Stable natural key only, no cached id
**Pros:** nothing to invalidate; no version table.
**Cons:** every bookmark join becomes a three-column text comparison rather
than an integer lookup. Needs a composite index to stay fast, and buys little
over Option A.

## Trade-off Analysis

The real choice is between Option A and Option B, and it reduces to whether
the dictionary will ever be rebuilt again. It already has been, twice, and the
remaining defects (residual Duden absorption, the `Ohr`/`Öhr` anchor defect,
the un-fixed hyphen cases that belong in the parser) all imply at least one
more anchor re-parse. Option B is only correct in a world that has already
been ruled out.

Option A's imperfection is worth stating plainly: a stable key is *more*
stable, not immutable. The important property is not that it never breaks — it
is that when it breaks it fails loudly and recoverably, whereas `entry_id`
fails silently and unrecoverably.

## Consequences

**Easier:** dictionary rebuilds become routine rather than destructive. Backup
and restore (Phase 7) becomes meaningful, since a restored `userdata.db` can
attach to any dictionary build.

**Harder:** every user-data write records three fields instead of one. The
resolve-on-version-change path needs writing and testing.

**To revisit:** if dictionary updates ever become routine rather than
occasional, resolution should become an explicit migration with a report of
what failed to resolve, instead of a best-effort lookup.

## Action Items

1. [ ] Add `meta(key, value)` to `schema.sql`; parsers write a build id
2. [ ] Define `userdata.db` schema with the stable tuple + nullable cached id
3. [ ] Composite index on `(headword_norm, source, homonym_index)` in `entries`
4. [ ] Resolve-on-version-change path in the data layer
5. [ ] Correct Decision 2 in `Claude.md` to point at this ADR
