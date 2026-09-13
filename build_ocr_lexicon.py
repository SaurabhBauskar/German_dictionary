#!/usr/bin/env python3
"""Freeze the OCR-repair lexicon used by parse_langenscheidt.py (defect 4).

The repair rule is "substitute only when the result is a known German word and
the original is not". That needs a word list which does NOT come from the
Langenscheidt headwords themselves (they are the thing under test) and which
survives `parse_langenscheidt.py --restart` wiping the anchor rows.

Sources, in order of trust:
  * PONS headwords and word_forms — PONS is digital text, not OCR, so these
    are clean.
  * Running body text of every source's senses/phrases, tokens seen >= 3 times.
    Body text is set in a different font from the headwords and is corrupted
    independently, so a headword-only OCR error has body frequency 0.

Deliberately excluded: Langenscheidt headwords and word_forms. Including them
would make every corrupted headword vouch for itself.

Run once, before a re-parse. The output is checked in as a build artifact.
"""
import collections
import os
import re
import sqlite3

PROJECT = os.path.dirname(os.path.abspath(__file__))
DB = os.path.join(PROJECT, "dictionary.db")
OUT = os.path.join(PROJECT, "ocr_lexicon.txt")
MIN_BODY_COUNT = 3
TOKEN_RE = re.compile(r"[A-Za-zÄÖÜäöüß\-]{2,}")


def main():
    db = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    body = collections.Counter()
    for d, e in db.execute("SELECT definition, examples FROM senses"):
        for v in (d, e):
            if v:
                for t in TOKEN_RE.findall(v):
                    body[t.lower().strip("-")] += 1
    for t_, m in db.execute("SELECT text, meaning FROM phrases"):
        for v in (t_, m):
            if v:
                for t in TOKEN_RE.findall(v):
                    body[t.lower().strip("-")] += 1

    known = {w for w, c in body.items() if c >= MIN_BODY_COUNT and w}
    for (v,) in db.execute("SELECT headword_norm FROM entries WHERE source='pons'"):
        known.add(v)
    for (v,) in db.execute("SELECT form_norm FROM word_forms WHERE source='pons'"):
        known.add(v)
    known.discard("")
    db.close()

    with open(OUT, "w", encoding="utf-8") as fh:
        for w in sorted(known):
            fh.write(w + "\n")
    print(f"{len(known)} tokens -> {OUT}")


if __name__ == "__main__":
    main()
