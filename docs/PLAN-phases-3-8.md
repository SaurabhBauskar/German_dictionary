# Execution Plan — Phases 3–8

**Author:** planning session, 2026-09-16
**Status:** Draft for approval. Creates no code. Recommends amendments to ADR-001
and to seven stale facts in `Claude.md`; none are applied here.

All figures below were measured in this session against the working tree and
`dictionary.db` (read-only). Anything not verifiable from this machine is marked
`[unverified]`.

---

## 0. Corrections to the carried-forward record

Seven facts in `Claude.md` / the ADRs disagree with the database as it stands.
They are listed first because three of them change design decisions.

| Claim | Source | Measured | Impact |
|---|---|---|---|
| DB is ~58 MB | `Claude.md` ×2, `.gitignore` | **70,471,680 B** (67.2 MiB); 17,205 pages × 4,096 | Sizing, §4 |
| FTS index ~6 MB | `Claude.md` | **9,166,848 B** (8.74 MiB) across 4 shadow tables | Sizing, §4 |
| 404 suppressed headwords | `Claude.md`, ADR-003 | **434** | Cosmetic; ADR-003 text |
| "add API 35 in SDK Manager" is a to-do | `Claude.md` resume step 1 | `platforms/android-35` **already installed** (also `android-37.0`) | Step is done |
| Deploy "over USB" | `Claude.md` | Task brief says sideload-only | **Blocks the entire on-device test tier — see §6.1** |
| Stable key = `(headword_norm, source, homonym_index)` | ADR-001 Decision | **Not unique: 387 groups / 775 rows** | **Changes ADR-001 — see §3.1** |
| `entry_id` may "match an unrelated word" | ADR-001 Context | Old/new id sets are **disjoint** (0 of 58,793 ids present in both builds) | ADR-001's conclusion holds; its stated failure mode is milder than feared *in this pair of builds only* — not a guarantee |

`schema.sql` is also behind the live database: `entries.is_suppressed`,
`entries.is_true_homonym` and `senses.is_label` exist in the file but were added
by `ALTER TABLE` in `phase2_cleanup.py`, so a fresh `schema.sql` run produces a
database the app cannot query. `is_true_homonym` *is* in `schema.sql`;
`is_suppressed` and `is_label` are **not**.

---

## 1. Phase sequence and dependencies

### Gate 0 — must complete before Phase 3 writes any code

Three of these bake irreversible decisions into schemas or entities.

| # | Item | Why it blocks | Effort |
|---|---|---|---|
| 0.1 | **Resolve ADR-001** (accept with the §3.1 amendment) | `entry_id` otherwise enters a Room entity it must never be in. Irreversible without a userdata migration. | 0.5 session |
| 0.2 | **Resolve ADR-003** (accept as written) | View names appear in every DAO query from Phase 3 onward. Adding them later means auditing every call site — the exact failure ADR-003 exists to prevent. | 0.25 session |
| 0.3 | **FTS5 / SQLite availability spike** (§5) | Decides whether the dictionary is Room or raw SQLite, and whether search is FTS5 or a range-scan fallback. Every DAO shape depends on the answer. | 1–2 sessions |
| 0.4 | **Resolve the sideload-vs-USB question** (§6.1) | Decides whether an instrumented test tier exists at all. | 0.25 session, user decision |
| 0.5 | **Toolchain: JDK** (§1.4) | No system JRE. Gradle cannot start. | 0.5 session |

ADR-002 does **not** block Phase 3 — it constrains Phase 5's search implementation
only, and its constraint was re-verified this session (§3.4). Accept it whenever
convenient.

### Phase 3 — Android foundation
**Deliverables**
- Gradle project, `com.langenscheidt.deen`, compileSdk 35, single `arm64-v8a` ABI.
- `DictionaryDatabase` — read-only access to the asset (Room or raw, per 0.3).
- `UserDatabase` — Room, `userdata.db`, stable-key schema per §3.2.
- Asset extraction with integrity gate and progress UI (§4.3).
- Hilt graph; `Navigation Compose` host with one route type (§2.4).
- **`DiagnosticsScreen` + persistent log ring buffer + uncaught-exception handler
  writing to app-private storage and surfaced on next launch.** Non-optional:
  with sideloading there is no logcat, so an unreported crash is unreportable.

**Depends on:** Gate 0 entire.
**Risks:** AGP/JDK incompatibility (§1.4); Room rejecting the asset (§5.3).
**Acceptance (binary)**
- [ ] App installs from a sideloaded release-signed APK and launches.
- [ ] First run extracts the asset; second run does not re-extract.
- [ ] `SELECT COUNT(*) FROM searchable_entries` returns **58,359** on device,
      shown on the Diagnostics screen.
