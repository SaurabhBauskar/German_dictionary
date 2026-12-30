# German Dictionary App — Project Memory

**Session start: read `README.md` first.** Its "Where we left off" and "Open points"
say what is done and what is next. Update both at the end of every session.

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
Python parsing → SQLite (dictionary.db) → Android (Kotlin, Compose, Hilt)
`dictionary.db` is read with raw `androidx.sqlite`; Room is used ONLY for
`userdata.db`. See Decision 2.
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
**The first working lookup runs end to end (2026-12-26, emulator only).** First
launch copies the dictionary out of the APK, typing `lief` offers `laufen`, the
entry opens, tapped words navigate, and Diagnostics shows facts, log and the last
crash. Bookmarks work on `userdata.db` since 2026-12-27 (`UserData.kt`,
`BookmarksScreen.kt`). Left in Phase 3: a properly signed release on the phone.
This slice reached into Phases 4-5 because Rule 1 leaves no way to show an entry
without tappable words. The entry screen also shows synonyms, opposites, idioms,
sentence patterns and phrases (`DictionaryDataSource.extras`). The search speed
target is still unmeasured.
**Gate 0 is COMPLETE.** The project builds: `./gradlew :app:assembleDebug`.

### Current DB state (validated, `validate_db.py` exits 0)
58,793 entries (32,224 Langenscheidt + 26,569 PONS)
**123,926 senses** (49,831 Langenscheidt + 74,095 PONS) | 160,001 word_forms
9,540 relations | 103,376 phrases (87,090 colloc / 12,088 valency / 4,198 idiom)
5,118 core-vocab | 1,142 `is_true_homonym` | 3,274 senses flagged `is_label`

Senses grew 80,716 → 123,926 when PONS definitions were kept on matched
entries (decision 1 below). The estimate going in was ~109,000; the real
figure is higher because matched headwords are the COMMON words and average
1.78 PONS senses, while PONS-only entries are rare compounds averaging 1.16.

Full plan: **`docs/PLAN-phases-3-8.md`** — phase-by-phase deliverables,
dependencies, risks and binary acceptance criteria. The next steps below are
its Gate 0.

### Resume here — next steps in order
1. ~~Finish the Android SDK install.~~ **DONE** — `platforms/android-35` is
   installed (alongside `android-37.0`). Note `cmdline-tools` is absent, so
   `sdkmanager` is unavailable; add SDK components through the Studio GUI.
   `build-tools` has only `36.0.0`.
