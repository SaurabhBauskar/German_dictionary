# ADR-002: Search is a two-step pipeline, not a single SQL query

**Status:** Accepted 2026-09-16. Decision unchanged; **Context corrected
2026-09-19** — the original statement about CTEs and subqueries was wrong. See
*Amendment*.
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
that query block. It fails through a join plus `GROUP BY`. SQLite 3.51.

> **This paragraph originally also claimed bm25 fails "through a CTE or a
> subquery that tries to materialise the score first". That is wrong.** A bare
> CTE works, and a `MATERIALIZED` one works even through a join and a
> `GROUP BY`. The rule is narrower than stated, and the mechanism is
> flattening, not CTEs. See *Amendment* for the measurements and for why the
> Decision below is unchanged anyway.

## Amendment (2026-09-19): the constraint is narrower than recorded

Re-tested on SQLite 3.51.0, every form, rather than the two the original
draft tried:

| Form | Result |
|---|---|
| `SELECT … bm25(…) FROM entries_fts WHERE … MATCH …` | ✅ works |
| join + `GROUP BY` | ❌ `unable to use function bm25 in the requested context` |
| plain subquery, then join + `GROUP BY` | ❌ same error |
| **bare CTE**, scoring only | ✅ **works** — contradicts the original text |
| plain CTE + join + `GROUP BY` | ❌ same error |
| **`WITH … AS MATERIALIZED` + join + `GROUP BY`** | ✅ **works** — 20 grouped, ranked rows in **1.74 ms** |

**The mechanism.** `bm25()` requires `entries_fts` to be the direct `FROM`
source of its own query block. A plain CTE or subquery *satisfies* that rule in
isolation — which is why the bare CTE works — but SQLite flattens it into the
outer query, and the flattening is what destroys the property. `MATERIALIZED`
forbids the flattening, so the query then succeeds.

So a **single-query** grouped, ranked search is possible after all. The
original Context ruled it out on a false premise; it needs to be ruled out, or
in, on real ones. See Option D.

**Related finding (2026-09-19):** `androidx.sqlite:sqlite-bundled` 2.7.1 ships
**SQLite 3.50.1** with `ENABLE_FTS5` compiled in — verified by inspecting
`jni/arm64-v8a/libsqliteJni.so`. 3.50.1 is well above the **3.35** that
`MATERIALIZED` requires, so if bundled SQLite is adopted, Option D is
genuinely available rather than theoretical.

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

### Option D: Single query via a MATERIALIZED CTE (added 2026-09-19, rejected)
| Dimension | Assessment |
|---|---|
| Complexity | Lowest — one statement |
| Cost | 1.74 ms measured, vs ~0.75 ms + a Kotlin fold for Option A |
| Portability | **Requires SQLite ≥ 3.35 and depends on an optimiser hint** |

**Pros:** grouping and ranking in one round trip; no over-fetch factor to tune;
no fold to write or test.

**Cons, and why this is still rejected:**

1. **It depends on `MATERIALIZED`, which is an optimiser hint.** The query is
   correct only so long as SQLite declines to flatten the CTE. That is a
   documented guarantee today, but it makes search correctness contingent on
   optimiser behaviour rather than on the documented `bm25()` rule. A silent
   regression here looks like a `GROUP BY` that started returning an error, or
   worse, a ranking that quietly changed.
2. **It adds a version floor to the exact risk the FTS5 work exists to
   remove.** Option A works on *any* SQLite that has FTS5 at all. Option D
   needs ≥ 3.35 as well. The bundled engine clears that bar — but if bundling
   is ever dropped in favour of the system SQLite, Option A survives the change
   and Option D may not.
3. **The performance difference is imperceptible.** 1.74 ms versus roughly
   0.75 ms plus a fold, on a local file, once per keystroke at most.

**The strongest argument for Option A is unaffected by this finding**, and it
is not performance: ranking weights and grouping rules stay in ordinary Kotlin,
where they are tunable and unit-testable without a database. Option D moves
that policy back into SQL.

Reconsider Option D only if the fold turns out to be a real maintenance burden,
and only with a measurement.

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
second fetch, reconsider Option B or D — but only with a measurement, not a
hunch. Note that the JVM test tier includes a **canary** asserting that the
grouped `bm25()` query still raises; if a future SQLite allows it directly,
that test fails and this ADR should be reopened.

## Action Items
1. [ ] Implement `searchRanked(query, limit)` returning ranked rowids
2. [ ] Implement grouping fold with a tunable over-fetch factor
3. [ ] Measure on the S25 Ultra; record the latency in `Claude.md`
4. [x] Note the bm25 context restriction in `Claude.md` Android packaging notes
5. [x] Correct the CTE/subquery claim in Context — done 2026-09-19
6. [ ] Add the grouped-bm25 canary test to the JVM tier, so a future SQLite
       that lifts the restriction reopens this ADR instead of going unnoticed