- [ ] Diagnostics screen reports: SQLite version, `fts5` compile option present
      y/n, extraction time ms, free bytes, `meta.build_id`.
- [ ] A deliberately thrown exception appears on the Diagnostics screen after a
      restart, with stack trace.

### Phase 4 — `GermanWordText`
**Deliverables** — the tappable-token composable; `WordResolver` implementing the
five-step lookup from `.claude/agents/android-developer.md` (exact headword →
`word_forms` → normalized → FTS5 → not-found); a Kotlin port of
`normalize_headword()`; disambiguation sheet (§2.3).

**Depends on:** Phase 3 (needs a working DB read path and navigation).
**Blocks:** Phases 5–8 — every screen renders German text through it.
**Risks** — the largest in the plan after FTS5:
- **Rule 2 is not a function.** `form_norm='lief'` returns **30 entries** in 30
  distinct headwords (`laufen`, `ablaufen`, `überlaufen`, …). "Tapping *lief*
  navigates to *laufen*" is unachievable as stated; the resolver must return a
  ranked list. `validate_db.py::check_rule2` passes on membership (`want in
  hits`), not rank, so the existing gate does **not** cover this.
- **Tokenization vs. separable verbs.** `word_forms` contains `form='bekam ab'`
  with `form_norm='bekamab'`, and **0 of 160,001 `form_norm` values contain a
  space**. A reader tapping the token `bekam` in running text resolves to
  nothing. Defect 2 is half-fixed: the prefixed form (`abbekam`) works, the
  split form does not. Phase 4 must either match multi-token spans or accept
  and document the gap.

**Acceptance (binary)**
- [ ] Kotlin `normalizeHeadword()` agrees with `normalize.py` on all 10 cases in
      that file's `__main__` block plus the 10 `RULE2_GOLDEN` forms.
- [ ] All 10 `RULE2_GOLDEN` forms resolve with the expected headword **ranked
      first**, not merely present.
- [ ] Tapping `lief` opens a disambiguation list with `laufen` first.
- [ ] Every whitespace-delimited German token in a rendered entry carries a click
      annotation (asserted by walking the `AnnotatedString`, §6.3).

### Phase 5 — Search + Entry Detail
**Deliverables** — two-step search per ADR-002; display grouping per Decision 3;
entry screen rendering Langenscheidt and PONS senses labelled by `source`.

**Depends on:** Phase 4.
**Risks** — entry screen must filter `senses.is_label` (3,274 rows) or grammar
headers render as definitions; ADR-003's views make this structural.
**Acceptance**
- [ ] Query `Haus` returns headword `Haus` in position 1.
- [ ] `Atlas` shows one row, expanding to its distinct meanings.
- [ ] No result row is a suppressed headword (`haushaltenBID->`, `aufwändig->`).
- [ ] `I. mit OBJ (haben)` appears nowhere as a numbered definition.
- [ ] Search p95 < 150 ms on device for a 3-character prefix.

### Phase 6 — Bookmarks, Flashcards, History, Settings
**Depends on:** Phase 5 (all need entry navigation) and §3.2 (stable keys).
**Acceptance** — a bookmark survives replacing `dictionary.db` with a rebuild
(§3.3); unresolvable references are listed to the user, never silently dropped.

### Phase 7 — Progress, Backup/Restore, S Pen
**Depends on:** Phase 6 (nothing to back up before it).
**Acceptance** — exported `userdata.db` restores onto a different dictionary
build with a report of resolved/unresolved counts.

### Phase 8 — Polish
**Depends on:** all. Predictive back is listed here but the **navigation
structure** it needs is Phase 3 work; only the animation is Phase 8.

### 1.4 Toolchain reality (measured)
- `adb`, `gradle`, `sdkmanager`, `kotlinc`: not on `PATH`. **`adb` is installed**
  at `~/Library/Android/sdk/platform-tools/adb` (1.0.41 / 37.0.1) and runs; it
  reports no devices attached. `gradle` is unnecessary — the wrapper supplies it.
- `cmdline-tools` is **absent**, so `sdkmanager` cannot be used; SDK components
  must be added through Android Studio's GUI.
