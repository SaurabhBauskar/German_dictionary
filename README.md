# German Dictionary

A personal, offline German–German dictionary app for Android, built for a Samsung
Galaxy S25 Ultra. Python scripts turn three printed dictionaries (PDF) into one
SQLite file, and a Kotlin/Compose app reads it.

Three rules the app never breaks:

1. Every German word on screen can be tapped.
2. Word forms work: tapping `lief` finds `laufen`.
3. Back always works, however many words deep you are.

> **Start here each session.** This page says where we are and what is open.
> [Claude.md](Claude.md) holds the detailed rules, decisions and known data flaws.
> [docs/PLAN-phases-3-8.md](docs/PLAN-phases-3-8.md) is the full plan.
> Update "Where we left off" and "Open points" at the end of every session.

## Where we left off

*Last updated: 27 December 2026*

| Phase | What | Status |
|---|---|---|
| 0–2 | Setup, reading the PDFs, checking the database | Done |
| **3** | **App foundation** | **Nearly done, see below** |
| 4 | Tappable words | Working, plan checklist not yet signed off |
| 5 | Search and entry screens | Basic version working |
| 6 | Bookmarks, flashcards, history, settings | Not started |
| 7 | Progress, backup, S Pen | Not started |
| 8 | Polish: accessibility, back animation, speed | Not started |

**What works today, on the emulator (Android 17):**

- First launch copies the dictionary out of the app and verifies it. An interrupted
  copy or a full phone is handled.
- Search as you type, including word forms.
- Entries show definitions from Langenscheidt and PONS, synonyms, opposites, idioms,
  sentence patterns and phrases.
- A Diagnostics screen shows dictionary facts, the log and the last crash.

**Dictionary:** 58,793 entries, 123,926 definitions, 103,865 phrases, 160,001 word forms.

**Tests:** 60 on the Mac and 7 on the emulator, all passing on 26 December 2026.

**Not tested:** anything on the real phone. That includes speed, Samsung's own
interface and the S Pen.

## Open points

### In progress

- [ ] **Show phrases grouped by meaning.** `extract_phrases()` in `parse_duden.py`
      gives the last phrase of each meaning the label of the *next* meaning (up to
      15,261 of 87,579 phrases; the phrase texts are right). Fix the parser, re-run
      only the Duden step on a copy, then group phrases in the entry screen.
      Checked already: re-running the unchanged Duden step reproduces the current
      tables row for row, so the full 45-minute rebuild is not needed.

### Next

- [ ] `userdata.db` (Room), then bookmarks. Bookmarks were deliberately left for later.
      Read [ADR-001](docs/adr/ADR-001-stable-keys-for-user-data.md) first: save the
      headword, homonym number and source, never the entry id.
- [ ] Measure search speed. The target is under 150 ms for a 3-letter search.
- [ ] Go through the Phase 4 and 5 checklists in the plan and tick what already holds.

### Only Saurabh can do

- [ ] Create the signing key. The command is at the bottom of `app/build.gradle.kts`.
      Keep a backup: without this key an installed app cannot be updated.
- [ ] Install the signed app on the S25 Ultra and try it.

### Known flaws in the dictionary data

None of these block the app. Details are in [Claude.md](Claude.md).

- `Ohr` (ear) is missing from Langenscheidt, probably misread as `Öhr`.
- A few hundred idioms are stuck together, for example under `Auge`.
- About 3.5% of Duden entries are swallowed by the entry before them.
- 689 noun forms are attached to the wrong lowercase word (`Ehe` under `ehe`).
- Scanning errors remain in some phrases.

## Build and run

The PDFs and the finished database are **not in this repository**. A fresh clone has
the code only, so keep your own backup of `pdfs/` and `dictionary.db`.

**1. Python**

```bash
python3 -m venv .venv && .venv/bin/pip install pdfplumber pymupdf pillow
```

**2. Dictionary** — only if `dictionary.db` is missing or a parser changed. Put the
three PDFs in `pdfs/`. A full rebuild takes about 45 minutes, and the order matters:
re-running Langenscheidt erases what PONS and Duden added.

```bash
.venv/bin/python parse_langenscheidt.py --full --restart
.venv/bin/python parse_pons.py --full --restart
.venv/bin/python parse_duden.py --full --restart
.venv/bin/python phase2_cleanup.py
.venv/bin/python validate_db.py
```

**3. Package it for the app.** This writes `dist/dictionary.db`.

```bash
./package_db.sh
```

**4. App.** Needs Android Studio with SDK 37. No separate Java is needed.

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew test
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
```

Tests that need the dictionary skip themselves when the file is missing, so check for
"0 skipped". Emulator commands are in [Claude.md](Claude.md). On this 8 GB Mac, build
first, run `./gradlew --stop`, and only then start the emulator.

## What is where

| Path | Contents |
|---|---|
| `parse_*.py`, `normalize.py`, `ocr_*` | Reading the PDFs and repairing scan errors |
| `phase2_cleanup.py`, `validate_db.py`, `schema.sql` | Cleaning and checking the database |
| `package_db.sh` | Makes the copy that ships in the app |
| `app/` | Screens, first-launch copy, crash log |
| `core/dictionary/` | Reads the dictionary: search, word forms, entries |
| `core/model/` | Shared types and word handling |
| `docs/` | The plan and the three design decisions (ADRs) |

## Sources

Langenscheidt Großwörterbuch DaF, PONS Großwörterbuch DaF and Duden Das
Stilwörterbuch. Their content belongs to the publishers. This is a personal project,
not affiliated with them. Do not add the PDFs, the database or a built app to this
repository, because all of them contain the dictionaries' text.
