# Execution Plan — Phases 3–8

**Author:** planning session, 2026-09-19. Supersedes the 2026-09-16 draft (commit `b387638`).
**Status:** **Gate 0 is COMPLETE.** The project builds end to end. Phase 3 is
unblocked. See *Implementation log* below.

## Implementation log — 2026-09-19

| Gate 0 item | State |
|---|---|
| 0.1 Implement the accepted ADRs | **DONE.** `schema.sql` + `phase2_cleanup.py` now create `searchable_entries`, `display_senses`, `resolvable_forms` and `meta`. Applied to the live database; `validate_db.py` exits 0 with the new invariants as FAIL-level checks. `build_id` = `f7f73c683c87f260` |
| 0.2 SQLite/FTS5 spike | **DONE.** FTS5 closed by inspecting the bundled .so; the Room half closed 2026-10-03 by `RoomSchemaSpikeTest` on the JVM — no device needed. Recommendation: raw SQLite for the dictionary, Room for `userdata.db`. See "The Room decision" in `Claude.md`. Formerly:** `ENABLE_FTS5` is compiled into `androidx.sqlite:sqlite-bundled` 2.7.1. See §5.2. What remains is Room-vs-raw, which needs a Gradle project |
| 0.3 First Gradle sync | **DONE.** `:app:assembleDebug` and `:app:assembleRelease` both green on Gradle 9.7.1 / JDK 25. **AGP accepts JDK 25** — no Temurin needed |
| 0.4 USB debugging decision | **DONE.** USB stays on during development; sideloading remains the install mechanism. They were never alternatives |
| (new) Toolchain matrix | Found by building, not by reading. AGP 8 needs Gradle ≤9.5; Hilt 2.60.1 needs AGP ≥9; AGP 9 rejects kotlin-android; AGP 9 built-in Kotlin needs KSP 2.3.x. See `gradle/libs.versions.toml` |
| (new) `package_db.sh` | **DONE.** Runs end to end; output 67,842,048 B raw / 24,596,742 B deflated |

One thing was decided rather than deferred: `resolvable_forms` (§3.2), proposed
here as an extension to ADR-003, was **implemented**. It is a view — no storage,
no data change, removable with one `DROP VIEW`. ADR-003 should be amended to
record it, or the view dropped.

Every figure below was measured in this session against the working tree and a
read-only handle on `dictionary.db`, or against a scratchpad copy for anything
mutating. Claims that cannot be checked from this machine are marked
`[unverified]` and each has a named place in the plan where it gets measured.

**Measurement environment:** sqlite3 3.51.0 (`/usr/bin/sqlite3`), Python 3.14.7
with sqlite3 module linked against 3.53.4, Darwin 25.5.0 arm64.

---

## 0. Corrections to the carried-forward record

The task brief and the previous draft both contain claims the database and the
repository no longer support. Nine are listed; five change a decision.

| Claim | Source | Measured this session | Impact |
|---|---|---|---|
| "ADR-001/002/003 are **Proposed, not Accepted**" | task brief | All three read `**Status:** Accepted 2026-09-16`; commit `ad4ec7b` is titled *Accept ADRs 001-003* | Gate 0 shrinks — see §1 |
| "`adb` and `gradle` not on PATH" | task brief | `adb` **is** on PATH (`~/Library/Android/sdk/platform-tools/adb`, 1.0.41 / 37.0.1) via `~/.zshrc`. `gradle` is correctly absent and stays absent — the wrapper supplies it | §1.4 |
| DB is "~58MB" | task brief, `.gitignore` | **70,471,680 B** (67.21 MiB) as it sits; **67,829,760 B** (64.69 MiB) packaged | §4 |
| ADR-002: bm25 "fails through a CTE or a subquery" | `docs/adr/ADR-002` | **Partly false.** A bare CTE works. `WITH … AS MATERIALIZED` + join + `GROUP BY` **works** and returns grouped ranked rows in 1.74 ms | **§3.4 — ADR-002's rationale is wrong; its decision still stands, on different grounds** |
| FTS index is 8.74 MiB of the total | `Claude.md` | 8.74 MiB **as it sits**; **10.10 MiB after the packaging VACUUM**. VACUUM *grows* `entries_fts_data` 8.00 → 9.36 MiB | §4.2 |
| Tapping `bekam` "resolves to nothing" | 2026-09-16 draft §Phase 4 | **False.** `form_norm='bekam'` returns **23 rows** incl. `bekommen`. The real gap is the 1,354 glued multiword norms | §2.4 |
| Core-vocab query "took 21 ms" → may need an index | 2026-09-16 draft §3.2 | **4.01 ms** median on a persistent connection. The 21 ms was sqlite3 process startup | §3.2 — the index is dropped from the plan entirely |
| `Ohr` idioms filed under "eye of a needle" | `Claude.md` known issues | **Stale in its consequence.** A PONS `Ohr` entry (id 110561) exists and carries **56 phrases**; both `Öhr` rows carry **0** | §3.5 |
| `normalize.py` `__main__` has 10 cases | 2026-09-16 draft §Phase 4 | **8** cases | §6.2 |

### 0.1 The ADRs are decided but not implemented

This is the single most important finding of this session. All three ADRs are
Accepted; **none of their data-layer action items have landed.** Measured:

```
SELECT COUNT(*) FROM sqlite_master WHERE type='view';                 -> 0
SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='meta';-> 0
PRAGMA user_version;                                                  -> 0
```

So `searchable_entries`, `display_senses`, `meta(key,value)` and
`user_version=1` do not exist. Gate 0 is therefore not "decide" — it is
"implement what was already decided". That is a smaller and much better-defined
gate than the previous draft's.

### 0.2 `schema.sql` drift, now with column order

`Claude.md` records that `is_suppressed` and `is_label` are missing from
`schema.sql`. Confirmed, and there is a second layer: **`is_true_homonym` is in
`schema.sql` at ordinal 4, but in the live database it is at ordinal 12** — it
too was added by `ALTER TABLE`, after `is_suppressed` at 11.

```
PRAGMA table_info(entries):  … 9|source  10|source_page  11|is_suppressed  12|is_true_homonym
```

This does not break Room (`TableInfo` compares name/type/notNull/default, not
ordinal) but it does mean `schema.sql` reproduces neither the column set nor the
layout of the shipping database. Folding all three columns in is Gate 0 work.

✅ Section 0 — evidence: ADR file headers, `git log`, `PRAGMA table_info(entries)`, `sqlite_master` view/meta counts, `PRAGMA user_version`, bm25 CTE/MATERIALIZED experiments, `word_forms` query for `bekam`, `dbstat` before and after VACUUM, persistent-connection timings, `entries`/`phrases` rows for `ohr`/`öhr`, `normalize.py` `__main__`.

---

## 1. Phase sequence and dependencies

### Gate 0 — must complete before Phase 3 writes any code

Four items. Each bakes something irreversible into a schema, an entity or a
build file.

| # | Item | Why it blocks Phase 3 | Effort |
|---|---|---|---|
| 0.1 | **Implement the accepted ADRs in the data pipeline** — two views, `meta` table, `user_version=1`, and fold `is_suppressed`/`is_label`/`is_true_homonym` into `schema.sql` | View names appear in every DAO written from Phase 3 on. Adding them later means auditing every call site — the exact failure ADR-003 exists to prevent. `meta.build_id` must exist before the first `userdata.db` row is written or there is nothing to compare against | 0.5 session |
| 0.2 | **SQLite/FTS5 spike** (§5) | Decides Room-vs-raw for the dictionary and FTS-vs-range for search. Every DAO shape depends on the answer | 1–1.5 sessions |
| 0.3 | **Toolchain: first Gradle sync** (§1.4) | `~/.gradle` does not exist; Gradle has never run here. Whether AGP accepts JDK 25 is unknown and unknowable until it runs | 0.5 session |
| 0.4 | **Decide USB debugging** (§6.1) | Decides whether an instrumented test tier exists at all, which changes the Phase 3 deliverable list | 0.25 session, user decision |

