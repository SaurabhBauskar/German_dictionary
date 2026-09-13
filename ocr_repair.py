#!/usr/bin/env python3
"""Conservative OCR repair for Langenscheidt headwords (defect 4).

The old `ocr_repair_candidates.tsv` covered j->i and g->q only, was produced
after the fact, and was never applied — applying it later is unsafe anyway,
because rewriting a headword changes `headword_norm` and can collide with an
existing row. So the repair runs at parse time instead.

How a repair is accepted
------------------------
1. The headword's normalized form must be UNKNOWN to `ocr_lexicon.txt`
   (see build_ocr_lexicon.py — PONS plus body-text tokens, never Langenscheidt
   headwords).
2. Substitutions are drawn only from CLASSES below, each of which was mined
   from the corpus and hand-verified. At most MAX_SUBS of them per headword.
3. The repaired form must be KNOWN to the lexicon.
4. If two different substitution sets both yield known words, the repair is
   ambiguous and is skipped.

Everything else is left corrupted on purpose. A wrong repair silently
destroys a correct headword, which is worse than a known-bad one that the
search index at least still finds under its corrupted spelling.

Measured precision
------------------
On the 32,388 headwords of the previous run this fires ~1,700 times.
Hand-checked: y->u, j->i, q->g, g->o and e->c were 100% correct in the sample.
p->o is the one lossy class (~1% wrong within the class) because a corrupted
`p` can land on a real but rare German word — `Alpe`->`Aloe`, `Mops`->`Moos`,
`prangen`->`orangen` were the three found, and are blocked by name below.
There are almost certainly a few more like them; see the module docstring note
in parse_langenscheidt.py and the report.
"""

from __future__ import annotations

import itertools
import os

from normalize import normalize_headword

PROJECT = os.path.dirname(os.path.abspath(__file__))
LEXICON_PATH = os.path.join(PROJECT, "ocr_lexicon.txt")

# (corrupted, correct). Mined by aligning unknown Langenscheidt headwords
# against the lexicon at edit distance 1-2 and keeping only the confusions
# with high support AND a clean hand-check. Rejected on inspection: n->t,
# i->e, u->e, e->s, a->e and friends, which look like support but are really
# the lexicon offering an INFLECTED form of a perfectly good headword
# ("abblättern" -> "abblättert").
CLASSES = (
    ("y", "u"),
    ("j", "i"),
    ("p", "o"),
    ("g", "o"),
    ("q", "g"),
    ("e", "c"),
    # "zuerkervnen" -> "zuerkennen". Neither "rvn" nor "rv" is a German
    # cluster, so these can only ever fire on corruption.
    ("rvn", "nn"),
    ("rv", "nn"),
)

MAX_SUBS = 3
MIN_LEN = 4

# Real German words the lexicon happens not to contain, which p->o would
# otherwise "repair" into a different real word. Verified individually.
BLOCKLIST = {"alpe", "mops", "prangen"}


class Repairer:
    def __init__(self, lexicon_path: str = LEXICON_PATH):
        self.known: set[str] = set()
        self.enabled = False
        self.stats: dict[str, int] = {}
        self.ambiguous = 0
        self.examples: list[tuple[str, str]] = []
        if os.path.exists(lexicon_path):
            with open(lexicon_path, encoding="utf-8") as fh:
                self.known = {ln.strip() for ln in fh if ln.strip()}
            self.enabled = bool(self.known)

    # -- candidate generation ------------------------------------------------
    @staticmethod
    def _sites(word: str):
        sites = []
        for bad, good in CLASSES:
            variants = {(bad, good), (bad.upper(), good.upper())}
            for src, dst in variants:
                i = word.find(src)
                while i >= 0:
                    sites.append((i, len(src), dst))
                    i = word.find(src, i + 1)
        return sorted(set(sites))

    def _candidates(self, word: str):
        sites = self._sites(word)
        if not sites or len(sites) > 14:
            return
        for r in range(1, min(MAX_SUBS, len(sites)) + 1):
            for combo in itertools.combinations(sites, r):
                prev = -1
                ok = True
                for i, ln, _ in combo:          # non-overlapping only
                    if i < prev:
                        ok = False
                        break
                    prev = i + ln
                if not ok:
                    continue
                out = word
                off = 0
                for i, ln, dst in combo:
                    out = out[: i + off] + dst + out[i + off + ln:]
                    off += len(dst) - ln
                yield out

    # -- public --------------------------------------------------------------
    def repair(self, text: str, norm: str | None = None) -> str:
        """Return a repaired spelling of `text`, or `text` unchanged."""
        if not self.enabled or not text:
            return text
        norm = norm if norm is not None else normalize_headword(text)
        if len(norm) < MIN_LEN or norm in self.known or norm in BLOCKLIST:
            return text
        hits: dict[str, str] = {}
        for cand in self._candidates(text):
            cnorm = normalize_headword(cand)
            if cnorm and cnorm != norm and cnorm in self.known:
                hits.setdefault(cnorm, cand)
        if not hits:
            return text
        if len(hits) > 1:
            self.ambiguous += 1
            return text
        repaired = next(iter(hits.values()))
        key = self._class_of(norm, normalize_headword(repaired))
        self.stats[key] = self.stats.get(key, 0) + 1
        if len(self.examples) < 400:
            self.examples.append((text, repaired))
        return repaired

    @staticmethod
    def _class_of(a: str, b: str) -> str:
        if len(a) != len(b):
            return "multi-char"
        diff = sorted({(x, y) for x, y in zip(a, b) if x != y})
        return "+".join(f"{x}->{y}" for x, y in diff) or "?"


if __name__ == "__main__":
    r = Repairer()
    print("lexicon:", len(r.known))
    for w in ["abonnjeren", "Abtej", "Ayskennen", "auftraqen", "dyrehbekommen",
              "zuerkervnen", "Alpe", "Mops", "prangen", "Haus", "laufen"]:
        print(f"  {w!r} -> {r.repair(w)!r}")
    print("stats", r.stats, "ambiguous", r.ambiguous)