- **No system JDK.** `/usr/bin/java` is the macOS stub and reports "Unable to
  locate a Java Runtime". Android Studio bundles **OpenJDK 25.0.3**.
  AGP's supported JDK range does not extend to 25 `[unverified — check the AGP
  release notes for the version chosen]`. Expect to either pin an AGP new enough
  to accept JDK 25 or install a JDK 17/21 and point `gradleJvm` at it. Installing
  is out of scope for this session.
- `build-tools` has only **36.0.0** (no 35.x). Usable with compileSdk 35
  `[unverified]`; if AGP objects, add 35.0.x via the GUI.

✅ Section 1 — evidence: `ls` of `~/Library/Android/sdk/{platforms,build-tools,cmdline-tools}`, `adb version`, `adb devices`, `java -version`, Studio JBR `java -version`, `word_forms` queries for `lief` / `bekam ab`, `validate_db.py:57-70,126-139`.

---

## 2. Architecture

### 2.1 Module boundaries
```
:app        Compose screens, navigation, DI wiring
:core:ui    GermanWordText, theme          <- Rule 1 lives here, nowhere else
:core:data  DictionaryRepository, UserRepository, WordResolver
:core:db    DictionaryDb (read-only asset), UserDb (Room)
:core:model Entry, Sense, Phrase, StableKey, GermanText
```
A four-module split is heavier than a one-person app needs *except* for one
purpose: `:core:ui` can be compiled without `:app`, which is what makes the
Rule 1 test (§6.3) cheap to run. Keep it at this granularity; do not split
further.

### 2.2 Two databases — and no cross-database join
ADR-001 proved its point with `ATTACH`. **Do not ship `ATTACH`.** Room owns
`userdata.db` and manages its own connection pool; attaching a second file to
those connections puts a read-only asset inside Room's WAL and transaction
lifecycle for no gain.

The join happens in `:core:data`:
```
UserRepository  -> List<StableKey>            (userdata.db, Room)
DictionaryRepo  -> resolve(StableKey) -> Entry?   (dictionary.db, read-only)
```
Both repositories are independently testable; neither needs the other's file
present. The cost is one extra query per bookmark list, against a local file
where an indexed lookup measured **< 1 ms** here.

### 2.3 Rule 1 — structural, not conventional
Make it impossible to render German text as a plain `String`:
1. `@JvmInline value class GermanText(val raw: String)` in `:core:model`.
   Repositories return `GermanText` for headwords, definitions, examples and
   phrases — never `String`.
2. `GermanWordText(text: GermanText, …)` is the only composable accepting it,
   and no overload of `Text()` does.
3. Anyone wanting raw text must call `.raw` explicitly, which is greppable and
   reviewable — a deliberate exception rather than a forgotten default.

This converts "remember to use the composable" into a compile error for the
common case and a one-line grep for the rest. A custom Lint rule would close the
remaining hole; it is not worth authoring for a single-developer project — the
grep is cheaper and equally effective at this scale.

### 2.4 Rule 2 — one resolver, ranked results
`WordResolver.resolve(token: String): List<Candidate>` — never `Entry?`. The
five-step ladder short-circuits, but each step may yield several candidates.
Ranking policy, in order:
1. exact `headword_norm == token` before any inflected form;
2. `is_core_vocab = 1` before non-core (5,070 non-suppressed entries);
3. `form_type` priority: `headword` > `preterite`/`participle`/`plural` > other;
4. shorter `headword_norm` first — this is what puts `laufen` above
   `durcheinanderlaufen` for `lief`;
5. `source='langenscheidt'` before `pons` (Langenscheidt is the anchor).

Rule 4 is the one doing the real work for the 30-way `lief` case. When more than
one candidate survives, the UI shows a disambiguation sheet rather than guessing.

### 2.5 Rule 3 — back stack
One navigation route, `entry/{headword}/{homonymIndex}/{source}` — the stable key
from §3.1, not an id. Unlimited depth is Navigation Compose's default behaviour;
the real risks are (a) process death restoring a deep stack and (b) Samsung's
gesture handling. Both are device-testable only (§6.1). Route arguments must be
URL-encoded: headwords contain `/` and `-` (`normalize.py` keeps both).

✅ Section 2 — evidence: `normalize.py` `_ALLOWED_EXTRA`, `word_forms` `lief` result set (30 rows, `form_type` values), `entries WHERE is_core_vocab=1 AND is_suppressed=0` = 5,070, `.claude/agents/android-developer.md` five-step spec, ADR-001 §Context.

---

## 3. Database

### 3.1 ADR-001 — accept the decision, change the key
**The proposed key is not unique.** Grouping `entries` by
`(headword_norm, source, homonym_index)` yields **387 groups covering 775 rows**.
Worked example — three distinct Langenscheidt entries collapse to one key:

| id | headword | headword_norm | homonym_index | source |
|---|---|---|---|---|
| 82557 | `S` | `s` | 0 | langenscheidt |
| 82558 | `s.` | `s` | 0 | langenscheidt |
| 82559 | `S.` | `s` | 0 | langenscheidt |

A bookmark on `S.` would resolve ambiguously to whichever row came back first —
reintroducing, in a quieter form, the silent-wrong-answer failure ADR-001 was
written to eliminate.

**Use `(headword, homonym_index, source)`** — the raw headword. Three arguments:

1. **Unique by construction.** It is the existing
   `UNIQUE (headword, homonym_index, source)` constraint. Measured duplicate
   groups: **0**.
2. **No new index needed.** Lookup plans as
   `SEARCH entries USING COVERING INDEX sqlite_autoindex_entries_1` — a covering
   index, so it never touches the table. ADR-001's Action Item 3 ("composite
   index on `(headword_norm, source, homonym_index)`") becomes unnecessary; the
   proposed key plans only as `SEARCH … USING INDEX idx_entries_norm
   (headword_norm=?)`, filtering the rest.
3. **Stability is a wash, so it is not the deciding factor.** Measured across the
   two builds: raw-headword tuple survives **57,026 / 60,515 = 94.2%**;
   `headword_norm` tuple survives **56,662 / 60,134 = 94.2%**. Identical to one
   decimal place. ADR-001's stability argument is sound but does not discriminate
   between the two candidates — uniqueness and index coverage do.

Keep `headword_norm` as a **secondary** resolution path: when the exact tuple
misses (≈5.8% of references after a rebuild, measured), retry on
`headword_norm` and present the matches as "this bookmark moved" rather than
dropping it. This is the loud-and-recoverable failure ADR-001 asked for.

Everything else in ADR-001 stands: `meta` table with a build id, nullable cached
`entry_id`, re-resolve when the build id changes.

> **Conflict declared.** This contradicts ADR-001's Decision paragraph and its
> Action Item 3. It does not contradict its reasoning — it applies that reasoning
> to a uniqueness fact the ADR did not measure. Requires your approval; this
> session marks no ADR Accepted.

### 3.2 Schema changes required

**`dictionary.db`** (via `schema.sql` + `phase2_cleanup.py`, not by hand):
```sql
-- ADR-003
CREATE VIEW searchable_entries AS SELECT * FROM entries WHERE is_suppressed = 0;
CREATE VIEW display_senses     AS SELECT * FROM senses  WHERE is_label  = 0;
-- ADR-001
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);  -- build_id, built_at, schema_version
-- currently: 0 views, no meta table (measured)
```
Also fold `is_suppressed` and `is_label` into `schema.sql` itself so a fresh
build is queryable without `phase2_cleanup.py` having run.

**Indexes.** The five existing indexes already cover every planned access path —
verified by `EXPLAIN QUERY PLAN`: entry-by-id (PK), by `headword_norm`
(`idx_entries_norm`), senses/phrases/relations by `entry_id`, `word_forms` by
`form_norm` (covering). **One addition is worth making:**
```sql
CREATE INDEX idx_entries_core ON entries (is_core_vocab) WHERE is_suppressed = 0;
```
`SELECT … WHERE is_core_vocab=1 AND is_suppressed=0` currently plans as
`SCAN entries USING INDEX idx_entries_norm` and took **21 ms** on this Mac for
5,070 rows; on device that is a visible pause on the Phase 6 flashcard screen.
Defer until Phase 6 measures it — do not add it speculatively.

**`userdata.db`** (Room, version 1):
```
bookmarks(id, headword, homonym_index, source, headword_norm, entry_id_cache, created_at)
flashcards(id, <same key 4>, entry_id_cache, box, due_at, …)
history(id, <same key 4>, entry_id_cache, viewed_at)
settings / progress
UNIQUE(headword, homonym_index, source) on bookmarks
```
`headword_norm` is stored as the fallback lane, not as the key.

### 3.3 Migration across dictionary rebuilds
Not a Room migration — `userdata.db`'s schema does not change when the
dictionary does. The procedure:
1. On open, compare `meta.build_id` with the value stored in `userdata.db`.
2. If unchanged, cached `entry_id` values are trusted. This is the normal path.
3. If changed, null every cache and re-resolve: exact tuple → `headword_norm`
   fallback → unresolved.
4. Persist counts and show them: *"Dictionary updated. 12,431 of 12,440 saved
   words re-linked; 9 could not be found."* with the 9 listed.

Step 4 is the whole point. Measured, a rebuild orphans ~5.8% of references; on a
personal bookmark list that is a handful of words, and the user can re-find them
— but only if told.

### 3.4 ADR-002 re-verified (SQLite 3.51.0)
- `ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0)` puts `Haus` first (−9.457);
  unweighted `bm25()` ranks `Zweifamilienhaus` first and `Haus` nowhere in the
  top 5. **Confirmed.**
- The grouped query fails: `Error: stepping, unable to use function bm25 in the
  requested context`. **Confirmed.**
- ADR-002's over-fetch factor: with 2,466 duplicate-norm entries out of 58,793,
  3× is ample. Accept as written.
- **Addendum for `Claude.md`:** the FTS5 tokenizer folds diacritics —
  `MATCH 'Läufer'` and `MATCH 'Laufer'` both return 20 rows. Umlaut-insensitive
  search is free, but `Ohr`/`Öhr` are indistinguishable in FTS, which interacts
  with the known anchor defect. `headword_norm` preserves umlauts; FTS does not.

✅ Section 3 — evidence: `GROUP BY` duplicate counts (387/775 vs 0), ids 82557–82559, four `EXPLAIN QUERY PLAN` runs, cross-build `ATTACH` join counts (57,026 / 56,662 of 60,515 / 60,134), `SELECT COUNT(*) FROM sqlite_master WHERE type='view'` = 0, `name='meta'` = 0, bm25 rankings and the grouped-query error, `MATCH 'Läufer'` vs `'Laufer'`, timing of the core-vocab query.

---

## 4. Size — measured, not estimated

### 4.1 Database
| State | Bytes | MiB |
|---|---|---|
| As it sits (WAL, 248 free pages) | 70,471,680 | 67.21 |
| After `wal_checkpoint(TRUNCATE)` + `journal_mode=DELETE` + `VACUUM` | **67,829,760** | **64.69** |
| Deflate `-9` (what an APK asset costs) | **24,597,171** | **23.46** |

Compression ratio 36.3%. Packaging saves 2.64 MB; `integrity_check` returns `ok`
and FTS still answers (`MATCH 'Haus'` → 420 rows) after the vacuum.

### 4.2 Where the bytes are (`dbstat`, MiB)
| Object | MiB | | Object | MiB |
|---|---|---|---|---|
| `senses` | 19.24 | | `entries` | 4.66 |
| `phrases` | 9.93 | | `idx_word_forms_norm` | 3.25 |
| `word_forms` | 8.10 | | `sqlite_autoindex_entries_1` | 1.91 |
| `entries_fts_data` | 8.00 | | `idx_senses_entry` | 1.61 |
| `sqlite_autoindex_word_forms_1` | 5.45 | | others | < 1.4 each |

FTS total = `_data` 8.00 + `_docsize` 0.68 + `_idx` 0.07 + `_config` 0.004 =
**8.74 MiB**, not the ~6 MB recorded. `unmatched_enrichment` (1,024 rows,
0.38 MiB) is build scaffolding and can be dropped from the shipped copy — it
saves 0.38 MiB and is not worth a special case.

### 4.3 APK and device cost
- APK ≈ **23.5 MiB** asset + ~4–8 MiB Compose/Hilt/Room `[unverified — measure
  at Phase 3]`. Single `arm64-v8a` ABI; no split APKs, no App Bundle (sideload).
- **First run must extract.** A compressed asset cannot be opened in place by
  SQLite, so the file is copied to app storage. Peak transient cost:
  23.5 MiB (APK) + 64.7 MiB (extracted) ≈ **88 MiB**.
- Steady state ≈ 88 MiB, because the APK is not deleted.
- Extraction is a plain stream copy of 64.7 MiB; on UFS 4.0 expect low single-digit
  seconds `[unverified — measure]`. It needs a progress UI and an integrity gate:
  after copying, run `PRAGMA quick_check` and assert `COUNT(*) FROM entries` =
  58,793 before marking extraction complete. A truncated copy that is never
  checked is the classic sideload failure, and without logcat it would present as
  an inexplicably empty dictionary.
- Do **not** mark the asset `noCompress` — it would add 41 MiB to the APK to save
  a few seconds once.

✅ Section 4 — evidence: `ls -l`, `PRAGMA page_count/page_size/freelist_count`, vacuum on a scratchpad copy, `zip -9`, `dbstat` aggregation, post-vacuum `integrity_check` and FTS query.

---

## 5. FTS5 availability — the top technical risk

### 5.1 The actual risk
FTS5 is a compile-time option in SQLite. Android's system SQLite has included it
since API 21 in AOSP `[unverified — cannot be checked without the device]`, but
the binary on a Samsung device is Samsung's, and `entries_fts` is **contentless**
(`content=''`), which is a narrower code path than ordinary FTS5. Two independent
failure modes: FTS5 missing entirely, or present but rejecting contentless
tables.

### 5.2 De-risk by removing the dependency, not by testing it
The spike in `Claude.md` step 2 asks "does the device's SQLite have FTS5?" — a
question whose "no" answer forces a redesign late. Invert it: **bundle SQLite**.
`androidx.sqlite:sqlite-bundled` ships a SQLite compiled from source inside the
APK, with FTS5 enabled `[unverified — confirm the artifact resolves and that its
build includes FTS5; this is the single most important thing to check in the
spike]`. Then the device's SQLite is irrelevant and the answer is known at build
time rather than at user-install time.

Costs: a native library per ABI (arm64-v8a only — low single-digit MiB
`[unverified]`), and one more dependency. Both are cheap next to redesigning
search after Phase 5.

### 5.3 Spike scope (Gate 0.3) — three questions, not one
Run as a throwaway project, deleted afterwards. It answers:
1. **Does `androidx.sqlite:sqlite-bundled` resolve, link for arm64-v8a, and
   report `fts5` in `PRAGMA compile_options`?** If yes, questions 2 and 3 are
   answered by construction and the risk is closed.
2. **Does the system SQLite also have it?** Report `sqlite_version()` and
   `compile_options` on the Diagnostics screen regardless — it is free, and if
   the system build is adequate the bundled dependency can be dropped later.
3. **Does Room tolerate the asset?** Two known traps, one measured:
   - `PRAGMA user_version` is **0** and there is no `room_master_table`.
     `@Database(version = 1)` against a `user_version = 0` asset is expected to
     request a 0→1 migration and fail `[unverified — the exact Room behaviour
     must be observed, not assumed]`. **Fix: set `PRAGMA user_version = 1` in the
     packaging step**, alongside the existing checkpoint/vacuum.
   - Room validates only declared entities; the four FTS shadow tables are
     undeclared and expected to be ignored `[unverified]`. Column definitions
     must match exactly, including `NOT NULL DEFAULT 0` on `is_suppressed`,
     `is_core_vocab`, `homonym_index` and `is_label`.

**Spike acceptance (binary)**
- [ ] Diagnostics-style output on device shows `sqlite_version()` and whether
      `ENABLE_FTS5` is in `compile_options`.
- [ ] `SELECT rowid FROM entries_fts WHERE entries_fts MATCH 'haus*' ORDER BY
      bm25(entries_fts,20.0,20.0,1.0) LIMIT 60` returns 60 rows on device.
- [ ] A written one-paragraph verdict: Room or raw SQLite for the dictionary;
      bundled or system SQLite.

### 5.4 Fallback if FTS5 is genuinely unavailable
Not a redesign — a degraded search path, and the measurement to build it already
exists:
- Prefix search via **range scan**, not `LIKE`. `headword_norm LIKE 'haus%'`
  plans as `SCAN entries` and took **17 ms**; `headword_norm >= 'haus' AND
  headword_norm < 'haut'` and `GLOB 'haus*'` both plan as
  `SEARCH … USING INDEX idx_entries_norm` and took **1 ms**. Use `GLOB` or an
  explicit range; never `LIKE` (SQLite's LIKE optimisation is off by default
  because `LIKE` is case-insensitive).
- Full-text-over-definitions would be lost. For a dictionary, headword-prefix
  search covers the dominant use; definition search becomes a Phase 8 nicety.
- Cost if taken: roughly 1 session, contained in `:core:data`.

✅ Section 5 — evidence: `PRAGMA user_version`=0, `application_id`=0, absence of `room_master_table`, `PRAGMA table_info` for `entries`/`senses`, the three `EXPLAIN QUERY PLAN` + timing comparisons for `LIKE`/`GLOB`/range, FTS shadow-table listing from `sqlite_master`.

---

## 6. Testing

### 6.1 The blocker: sideload vs. USB
`Claude.md` says "deploy to the real S25 Ultra over USB"; the task brief says
sideloaded APK, no logcat. These conflict, and the conflict decides whether an
instrumented test tier exists.

`adb` **is installed and runs** (37.0.1), so USB debugging is available as a
capability; it currently reports no device attached. If USB is genuinely off the
table, then Compose UI tests, the FTS5 spike's on-device assertions, back-stack
depth tests and all performance measurement cannot run — and the plan's answer is
to move them **into the app** as a debug-build self-test screen that runs the
assertions and displays pass/fail. That is strictly worse than instrumentation
and roughly doubles the cost of the device tier.

**Recommendation:** enable USB debugging for development; keep sideloading as the
*distribution* mechanism. These are independent choices, and the Diagnostics
screen (Phase 3) is worth building either way. **This is a decision for you.**

### 6.2 What runs where
**CI / JVM — no device, no emulator.** Use the `xerial` JDBC SQLite driver, whose
bundled build includes FTS5, so SQL contracts are testable on the desktop.
- **Data contract tests against the real `dictionary.db`** (the highest-value
  tier, and the cheapest): `(headword, homonym_index, source)` is unique;
  `searchable_entries` excludes all 434 suppressed rows; `display_senses`
  excludes all 3,274 label senses; weighted bm25 ranks `Haus` first; the grouped
  bm25 query still raises (a canary — if a future SQLite allows it, ADR-002 can
  be simplified).
- **Pure Kotlin unit tests:** `normalizeHeadword()` parity with `normalize.py`;
  the grouping fold and over-fetch factor from ADR-002; `WordResolver` ranking
  against a fake data source; stable-key re-resolution logic including the
  unresolved path.
- **Python:** extend `validate_db.py` with the new invariants (views exist,
  `meta.build_id` present, `user_version = 1`, stable key unique). It is already
  the data gate and exits 0 today; adding to it beats writing a parallel gate.

**On device (instrumented), assuming §6.1 resolves to "USB available":**
- FTS5 / SQLite compile options — the only place this can be answered.
- Asset extraction: timing, integrity, idempotence on second launch.
- Rule 1: render an entry, walk the `AnnotatedString`, assert every
  whitespace-delimited German token carries a click annotation.
- Rule 2: the 10 `RULE2_GOLDEN` forms, asserting **rank 1**, not membership —
  strictly stronger than the Python gate.
- Rule 3: push 50 entries deep, pop all 50, assert the start destination; repeat
  across a process-death restore.
- Performance: search p95, entry-open p95, cold start.

### 6.3 What is not worth testing
- Compose screenshot/pixel tests — high maintenance, single device, single user.
- Hilt graph construction — a failure is a build error or an immediate crash.
- Generated Room DAOs for trivial CRUD — tests the generator, not the code.
- Anything re-asserting what `validate_db.py` already baselines. The seven WARN
  baselines are the data gate; do not duplicate them in Kotlin.

Concretely: roughly 25 JVM tests, roughly 12 instrumented tests. That is the
whole strategy — a personal app does not need more, and the JVM data-contract
tier is where the defects this project has actually suffered would have been
caught.

✅ Section 6 — evidence: `adb version` / `adb devices`, `validate_db.py` run (0 fail / 7 warn / 7 info) and its `RULE2_GOLDEN` + `check_rule2` membership semantics, suppressed=434 and is_label=3,274 counts, bm25 behaviours from §3.4.

---

## 7. Custom skills — recommend none

Assessed against what a skill is for: a repeatable procedure whose steps are
easy to get wrong and are performed more than a handful of times.

| Candidate | Verdict |
|---|---|
| "Room + large read-only asset" | **No.** It is a one-time setup, done once in Phase 3. A skill would be written once, used once, and its content belongs in the Phase 3 acceptance criteria above. |
| "SQLite FTS5 on Android" | **No.** The project's FTS5 knowledge is three specific facts (weighted bm25, the bm25 context restriction, diacritic folding) already recorded in ADR-002 and §3.4. Prose in an ADR beats a skill nobody invokes. |
| "Package dictionary.db for shipping" | **No — write a script instead.** Checkpoint, `journal_mode=DELETE`, `user_version=1`, `VACUUM`, `integrity_check`, row-count assertion, then copy to `assets/`. That is deterministic, so it should be `package_db.sh` gated by `validate_db.py --shipping`, not a skill. A script fails loudly in CI; a skill relies on someone invoking it. |
| Compose screen scaffolding | **No.** `.claude/agents/android-developer.md` already carries the conventions (fonts, colours, the five-step lookup, the non-negotiables). |

**No custom skills should be authored.** The registry search finding nothing is
not evidence of a gap — it is consistent with these being ordinary, well-trodden
Android tasks whose project-specific parts are already captured in `Claude.md`,
the ADRs and the agent definition. The one genuine repeatable procedure
(packaging) should be code, because code can be gated.

✅ Section 7 — evidence: `.claude/agents/android-developer.md` contents, `validate_db.py` `--shipping` WAL check (`check_shippable`, lines 86–101), packaging steps in `Claude.md`.

---

## 8. Agents

### 8.1 Existing
Four agents in `.claude/agents/`: `langenscheidt-parser`, `pons-parser`,
`duden-parser`, `android-developer`.

The three parser agents are **idle for Phases 3–8** and should stay defined. They
become relevant only for an anchor re-parse round, and when that happens they
must run **in sequence** — `Claude.md`'s cascade rule means parallelising them
would destroy enrichment. Do not delegate them concurrently, ever.

`android-developer` needs three edits before use:
1. It says "Room 2.6+ (FTS5)" — premature; Gate 0.3 decides whether the
   dictionary is Room at all.
2. It says "Android 14"; the S25 Ultra shipped on Android 15 `[unverified —
   confirm from the device, and surface `Build.VERSION` on the Diagnostics
   screen]`.
3. It carries no key policy. Add: *user data references the dictionary by
   `(headword, homonym_index, source)`; `entry_id` is a cache only.* Without
   this an agent will write `entry_id` into a Room entity on its first task.

### 8.2 Where delegation pays
| Workstream | Recommendation |
|---|---|
| Gate 0 (ADRs, spike, toolchain) | **Single session.** Every item feeds the next; a subagent would re-derive the context this session just established. |
| Phase 3 foundation | **Single session** with `android-developer`. It is one coherent skeleton; splitting it creates merge conflicts in Gradle and Hilt wiring. |
| Phase 4 `GermanWordText` | **Single session.** `Claude.md` says build it first and test it completely. It is the spine of Rules 1 and 2. |
| Phase 5 Search + Entry Detail | **Two sessions, sequential** — Entry Detail is where search results land. |
| **Phase 6** | **The one place parallel agents pay.** Bookmarks, Flashcards, History and Settings are genuinely independent: separate Room tables, separate screens, one shared navigation contract fixed in Phase 3. Two to three `android-developer` instances, one feature each, is defensible here and nowhere earlier. |
| Phase 7–8 | **Single session.** Backup/restore touches every table; polish is cross-cutting. |

The honest summary: **delegation is worth it exactly once, at Phase 6.**
Everything before it is a single dependency chain where a second agent would
spend its context rediscovering what the first one knows. Phases 3–5 are not
large enough to pay that cost.

✅ Section 8 — evidence: `ls .claude/agents/`, full text of `android-developer.md`, `Claude.md` re-parse ordering trap and Phase-4-first instruction.

---

## 9. Review pass — what this draft changed

Re-read against the four required checks; four substantive changes resulted.

**Does any phase depend on something a later phase produces?**
One found and fixed. The first draft placed predictive-back entirely in Phase 8,
but it constrains the navigation structure written in Phase 3. Split: structure
in Phase 3, animation in Phase 8. One near-miss kept deliberately: the
`idx_entries_core` index is specified in §3.2 but explicitly deferred to Phase 6,
when there is a measurement to justify it — specifying it now without measuring
would be the padding this review is meant to catch.

**Does any step assume an unverified fact?**
Two removed. The draft asserted the DB was 58 MB and the FTS index 6 MB, both
carried from `Claude.md`; measurement gave 67.2 MiB and 8.74 MiB, which changed
the §4 storage arithmetic. Everything still unverifiable from this machine —
device SQLite, Room's exact `user_version` behaviour, the AndroidX bundled-SQLite
artifact, AGP/JDK-25 compatibility, APK framework overhead, the S25 Ultra's OS
version — is marked `[unverified]` rather than asserted, and each one has a
named place in the plan where it gets measured.

**Does anything conflict with a recorded decision?**
Two conflicts, both declared rather than silently applied:
1. **ADR-001's stable key** (§3.1). Its decision is right, its key is not unique
   — 387 colliding groups. Argued on uniqueness and index coverage, and the
   stability argument is explicitly reported as *not* discriminating (94.2% both
   ways) rather than being stretched to support the conclusion. Needs approval.
2. **USB vs. sideload** (§6.1). `Claude.md` says USB; the brief says sideload.
   Not overridden — surfaced as a decision for you, with the cost of each path
   stated.
Nothing here revisits Decisions 1–4 in `Claude.md`. Decision 2's `entry_id`
clause was already superseded by ADR-001, which this plan amends rather than
reopens.

**Are the estimates defensible?**
Gate 0 is 2.5–3.5 sessions, of which the spike is 1–2 — that is the only item
with real unknowns, and its range reflects them. Per-phase effort is deliberately
**not** estimated beyond Gate 0: with the FTS5 question open and the test tier
undecided, Phase 5's cost could vary by a factor of two, and a number written
today would be invented. The one estimate carried through is the FTS5 fallback at
~1 session, which is defensible because §5.4's query-plan work is already done —
the fallback is a known substitution, not a discovery.

---

## First five actions, in order

1. **Approve or amend the ADR-001 key change** (§3.1): `(headword, homonym_index,
   source)` in place of `(headword_norm, source, homonym_index)`. Then mark
   ADR-001 and ADR-003 Accepted. Nothing else can start without this.
2. **Sort the JDK** (§1.4): either point Gradle at Studio's bundled OpenJDK 25
   and pin an AGP that accepts it, or install a JDK 17/21. Verify by running
   `gradlew --version` in a throwaway project.
3. **Run the FTS5 spike** (§5.3) and answer its three questions in writing —
   bundled vs. system SQLite, Room vs. raw for the dictionary, and whether
   `user_version = 1` is required on the asset.
4. **Decide USB debugging** (§6.1). If yes, the instrumented tier in §6.2 is
   live. If no, budget the in-app self-test screen instead and say so here.
5. **Write `package_db.sh`** (§7): checkpoint → `journal_mode=DELETE` →
   `user_version=1` → `VACUUM` → `integrity_check` → assert `entries` = 58,793 →
   copy to `assets/`. Gate it behind `validate_db.py --shipping`. Measured
   output: 67,829,760 bytes, 24,597,171 compressed.

Update `Claude.md` with the seven corrections in §0 alongside action 1 — the
project's own rule is that a baseline is lowered in the same commit as the fix.