The previous draft's Gate 0.1 and 0.2 ("resolve ADR-001", "resolve ADR-003")
are **complete as decisions** and are folded into 0.1 above as implementation.

ADR-002 does not block Phase 3. It constrains Phase 5 only, and §3.4 revises its
rationale without changing its decision.

### Phase 3 — Android foundation

**Deliverables**
- Gradle project, `com.langenscheidt.deen`, ~~compileSdk 35~~ **compileSdk 37**
  (current AndroidX refuses to be consumed below 36), `arm64-v8a` only. **DONE.**
- `DictionaryDatabase` — read-only access to the extracted asset. ~~(Room or
  raw, per 0.2)~~ **RESOLVED 2026-10-03: raw `androidx.sqlite`, not Room.** Room
  writes `room_master_table` into the asset and cannot verify FTS5 or view
  queries. Recorded in Decision 2.
- `UserDatabase` — Room, `userdata.db`, stable-key schema per §3.3.
- Asset extraction with an integrity gate and progress UI (§4.3).
- Hilt graph; Navigation Compose host with the single route type of §2.5.
- **`DiagnosticsScreen`, a persistent log ring buffer, and an uncaught-exception
  handler** writing to app-private storage and surfacing on next launch.
  Non-optional: under sideload-only distribution there is no logcat, so an
  unreported crash is an unreportable crash.

**Depends on:** Gate 0 entire.
**Blocks:** everything.
**Risks:** AGP/JDK-25 incompatibility (§1.4); Room rejecting the asset (§5.3).

**Acceptance (binary)** — ticked items were verified 2026-12-26 on the Android 17
emulator, on the R8 release build signed with the debug key; not yet on the S25 Ultra.
- [ ] App installs from a sideloaded release-signed APK and launches.
- [x] First run extracts the asset; second run does not re-extract.
- [x] Diagnostics shows `SELECT COUNT(*) FROM searchable_entries` = **58,359**
      and `SELECT COUNT(*) FROM entries` = **58,793** on device.
- [x] Diagnostics shows: `sqlite_version()`, whether `ENABLE_FTS5` appears in
      `PRAGMA compile_options`, extraction ms, free bytes, `meta.build_id`,
      `Build.VERSION.RELEASE`.
- [x] A deliberately thrown exception appears on Diagnostics after a restart,
      with its stack trace.

### Phase 4 — `GermanWordText`

**Deliverables** — the tappable-token composable; `WordResolver` implementing the
five-step lookup from `.claude/agents/android-developer.md`; a Kotlin port of
`normalize_headword()`; the disambiguation sheet (§2.4).

**Depends on:** Phase 3.
**Blocks:** Phases 5–8 — every screen renders German through it.

**Risks — the largest in the plan after FTS5:**

- **Rule 2 is not a function, and the gap is wider than recorded.**
  `form_norm='lief'` returns **30 rows across 29 distinct headwords**. Worse
  cases exist: `ging` → **82** entries, `gehst` → 67, `kam` → 61. The full
  distribution: of 126,541 distinct `form_norm` values, **121,087 (95.7%)
  resolve to exactly one entry** and 5,454 are ambiguous. "Tapping *lief*
  navigates to *laufen*" is unachievable as stated; the resolver must return a
  ranked list. `validate_db.py::check_rule2` asserts `want in hits` —
  **membership, not rank** — so the existing gate does not cover this.
- **Glued multiword forms are unreachable.** 0 of 160,001 `form_norm` values
  contain a space, while **1,409 `form` values do**, collapsing to **1,354
  distinct glued norms** (`bekam ab` → `bekamab`). No German text contains
  `bekamab`, so these are dead keys. *This is narrower than the previous draft
  claimed*: the bare token `bekam` resolves fine (23 rows incl. `bekommen`), and
  `phase2_cleanup` emits the joined form (`abbekam`) too. The residue is the
  spaced surface form only. Phase 4 should either match two-token spans or
  document the gap; it is not a correctness hole in single-token tapping.
- **Word forms are not covered by ADR-003's views.** **972 `word_forms` rows
  point at suppressed entries.** A tap can therefore navigate straight to a
  suppressed headword such as `ablaufenvERB B etwas läuft irgendwie ab`,
  bypassing `searchable_entries` entirely. See §3.2 — this needs a third view.

**Acceptance (binary)**
- [ ] Kotlin `normalizeHeadword()` agrees with `normalize.py` on all **8** cases
      in that file's `__main__` block plus all 10 `RULE2_GOLDEN` forms.
- [ ] All 10 `RULE2_GOLDEN` forms resolve with the expected headword **ranked
      first**, not merely present — strictly stronger than the Python gate.
- [ ] Tapping `lief` opens a disambiguation list with `laufen` first; tapping
      `ging` does likewise with `gehen` first out of 82.
- [ ] No resolution result is a suppressed entry (all 972 filtered).
- [ ] Every whitespace-delimited German token in a rendered entry carries a
      click annotation, asserted by walking the `AnnotatedString` (§6.2).

### Phase 5 — Search + Entry Detail

**Deliverables** — search per §3.4; display grouping per Decision 3; entry screen
rendering Langenscheidt (49,831) and PONS (74,095) senses labelled by `source`.

**Depends on:** Phase 4.

**Risks**
- The entry screen must filter `senses.is_label` (3,274 rows) or PONS grammar
  headers (`I. mit OBJ (haben)`, `Adj.`) render as numbered definitions.
  ADR-003's `display_senses` view makes this structural.
