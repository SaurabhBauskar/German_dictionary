# ADR-002: Search is a two-step pipeline, not a single SQL query

**Status:** Accepted 2026-09-16
**Date:** 2026-09-16
**Relates to:** Decisions 3 and 4 in `Claude.md` (2026-09-13)

## Context

Two decisions were recorded independently and turn out not to compose.

Decision 4: search must weight headword columns above definitions, because a
plain `MATCH 'Haus'` does not return `Haus` — the definitions column drowns it.
Verified: `ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0)` puts `Haus` first,
while both unweighted `bm25()` and FTS5's default `rank` do not.

Decision 3: duplicate spellings are grouped at display time, one row per
spelling, expanding to each distinct meaning.

Combining them in SQL fails:

```
SELECT e.headword_norm, min(bm25(entries_fts,20.0,20.0,1.0))
FROM entries_fts f JOIN entries e ON e.id=f.rowid
WHERE entries_fts MATCH 'Haus' GROUP BY e.headword_norm;
-- Runtime error: unable to use function bm25 in the requested context
```

`bm25()` is only callable where the FTS5 table is the direct `FROM` source of
that query block. It fails through a join plus `GROUP BY`, and also through a
CTE or a subquery that tries to materialise the score first. SQLite 3.51.

## Decision

Search runs as two steps. Step one queries `entries_fts` alone and returns
ranked rowids. Step two fetches those entries and groups them by
`headword_norm` in Kotlin, preserving the rank order from step one.

## Options Considered

### Option A: Two-step, group in Kotlin (chosen)
| Dimension | Assessment |
|---|---|
| Complexity | Low — two queries and a fold |
| Cost | One extra round trip to a local file |
| Flexibility | Grouping and ranking rules are ordinary code, easy to tune |

**Pros:** works within the documented FTS5 constraint rather than around it;
grouping logic is testable without a database; no schema change.
**Cons:** result-set size is decided before grouping, so fetching 20 groups may
need more than 20 rows from step one. Needs an over-fetch factor.

### Option B: Denormalise a ranking column into the FTS table
**Pros:** single query.
**Cons:** requires rebuilding the FTS index with extra columns and keeping a
precomputed score in sync with content. `entries_fts` is contentless, which
makes this harder, and it bakes a ranking policy into the data.

### Option C: Temp table per search
**Pros:** keeps everything in SQL.
**Cons:** a write per keystroke against a database we deliberately mount
read-only. Directly conflicts with ADR-001's asset model.

## Trade-off Analysis

Option C is ruled out by the read-only asset decision. Option B trades a
schema rebuild and an ongoing sync obligation for the removal of one round
trip against a local file — a bad trade on a single-user offline app where
that round trip costs microseconds.

Option A's over-fetch is the only real cost. With 2,466 entries sharing a
`headword_norm` out of 58,793, the observed grouping factor is small; fetching
3× the desired group count is ample and can be tuned once measured on device.

## Consequences

**Easier:** ranking weights and grouping rules become ordinary Kotlin, tunable
without touching the database or reindexing.

**Harder:** "just add GROUP BY" is not available. Anyone writing search must
know this constraint or they will hit the same runtime error. That is the
reason this ADR exists rather than a code comment.

**To revisit:** if search latency on device turns out to be dominated by the
second fetch, reconsider Option B — but only with a measurement, not a hunch.

## Action Items
1. [ ] Implement `searchRanked(query, limit)` returning ranked rowids
2. [ ] Implement grouping fold with a tunable over-fetch factor
3. [ ] Measure on the S25 Ultra; record the latency in `Claude.md`
4. [x] Note the bm25 context restriction in `Claude.md` Android packaging notes