2. ~~Install/choose a JDK.~~ **DONE — nothing installed, and AGP ACCEPTS
   JDK 25 (verified 2026-09-19 by an actual build, not a sync).** There was no system
   Java (`/usr/bin/java` is the macOS stub, and
   `/Library/Java/JavaVirtualMachines` was empty), but Studio's bundled
   OpenJDK **25.0.3** compiles and runs fine; it was simply invisible to the
   shell. `~/.zshrc` now exports `JAVA_HOME` (Studio's JBR), `ANDROID_HOME`
   and `platform-tools` on `PATH`; original backed up to `~/.zshrc.bak`.
   Verified in a fresh interactive zsh: `java -version` → 25.0.3,
   `adb version` → 1.0.41.
   **RESOLVED.** `:app:assembleDebug` and `:app:assembleRelease` both
   succeed on Gradle 9.7.1 with Studio's JDK 25.0.3. Temurin 21 is NOT needed.
   Gradle's own compatibility table confirms JDK 25 requires Gradle >= 9.1.0,
   which 9.7.1 satisfies.
3. ~~**Room/FTS5 spike**~~ — **the FTS5 half is CLOSED, 2026-09-19.**
   `androidx.sqlite:sqlite-bundled-android:2.7.1` was downloaded from Google
   Maven and its `jni/arm64-v8a/libsqliteJni.so` inspected: the embedded
   compile options include **`ENABLE_FTS5`** (plus FTS3/FTS4/RTREE/STAT4), the
   `bm25`, `snippet` and `highlight` symbols are present, and the engine is
   **SQLite 3.50.1**. Bundling therefore makes the device's own SQLite
   irrelevant, and costs **0.61 MiB** deflated for arm64-v8a alone — measured,
   not estimated.
   **The Room half is now CLOSED too, 2026-10-03.** It did NOT need a device:
   Room 2.7+ is Kotlin Multiplatform and runs on plain JVM with
   `androidx.sqlite:sqlite-bundled-jvm`, which ships
   `natives/osx_arm64/libsqliteJni.dylib`. An earlier claim in this project
   that the question required the phone was wrong — schema validation is
   library behaviour, not hardware behaviour. See `RoomSchemaSpikeTest`
   (4 tests, green) and "The Room decision" below.
4. Phase 3 proper, then Phase 4 (`GermanWordText`).

**Deployment:** the app is *installed* as a sideloaded APK — that is the
delivery mechanism and it does not change. **USB debugging is separate and
stays on during development**: without it there is no logcat, no instrumented
tests, and no on-device performance measurement, so a crash becomes
unreportable. `adb` is already present at
`~/Library/Android/sdk/platform-tools/adb` (37.0.1).

**Emulator is the development device (decided 2026-12-26; supersedes "skip the
emulator").** The phone will not be connected during development. AVD
`S25_Ultra_API37`: Android 17 (API 37.0, google_apis, arm64-v8a), 1080x2340 at
450 dpi. Config asks for 2 GB RAM but the emulator allocates 4 GB; on this 8 GB
Mac run one at a time, headless, and stop it when done:
`~/Library/Android/sdk/emulator/emulator -avd S25_Ultra_API37 -no-window -no-audio -no-metrics`
/ `adb emu kill`. It cannot judge S25 speed, One UI behaviour or the S Pen;
check those on the real phone at milestones.
Build the on-screen Diagnostics page anyway, for when the cable is not around.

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
- **defect 6** 434 malformed headwords flagged `is_suppressed`, excluded from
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
- **`phrases.sense_context` was off by one at every sense boundary — FIXED
  2026-12-27** in `extract_phrases()`; `test_parse_duden.py` pins it. Three
  related faults went with it: a definition containing `;` lost its first half, a
  new sense printed without a definition inherited the previous one, and the full
  stop in `bes.` / `jmdm.` / `o. ä.` cut definitions in two. 489 half-definitions
  stopped being stored as phrases. NULL (6,026 collocations) means "no meaning
  known"; the app lists those first, without a heading. In a seeded sample of 45,
  about 40 labels were right. What is left is lost punctuation in the scan.
- **A Duden-only re-run is safe and takes 25 seconds**, not 45 minutes: the
  unchanged parser reproduced every table row for row. `phrases` has no children
  and `phase2_cleanup.py` does not touch it. Work on a copy, then run
  `package_db.sh`.
- **Glued idioms**, a few hundred rows, where OCR lost the bullet and two
  idioms merged. Detectable by `)` followed by `(ugs.:)` mid-text — fixable by
  transformation, no re-parse needed.
- `pos_null` 4,480 · `dead_keys` 595 (multiword lemmas, correct as they stand)
  · `empty_entries` 8. None matter until the entry screen exists.
- **`senses.is_label`** flags 3,274 PONS grammar headers (`I. mit OBJ (haben)`,
  `Adj.`) that the splitter emitted as senses. Kept because they record real
  valency, but the entry screen MUST filter them or they render as numbered
  definitions beside genuine ones.
- `fix_hyphen_breaks` rejoined 651 of ~1,992 broken line-hyphens. The rest are
  deliberately left: joining across a coordinator would turn
  `Gewürz- und Heilpflanze` into `Gewürzund`, and `schwarz- weiß` has a real
  hyphen. Under-fixing is the correct direction here.
- **689 misattributed genitives/plurals** (found 2026-10-10): lowercase-headword
  entries carrying a CAPITALISED genitive or plural — the conjunction `ehe`
  owns the genitive `Ehe`, the verb `abkommen` owns `Abkommens`. The parser
  attached the following noun's grammar block to the preceding lowercase
  homograph. Harmless for lookup (the noun entry still has its own forms), but
  it misled an early version of the resolver and will mislead any rule that
  trusts `form_type`. Fixable by transformation in `phase2_cleanup.py`.
  Detect with: `form_type IN ('genitive','plural')` on a lowercase headword
  with a capitalised `form`.
- `gut` and `Gut` both received the same 167 Duden phrases — Duden does not
  distinguish them and the parser attaches to both rather than guessing.

### Re-parse ordering trap
`entries` cascades ON DELETE to senses, word_forms, relations and phrases.
Re-running the Langenscheidt parser destroys ALL PONS and Duden enrichment
attached to anchor entries. Any anchor re-parse therefore forces the full
chain: **Langenscheidt → PONS → Duden → phase2_cleanup → validate_db**
(~45 min). Batch every parser-level fix into one round.

---

## Decisions made 2026-09-13 (do not silently revisit)

**1. PONS definitions are kept on matched entries.** When a PONS headword
matches a Langenscheidt entry, PONS's definition is now ALSO stored as a sense
with `source='pons'`, alongside Langenscheidt's. Previously it was discarded —
~28,000 definitions thrown away per run, an unsurfaced design error in the
original merge brief.
*Why:* PONS is a learner's dictionary and usually phrases things more simply.
A second phrasing of a hard word is the whole point for a learner.
*How to apply:* senses grow to ~109,000. The entry screen must render both
sources, labelled. PONS sense numbering restarts at 1 within PONS — `source`
is the separator, not the number. Never overwrite a Langenscheidt sense.

**2. Two databases, not one — and two different access layers.**
- `dictionary.db` — read-only, ships as an APK asset, never written at runtime.
  **Accessed with raw SQLite through `androidx.sqlite`'s bundled driver, NOT
  Room** (resolved 2026-10-03; see below).
- `userdata.db` — small **Room** database for bookmarks, flashcards, history,
  settings and progress. ~~References the dictionary by `entry_id` only.~~
  **Superseded by ADR-001:** user data references the dictionary by the stable
  key `(headword, homonym_index, source)`; no `entry_id` is stored (Amendment 2).
  Entry ids are rowids and are reassigned on every rebuild — measured, the old
  and current builds share **zero** ids.
*Why two files:* Phase 7 backup would otherwise drag 67MB of static dictionary
along to save a few KB, and a future dictionary rebuild would wipe user data.

**Room-vs-raw for the dictionary: RESOLVED 2026-10-03 — raw SQLite.**
This clause used to read "if Room rejects the FTS5 tables, use plain SQLite …
both paths are fine, so the spike chooses between them". The spike has now run
(`RoomSchemaSpikeTest`, 4 tests, JVM only — it needed no device) and chose raw
SQLite. Four reasons, in order of weight:

1. **Room writes to the file.** With no `room_master_table` in the asset, Room
   reads it as a new database, runs `createAllTables()` and inserts its
   identity hash. Measured. That breaks the first bullet above — "never written
   at runtime" — which the whole two-file split exists to guarantee.
2. **Room's compile-time query verification is unavailable where it matters.**
   Room verifies every `@Query` against a schema rebuilt from declared
   entities, never the real file. There is no `@Fts5` annotation, so
   `entries_fts` can never be an entity, and `@DatabaseView` cannot be used
   either (Room emits `CREATE VIEW` without `IF NOT EXISTS` and the open fails
   on the view already present). Search and entry display would both run with
   `@SkipQueryVerification` — Room's biggest benefit switched off exactly where
   the queries are hardest.
3. **Room's remaining value does not apply.** Migrations, write codegen and
   observable queries are the reasons to use Room. The dictionary is read-only.
4. **The bundled driver already ships** for FTS5 (0.61 MiB, arm64-v8a). Using
   it directly is less machinery, not more.

*Correction to the original reasoning:* this decision's old *Why* predicted
that "Room would have to manage a file it cannot fully validate because of the
contentless FTS5 tables". That prediction was wrong — Room validates only its
declared entities and ignores the four shadow tables without complaint. The
real obstacles were the two above, neither of which was anticipated.

*How to apply:* `userdata.db` stays Room — it is written constantly, its schema
will migrate, and observable queries are what the bookmark and flashcard
screens want. The dictionary gets a hand-written data source over
`androidx.sqlite`, querying the ADR-003 views. `RoomSchemaSpikeTest` stays in
the tree as the regression guard if Room is ever reconsidered.

**3. Duplicate spellings are grouped at DISPLAY time, never merged in data.**
Search shows one row per spelling; tapping expands to each distinct meaning.
*Why:* the duplication is mostly real content, not noise. `Atlas` is 1
Langenscheidt entry + 5 genuine PONS homonyms (map book, the North African
range, a silk fabric, the Greek god, the first cervical vertebra). `Bank` is
legitimately two Langenscheidt entries. Only the first row of a group is a
true overlap — merging would delete real meanings to fix a display problem.
*How to apply:* Phase 5 UI work, `GROUP BY headword_norm`. Changes no data.

**4. Search must weight headword columns above definitions.**
Plain `MATCH 'Haus'` does NOT return `Haus` — the definitions column drowns it.
Fix is query-level, no schema change:
`ORDER BY bm25(entries_fts, 20.0, 20.0, 1.0)` — verified to put `Haus` first.
*Limit found 2026-10-10:* the weights hold for EXACT-term queries only. Under
the prefix query search-as-you-type actually sends (`"haus"*`), bm25 does not
put `Haus` in its top 6, nor `Tisch` for `"tisch"*` — so no re-ranking of its
output can recover the headword. `DictionaryDataSource.search` therefore runs
an indexed headword-prefix lane FIRST and uses FTS only for definition matches.
The weights are kept for that FTS lane; this decision is extended, not reversed.

## schema.sql drift — FIXED 2026-09-19
`schema.sql` now declares `is_suppressed`, `is_label` and `is_true_homonym`,
**at the end of their tables**, matching the ordinals the live database got
from `ALTER TABLE`. It also declares the `meta` table and all three views, so a
fresh `schema.sql` run produces a database the app can query.

`phase2_cleanup.py` still adds the same objects to existing databases, so
neither path needs the other and no re-parse is required to gain them.

## Query the views, not the raw tables (ADR-003)
`dictionary.db` now carries three views. Application code queries these;
`validate_db.py` and tooling keep using the raw tables, because counting
suppressed rows requires seeing them.

| View | Filters | Rows |
|---|---|---|
| `searchable_entries` | `is_suppressed = 0` | 58,359 |
| `display_senses` | `is_label = 0` | 120,652 |
| `resolvable_forms` | tap targets on unsuppressed entries | 159,029 |

`resolvable_forms` is an extension beyond ADR-003 as originally written: 972
`word_forms` rows point at suppressed entries, so a tap could navigate onto a
malformed headword while bypassing `searchable_entries` entirely. **ADR-003 was
amended on 2026-09-19 to record it**, and `DictionaryContractTest` fails if any
tap target reaches a suppressed entry.

## dictionary.db build identity (ADR-001)
`meta(key, value)` holds `build_id`, `built_at` and `schema_version`.
`build_id` is a sha256 prefix over the ordered `(id, headword, homonym_index,
source)` tuples — i.e. it fingerprints the id-to-stable-key mapping, which is
exactly what `userdata.db`'s cached `entry_id` values depend on. Content-derived
rather than a timestamp, so rebuilding identical data does NOT needlessly
invalidate the user's caches.

Current build: **`f7f73c683c87f260`**.

## The first-launch copy
The Gradle task `stageDictionaryAsset` writes `dictionary.sha256` beside the asset.
`DictionaryInstaller` hashes the bytes as it copies and writes its marker last. The
marker holds the FILE hash, not `build_id`: `build_id` covers entry keys only, so a
rebuild that only corrects definitions would otherwise never reach the phone.
The hash replaces the plan's `quick_check` + row count gate, which it subsumes.
Check free space BEFORE `mkdirs`: on a full disk `mkdirs` fails without a reason, and
the log cannot be written either (found on the emulator).

## How an entry looks
Modelled on the original Langenscheidt app, at the user's request (2026-12-28). Colours
have fixed meanings, set in `Theme.kt`: navy headwords, maroon sense numbers, teal idioms
and patterns, grey-blue banners. `EntryText.kt` decides how the parts run together and is
JVM-tested. Not possible from the current data: teal patterns inside Langenscheidt senses
(`parse_langenscheidt.py` drops the bold) and stress marks.

## Changing userdata.db
It holds what the user made, so it must survive every update. Raise the version, write
a `Migration`, and test it against `app/schemas/` (committed, one file per version).
Never use `fallbackToDestructiveMigration`: it deletes the user's data. Android backup
is off, so uninstalling the app loses bookmarks until Phase 7 adds an export.
Open it only through `openUserDatabase()`, which uses the bundled driver: Android's own
driver deletes a damaged file and starts an empty one (seen on the emulator). The
bundled driver throws `android.database.SQLException`, not `SQLiteException`, so catch
that. Every flow that reads it needs `.catch`, or a damaged file crashes the app.

## Packaging: run package_db.sh, do not do it by hand
`./package_db.sh [OUTPUT_DIR]` (default `dist/` — **not** `build/`, which is Gradle's) validates the source, copies
it, then checkpoints, sets `journal_mode=DELETE`, VACUUMs, sets
`user_version=1`, and re-validates the copy with `--shipping` plus ten
file-level assertions. Measured output: **67,842,048 B raw / 24,578,060 B
deflated (23.44 MiB)** — the APK asset cost.

`validate_db.py` now takes an optional path, which is what lets `--shipping`
be run against the packaged copy rather than the working database.

## Tests
`.venv/bin/python test_parse_duden.py` — 5 tests, no PDF or database needed.

`./gradlew test` — **63 JVM tests**, no device. Plus **11 emulator tests**
(`LookupTest`, and `BookmarksTest`, which empties the DEBUG app's bookmarks), including 12 taps deep, activity recreation, and unwinding every
step. On this 8 GB Mac build first, stop Gradle, then start the emulator:
`./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, `adb install -r` both
APKs, then `adb shell am instrument -w
com.langenscheidt.deen.debug.test/androidx.test.runner.AndroidJUnitRunner`.
If tests fail with `RootViewWithoutFocusException`, a "Pixel Launcher isn't responding"
dialog is covering the app: `adb shell am force-stop com.google.android.apps.nexuslauncher`,
press HOME, wait for the load to drop, and rerun.
To test the R8 build without the real key, sign a COPY of
`app-release-unsigned.apk` with `~/.android/debug.keystore`; never install that copy
on the phone, or the real release cannot replace it without an uninstall.

`./gradlew :core:dictionary:test` — 16 tests against the PACKAGED
`dist/dictionary.db` (what ships), through the real `DictionaryDataSource`:
all 10 RULE2_GOLDEN forms at **rank 1** (stronger than `validate_db.py`, which
checks membership) both lowercase and sentence-initial; capitalisation
choosing `Ehe` over `ehe`; prefix search putting `Haus` first; `Atlas` as one
group of six; FTS-only matches; FTS syntax treated as inert text; and a
SHA-256 check that using the data source never modifies the file. Four
mutations were run against the ranking — three caught, and the fourth exposed
a rule doing net harm, which was removed (see `DictionaryDataSource.resolve`).

The `:core:model` tier:

`./gradlew :core:model:test` — 20 tests. The important one is
`NormalizeParityTest.kotlinPortReproducesEveryStoredKey`: it replays all
**218,794** headwords and inflected forms out of `dictionary.db` and asserts
the Kotlin `normalizeHeadword()` reproduces every Python-produced key exactly.
Eight hand-written cases would not catch the porting mistake that matters —
Java's `\w` is ASCII-only, so a literal translation deletes every umlaut.
Verified by mutation: swapping in `[^\w/-]` fails the suite.

`DictionaryContractTest` asserts the invariants the app's queries depend on:
the ADR-001 stable key is unique, all three views exist and agree with the
flags they filter, no tap target reaches a suppressed entry, weighted bm25
ranks `Haus` first and unweighted does not, and the grouped-bm25 query still
raises (a canary — if it stops raising, ADR-002 Option D is available and
should be reconsidered deliberately).

The tests SKIP rather than fail when `dictionary.db` is absent, since it is
gitignored and regenerated by a 45-minute pipeline.

Deliberately not duplicated in Kotlin: the seven WARN baselines below.
`validate_db.py` owns them; asserting them twice creates two places to update.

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

## The Android build (Gate 0.3 — CLOSED 2026-09-19)

`./gradlew :app:assembleDebug` — green. Run it with Studio's JDK:
`export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`

**The toolchain matrix was found by building, not by reading docs.** Every line
below was an observed build failure. Full detail at the top of
`gradle/libs.versions.toml`; the short version:

- **AGP 8.x needs Gradle <= 9.5** — it uses `InternalProblems`, removed in
  Gradle 9.6.0.
- **Hilt 2.60.1 needs AGP >= 9.0.0** — so AGP 8 is ruled out entirely.
- **AGP 9 + the kotlin-android plugin is rejected** (`android.newDsl=true` is
  the default). The escapes are `builtInKotlin=true` or `newDsl=false`, and the
  latter is explicitly temporary, removed in AGP 10.
- **AGP 9's built-in Kotlin cannot run KSP 2.2.x**, and Room and Hilt are both
  KSP processors.
- **KSP 2.3.x (decoupled semver) DOES work with AGP 9's built-in Kotlin.**

So the only combination with no deprecated bypass is **AGP 9.4.1 + built-in
Kotlin (no kotlin-android plugin in `:app`) + KSP 2.3.12 + Hilt 2.60.1 +
Gradle 9.7.1 + JDK 25**. An earlier attempt pinned Kotlin 2.2.21 / KSP
2.2.21-2.0.5 as the "safe" choice; that was exactly backwards.

**compileSdk is 37, targetSdk stays 35.** Current AndroidX (core-ktx 1.18.0,
activity-compose 1.13.0, Compose BOM 2026.09.00) refuses to be consumed below
compileSdk 36. `android-36` is not installed and `cmdline-tools` is absent, so
`android-37.0` — a stable base SDK, Android 17, not a preview — is both the
available and the correct choice. compileSdk and targetSdk move independently.

### Measured APK sizes (built, not estimated)
| Variant | Bytes | MiB |
|---|---|---|
| debug (unminified, applicationId `...deen.debug`) | 42,608,867 | 40.63 |
| **release (R8 + resource shrinking, unsigned)** | **26,983,506** | **25.73** |

Inside the release APK: dictionary asset **24,749,276 B (23.60 MiB)** deflated,
**everything else 2,198,181 B (2.10 MiB)** — Compose, Hilt, Room, Navigation,
DataStore and three native libraries after R8. The plan had estimated 4-8 MiB
of framework; R8 is far more effective than that.

`lib/arm64-v8a/libsqliteJni.so` is in the APK at 1,281,456 bytes — bundled
SQLite 3.50.1 with FTS5. Only `arm64-v8a` is packaged.

The release APK is named `app-release-unsigned.apk` and will not install. That
is deliberate: no keystore is configured, and silently falling back to the
debug certificate is how the signature-mismatch trap gets set. See the keytool
command at the bottom of `app/build.gradle.kts`.

**Debug installs as a separate app** (`applicationIdSuffix = ".debug"`), so a
debug build can never force an uninstall of the release build and take
`userdata.db` with it.

## The Room decision (spike CLOSED 2026-10-03)

`Claude.md` Decision 2 said the spike should *choose* between Room and raw
SQLite for the dictionary, not pass or fail. Here is what it found.
`core/model/src/test/kotlin/.../RoomSchemaSpikeTest.kt` — 4 tests, green, JVM
only, no device or emulator.

**Room CAN open the packaged dictionary.** `@Database(version = 1)` accepts an
asset whose `user_version` is 1 without demanding a migration; `COUNT(*) FROM
entries` returns 58,793 through a Room DAO. The four undeclared FTS5 shadow
tables are ignored — Room validates only its declared entities — and
`entries_fts MATCH` with `bm25()` works, as do the ADR-003 views.

**But it needs three concessions, and the last two are the problem:**

1. **Entities must mirror SQLite's quirks, not Kotlin's instincts.** Two
   validation failures, each found by reading Room's own expected-vs-found diff:
   - `id` must be `Long?`, not `Long`. `id INTEGER PRIMARY KEY` is a rowid
     alias and `PRAGMA table_info` reports it NULLABLE. A non-null Kotlin
     primary key makes Room expect `NOT NULL` and validation fails on exactly
     one column. Fixing it on the entity is correct — adding `NOT NULL` to the
     column would mean recreating the table and a full 45-minute re-parse.
   - `@ForeignKey` must be declared on `senses` and `word_forms`, because the
     `ON DELETE CASCADE` in `schema.sql` is part of what Room validates.

2. **`@SkipQueryVerification` is mandatory for the queries that matter.** Room
   verifies every `@Query` at COMPILE time against a schema it reconstructs
   from the declared entities — it never looks at the real file. Room has
   `@Fts3` and `@Fts4` annotations and **no `@Fts5`**, so `entries_fts` can
   never be an entity. `@DatabaseView` does restore verification for the views
   and compiles — but it cannot open this database: Room's generated
   `createAllTables()` emits `CREATE TABLE IF NOT EXISTS` and
   `CREATE INDEX IF NOT EXISTS` but plain **`CREATE VIEW`**, so the open dies
   with ``view `searchable_entries` already exists``. Net: search and entry
   display, the two most important query families, run with Room's single
   biggest safety feature switched off.

3. **Room WRITES to the dictionary.** Because the asset has no
   `room_master_table`, Room reads it as a new database, runs
   `createAllTables()` and inserts its identity hash
   (`INSERT OR REPLACE INTO room_master_table ... VALUES(42, '<hash>')`).
   Measured: after one open, the file contains `room_master_table`. That
   directly contradicts Decision 2, which calls `dictionary.db` "read-only …
   **never written at runtime**".

### Recommendation: raw SQLite for the dictionary, Room for `userdata.db` only

This is Decision 2's stated fallback, and the evidence now supports it rather
than merely permitting it:

- The dictionary is **read-only**. Room's real value is migrations, write
  codegen and observable queries. None of the three applies.
- Room's compile-time verification is unavailable for FTS5 and unusable for
  the views, so the complexity is paid for and the safety is not received.
- Room mutates a file the project declares immutable.
- `androidx.sqlite`'s bundled driver is **already shipping** for FTS5, so
  using it directly is less machinery, not more.

`userdata.db` stays Room: it is written constantly, its schema will migrate,
and observable queries are exactly what bookmark and flashcard screens want.

**Written into Decision 2 on 2026-10-03.** The spike test stays either way: it
is the regression guard if Room is ever reconsidered.

## Android packaging notes
- **Measured 2026-09-16**, not estimated. `dictionary.db` as it sits:
  **70,471,680 B** (67.2 MiB, 17,205 pages × 4,096). After the packaging
  sequence below: **67,829,760 B** (64.69 MiB). Deflated as an APK asset:
  **24,597,171 B** (23.46 MiB). Peak device cost after first-run extraction
  ≈ 88 MiB (APK is not deleted). The FTS index is **8.74 MiB** of the total
  (`_data` 8.00 + `_docsize` 0.68 + `_idx` 0.07 + `_config`), not ~6MB.
  Largest objects: `senses` 19.24, `phrases` 9.93, `word_forms` 8.10 MiB.
- **`PRAGMA user_version` is 0** and there is no `room_master_table`. Set
  `user_version = 1` during packaging to match `@Database(version = 1)`, or
  Room is expected to demand a 0→1 migration and fail.
- **`bm25()` is only callable where the FTS5 table is the direct `FROM` source**
  of that query block. It fails through a join plus `GROUP BY`. It does **not**
  fail through a bare CTE, and `WITH … AS MATERIALIZED` works even through a
  join and a `GROUP BY` (20 grouped ranked rows, 1.74 ms) — the mechanism is
  SQLite flattening the CTE, not CTEs as such. Corrected 2026-09-19; the
  earlier note here and in ADR-002 said otherwise. Search is still two steps,
  but for the reasons in ADR-002 Option D, not because one query is impossible.
- **Packaging also sets `PRAGMA user_version = 1`.** `package_db.sh` does it;
  `validate_db.py --shipping` fails if it is not 1.
- **The FTS5 tokenizer folds diacritics**: `MATCH 'Läufer'` and `MATCH 'Laufer'`
  both return 20 rows. Umlaut-insensitive search is free, but `Ohr`/`Öhr` are
  indistinguishable in FTS — which interacts with the known anchor defect.
  `headword_norm` preserves umlauts; FTS does not.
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
`dictionary_pre_duden_fix.db` — state before the 2026-12-27 phrase-meaning fix.
`dictionary_pre_reparse.db` — state before the re-parse round. Safe to delete
once Phase 3 is underway. The project IS a git repo (since 2026-09-13).

Phase 4: GermanWordText composable ← BUILD THIS FIRST after Phase 3
Phase 5: Search + Entry Detail screens
Phase 6: Supporting features (Bookmarks, Flashcards, History, Settings)
Phase 7: Progress stats, Backup/Restore, S Pen support
Phase 8: Polish (accessibility, predictive back, performance)

---

# Coding guidelines

Source: https://github.com/multica-ai/andrej-karpathy-skills (CLAUDE.md).
Merged here rather than used as a replacement, per that file's own
instruction. Generic behavioural guidance — everything above this line is
project-specific and takes precedence where they disagree.

Behavioral guidelines to reduce common LLM coding mistakes. Merge with project-specific instructions as needed.

**Tradeoff:** These guidelines bias toward caution over speed. For trivial tasks, use judgment.

## 1. Think Before Coding

**Don't assume. Don't hide confusion. Surface tradeoffs.**

Before implementing:
- State your assumptions explicitly. If uncertain, ask.
- If multiple interpretations exist, present them - don't pick silently.
- If a simpler approach exists, say so. Push back when warranted.
- If something is unclear, stop. Name what's confusing. Ask.

## 2. Simplicity First

**Minimum code that solves the problem. Nothing speculative.**

- No features beyond what was asked.
- No abstractions for single-use code.
- No "flexibility" or "configurability" that wasn't requested.
- No error handling for impossible scenarios.
- If you write 200 lines and it could be 50, rewrite it.

Ask yourself: "Would a senior engineer say this is overcomplicated?" If yes, simplify.

## 3. Surgical Changes

**Touch only what you must. Clean up only your own mess.**

When editing existing code:
- Don't "improve" adjacent code, comments, or formatting.
- Don't refactor things that aren't broken.
- Match existing style, even if you'd do it differently.
- If you notice unrelated dead code, mention it - don't delete it.

When your changes create orphans:
- Remove imports/variables/functions that YOUR changes made unused.
- Don't remove pre-existing dead code unless asked.

The test: Every changed line should trace directly to the user's request.

## 4. Goal-Driven Execution

**Define success criteria. Loop until verified.**

Transform tasks into verifiable goals:
- "Add validation" → "Write tests for invalid inputs, then make them pass"
- "Fix the bug" → "Write a test that reproduces it, then make it pass"
- "Refactor X" → "Ensure tests pass before and after"

For multi-step tasks, state a brief plan:
```
1. [Step] → verify: [check]
2. [Step] → verify: [check]
3. [Step] → verify: [check]
```

Strong success criteria let you loop independently. Weak criteria ("make it work") require constant clarification.

---

**These guidelines are working if:** fewer unnecessary changes in diffs, fewer rewrites due to overcomplication, and clarifying questions come before implementation rather than after mistakes.