- **Empty-state arithmetic, measured:** 30 non-suppressed entries have zero
  visible senses. 26 of those had senses that were *all* labels. Only 8 of the
  30 have phrases or relations to fall back on, so **22 entries render entirely
  empty.** Rule 5 in the agent brief ("missing data = section hidden, never a
  crash") means these need a real empty state, not a blank screen.

**Acceptance (binary)**
- [ ] Query `Haus` returns headword `Haus` in position 1.
- [ ] `Atlas` shows one search row, expanding to **6** entries (1 Langenscheidt
      + 5 PONS, `is_true_homonym=1` on all five). `Bank` expands to 2.
- [ ] No result row is a suppressed headword.
- [ ] `I. mit OBJ (haben)` appears nowhere as a numbered definition.
- [ ] All 22 zero-content entries render an empty state, not a crash or a blank.
- [ ] Search p95 < 150 ms on device for a 3-character prefix.

### Phase 6 — Bookmarks, Flashcards, History, Settings

**Depends on:** Phase 5 (all need entry navigation) and §3.3 (stable keys).
**Note:** flashcards study the 5,070 non-suppressed core-vocab entries; that
query measures **4.01 ms** and needs no index (§3.2).

**Acceptance**
- [x] A bookmark survives replacing `dictionary.db` with a rebuild (§3.4).
- [x] Unresolvable references are listed to the user, never silently dropped.
      Both verified 2026-12-27 on the emulator by updating the release build over
      one whose dictionary had different ids. No id cache: ADR-001, Amendment 2.

### Phase 7 — Progress, Backup/Restore, S Pen

**Depends on:** Phase 6 (nothing to back up before it).
**Acceptance** — an exported `userdata.db` restores onto a *different*
dictionary build and reports resolved/unresolved counts.

### Phase 8 — Polish

**Depends on:** all. Predictive back is listed here, but the **navigation
structure** it requires is Phase 3 work; only the animation belongs in Phase 8.
Accessibility and performance work are genuinely last.

### 1.4 Toolchain reality (measured)

| Item | State |
|---|---|
| `adb` | **On PATH**, 1.0.41 / 37.0.1. `adb devices` → daemon starts, **no device attached** |
| `gradle`, `sdkmanager`, `kotlinc`, `zipalign`, `apksigner` | Not on PATH |
| `~/.gradle` | **Does not exist — Gradle has never run on this machine** |
| System JDK | **None.** `/usr/bin/java` → "Unable to locate a Java Runtime"; `/Library/Java/JavaVirtualMachines/` is empty |
| Studio JBR | **OpenJDK 25.0.3** at `/Applications/Android Studio.app/Contents/jbr/…`, exported as `JAVA_HOME` in `~/.zshrc:5` |
| Android Studio | **2026.1** (`AI-261.26222.65.2614.16204760`) |
| SDK platforms | `android-35`, `android-37.0` |
| `build-tools` | **36.0.0 only** — no 35.x |
| `cmdline-tools` | **Absent** — `sdkmanager` unavailable; SDK components must be added via the Studio GUI |
| Disk free | 64 GiB |

**Current stable versions, fetched from Google Maven / Maven Central this
session:** AGP **9.4.1** · Kotlin **2.4.20** · Room **2.8.5** ·
`androidx.sqlite` **2.7.1** · Hilt (Dagger) **2.60.1**.

Whether AGP 9.4.1 accepts JDK 25 is `[unverified — no Gradle run has ever
happened here; this is Gate 0.3]`. AGP 9.x is contemporary with JDK 25, so
acceptance is more likely than it was for the AGP 8.x line, but it must be
observed, not assumed. Fallback stays as recorded in `Claude.md`:
`brew install --cask temurin@21` and point Studio's Gradle JDK at it.

`build-tools 36.0.0` with `compileSdk 35` is `[unverified]`; AGP generally
accepts a newer build-tools than the compile SDK. If it objects, add 35.0.x
through the GUI.

✅ Section 1 — evidence: ADR headers and `git log`; `command -v` for eight tools; `adb version`/`adb devices`; `/usr/bin/java -version`; Studio JBR `java -version`; `Info.plist` version keys; `ls ~/Library/Android/sdk/{platforms,build-tools,cmdline-tools}`; `ls ~/.gradle`; `df -h`; Google Maven `group-index.xml` for `com.android.tools.build`, `androidx.room`, `androidx.sqlite`; Maven Central metadata for Hilt and Kotlin; `word_forms` ambiguity distribution and suppressed-target count; `senses`/`entries` empty-state counts; `entries` rows for `atlas`/`bank`.

---

## 2. Architecture and system design

### 2.1 Module boundaries

> **SUPERSEDED 2026-09-19.** The five-module layout below was built and then
> collapsed to **`:app` + `:core:model`**. Three of the four core modules had no
> benefit that survived scrutiny: the justification given here is that
> `:core:ui` compiles without `:app`, but Rule 1 is enforced by the `GermanText`
> value class, which works inside a single module — the boundary was never what
> made it structural. They contained 0 Kotlin files.
>
> `:core:model` was kept for a reason that does hold: it is pure Kotlin/JVM, so
> the `normalizeHeadword` parity tests and the data-contract tests run with no
> Android toolchain at all. Split further when there is code that justifies a
> seam. Original text kept below for the record.

```
:app         Compose screens, navigation, DI wiring
:core:ui     GermanWordText, theme            <- Rule 1 lives here and nowhere else
:core:data   DictionaryRepository, UserRepository, WordResolver
:core:db     DictionaryDb (read-only asset), UserDb (Room)
:core:model  Entry, Sense, Phrase, StableKey, GermanText
```

A four-module split is heavier than a one-person app needs, with one
justification: `:core:ui` compiles without `:app`, which is what makes the Rule 1
test (§6.2) cheap to run on the JVM. Keep this granularity; do not split further.

### 2.2 The two databases, and why they never join

| | `dictionary.db` | `userdata.db` |
|---|---|---|
| Size | 64.69 MiB packaged | kilobytes |
| Written at runtime | Never | Constantly |
| Ships as | APK asset, extracted on first run | Created by Room on first launch |
| Access | Read-only; Room or raw per Gate 0.2 | Room, version 1 |
| Rebuilt | Whenever the pipeline re-runs | Never by the pipeline |

ADR-001 proved its point using `ATTACH`. **Do not ship `ATTACH`.** Room owns
`userdata.db` and its connection pool; attaching a 64.69 MiB read-only file to
those connections puts the asset inside Room's WAL and transaction lifecycle for
no gain, and would force Room to validate tables it cannot describe (the four
contentless-FTS shadow tables).

The join happens one layer up, in `:core:data`:

```
UserRepository   -> List<StableKey>              (userdata.db, Room)
DictionaryRepo   -> resolve(StableKey): Entry?   (dictionary.db, read-only)
BookmarksUseCase -> zip of the two
```

Both repositories are independently testable and neither needs the other's file
to exist. The cost is one extra lookup per bookmark. Measured, that lookup is
**0.00 ms median** (`SEARCH entries USING COVERING INDEX
sqlite_autoindex_entries_1`) — it never touches the table. A 200-bookmark list
costs well under a millisecond of database time.

### 2.3 Rule 1 — every German word tappable, enforced by the type system

Convention cannot carry this: Phases 4–8 add dozens of call sites, and one plain
`Text()` silently breaks the rule with no test failure. Make it a compile error:

1. `@JvmInline value class GermanText(val raw: String)` in `:core:model`.
   Repositories return `GermanText` — never `String` — for headwords,
   definitions, examples, phrase text and relation targets.
2. `GermanWordText(text: GermanText, …)` is the only composable that accepts it.
   No overload of `Text()` does.
3. Rendering raw text requires an explicit `.raw`, which is greppable and
   reviewable — a deliberate exception rather than a forgotten default.

This converts the common case into a compile error and the remainder into a
one-line grep. A custom Lint rule would close the last hole; it is not worth
authoring for a single-developer project where `grep -rn '\.raw'` is equally
effective and free.

### 2.4 Rule 2 — one resolver, ranked, never a single answer

> **CORRECTED 2026-10-10 by implementing it.** Ranking rule 1 below — "exact
> `headword_norm == token` before any inflected form" — is wrong. `lief`,
> `ging`, `gelaufen` and `läuft` are Langenscheidt cross-reference stubs whose
> whole content is *"Präteritum … → laufen"*; that rule lands the tap on the
> stub. The implemented order is: **(1) the token's capitalisation matches the
> stored form's** (German capitalises nouns, normalization discards it — this
> picks `Ehe` over `ehe`), **(2) core vocabulary**, (3) headword before
> inflection before variant, (4) shorter headword, (5) Langenscheidt first.
> Core vocabulary is what moves the stubs down. A further rule demoting
> no-POS headword matches was built and removed after measuring it: +96 / −326
> lookups. See `DictionaryDataSource.resolve` for the evidence. Original text
> below for the record.

`WordResolver.resolve(token: String): List<Candidate>` — the return type is a
list, never `Entry?`. Making it a list is the structural part: a signature that
cannot return one answer cannot pretend the 82-way `ging` case is unambiguous.

The five-step ladder from the agent brief short-circuits, but each step may yield
several candidates. Ranking, in order:

1. exact `headword_norm == token` before any inflected form;
2. `is_core_vocab = 1` before non-core (5,070 non-suppressed rows);
3. `form_type` priority: `headword` > `preterite` / `participle` / `plural` /
   `genitive` > `variant` > other. Measured distribution: `headword` 58,793 ·
   `genitive` 41,845 · `plural` 27,834 · `preterite` 10,934 · `present_2sg`
   8,840 · `participle` 7,577 · `variant` 3,031 · rest < 500;
4. shorter `headword_norm` first — this is what lifts `laufen` above
   `durcheinanderlaufen` for `lief`, and `gehen` above 81 others for `ging`;
5. `source='langenscheidt'` before `pons` (Langenscheidt is the anchor).

Rule 4 does the real work. When more than one candidate survives, the UI shows a
disambiguation sheet rather than guessing — and because 95.7% of forms resolve
uniquely, that sheet is rare in practice.

**Structural filter:** the resolver queries a `resolvable_forms` view (§3.2), not
`word_forms`, so the 972 rows pointing at suppressed entries cannot leak into a
tap target.

### 2.5 Rule 3 — unlimited back stack

One route type: `entry/{headword}/{homonymIndex}/{source}` — the stable key of
ADR-001, **not** an id. Unlimited depth is Navigation Compose's default; the
real risks are process-death restoration of a deep stack and Samsung's gesture
handling, and both are device-testable only (§6.1).

