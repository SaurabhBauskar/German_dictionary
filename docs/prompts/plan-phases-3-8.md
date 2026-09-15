# Prompt: plan Phases 3-8

Paste the block below as the first message of a **new Claude Code session**,
with the working directory set to the project root so `Claude.md` and
`docs/adr/` resolve.

A fresh session is deliberate. The prompt requires every claim to be backed by a
tool call, so a session that did not participate in the original decisions
re-derives them independently. That has already caught two flaws in decisions
recorded in `Claude.md`: the `entry_id` reference in Decision 2 (ADR-001) and
Decisions 3 and 4 not composing in SQL (ADR-002).

Expected output: one new file, `docs/PLAN-phases-3-8.md`. If the agent starts
creating a Gradle project or editing parsers, stop it — the boundaries forbid
both, and that means the prompt needs tightening.

---

# Task: produce an execution plan for Phases 3-8 of this project

You are a senior Android architect. Produce a written plan. Do NOT write app code
in this session.

## Context (carry forward — verify, don't trust)

Personal offline German dictionary app for one Samsung S25 Ultra (Android 14).
Read `Claude.md` and every file in `docs/adr/` before planning. They hold the
current state, seven known defects, four recorded decisions and three proposed
ADRs. Treat this summary as orientation only and verify anything you rely on:

- Phases 0-2 DONE. `dictionary.db` (~58MB) holds 58,793 entries / 123,926 senses
  / 160,001 word_forms / 103,865 phrases, built by a reproducible Python pipeline
  (3 parsers -> `phase2_cleanup.py` -> `validate_db.py`, exits 0).
- Phase 3 (Room/Hilt/Navigation) is next. No Android code exists yet.
- ADR-001/002/003 are **Proposed, not Accepted**. ADR-001 must be resolved before
  any Room entity is written, or `entry_id` gets baked into a schema it must not
  be in.
- Toolchain: Android Studio + SDK installed, API 35 present, `adb` and `gradle`
  not on PATH. Deployment is **sideloaded APK, not USB debugging** — so the app
  must surface diagnostics on screen, because there is no logcat.
- Three rules that cannot break: every German word tappable; inflected forms
  resolve to their headword; unlimited back-stack depth.

## Grounding requirement

Every factual claim in the plan MUST be backed by a tool call made in this
session — read the file, query the database, check the path. Do not state counts,
schema details, file contents or tool versions from memory or from this prompt.
Where you cannot verify something, write `[unverified]` next to it rather than
asserting it.

## The plan must cover

1. **Phase-by-phase sequence** for Phases 3-8, with dependencies made explicit.
   State what blocks what, and why. Flag anything that must happen before Phase 3
   writes code.
2. **Architecture and system design** — component boundaries, the two-database
   split, how `dictionary.db` and `userdata.db` are joined, and how the three
   rules are satisfied structurally rather than by convention.
3. **Database** — final schema changes needed (including anything ADR-001/003
   imply), indexes required by the actual query patterns, and migration strategy
   for `userdata.db` across dictionary rebuilds.
4. **Database size and APK size** — measure both. Cover asset compression,
   first-run extraction cost and device storage. State the numbers you measured,
   not estimates.
5. **Compatibility** — the FTS5 availability question is unresolved and is the
   single largest technical risk. Say how the plan de-risks it and what the
   fallback is if FTS5 is unavailable on the target device.
6. **Testing** — there is currently no test strategy at all. Propose one covering
   the data layer, the three rules, and Compose UI, and say what runs in CI versus
   on device. Be concrete about what is worth testing and what is not.
7. **Custom skills** — assess whether any should be authored for this project. A
   registry search already found nothing covering SQLite FTS5 on Android or Room
   with a large pre-built read-only asset. Recommend only where a skill would
   genuinely outperform writing the code directly; say so plainly if none would.
8. **Agents** — which specialised subagents to define or reuse, and for which
   workstreams. Four parser agents already exist in `.claude/agents/`. Recommend
   delegation only for independent, sizeable tracks; say where a single session is
   the better choice.

## Review pass before finalising

After drafting, re-read your own plan once and check it against these, then state
what you changed:
- Does any phase depend on something a later phase produces?
- Does any step assume a fact you did not verify with a tool?
- Does any recommendation conflict with a decision already recorded in
  `Claude.md` or `docs/adr/`? If it does, name the conflict and argue the case —
  do not silently override it.
- Are the estimates for effort and risk defensible, or padded?

## Output

Write the plan to `docs/PLAN-phases-3-8.md`. Structure it with one section per
numbered item above. For each phase give: deliverables, dependencies, risks,
and binary acceptance criteria. End with an ordered list of the first five
concrete actions.

Keep it dense. No filler, no restating this prompt back.

## Boundaries

- MUST NOT write Android/Kotlin source, create a Gradle project, or modify any
  parser, `phase2_cleanup.py`, `validate_db.py`, `normalize.py` or `schema.sql`.
- MUST NOT modify `dictionary.db`. Read-only queries are expected and fine.
- MUST NOT run any parser or re-parse anything. An anchor re-parse cascades
  ~130k enrichment rows and costs ~45 minutes.
- MUST NOT install dependencies or SDK components.
- The only file you create is `docs/PLAN-phases-3-8.md`.
- STOP and ask before: deleting any file, changing any schema, marking any ADR
  Accepted, or taking any action outside this directory.
- After each major section, output one line: `✅ [section] — [evidence used]`.