Route arguments **must be URL-encoded**. `normalize.py` keeps `-` and `/` in
`headword_norm` (`_ALLOWED_EXTRA = "-/"`), and the raw `headword` is less
constrained still — **224 non-suppressed headwords contain a space** and 692
begin or end with a hyphen. An unencoded `/` silently splits a route.

✅ Section 2 — evidence: `normalize.py` `_ALLOWED_EXTRA`; persistent-connection timing of the stable-key lookup (0.00 ms) and its `EXPLAIN QUERY PLAN`; `word_forms` `form_type` histogram; ambiguity distribution (121,087 unique of 126,541); `lief`/`ging`/`bekam` result sets; 972 forms on suppressed entries; counts of spaced (224) and affix (692) headwords; `.claude/agents/android-developer.md` five-step spec.

---

## 3. Database

### 3.1 ADR-001 is settled — implement it as amended

ADR-001 was Accepted on 2026-09-16 with its key amended to
**`(headword, homonym_index, source)`**. Both of the amendment's load-bearing
claims re-verify exactly:

| Claim | Measured now |
|---|---|
| `(headword_norm, source, homonym_index)` is not unique | **387 duplicate groups covering 775 rows** |
| `(headword, homonym_index, source)` is unique | **0 duplicate groups** |
| The amended key needs no new index | `SEARCH entries USING COVERING INDEX sqlite_autoindex_entries_1 (headword=? AND homonym_index=? AND source=?)` |
| The rejected key would have needed one | `SEARCH entries USING INDEX idx_entries_norm (headword_norm=?)` — filters the other two columns |

No further argument is needed. This plan raises **no conflict with ADR-001**; it
implements it.

### 3.2 Schema changes required in `dictionary.db`

All of these are ADR action items already accepted but not yet applied. They go
into `schema.sql` **and** `phase2_cleanup.py` (so existing databases gain them
without a re-parse), never by hand on the shipping file.

```sql
-- ADR-003, as accepted
CREATE VIEW searchable_entries AS SELECT * FROM entries WHERE is_suppressed = 0;
CREATE VIEW display_senses     AS SELECT * FROM senses  WHERE is_label = 0;

-- ADR-001, as accepted
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);  -- build_id, built_at, schema_version
```

Plus two things ADR-003 did not cover:

```sql
-- NEW: proposed extension to ADR-003. Rule 2's tap targets are not filtered today.
CREATE VIEW resolvable_forms AS
  SELECT w.* FROM word_forms w
  JOIN entries e ON e.id = w.entry_id
  WHERE e.is_suppressed = 0;          -- excludes the measured 972 rows

PRAGMA user_version = 1;              -- packaging step, not schema.sql
```

**Why `resolvable_forms` is not scope creep.** ADR-003's stated purpose is that
display invariants be structural rather than remembered. It enumerated the two
flags it knew about and covered `entries` and `senses`. `word_forms` carries the
same exposure through a different door: 972 rows resolve a tap directly onto a
suppressed headword, bypassing `searchable_entries` entirely. This is an
extension in the ADR's own spirit, not a reversal — but it is a **new** view, so
it needs the same approval the other two got. It is listed as a proposal, not
applied.

Also fold `is_suppressed`, `is_label` and the *correct position* of
`is_true_homonym` into `schema.sql` (§0.2), so a fresh `schema.sql` run produces
a database the app can query.

### 3.3 Indexes — none needed

The five existing indexes plus the two implicit unique indexes cover every
planned access path. Verified by `EXPLAIN QUERY PLAN` and timed on a persistent
connection (median of 7 runs, warm):

| Access path | Plan | Median |
|---|---|---|
| Entry by stable key | `SEARCH … COVERING INDEX sqlite_autoindex_entries_1` | **0.00 ms** |
| Forms by `form_norm` | `SEARCH … COVERING INDEX sqlite_autoindex_word_forms_1` | **0.01 ms** |
| Senses / phrases by `entry_id` | `idx_senses_entry` / `idx_phrases_entry` | 0.01 / 0.06 ms |
| Prefix, range | `SEARCH … COVERING INDEX idx_entries_norm` | **0.02 ms** |
| Prefix, `GLOB 'haus*'` | `SEARCH … COVERING INDEX idx_entries_norm` | **0.03 ms** |
| Prefix, `LIKE 'haus%'` | **`SCAN entries`** | **3.11 ms** |
| Core vocab (`is_core_vocab=1 AND is_suppressed=0`) | `SCAN entries` | **4.01 ms** |
| FTS ranked, `MATCH 'haus*'` LIMIT 60 | FTS5 | **0.74 ms** |

**The previous draft's proposed `idx_entries_core` is withdrawn.** It rested on a
21 ms measurement that was ~24 ms of `sqlite3` process startup; the real figure
is 4.01 ms for a full scan returning 5,070 rows, once, on a screen the user
opens deliberately. An index to save 4 ms is padding.

**`LIKE` is 100× slower than `GLOB`** on identical results (3.11 vs 0.03 ms, 90
rows each), because SQLite's LIKE optimisation is off by default — `LIKE` is
case-insensitive and so cannot use the index. Never write `LIKE` for prefix
search in this project. This is the load-bearing measurement behind the §5.4
fallback.

### 3.4 Search — ADR-002's decision stands, its rationale does not

ADR-002 says bm25 "fails through a join plus `GROUP BY`, and also through a CTE
or a subquery". Re-tested on SQLite 3.51.0:

| Form | Result |
|---|---|
| `SELECT … bm25(…) FROM entries_fts WHERE MATCH …` | ✅ works |
| join + `GROUP BY` | ❌ `unable to use function bm25 in the requested context` |
| plain subquery, then join + `GROUP BY` | ❌ same error |
| **bare CTE** scoring only | ✅ **works** — contradicts the ADR text |
| plain CTE + join + `GROUP BY` | ❌ same error |
| **`WITH … AS MATERIALIZED` + join + `GROUP BY`** | ✅ **works** — 20 grouped, ranked rows in **1.74 ms** |

The mechanism is now clear and is narrower than the ADR states: bm25 requires
`entries_fts` to be the direct `FROM` source of its own query block. A plain CTE
or subquery *satisfies* that rule in isolation, but SQLite flattens it into the
outer query, which destroys the property. `MATERIALIZED` forbids the flattening,
and the query then works.

**Recommendation: keep ADR-002's two-step decision anyway.** Three reasons,
stated honestly against the fact that a one-query alternative now demonstrably
exists:

1. `MATERIALIZED` is a SQLite 3.35+ feature. Gate 0.2 has not yet decided
   whether the dictionary runs on bundled SQLite or the device's, and the
   device's version is `[unverified]`. The two-step form works on every SQLite
   that has FTS5 at all; the one-query form adds a second version dependency to
   the exact risk §5 is trying to remove.
2. ADR-002's *consequence* — "ranking weights and grouping rules become ordinary
   Kotlin, tunable without touching the database" — is unaffected by this
   finding and remains the stronger argument.
3. 1.74 ms versus roughly 0.75 ms + a fold is not a difference a user can feel.

**Conflict declared:** ADR-002's Context section contains a false statement about
CTEs and subqueries. Its Decision is sound. The recommendation is to **amend the
Context** with the table above and add a fourth Option (`MATERIALIZED`, rejected
on version-dependency grounds), leaving Status Accepted. No ADR is edited in this
session.

Two further search facts re-verified:

- `ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0)` puts `Haus` first (−9.457).
  Unweighted `bm25()` ranks `Zweifamilienhaus` first and `Haus` nowhere in the
  top 5. Decision 4 confirmed.
- **The FTS5 tokenizer folds diacritics.** `MATCH 'Läufer'` and `MATCH 'Laufer'`
  both return 20 rows; `MATCH 'Ohr'` and `MATCH 'Öhr'` both return 38.
  Umlaut-insensitive search is free; `Ohr`/`Öhr` are indistinguishable in FTS.
  `headword_norm` preserves umlauts, so exact disambiguation must go through it.

### 3.5 The `Ohr`/`Öhr` anchor defect is stale in its consequence

`Claude.md` records 55 ear idioms filed under "eye of a needle". Measured now:

| id | headword | norm | source | phrases |
|---|---|---|---|---|
| 110561 | `Ohr` | `ohr` | pons | **56** |
| 79665 | `Öhr` | `öhr` | langenscheidt | 0 |
| 79667 | `Öhr` | `öhr` | langenscheidt | 0 |

The Duden parser's "prefer an exact hit in either source" fix worked: the idioms
are on a real `Ohr` entry. What remains true is the narrower statement —
Langenscheidt still has no `ohr` row, so the *anchor* is still wrong, and
`Ohr` is a PONS-sourced entry. No UI consequence. Worth downgrading in
`Claude.md` from a defect to a note.

### 3.6 `userdata.db` schema (Room, version 1)

> Version 1 as built has only `bookmarks`, without `entry_id_cache`, and there is no
> `db_state` (ADR-001, Amendment 2). Add the other tables with their features.

```
bookmarks  (id, headword, homonym_index, source, headword_norm, entry_id_cache, created_at)
flashcards (id, headword, homonym_index, source, headword_norm, entry_id_cache, box, due_at, …)
history    (id, headword, homonym_index, source, headword_norm, entry_id_cache, viewed_at)
settings   (key, value)
progress   (…)
db_state   (key, value)   -- holds the dictionary build_id this data was resolved against

UNIQUE (headword, homonym_index, source) on bookmarks and flashcards
INDEX on history(viewed_at DESC)
```

`headword_norm` is stored as the **fallback lane**, never as the key.
`entry_id_cache` is nullable and is a cache only — ADR-001's central point.

### 3.7 Migration across dictionary rebuilds

This is **not** a Room migration. `userdata.db`'s schema does not change when the
dictionary is rebuilt; what changes is whether its cached ids still mean
anything. Measured across the two existing builds, **the old and current `id`
sets are disjoint** — which is why the cache must be invalidated, not trusted.

1. On open, compare `dictionary.db`'s `meta.build_id` with the value in
   `userdata.db.db_state`.
2. Unchanged → cached `entry_id` values are trusted. Normal path, no work.
3. Changed → null every cache and re-resolve:
   exact tuple → `headword_norm` fallback → unresolved.
4. Persist the counts and **show them**: *"Dictionary updated. 12,431 of 12,440
   saved words re-linked; 9 could not be found"* — with the 9 listed and
   individually re-searchable.

Step 4 is the whole point of ADR-001. A rebuild orphans roughly 5.8% of
references (ADR-001's measurement); on a personal list that is a handful of
words the user can re-find — but only if told.

✅ Section 3 — evidence: duplicate-group counts (387/775 vs 0); seven `EXPLAIN QUERY PLAN` runs; persistent-connection timings for nine query shapes; the six bm25 context experiments incl. `MATERIALIZED` (1.74 ms, 20 rows); weighted vs unweighted bm25 top-5; `MATCH` counts for `Läufer`/`Laufer`/`Ohr`/`Öhr`; `entries`+`phrases` rows for `ohr`/`öhr`; `sqlite_master` view/meta absence; `PRAGMA table_info` for `entries` and `senses`.

---

## 4. Database size and APK size — measured

All figures produced this session by copying `dictionary.db` to the scratchpad
and running the packaging sequence there. **The project's `dictionary.db` was
not modified.**

### 4.1 The packaging sequence and what it costs

```
PRAGMA wal_checkpoint(TRUNCATE);
PRAGMA journal_mode = DELETE;
VACUUM;
PRAGMA user_version = 1;
```

| State | Bytes | MiB |
|---|---|---|
| As it sits (WAL, 17,205 pages × 4,096, 248 free) | 70,471,680 | 67.21 |
| After the sequence above (16,560 pages, 0 free) | **67,829,760** | **64.69** |
| Deflate `-9` — the APK asset cost | **24,596,952** | **23.46** |
| Deflate `-6` — for comparison | 24,777,391 | 23.63 |
| Stored, uncompressed (`noCompress`) | 67,829,936 | 64.69 |

Compression ratio **36.26%**. Packaging saves 2.52 MiB on disk and the deflate
level barely matters (0.7% between `-6` and `-9`), so there is nothing to tune.

Post-sequence verification, all run on the packaged copy:
`PRAGMA integrity_check` → `ok` · `journal_mode` → `delete` · `user_version` →
`1` · `COUNT(*) FROM entries` → 58,793 · `COUNT(*) FROM senses` → 123,926 ·
`entries_fts MATCH 'Haus'` → 420 rows. **The FTS index survives VACUUM intact.**

### 4.2 Where the bytes are — and a surprise

`dbstat`, MiB, **after** packaging:

| Object | MiB | | Object | MiB |
|---|---|---|---|---|
| `senses` | 17.72 | | `idx_word_forms_norm` | 3.03 |
| `phrases` | 9.96 | | `sqlite_autoindex_entries_1` | 1.72 |
| **`entries_fts_data`** | **9.36** | | `idx_senses_entry` | 1.44 |
| `word_forms` | 8.12 | | `idx_phrases_entry` | 1.21 |
| `sqlite_autoindex_word_forms_1` | 5.04 | | `idx_entries_norm` | 1.10 |
| `entries` | 4.46 | | `entries_fts_docsize` | 0.68 |

**VACUUM grows the FTS index.** `entries_fts_data` goes 8.00 → 9.36 MiB and the
FTS total goes **8.74 → 10.10 MiB**, while `senses` shrinks 19.24 → 17.72 and the
file shrinks overall. `Claude.md`'s "the FTS index is 8.74 MiB of the total" is
therefore correct for the working database and **wrong for the shipped one**.
Nothing to act on — the file still gets smaller — but the figure in `Claude.md`
should say which state it describes.

Dropping `unmatched_enrichment` (1,024 rows of build scaffolding) was measured
rather than assumed: **67,440,640 B packaged / 24,498,247 B compressed**, i.e.
it saves **96 KiB in the APK**. Not worth a special case in the packaging script,
exactly as the previous draft concluded — now with the number behind it.

### 4.3 APK and device storage

- **APK, MEASURED 2026-09-19 by building it — not estimated.**

  | Variant | Bytes | MiB |
  |---|---|---|
  | debug (unminified) | 42,608,867 | 40.63 |
  | **release (R8 + resource shrinking)** | **26,983,506** | **25.73** |

  Inside the release APK: the dictionary asset is **24,749,276 B (23.60 MiB)**
  deflated, and **everything else is 2,198,181 B (2.10 MiB)** — Compose, Hilt,
  Room, Navigation, DataStore and three native libraries, after R8.

  **This section previously estimated 4–8 MiB of framework and a 28–32 MiB
  APK. Both were too high**; R8 is considerably more effective than assumed.
  The real figure is 25.73 MiB, of which 92% is the dictionary.
- **First run must extract.** SQLite cannot open a deflated asset in place, so
  the 64.69 MiB file is streamed to app-private storage.
- **Peak transient cost ≈ APK + 64.69 MiB ≈ 93–100 MiB.** Steady state is the
  same, because the APK is not deleted after install.
- **Extraction time on device is `[unverified]`.** A host-side copy measured
  0.04 s but that is page-cache-warm and meaningless as a proxy. The S25 Ultra's
  UFS 4.0 makes low single-digit seconds plausible; measure it and show it on
  the Diagnostics screen.
- **Extraction needs an integrity gate**, not just a copy. After streaming: run
  `PRAGMA quick_check`, assert `COUNT(*) FROM entries = 58,793`, and only then
  write the completion marker. A truncated copy that is never checked is the
  classic sideload failure, and with no logcat it would present to the user as
  an inexplicably empty dictionary with no way to diagnose it.
- **Do not mark the asset `noCompress`.** Measured, it would add **41.23 MiB**
  to the APK to save one stream-decompression, once, on first launch.

✅ Section 4 — evidence: `stat -f '%z'` before and after; the four-statement packaging sequence run on a scratchpad copy; `zip -0/-6/-9`; `dbstat` aggregation pre- and post-VACUUM; post-VACUUM `integrity_check`, `journal_mode`, `user_version`, row counts and FTS `MATCH`; `DROP TABLE unmatched_enrichment; VACUUM` measured separately.

---

## 5. Compatibility — FTS5 availability, the top technical risk

### 5.1 What the risk actually is

FTS5 is a **compile-time** option in SQLite. Android's system SQLite is whatever
the OEM shipped, and this project's index is **contentless**
(`CREATE VIRTUAL TABLE entries_fts USING fts5(headword, headword_norm,
definitions, content='')`) — a narrower code path than ordinary FTS5. Two
independent failure modes: FTS5 absent entirely, or present but rejecting
contentless tables. Neither is observable from this machine
(`adb devices` reports **no device attached**), so both stay `[unverified]`.

The risk is not that FTS5 fails. It is that **it fails in Phase 5, after search
has been designed around it**, and the fallback then costs a redesign rather than
a substitution.

### 5.2 De-risk by removing the dependency, not by testing it

`Claude.md`'s spike asks "does the device's SQLite have FTS5?" — a question whose
"no" answer arrives late and expensively. Invert it: **bundle SQLite**, and the
device's build becomes irrelevant.

**Verified this session:** `androidx.sqlite:sqlite-bundled` exists on Google
Maven with a current stable of **2.7.1** (2.8.0-alpha01 also published), and
ships a real Android target, `sqlite-bundled-android`, at the same versions.
This closes the previous draft's largest `[unverified]` — the artifact is real
and resolvable.

**RESOLVED 2026-09-19 — FTS5 is compiled in.** `sqlite-bundled-android:2.7.1`
was downloaded from Google Maven and its `jni/arm64-v8a/libsqliteJni.so`
inspected directly. The binary's embedded compile options include:

```
ENABLE_FTS3  ENABLE_FTS3_PARENTHESIS  ENABLE_FTS4  ENABLE_FTS5
ENABLE_RTREE  ENABLE_STAT4  ENABLE_MATH_FUNCTIONS  ENABLE_COLUMN_METADATA
THREADSAFE=2  COMPILER=clang-19.1.4
```

`bm25`, `snippet` and `highlight` are all present as symbols, and the bundled
engine is **SQLite 3.50.1** (source id dated 2025-06-06). Two consequences:

- **The project's largest technical risk is closed at build time**, without a
  device, exactly as this section argued it should be. Search can be designed
  on FTS5 with confidence, and §5.4's fallback moves from "likely needed" to
  "contingency only".
- 3.50.1 is well above the 3.35 that `MATERIALIZED` requires, so §3.4's
  one-query alternative **would** work if bundled SQLite is adopted. That
  removes argument 1 of the three given there for keeping ADR-002's two-step.
  Arguments 2 and 3 (testability; 1.74 ms vs 0.75 ms is imperceptible) stand,
  so the recommendation does not change — but it now rests on two legs, not
  three.

**Measured APK cost of bundling**, deflated, from the same AAR:

| ABI | raw | deflated |
|---|---|---|
| **arm64-v8a** (the only one to ship) | 1,281,456 | **642,192 B — 0.61 MiB** |
| armeabi-v7a | 1,254,892 | 622,744 |
| x86 / x86_64 | 1,140,764 / 1,189,688 | 631,501 / 622,917 |

0.61 MiB is far below this section's earlier 1–3 MiB guess. At that price,
bundling is not a trade-off — take it.

The original verification recipe, kept because it is how the above was produced
and how to re-check it on a version bump:

```bash
# build-time, no device: inspect the published AAR's native library
curl -sO https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled-android/2.7.1/sqlite-bundled-android-2.7.1.aar
unzip -o sqlite-bundled-android-2.7.1.aar 'jni/arm64-v8a/*' && strings jni/arm64-v8a/*.so | grep -i fts5
```

```sql
-- run-time, on device, surfaced on the Diagnostics screen
SELECT sqlite_version();
SELECT * FROM pragma_compile_options() WHERE compile_options LIKE '%FTS5%';
```

The first is decisive and needs no device, which is the point: **the answer
should arrive at build time, not at install time.** Cost of bundling: one extra
dependency and a native library for one ABI, `[unverified — measure the APK
delta at Phase 3]`. Both are cheap next to redesigning search after Phase 5.

### 5.3 Spike scope (Gate 0.2) — three questions

Run as a throwaway project, deleted afterwards. Do not let it grow into Phase 3.

1. **Does `androidx.sqlite:sqlite-bundled:2.7.1` resolve, link for `arm64-v8a`,
   and report `fts5` in `PRAGMA compile_options`?** If yes, questions 2 and 3
   are answered by construction and this risk is closed at build time.
2. **Does the device's system SQLite also have it?** Report `sqlite_version()`
   and `compile_options` on Diagnostics regardless — it is free, and if the
   system build is adequate the bundled dependency can be dropped later.
   Also record whether the version is ≥ 3.35, which is what §3.4's
   `MATERIALIZED` alternative would need.
3. **Does Room tolerate the asset?** Two known traps:
   - **`PRAGMA user_version` is 0** (measured) and there is **no
     `room_master_table`** (measured). `@Database(version = 1)` against a
     `user_version = 0` asset is expected to demand a 0→1 migration and fail
     `[unverified — observe it, do not assume it]`. Fix: `PRAGMA user_version=1`
     in the packaging step, already folded into §4.1.
   - Room validates declared entities only; the four FTS shadow tables
     (`entries_fts_data`, `_idx`, `_docsize`, `_config`) are undeclared and
     expected to be ignored `[unverified]`. Column definitions must match
     exactly, including `NOT NULL DEFAULT 0` on `homonym_index`,
     `is_core_vocab`, `is_suppressed` and `is_label`, and **nullable**
     `is_true_homonym` (measured: `PRAGMA table_info` shows notnull=0, no
     default). An entity declaring `is_true_homonym: Int` rather than `Int?`
     will fail validation.

**Spike acceptance (binary)**
- [ ] `strings` on the bundled `.so` either shows fts5 symbols or does not —
      recorded either way, before any device is involved.
- [ ] On device, Diagnostics-style output shows `sqlite_version()` and whether
      `ENABLE_FTS5` is in `compile_options`.
- [ ] `SELECT rowid FROM entries_fts WHERE entries_fts MATCH 'haus*' ORDER BY
      bm25(entries_fts,20.0,20.0,1.0) LIMIT 60` returns **60 rows** on device.
- [ ] A written one-paragraph verdict: Room or raw SQLite for the dictionary;
      bundled or system SQLite. Recorded in `Claude.md`.

### 5.4 Fallback if FTS5 is genuinely unavailable

Not a redesign — a degraded search path, and the measurements for it are already
done (§3.3):

- **Prefix search by range scan or `GLOB`, never `LIKE`.** Measured on identical
  90-row results: `GLOB 'haus*'` **0.03 ms**, explicit range **0.02 ms**,
  `LIKE 'haus%'` **3.11 ms** with a full `SCAN`. `GLOB` is case-sensitive and so
  can use `idx_entries_norm`; `LIKE` cannot.
- **What is lost:** full-text search over definitions. For a dictionary,
  headword-prefix search covers the dominant use — the user types a word they
  read. Definition search becomes a Phase 8 nicety rather than a core feature.
- **What is also lost:** diacritic folding, which FTS5 gives free (§3.4).
  `headword_norm` preserves umlauts, so a fallback needs an explicit
  umlaut-folded column or a second query per umlaut variant. Budget for it.
- **Cost if taken: ~1 session, contained entirely in `:core:data`.** Defensible
  because the query-plan work is already done — this is a known substitution,
  not a discovery.

✅ Section 5 — evidence: `adb devices` (none attached); Google Maven `group-index.xml` for `androidx.sqlite` listing `sqlite-bundled` and `sqlite-bundled-android` through 2.7.1/2.8.0-alpha01; `PRAGMA user_version`=0; `sqlite_master` showing no `room_master_table` and the four FTS shadow tables; `PRAGMA table_info(entries)` nullability; `GLOB`/range/`LIKE` plans and timings; `entries_fts` DDL.

---

## 6. Testing

### 6.1 The blocker: sideload vs. USB

`Claude.md` says USB debugging "stays on during development"; the task brief says
deployment is "sideloaded APK, not USB debugging". These are not actually in
conflict — they describe different things — but the plan needs the distinction
stated, because it decides whether an instrumented tier exists:

- **Sideloading is the distribution mechanism.** It does not change.
- **USB debugging is a development capability.** `adb` is installed and runs
  (37.0.1); it currently reports no device attached.

If USB is available, the instrumented tier below is live. If it is genuinely
off the table, then Compose UI tests, the spike's on-device assertions,
back-stack depth tests and all performance measurement must move **into the
app** as a debug-build self-test screen that runs the assertions and renders
pass/fail. That is strictly worse than instrumentation and roughly doubles the
cost of the device tier.

**Recommendation: keep USB debugging on for development.** This agrees with
`Claude.md` and costs nothing. The Diagnostics screen is worth building either
way — it is the only channel that survives into normal sideloaded use.

### 6.2 What runs where

**JVM / CI — no device, no emulator.** Use the `xerial` JDBC SQLite driver,
whose bundled build includes FTS5, so SQL contracts are testable on the desktop.

*Data-contract tests against the real `dictionary.db` — the highest-value tier
and the cheapest to write:*
- `(headword, homonym_index, source)` is unique — **0 duplicate groups**.
- `searchable_entries` excludes all **434** suppressed rows; count is **58,359**.
- `display_senses` excludes all **3,274** label senses; count is **120,652**.
- `resolvable_forms` excludes the **972** forms on suppressed entries (once
  §3.2 is approved).
- Weighted bm25 ranks `Haus` first; unweighted does not.
- The grouped bm25 query still raises — a **canary**, not a requirement. If a
  future SQLite allows it, §3.4's recommendation should be revisited.
- `meta.build_id` exists and `user_version = 1` on the packaged file.

*Pure Kotlin unit tests:*
- `normalizeHeadword()` parity with `normalize.py` over the **8** `__main__`
  cases and the 10 `RULE2_GOLDEN` forms. This is the load-bearing contract —
  `Claude.md` says a change there invalidates every merge — so parity between
  the Python and Kotlin implementations deserves the most thorough test in the
  suite, including umlauts, `ß`, the star characters (`★ ♦ *`), and the kept
  `-` and `/`.
- `WordResolver` ranking against a fake data source: `lief`→`laufen` first out
  of 30, `ging`→`gehen` first out of 82.
- The grouping fold and over-fetch factor from ADR-002.
- Stable-key re-resolution including the unresolved path and its user report.

*Python:* extend `validate_db.py` with the new invariants (views exist,
`meta.build_id` present, `user_version=1`, stable key unique, no
`resolvable_forms` row targets a suppressed entry). It is already the data gate
and exits 0 today (**0 fail, 7 warn, 7 info**, verified this session); adding to
it beats writing a parallel gate in Kotlin.

**On device (instrumented), assuming §6.1 resolves to "USB available":**
- FTS5 / SQLite compile options — the only place this can be answered.
- Asset extraction: timing, integrity, idempotence on second launch.
- **Rule 1:** render an entry, walk the `AnnotatedString`, assert every
  whitespace-delimited German token carries a click annotation.
- **Rule 2:** the 10 `RULE2_GOLDEN` forms asserting **rank 1**, not membership.
  This is strictly stronger than `validate_db.py::check_rule2`, which tests
  `want in hits`.
- **Rule 3:** push 50 entries deep, pop all 50, assert the start destination;
  repeat across a process-death restore (the case Navigation Compose actually
  gets wrong).
- Performance: search p95, entry-open p95, cold start.

### 6.3 What is not worth testing

- **Compose screenshot / pixel tests.** High maintenance, one device, one user.
- **Hilt graph construction.** A failure is a build error or an immediate crash.
- **Generated Room DAOs for trivial CRUD.** That tests the generator.
- **Anything `validate_db.py` already baselines.** The 7 WARN baselines are the
  data gate; duplicating them in Kotlin creates two places to update.
- **The parsers.** Out of scope for Phases 3–8 and protected by the re-parse
  cascade rule.

Concretely: roughly **25 JVM tests and 12 instrumented tests**. That is the whole
strategy. A personal single-user app does not need more, and the JVM
data-contract tier is precisely where the defects this project has actually
suffered — the 30% `is_core_vocab` gap, the non-unique stable key — would have
been caught.

✅ Section 6 — evidence: `adb version` / `adb devices`; `validate_db.py` run (0 fail, 7 warn, 7 info, exit 0) and its `RULE2_GOLDEN` list and `check_rule2` membership semantics; suppressed=434 / visible=58,359; is_label=3,274 / visible senses=120,652; 972 forms on suppressed entries; `normalize.py` `__main__` (8 cases) and `_STRIP_CHARS`; bm25 experiments from §3.4.

---

## 7. Custom skills — author none

Assessed against what a skill is for: a repeatable procedure whose steps are easy
to get wrong and which is performed more than a handful of times.

| Candidate | Verdict |
|---|---|
| "Room + large read-only asset" | **No.** One-time setup, done once in Phase 3. A skill would be written once and used once; its content belongs in the Phase 3 acceptance criteria above. |
| "SQLite FTS5 on Android" | **No.** This project's FTS5 knowledge is four specific facts — weighted bm25, the bm25 direct-`FROM` restriction, the `MATERIALIZED` escape hatch, diacritic folding — all recorded in ADR-002 and §3.4. Prose in an ADR beats a skill nobody invokes. |
| "Package `dictionary.db` for shipping" | **No — write a script.** Checkpoint → `journal_mode=DELETE` → `user_version=1` → `VACUUM` → `integrity_check` → assert 58,793 rows → copy to `assets/`. Fully deterministic, so it should be `package_db.sh` gated by `validate_db.py --shipping`. A script fails loudly in CI; a skill relies on someone remembering to invoke it. |
| Compose screen scaffolding | **No.** `.claude/agents/android-developer.md` already carries the conventions — Lora 32sp headwords, Inter body, `#1A56A0`, IO dispatcher, the five-step lookup, "missing data = section hidden". |

**Recommendation: author no custom skills.** The registry search finding nothing
is not evidence of a gap — it is consistent with these being ordinary,
well-trodden Android tasks whose project-specific parts are already captured in
`Claude.md`, the three ADRs and the agent definition. The one genuinely
repeatable procedure is packaging, and it should be code, because code can be
gated by `validate_db.py --shipping`, which already exists
(`check_shippable`, and it currently WARNs on WAL exactly as designed).

✅ Section 7 — evidence: full text of `.claude/agents/android-developer.md`; `validate_db.py::check_shippable` and its live WARN output; the packaging sequence measured in §4.1; ADR-002 plus the §3.4 experiments.

---

## 8. Agents

### 8.1 What exists

Four definitions in `.claude/agents/`: `langenscheidt-parser`, `pons-parser`,
`duden-parser`, `android-developer`.

The three parser agents are **idle for Phases 3–8** and should stay defined, not
deleted. They become relevant only for an anchor re-parse round, and when that
happens they must run **strictly in sequence** — `Claude.md`'s cascade rule means
`entries` cascades `ON DELETE` to senses, word_forms, relations and phrases, so
parallelising them would destroy enrichment. **Never delegate them concurrently.**

`android-developer` needed three edits before its first Phase 3 task.
**All three were applied on 2026-10-03.**

1. ~~It says **"Room 2.6+ (FTS5)"**.~~ **DONE.** Doubly wrong by the end: Room
   is not used for the dictionary at all, and Room has no FTS5 support in any
   version (`@Fts3` and `@Fts4` only). Replaced with the resolved data-layer
   policy plus the verified build matrix.
2. ~~It says **"Android 14"**.~~ **DONE.** The version claim is removed; the
   agent is told to surface `Build.VERSION` on the Diagnostics screen rather
   than assume one. Still `[unverified — no device attached]`.
3. It carries **no key policy**. Add verbatim: *user data references the
   dictionary by `(headword, homonym_index, source)`; `entry_id` is a nullable
   cache only, invalidated when `meta.build_id` changes.* Without this line an
   agent will write `entry_id` into a Room entity on its first task — the exact
   failure ADR-001 exists to prevent.

A fourth edit is worth considering: add *"query the views
(`searchable_entries`, `display_senses`, `resolvable_forms`), never the raw
tables"*, which is ADR-003's Action Item 3 applied to the agent rather than only
to `Claude.md`.

### 8.2 Where delegation pays

| Workstream | Recommendation |
|---|---|
| Gate 0 | **Single session.** Every item feeds the next, and a subagent would spend its context re-deriving what this session established. |
| Phase 3 foundation | **Single session** with `android-developer`. One coherent skeleton; splitting it creates merge conflicts in Gradle and Hilt wiring, which is the worst kind. |
| Phase 4 `GermanWordText` | **Single session.** `Claude.md` says build it first and test it completely; it is the spine of Rules 1 and 2. |
| Phase 5 Search + Entry Detail | **Two sessions, sequential.** Entry Detail is where search results land, so it needs search's contract first. |
| **Phase 6** | **The one place parallel agents pay.** Bookmarks, Flashcards, History and Settings are genuinely independent: separate Room tables, separate screens, one shared navigation contract already fixed in Phase 3. Two or three `android-developer` instances, one feature each, is defensible here — and nowhere earlier. |
| Phase 7–8 | **Single session.** Backup/restore touches every table; polish is cross-cutting by definition. |

**The honest summary: delegation is worth it exactly once, at Phase 6.**
Everything before it is a single dependency chain where a second agent would burn
its context rediscovering what the first one already knows. Phases 3–5 are not
large enough to pay that cost.

✅ Section 8 — evidence: `ls .claude/agents/`; full text of `android-developer.md`; `Claude.md` re-parse ordering trap and the "build GermanWordText FIRST" instruction; `schema.sql` `ON DELETE CASCADE` declarations; Google Maven Room versions; `adb devices` (no device, so OS version unverifiable).

---

## 9. Review pass — what this draft changed

Re-read once against the four required checks. Six substantive changes resulted.

**Does any phase depend on something a later phase produces?**
One found and fixed, one deliberately kept. *Fixed:* predictive back was listed
wholly in Phase 8, but the navigation structure it needs is written in Phase 3 —
split, with only the animation left in Phase 8. *Kept deliberately:* §3.2's
`resolvable_forms` view is Gate 0 work whose motivating defect is a Phase 4
concern. That is the right order — the view must exist before the DAOs that
query it, which is ADR-003's whole argument.

**Does any step assume a fact not verified with a tool?**
Four assertions from the previous draft were removed after measurement
contradicted them: the 21 ms core-vocab timing (really 4.01 ms, which withdrew a
proposed index), the claim that tapping `bekam` resolves to nothing (it returns
23 rows), the claim that `androidx.sqlite:sqlite-bundled` might not resolve (it
exists, stable 2.7.1), and the count of `normalize.py` test cases (8, not 10).
The `Ohr`/`Öhr` defect was also re-measured and downgraded. Everything still
unverifiable from this machine — device SQLite, whether the bundled `.so` has
FTS5, Room's exact `user_version` behaviour, AGP/JDK-25 compatibility, APK
framework overhead, extraction time, the S25 Ultra's OS version — is marked
`[unverified]` and has a named place where it gets measured.

**Does anything conflict with a recorded decision?**
Two conflicts and one extension, all declared rather than silently applied.

1. **ADR-002's Context is factually wrong** (§3.4). It states bm25 fails through
   a CTE or subquery; a bare CTE works, and `WITH … AS MATERIALIZED` + join +
   `GROUP BY` returns grouped ranked rows in 1.74 ms. This session
   **recommends keeping ADR-002's Decision** — the version dependency on SQLite
   3.35+ is a bad trade against the very risk §5 exists to remove, and the ADR's
   testability argument is untouched — but its Context should be amended and a
   fourth Option recorded and rejected on stated grounds. Nothing was edited.
2. **USB vs. sideload** (§6.1). `Claude.md` and the task brief appear to
   disagree. Resolved by distinguishing distribution from development capability
   rather than by overriding either; the recommendation agrees with `Claude.md`.
   Still a decision for the user.
3. **`resolvable_forms` is a new view ADR-003 did not specify** (§3.2). Argued
   as an extension in that ADR's own spirit — 972 measured rows expose the same
   class of failure through `word_forms` — but it is genuinely new, so it is
   proposed, not applied, and needs the same approval the other two views got.

No decision in `Claude.md` is revisited. Decisions 1, 3 and 4 are re-verified and
confirmed (PONS senses at 74,095 vs Langenscheidt's 49,831; `Atlas` at 6 entries
and `Bank` at 2; weighted bm25 ranking `Haus` first). Decision 2's `entry_id`
clause was already superseded by ADR-001, which this plan implements rather than
reopens.

**Are the estimates defensible or padded?**
Gate 0 totals **2.25–2.75 sessions**, down from the previous draft's 2.5–3.5,
because two of its five items turned out to be already-made decisions needing
implementation rather than deliberation. The spike remains the only item with a
real range (1–1.5 sessions) and that range reflects genuine unknowns. Per-phase
effort beyond Gate 0 is **deliberately not estimated**: with FTS5 open and the
test tier undecided, Phase 5's cost could vary by a factor of two and a number
written today would be invented. The one estimate carried through is the FTS5
fallback at ~1 session, defensible because §5.4's query-plan work is already
done — it is a known substitution, not a discovery. One proposed index was
**withdrawn** on measurement, which is the direction this review is supposed to
push.

---

## First five actions, in order

> **Actions 1–3 are complete as of 2026-09-19** — see the Implementation log at
> the top of this document. They are kept below as the record of what was done.
> Actions 4 and 5 are the live ones.

1. **Implement the three accepted ADRs in the pipeline.** Add
   `searchable_entries` and `display_senses` (ADR-003 AI 1–2) and `meta(key,
   value)` with a `build_id` (ADR-001 AI 1) to `schema.sql` **and** to
   `phase2_cleanup.py` so the existing database gains them without a re-parse.
   Fold `is_suppressed`, `is_label` and the live position of `is_true_homonym`
   into `schema.sql`. Decide on `resolvable_forms` (§3.2) at the same time.
   Re-run `phase2_cleanup.py` then `validate_db.py`; it must still exit 0.
   *No parser runs. This does not touch the 45-minute cascade.*

2. **Write `package_db.sh`** (§4.1, §7): `wal_checkpoint(TRUNCATE)` →
   `journal_mode=DELETE` → `user_version=1` → `VACUUM` → `integrity_check` →
   assert `entries` = 58,793 → copy to `assets/`. Gate it behind
   `validate_db.py --shipping`. Expected output, measured:
   **67,829,760 bytes raw, 24,596,952 compressed.**

3. **Answer the bundled-SQLite question at build time, before any device.**
   Download `sqlite-bundled-android-2.7.1.aar` from Google Maven and run
   `strings` on `jni/arm64-v8a/*.so` for fts5 symbols (§5.2). This is the single
   highest-value hour in the plan: it either closes the project's largest
   technical risk outright or tells you to budget §5.4, and it needs no device,
   no Gradle and no JDK.

4. **Sort the JDK and run the first Gradle sync** (§1.4). `~/.gradle` does not
   exist, so nothing about AGP-on-JDK-25 is known. Either point Gradle at
   Studio's bundled OpenJDK 25.0.3 with AGP 9.4.1, or install Temurin 21.
   Verify with `./gradlew --version` in a throwaway project. This is also
   step 1 of the Gate 0.2 spike.

5. **Decide USB debugging** (§6.1). If yes, the instrumented tier in §6.2 is
   live as written. If no, budget the in-app self-test screen instead and record
   that decision here, because it roughly doubles the device-tier cost.

Fold the §0 corrections into `Claude.md` alongside action 1 — the project's own
rule is that a baseline is lowered in the same commit as the fix, and the same
logic applies to a stale fact.
