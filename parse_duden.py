#!/usr/bin/env python3
"""Duden "Das Stilwörterbuch" -> dictionary.db (ENRICHMENT ONLY).

Creates no entries.  Writes only `phrases` rows with source='duden'
(phrase_type 'collocation' or 'idiom') and `unmatched_enrichment` rows.

Verified layout facts (checked on all 424 body pages, not on a sample):

  * Body runs from PDF page 12 to 435.  Pages 1-11 are front matter.
  * The brief said "2-column, split at x=340".  That is WRONG.  Every PDF page
    carries TWO printed book pages side by side and each book page has TWO
    text columns, i.e. FOUR columns per PDF page, at roughly
    x0 = 27 / 183 / 369 / 525.  x=340 is only the gutter between the two book
    pages.  A 2-column split would have glued two unrelated columns together.
  * The scan is skewed: column 0 starts anywhere from x=6 to x=37 and column 2
    from x=358 to x=376 across the book, so the split is derived per page from
    an x0 histogram of that page's own body lines, never from a constant.
  * Reading order is col0, col1 (book page N), col2, col3 (book page N+1).
  * Running heads sit above a gap larger than the 6.6pt body leading and are
    removed per page by locating that gap.
  * Font flags are OCR-synthesised (Times-Roman/Bold/Italic) and bold/italic
    are unreliable: idiom text is bold too, and bold frequently bleeds onto
    neighbouring words.  Font is therefore NOT used as a structural signal.

Entry segmentation:
  Headwords are bold in print but that is not recoverable, so candidates are
  generated at every sentence boundary and filtered by a WEIGHTED longest
  non-decreasing subsequence over German sort keys -- the book is strictly
  alphabetical, which is the only trustworthy global invariant.  Weights favour
  canonical headword shapes ("Wort, das:", "wort:") and the presence of Duden's
  headword abbreviation ("der K. des Berges") inside the following text.

Defect 1 (headword absorption) — fixed in this revision.  A headword that the
scanner does not recognise is not merely lost: its whole entry is appended to
the PREVIOUS headword, so the content shows up in the app under the wrong
word.  Three causes were found and fixed, in falling order of impact:
  * 262 idiom-only entries are printed WITHOUT a colon, as
    "Abweg (in der Wendung) auf Abwege geraten: ...".  They are now matched by
    WENDUNG before read_tail runs and parsed by extract_wendung.  236 recovered.
  * slash-delimited metalanguage after the headword ("gut /vgl. besser; vgl.
    beste/:") contains a ';' which used to abort read_tail.  `gut` was lost
    this way and all of its collocations were filed under `Guß`.
  * capital-I read for lowercase-l ("ÖI, das:"), whose sort key "oi" the
    alphabetical filter then rejects.  8 repairs, all verified; see
    repair_capital_i for the two bounded sub-classes.
Measured against the running heads, absorption fell from 4.37% to 3.47%.

Usage:
    python parse_duden.py --sample 20
    python parse_duden.py --full
    python parse_duden.py --full --restart
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import sys
import time
from collections import Counter, defaultdict

import pymupdf

from normalize import normalize_headword

PROJECT = os.path.dirname(os.path.abspath(__file__))
PDF_PATH = os.path.join(PROJECT, "pdfs", "Duden_Das_Stilwoerterbuch.pdf")
DB_PATH = os.path.join(PROJECT, "dictionary.db")
SKIP_LOG = os.path.join(PROJECT, "parse_duden_skipped.log")
STATE_PATH = os.path.join(PROJECT, "parse_duden_state.json")
CACHE_PATH = os.path.join(PROJECT, "parse_duden_entries.jsonl")

SOURCE = "duden"
FIRST_PAGE = 12          # 1-based
LAST_PAGE = 435

# --------------------------------------------------------------------- layout

def page_lines(page):
    out = []
    for b in page.get_text("dict")["blocks"]:
        if b.get("type", 0) != 0:
            continue
        for l in b.get("lines", []):
            t = "".join(s["text"] for s in l["spans"])
            if not t.strip():
                continue
            out.append({"x0": l["bbox"][0], "y0": l["bbox"][1], "text": t})
    return out


def find_header_cut(lines):
    """Running heads are a small top group separated by a gap > body leading."""
    ys = sorted({round(l["y0"], 1) for l in lines})
    if not ys:
        return 0.0
    top = [y for y in ys if y < 60]
    best = None
    for i in range(len(top) - 1):
        gap = top[i + 1] - top[i]
        if gap > 5.5 and (best is None or gap > best[0]):
            best = (gap, (top[i] + top[i + 1]) / 2, i + 1)
    if best and best[2] <= 6:
        return best[1]
    return ys[0] - 1


def column_peaks(lines):
    """Per-page column left edges from an x0 histogram (never a constant)."""
    h = Counter(round(l["x0"] / 2.0) * 2 for l in lines)
    peaks = []
    for x, c in sorted(h.items(), key=lambda kv: (-kv[1], kv[0])):
        if c < 5:
            break
        if any(abs(x - p) < 60 for p in peaks):
            continue
        peaks.append(x)
    peaks.sort()
    return [float(p) for p in peaks] or [0.0]


def merge_visual_lines(col):
    col = sorted(col, key=lambda l: (l["y0"], l["x0"]))
    rows = []
    for l in col:
        if rows and abs(l["y0"] - rows[-1][0]["y0"]) <= 3.0:
            rows[-1].append(l)
        else:
            rows.append([l])
    out = []
    for r in rows:
        r.sort(key=lambda l: l["x0"])
        out.append(re.sub(r"\s+", " ", " ".join(x["text"].strip() for x in r)).strip())
    return out


_ZW = dict.fromkeys(map(ord, "\xad​‌‍﻿"))
# OCR renders Duden's valency angle brackets ⟨ ⟩ as any of < > ( ) at random.
_BRACKET = str.maketrans({"<": "(", ">": ")", "{": "(", "}": ")",
                          "‹": "(", "›": ")",
                          "„": "(", "“": ")"})


def flow(col_lines):
    """Join a column's lines, rejoining hyphenated line breaks."""
    txt = ""
    for t in col_lines:
        t = t.translate(_ZW)
        if not txt:
            txt = t
        elif txt.endswith("-") and not txt.endswith("--"):
            txt = txt[:-1] + t.lstrip()
        else:
            txt = txt + " " + t
    txt = txt.translate(_BRACKET)
    txt = ocr_repair(txt)
    return re.sub(r"\s+", " ", txt).strip()


# --- OCR repairs measured over the whole body text, not over a sample page ---
# 1. sharp-s scanned as a capital B or R inside a lowercase word ("muB",
#    "abbeiRen", "einschlieRlich").  ~40 occurrences book-wide.
_SS = re.compile(r"(?<=[a-zäöü])[BR](?=[a-zäöü]|\b)")
# 2. line-break hyphens the OCR did not put at end of line ("et-was" x214,
#    "ha-ben" x55).  Lowercase-lowercase hyphens in German running text are
#    overwhelmingly this artefact; a few genuine compounds ("geistig-seelisch")
#    are joined as collateral damage.
_HYP = [(re.compile(r"(?<=[a-zäöüß])\s*-\s*(?=[a-zäöüß])"), ""),
        (re.compile(r"(?<=[a-zäöüß])\s+-(?=[a-zäöüß])"), "")]
_FIX = [("iibertr", "übertr"), ("Mdn.", "jmdn."), ("jrndn.", "jmdn."),
        ("jrnd.", "jmd."), ("jrndm.", "jmdm."),
        # the usage label "bildl." is read as "bildI." (12x) / "biId." (2x)
        ("bildI", "bildl"), ("biId", "bildl")]

# 3. capital-I for lowercase-l (defect 1).  German orthography never puts a
#    capital inside a word, so an 'I' at a non-initial position of a letter run
#    can only be OCR.  This is what turns "Öl, das:" into "ÖI, das:", whose
#    sort key "oi" is then rejected by the alphabetical filter and the WHOLE
#    entry is absorbed into the preceding one.
#    Two bounded sub-classes only; everything else is left corrupted:
#      A. ALL-CAPS run of 2-4 letters, not a roman numeral: repair I->l when
#         the repaired form is a known word.  ("ÖI" -> "Öl")
#      B. mixed-case run of >=4 letters: repair I->l, else I->i, when the
#         repaired form is known AND the original is not.
#    Roman numerals (II, III, XIV) are excluded by name -- they are Duden's
#    own section markers and must survive.
_LEX_PATH = os.path.join(PROJECT, "ocr_lexicon.txt")
_ROMAN_ALPHA = set("IVXLCDM")
_LETTER_RUN = re.compile(r"[A-Za-zÄÖÜäöüß]{2,}")
_capI_stats = Counter()
_capI_examples = []
_LEXICON = None
_LEMMAS = None


def _lexicon():
    """ocr_lexicon.txt, frozen build artefact.  NEVER regenerated here."""
    global _LEXICON
    if _LEXICON is None:
        try:
            with open(_LEX_PATH, encoding="utf-8") as fh:
                _LEXICON = {ln.strip() for ln in fh if ln.strip()}
        except OSError:
            _LEXICON = set()
    return _LEXICON


def _lemmas():
    """headword_norm of the existing anchor entries.  READ ONLY."""
    global _LEMMAS
    if _LEMMAS is None:
        _LEMMAS = set()
        try:
            c = sqlite3.connect("file:%s?mode=ro" % DB_PATH, uri=True)
            _LEMMAS = {r[0] for r in c.execute("SELECT headword_norm FROM entries")}
            c.close()
        except sqlite3.Error:
            pass
    return _LEMMAS


def _known(w):
    """Lexicon membership, used as evidence FOR a repair."""
    return normalize_headword(w) in _lexicon()


def _known_against(w):
    """Lexicon membership used as evidence AGAINST a repair.  Tokens of one or
    two characters are excluded: the lexicon absorbs body text from the OCR'd
    sources, and its 296 short tokens are mostly that noise -- "öi" is in
    there, which would otherwise veto the repair of "ÖI" -> "Öl"."""
    n = normalize_headword(w)
    return len(n) > 2 and n in _lexicon()


def _repair_run(m):
    tok = m.group(0)
    if "I" not in tok[1:]:
        return tok
    upper = tok.upper() == tok
    if upper and set(tok) <= _ROMAN_ALPHA:        # II, III, XIV -> section marks
        return tok
    if upper:
        if not (2 <= len(tok) <= 4):
            return tok
        cand = tok[0] + tok[1:].replace("I", "l")
        # A 2-4 letter all-caps run is the riskiest case, so the repaired form
        # must be an actual LEMMA of the anchor dictionary, not merely a token
        # of the lexicon.  Without this, "HI." (really the section mark III.)
        # and "GI" repair to the abbreviations "Hl"/"Gl", which are in the
        # lexicon but are not words.  "öl" is a lemma; "hl", "gl", "il" are not.
        if _known(cand) and normalize_headword(cand) in _lemmas():
            _capI_stats["I->l (allcaps)"] += 1
            if len(_capI_examples) < 60:
                _capI_examples.append((tok, cand))
            return cand
        return tok
    if len(tok) < 4 or _known_against(tok):
        return tok
    for repl in ("l", "i"):
        cand = tok[0] + tok[1:].replace("I", repl)
        if _known(cand):
            _capI_stats["I->%s (mixed)" % repl] += 1
            if len(_capI_examples) < 60:
                _capI_examples.append((tok, cand))
            return cand
    return tok


def repair_capital_i(txt):
    return _LETTER_RUN.sub(_repair_run, txt)


def ocr_repair(txt):
    for a, b in _FIX:
        txt = txt.replace(a, b)
    txt = repair_capital_i(txt)
    txt = _SS.sub("ß", txt)
    for rx, rep in _HYP:
        txt = rx.sub(rep, txt)
    return txt


def page_columns(page):
    lines = page_lines(page)
    if not lines:
        return [], []
    cut = find_header_cut(lines)
    body = [l for l in lines if l["y0"] > cut]
    heads = [l["text"].strip() for l in lines if l["y0"] <= cut]
    if not body:
        return [], heads
    peaks = column_peaks(body)
    cols = [[] for _ in peaks]
    for l in body:
        j = 0
        for i, p in enumerate(peaks):
            if l["x0"] >= p - 3.0:
                j = i
        cols[j].append(l)
    return [merge_visual_lines(c) for c in cols if c], heads


# --------------------------------------------------------------- headword scan

_HW = r"[A-Za-zÄÖÜäöüß][A-Za-zÄÖÜäöüß]{1,24}(?:-[A-Za-zÄÖÜäöüß]{1,20})?"
# leading junk = OCR of the homonym superscript ¹ ² and of the idiom bullet
HW_AT = re.compile(r"[¹²³'‘’\"\*•=+»♦◆.,]{0,2}\s?(?P<hw>" + _HW + r")")
BOUND = re.compile(r"[.?!]\s")

_UM = str.maketrans({"ä": "a", "ö": "o", "ü": "u", "ß": "s",
                     "Ä": "a", "Ö": "o", "Ü": "u"})


def sortkey(w: str) -> str:
    return re.sub(r"[^a-z]", "", w.lower().translate(_UM))


def read_tail(txt, i, limit=70):
    """From index i walk forward to the ':' that closes the headword's
    grammar/label block.  Bracket-aware, so ';' and ':' inside ( ) [ ] are fine.
    Returns (tail, end_index_after_colon) or (None, None)."""
    depth = 0
    j = i
    end = min(len(txt), i + limit)
    while j < end:
        ch = txt[j]
        # Duden's metalanguage is slash-delimited: "gut /vgl. besser; vgl.
        # beste/: ...".  The ';' inside it used to abort the scan, so `gut`
        # was never recognised as a headword and its whole entry was absorbed
        # into `Guß`.  Treat a slash group as one opaque bracketed unit.  An
        # alternatives slash ("damit/davon", "km/h") never follows whitespace,
        # which is what tells the two apart.
        if ch == "/" and depth == 0 and (j == i or txt[j - 1] == " "):
            k = txt.find("/", j + 1)
            if k != -1 and k - j <= 90:
                j = k + 1
                continue
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth -= 1
            if depth < 0:
                return None, None
        elif depth == 0:
            if ch == ":":
                tail = txt[i:j]
                if re.search(r"\d", tail) or re.search(r"\.\s*[A-ZÄÖÜ]", tail):
                    return None, None
                return tail, j + 1
            if ch == ";":
                return None, None
        j += 1
    return None, None


# Idiom-only headwords are printed WITHOUT a colon:
#     "Abweg (in der Wendung) auf Abwege geraten: ..."
# read_tail therefore ran past the marker into the idiom text and found a ';'
# first, so 262 such entries were never recognised and were absorbed whole
# into the preceding headword.  The marker is required to close immediately
# after the keyword, which keeps it apart from the ordinary usage note
# "(nur in Verbindung mit ...)".
# The optional extra words carry multiword lemmas ("ad acta", "Adam Riese").
# One regex, so the extra-word group can backtrack to let the marker match.
WENDUNG = re.compile(
    r"(?P<extra>(?:\s+[A-Za-zÄÖÜäöüß]{2,15}){0,2})"
    r"\s*\((?:nur\s+)?(?:in\s+)?(?:(?:der|den)\s+)?(?:festen\s+)?"
    r"(?:Wendung|Wendungen|Verbindung|Verbindungen)\)")


def candidates(text):
    out = []
    positions = [0] + [m.end() for m in BOUND.finditer(text)]
    for pos in positions:
        m = HW_AT.match(text, pos)
        if not m:
            continue
        # The marker is tested BEFORE read_tail: the idiom that follows it
        # usually contains a colon of its own within the 70-char window, so
        # read_tail would otherwise "succeed" and swallow the entire first
        # idiom into the grammar tail ("Abweg" lost all of its phrases that
        # way).
        wend = False
        full = None
        w = WENDUNG.match(text, m.end("hw"))
        if w:
            tail, end, wend = w.group(0).strip(), w.end(), True
            full = text[m.start("hw"):m.end("hw") + len(w.group("extra"))].strip()
        else:
            tail, end = read_tail(text, m.end("hw"))
            if tail is None:
                continue
        out.append({"pos": pos, "hstart": m.start("hw"), "hend": end,
                    "hw": m.group("hw"), "full": full or m.group("hw"),
                    "tail": tail, "wendung": wend})
    return out


def weight(c, text):
    t = c["tail"].strip()
    if t == "" or re.fullmatch(r",\s*(der|die|das)(\s*/\s*(der|die|das))?", t):
        w = 10.0
    elif re.fullmatch(r",\s*(der|die|das)\s*\([^()]*\)", t):
        w = 9.0
    elif re.fullmatch(r"\([^()]*\)", t):
        w = 7.0
    elif "(" not in t:
        w = 4.0
    else:
        w = 2.0
    seg = text[c["hend"]:c["hend"] + 700]
    if re.search(r"(?<![A-Za-zÄÖÜäöüß])" + re.escape(c["hw"][0]) + r"\.", seg):
        w += 6.0
    if len(c["hw"]) < 3:
        w -= 4.0
    return w


def weighted_lis(cands, text):
    """Longest (max-weight) non-decreasing subsequence of German sort keys.
    The book is alphabetical; this is the only global invariant strong enough
    to separate real headwords from mid-entry 'label:' false positives."""
    keys = [sortkey(c["hw"]) for c in cands]
    uniq = sorted({k for k in keys if k})
    idx = {k: i + 1 for i, k in enumerate(uniq)}
    n = len(uniq)
    tree = [(0.0, -1)] * (n + 1)

    def upd(i, val):
        while i <= n:
            if tree[i][0] < val[0]:
                tree[i] = val
            i += i & -i

    def qry(i):
        best = (0.0, -1)
        while i > 0:
            if tree[i][0] > best[0]:
                best = tree[i]
            i -= i & -i
        return best

    prev = [-1] * len(cands)
    best = (0.0, -1)
    for i, c in enumerate(cands):
        k = keys[i]
        if not k:
            continue
        b = qry(idx[k])
        tot = b[0] + weight(c, text)
        prev[i] = b[1]
        upd(idx[k], (tot, i))
        if tot > best[0]:
            best = (tot, i)
    res = []
    i = best[1]
    while i != -1:
        res.append(i)
        i = prev[i]
    return sorted(res)


# ------------------------------------------------------------ phrase splitting

# The bullet that introduces Duden's idiom block survives OCR as '*' (1425x),
# '•' (1481x) or -- degraded -- as a lone '.' or ',' after the closing paren of
# the preceding gloss (~1350x).  The degraded form is only accepted after ')'
# and not before a sense number, which is where it is unambiguous.
IDIOM_MARK = re.compile(
    r"(?:(?:^|\s)[\*•+♦◆▪●·¢§■](?=\s|\()"
    r"|(?<=\))\s+[.,](?=\s+(?!\d{1,2}\s*\.|[a-hA-H]\s*\))))")
SENSE_PREFIX = re.compile(
    r"^\s*(?:[IVX]+\s*\.|\d+\s*\.|[a-hA-H]\s*\)|[\*•+♦◆]|/[^/]{1,40}/)\s*")
LABEL_ONLY = re.compile(
    r"^\(?(?:ugs|geh|salopp|derb|scherzh|abwertend|veraltet|veraltend|dichter|"
    r"landsch|österr|schweiz|nordd|südd|berlin|md|ostmd|fachspr|Fachspr|"
    r"Seemannsspr|Soldatenspr|Jargon|Papierdt|emotional|iron|bildl|übertr|"
    r"auch|meist|selten|oft|häufig|gewöhnlich|besonders|bes|nur|vgl|s)\.?"
    r"[:\)]?\s*$")

# tokens that must never be treated as a phrase on their own
JUNK = re.compile(r"^[\W\d]*$")


def split_top_level(text, seps=";"):
    parts, depth, cur = [], 0, []
    for ch in text:
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        if ch in seps and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    parts.append("".join(cur))
    return [p.strip() for p in parts if p.strip()]


def find_top_colon(text):
    depth = 0
    last = -1
    for i, ch in enumerate(text):
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        elif ch == ":" and depth == 0:
            last = i
    return last


_ABBR_GUARD = re.compile(r"(?:\b[a-zäöüA-ZÄÖÜ]\.\s*)$")


def expand_abbrev(text, headword):
    """Duden abbreviates the headword to its initial: 'der K. des Berges'."""
    init = headword[0]
    pat = re.compile(r"(?<![A-Za-zÄÖÜäöüß])" + re.escape(init) + r"\.(?![A-Za-zÄÖÜäöüß])")
    out, last = [], 0
    for m in pat.finditer(text):
        before = text[:m.start()]
        if _ABBR_GUARD.search(before):      # "o. ä.", "u. a." -> leave alone
            continue
        out.append(text[last:m.start()])
        out.append(headword)
        last = m.end()
    out.append(text[last:])
    return "".join(out)


_PAREN_TAIL = re.compile(r"\s*\(([^()]{3,160})\)\s*[.;]?\s*$")


def strip_gloss(text):
    """Pull a trailing parenthetical gloss off an idiom."""
    m = _PAREN_TAIL.search(text)
    if not m:
        return text.strip(" .;,"), None
    inner = m.group(1).strip()
    if LABEL_ONLY.match(inner):
        return text.strip(" .;,"), None
    return text[:m.start()].strip(" .;,"), inner.strip(" .;,")


TRAIL_MARK = __import__("re").compile(r"(?:\s+(?:\d{1,2}\s*\.?|[a-hA-H]\s*\)|[IVX]{1,4}\s*\.))+$")


def clean(text):
    text = re.sub(r"\s+", " ", text).strip()
    text = re.sub(r"\s+([,.;:!?])", r"\1", text)
    text = re.sub(r"\(\s+", "(", text)
    text = re.sub(r"\s+\)", ")", text)
    text = text.strip(" .;,:")
    text = TRAIL_MARK.sub("", text)
    return text.strip(" .;,:")


SENSE_CUT = re.compile(r"(?:(?<=^)|(?<=[.;!?\s]))(?:\d{1,2}\s*\.|[a-hA-H]\s*\)|[IVX]{1,4}\s*\.)\s")
# not inside "o. ä.", "u. a.", "z. B."
SENT_CUT = re.compile(r"(?<=[a-zäöüß\)\]])\.\s(?!(?:[aä]|B|dgl)\s?\.)")
# ... nor after an abbreviation, whose full stop does not end a sentence
_ABBR_END = re.compile(r"(?:^|[\s(/,])(?:jmdm|jmdn|jmds|jmd|etw|bes|usw|bzw|ä|z\.\s?B|[uo]\.\s?[aä])$")


def split_top(text, sep):
    parts, depth, cur = [], 0, []
    for ch in text:
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        if ch == sep and depth == 0:
            parts.append("".join(cur)); cur = []
        else:
            cur.append(ch)
    parts.append("".join(cur))
    return parts


def cut_definition(part):
    """A pre-colon fragment is [tail of previous example][sense marker][definition].
    Return (example_tail, definition)."""
    depth = 0
    mask = []
    for ch in part:
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth = max(0, depth - 1)
        mask.append(depth)
    cut = (0, 0)
    for rx in (SENSE_CUT, SENT_CUT):
        for m in rx.finditer(part):
            if (mask[m.start()] == 0 and m.end() > cut[1]
                    and not (rx is SENT_CUT and _ABBR_END.search(part, 0, m.start()))):
                cut = (m.start(), m.end())
    return part[:cut[0]], part[cut[1]:]


def _strip_leading_grammar(d):
    prev = None
    while d != prev:
        prev = d
        # one level of nesting: "(sich (Dativ) etwas l.; mit Umstandsangabe)"
        d = re.sub(r"^\s*(?:\((?:[^()]|\([^()]*\))*\)|/[^/]*/|\[[^\[\]]*\])\s*", "", d)
        d = SENSE_PREFIX.sub("", d)
    return d.strip(" .,;:")


# "übertr.:" / "bildl.:" introduce a figurative use OF THE CURRENT sense.  The
# scan letterspaces them and misreads the ü, hence the variants.
_FIGURATIVE = re.compile(r"^(?:ü|u|fi|ti|ii)bertr$|^bild[lIi1]$")
# These introduce something that is not the current sense, and name no meaning.
_OTHER_USE = re.compile(r"^(?:adj\.?)?(?:Part|subst)$|^R(?:\([^()]*\))?$")
MAX_SENSE = 220


def next_sense(cur, marked, d):
    """The sense in force after a pre-colon fragment whose definition part is d.
    marked = a printed sense number or letter precedes it."""
    d = _strip_leading_grammar(d)
    compact = d.replace(" ", "")
    if _OTHER_USE.match(compact):
        return None
    if len(d) <= 2 or LABEL_ONLY.match(d) or _FIGURATIVE.match(compact):
        # a new sense explained only by /metalanguage/ must not inherit the
        # definition of the one before it
        return None if marked else cur
    # run-together text, not a definition: an example ended in ? or !, or a
    # lost full stop glued several senses together
    if len(d) > MAX_SENSE or re.search(r"[?!]\W*\s", d):
        return None
    return d


def extract_phrases(headword, body):
    """-> list of (phrase_type, text, meaning, sense_context)."""
    out = []
    marks = list(IDIOM_MARK.finditer(body))
    if marks:
        main = body[:marks[0].start()]
        zone = [body[m.end():(marks[i + 1].start() if i + 1 < len(marks) else len(body))]
                for i, m in enumerate(marks)]
    else:
        main, zone = body, []

    # a lost bullet shows up as "... (gloss). next idiom ..." -- split there too
    zone = [z for raw in zone for z in re.split(r"(?<=\))\.\s+", raw)]
    for raw in zone:
        raw = raw.strip()
        if not raw:
            continue
        c = find_top_colon(raw)
        if c != -1 and c < 120:
            head, rest = raw[:c], raw[c + 1:]
            # Duden prints "IDIOM (what it means): example", so a gloss
            # attached to the idiom itself outranks any gloss found inside
            # the examples.  Without this the meaning stayed embedded in the
            # phrase text ("Öl ins Feuer gießen (einen Streit ... anfachen)").
            head, own = strip_gloss(head)
            gl = [g.strip(" .;,") for g in re.findall(r"\(([^()]{3,160})\)", rest)
                  if not LABEL_ONLY.match(g.strip())]
            txt = clean(expand_abbrev(head, headword))
            mean = own or "; ".join(gl) or None
        else:
            txt, mean = strip_gloss(raw)
            txt = clean(expand_abbrev(txt, headword))
        mean = strip_label_prefix(mean)
        txt = SENSE_PREFIX.sub("", txt).strip()
        txt = re.sub(r"^\s*(?:\([^()]{1,40}\)|/[^/]{1,40}/)\s*", "", txt).strip()
        if (len(txt) < 6 or len(txt) > 170 or " " not in txt
                or JUNK.match(txt) or LABEL_ONLY.match(txt)):
            continue
        # meaning = what the idiom itself means.  sense_context stays NULL:
        # Duden's idiom block hangs off the whole entry, not off one sense.
        out.append(("idiom", txt, mean, None))

    cur_def = None

    def emit(cand):
        # A collocation has no meaning of its own; cur_def is the sense of the
        # HEADWORD that it illustrates, which is a different thing -> own column.
        ex = clean(expand_abbrev(cand, headword))
        ex = SENSE_PREFIX.sub("", SENSE_PREFIX.sub("", ex)).strip()
        if (len(ex) < 4 or len(ex) > 240 or JUNK.match(ex)
                or LABEL_ONLY.match(ex)):
            return
        out.append(("collocation", ex, None, cur_def))

    chunks = [split_top(c, ":") for c in split_top(main, ";") if c.strip()]
    gloss = None      # first half of a definition that contains a ';'
    for n, parts in enumerate(chunks):
        if len(parts) == 1:
            pre, d = cut_definition(parts[0])
            marked = bool(SENSE_CUT.match(parts[0], len(pre)))
            # "...example. 2. Glück; Erfolg: examples" -- the ';' is inside the
            # definition only if the next chunk carries straight on to a colon
            if ((n == 0 or marked) and n + 1 < len(chunks)
                    and len(chunks[n + 1]) > 1
                    and cut_definition(chunks[n + 1][0])[0] == ""
                    and not SENSE_CUT.match(chunks[n + 1][0].lstrip())):
                if n:
                    emit(pre)
                gloss = _strip_leading_grammar(d)
            elif n:
                emit(parts[0])
            continue
        for part in parts[:-1]:
            pre, d = cut_definition(part)
            marked = bool(SENSE_CUT.match(part, len(pre)))
            emit(pre)                       # still the PREVIOUS sense
            if gloss:
                d, marked, gloss = f"{gloss}; {_strip_leading_grammar(d)}", True, None
            cur_def = next_sense(cur_def, marked, d)
        emit(parts[-1])
    return out


_LABEL_TAIL = re.compile(r"\s*\(([^()]{1,40})\)\s*$")
_LABEL_WORD = re.compile(LABEL_ONLY.pattern.replace(r"[:\)]?\s*$", r"[:;,]?$"))
_LABEL_PREFIX = re.compile(
    r"^\(?\s*(?:(?:ugs|geh|salopp|derb|scherzh|abwertend|veraltet|veraltend|"
    r"dichter|landsch|österr|schweiz|nordd|südd|berlin|md|ostmd|fachspr|"
    r"Seemannsspr|Soldatenspr|Jargon|Papierdt|emotional|iron|bildl|übertr|"
    r"auch|meist|selten|oft|häufig|gewöhnlich|besonders|bes)\.\s*)+[;:,]?\s*")


def _all_labels(inner):
    toks = [t for t in re.split(r"[\s;,]+", inner.strip()) if t]
    return bool(toks) and all(_LABEL_WORD.match(t) for t in toks)


def _drop_label_tail(txt):
    m = _LABEL_TAIL.search(txt)
    if m and _all_labels(m.group(1)):
        return txt[:m.start()].strip()
    return txt


def strip_label_prefix(mean):
    """"(geh.; jmdn. durch einen Stich töten)" -> the meaning without the
    usage label, which belongs to the entry, not to the gloss."""
    if not mean:
        return mean
    out = _LABEL_PREFIX.sub("", mean).strip(" .;,:")
    return out or None


def extract_wendung(headword, body):
    """Body of an idiom-only entry:  IDIOM (label): MEANING: examples
    repeated, separated by the same bullet that marks a normal idiom block.
    The whole body is idiom material -- there is no definition+example part --
    so it is parsed here rather than by extract_phrases, which would file all
    of it as collocations."""
    out = []
    spans, start = [], 0
    for m in IDIOM_MARK.finditer(body):
        spans.append(body[start:m.start()])
        start = m.end()
    spans.append(body[start:])
    for span in spans:
        for unit in re.split(r"(?<=\))\.\s+", span):
            unit = unit.strip()
            if not unit:
                continue
            parts = split_top(unit, ":")
            mean = None
            if len(parts) >= 2:
                txt = parts[0]
                d = _strip_leading_grammar(parts[1])
                if d and len(d) > 2 and not LABEL_ONLY.match(d):
                    mean = clean(expand_abbrev(d, headword))[:220] or None
                rest = parts[2:]
            else:
                txt, mean = strip_gloss(unit)
                rest = []
            mean = strip_label_prefix(mean)
            txt = clean(expand_abbrev(_drop_label_tail(txt.strip()), headword))
            txt = SENSE_PREFIX.sub("", txt).strip()
            txt = re.sub(r"^\s*(?:\([^()]{1,40}\)|/[^/]{1,40}/)\s*", "", txt).strip()
            if (6 <= len(txt) <= 170 and " " in txt
                    and not JUNK.match(txt) and not LABEL_ONLY.match(txt)):
                out.append(("idiom", txt, mean, None))
            for chunk in rest:
                for ex in split_top(chunk, ";"):
                    ex = clean(expand_abbrev(ex, headword))
                    ex = SENSE_PREFIX.sub("", ex).strip()
                    if (4 <= len(ex) <= 240 and not JUNK.match(ex)
                            and not LABEL_ONLY.match(ex)):
                        # the example illustrates the wendung's one sense
                        out.append(("collocation", ex, None, mean))
    return out


# ------------------------------------------------ grammar-notation diversion

# Function words are described in Duden with metalanguage (/slash markers/,
# "(Präp. mit Dativ oder Akk.)", roman-numeral sections) rather than with
# definition+example, and the state machine cannot turn that into usable
# phrases.  Such entries are diverted whole to unmatched_enrichment so that no
# visible junk reaches the app, while the raw payload stays available.
# Metalanguage that Duden uses INSTEAD of an example: /slash markers/,
# part-of-speech headers, roman-numeral section numbers.  Note that
# "(auch ohne Präp.-Obj.)" is a normal valency note and must NOT count.
# Duden's metalanguage marker is a slash-delimited PHRASE ("/Grußformel/",
# "/kennzeichnet die Lage oberhalb von etwas/").  A slash that merely joins
# alternatives ("damit/davon", "gärte/gor", "km/h") never follows whitespace,
# which is what separates the two cases.
SLASHY = re.compile(r"(?:^|\s)/[^/]{2,90}(?:/|$)")
POSHEAD = re.compile(
    r"^\(?\s*(?:Präp|Konj|Adv|Pron|Art|Interj|Partikel|Num|Adj)\b"
    r"|^\(?\s*(?:mit|in|ohne)\s+(?:Dativ|Akk|Gen|Dat)\b")
ROMAN = re.compile(r"^[ivxIVX]{1,4}\s*[.)]\s")


def is_grammar_row(text):
    """True for a row that is grammar notation, not a usable example."""
    if POSHEAD.match(text) or ROMAN.match(text):
        return True
    if SLASHY.search(text):
        return True
    # a bare valency pattern such as "(etwas abblasen)" with nothing outside
    # the brackets is notation, not an example
    bare = re.sub(r"\([^()]*\)|\[[^\[\]]*\]", "", text).strip(" .,;:")
    if not bare:
        return True
    return False


def split_grammar_rows(phrases):
    """-> (keep, junk) for one entry's phrase list."""
    keep, junk = [], []
    for ph in phrases:
        (junk if ph[0] == "collocation" and is_grammar_row(ph[1]) else keep).append(ph)
    return keep, junk


def is_grammar_entry(e):
    """Whole entry is metalanguage (the closed-class function words)."""
    ph = e["phrases"]
    coll = [t for k, t, m, sc in ph if k == "collocation"]
    if len(ph) < 3 or not coll:
        return False
    bad = sum(1 for t in coll if is_grammar_row(t))
    return bad / len(coll) >= 0.40


# --------------------------------------------------------------------- parsing

def build_stream(doc, first=FIRST_PAGE, last=LAST_PAGE):
    """One alphabetical text stream for the whole body + offset->page map."""
    chunks, marks, heads = [], [], {}
    off = 0
    per_col = []
    for pno in range(first - 1, last):
        cols, hd = page_columns(doc[pno])
        heads[pno + 1] = hd
        for ci, c in enumerate(cols):
            t = flow(c)
            if not t:
                per_col.append((pno + 1, ci, 0))
                continue
            chunks.append(t)
            marks.append((off, pno + 1, ci))
            per_col.append((pno + 1, ci, len(t)))
            off += len(t) + 1
    return " ".join(chunks), marks, heads, per_col


def page_of(marks, pos):
    lo, hi = 0, len(marks) - 1
    best = marks[0]
    while lo <= hi:
        mid = (lo + hi) // 2
        if marks[mid][0] <= pos:
            best = marks[mid]
            lo = mid + 1
        else:
            hi = mid - 1
    return best[1]


def parse(doc, log=None):
    text, marks, heads, per_col = build_stream(doc)
    cands = candidates(text)
    keep = weighted_lis(cands, text)
    entries = []
    for n, i in enumerate(keep):
        c = cands[i]
        end = cands[keep[n + 1]]["pos"] if n + 1 < len(keep) else len(text)
        body = text[c["hend"]:end]
        hw = c.get("full") or c["hw"]
        ph = (extract_wendung(c["hw"], body) if c.get("wendung")
              else extract_phrases(c["hw"], body))
        entries.append({
            "headword": hw,
            "headword_norm": normalize_headword(hw),
            "page": page_of(marks, c["hstart"]),
            "grammar": c["tail"].strip() or None,
            "phrases": ph,
            "wendung": bool(c.get("wendung")),
            "dropped": len(body),
        })
    return entries, cands, keep, text, marks, per_col


# ------------------------------------------------------------------- db merge

def connect():
    con = sqlite3.connect(DB_PATH)
    con.execute("PRAGMA foreign_keys=ON")
    return con


OCR_REPAIR = os.path.join(PROJECT, "ocr_repair_candidates.tsv")


def load_repair_map():
    """Langenscheidt has ~672 OCR-corrupted headwords ("abonnjeren").  The
    project already ships a candidate repair list; it is READ ONLY, never
    applied to the entries table, and used purely to find the anchor."""
    m = defaultdict(set)
    if not os.path.exists(OCR_REPAIR):
        return m
    import csv
    with open(OCR_REPAIR, encoding="utf-8") as fh:
        for row in csv.DictReader(fh, delimiter="\t"):
            good = normalize_headword(row.get("pons_suggestion", ""))
            bad = row.get("langenscheidt_norm", "")
            if good and bad:
                m[good].add(bad)
    return m


def match_variants(hn, repair):
    """Duden is pre-1996 orthography ("Anschluß") and the scan loses the
    umlaut dots on capital vowels ("Arger", "Ahnlichkeit").  Try the exact
    key first, then these two systematic variants, then the Langenscheidt
    OCR repair list."""
    out = [hn]
    if "ß" in hn:
        out.append(hn.replace("ß", "ss"))
    for a, b in (("a", "ä"), ("o", "ö"), ("u", "ü")):
        if hn.startswith(a):
            out.append(b + hn[1:])
    out.extend(sorted(repair.get(hn, ())))
    seen, res = set(), []
    for v in out:
        if v not in seen:
            seen.add(v)
            res.append(v)
    return res


def anchor_index(con):
    """headword_norm -> (list of langenscheidt ids, list of pons ids)."""
    ls, po = defaultdict(list), defaultdict(list)
    for eid, hn, src in con.execute(
            "SELECT id, headword_norm, source FROM entries"):
        (ls if src == "langenscheidt" else po)[hn].append(eid)
    return ls, po


def merge(entries, restart=False, resume=True):
    con = connect()
    cur = con.cursor()
    if restart:
        cur.execute("DELETE FROM phrases WHERE source=?", (SOURCE,))
        cur.execute("DELETE FROM unmatched_enrichment WHERE source=?", (SOURCE,))
        con.commit()
        if os.path.exists(STATE_PATH):
            os.remove(STATE_PATH)
    done = 0
    if resume and os.path.exists(STATE_PATH):
        done = json.load(open(STATE_PATH)).get("entries_done", 0)
    ls, po = anchor_index(con)
    repair = load_repair_map()
    stats = Counter()
    multi = Counter()
    samples = []
    skipped = open(SKIP_LOG, "a" if done else "w", encoding="utf-8")
    for n, e in enumerate(entries):
        if n < done:
            continue
        hn = e["headword_norm"]
        if not hn or len(hn) < 2:
            stats["bad_headword"] += 1
            skipped.write(f"p{e['page']}\tbad_headword\t{e['headword']!r}\n")
            continue
        variants = match_variants(hn, repair)
        ids, matched_src, used = [], None, None
        # An EXACT hit in either source beats a variant hit in the anchor.
        # Without this, Duden's "Ohr" lost to the anchor's "Öhr" through the
        # restored-umlaut fallback and the whole ear entry was filed under
        # "eye of a needle", because Langenscheidt has no "Ohr" row at all.
        for src, table in (("langenscheidt", ls), ("pons", po)):
            if table.get(hn):
                ids, matched_src, used = table[hn], src, hn
                break
        if not ids:
            for src, table in (("langenscheidt", ls), ("pons", po)):
                for v in variants[1:]:
                    if table.get(v):
                        ids, matched_src, used = table[v], src, v
                        break
                if ids:
                    break
        if ids and used != hn:
            stats["matched_via_variant"] += 1
        if not e["phrases"]:
            stats["no_phrases"] += 1
            skipped.write(f"p{e['page']}\tno_phrases\t{e['headword']!r}\n")
        # entries that are metalanguage rather than definition+example never
        # reach `phrases`; the raw payload is parked instead
        if is_grammar_entry(e):
            stats["diverted_grammar_entry"] += 1
            skipped.write(f"p{e['page']}\tgrammar_entry\t{e['headword']!r}\n")
            cur.execute(
                "INSERT INTO unmatched_enrichment(headword, headword_norm, payload, source)"
                " VALUES (?,?,?,?)",
                (e["headword"], hn,
                 json.dumps({"reason": "grammar_entry", "page": e["page"],
                             "grammar": e["grammar"], "phrases": e["phrases"]},
                            ensure_ascii=False), SOURCE))
            continue
        keep_ph, junk_ph = split_grammar_rows(e["phrases"])
        if junk_ph:
            stats["diverted_grammar_rows"] += len(junk_ph)
            stats["entries_with_diverted_rows"] += 1
            cur.execute(
                "INSERT INTO unmatched_enrichment(headword, headword_norm, payload, source)"
                " VALUES (?,?,?,?)",
                (e["headword"], hn,
                 json.dumps({"reason": "grammar_rows", "page": e["page"],
                             "phrases": junk_ph}, ensure_ascii=False), SOURCE))
        if not ids:
            stats["unmatched"] += 1
            cur.execute(
                "INSERT INTO unmatched_enrichment(headword, headword_norm, payload, source)"
                " VALUES (?,?,?,?)",
                (e["headword"], hn,
                 json.dumps({"reason": "no_anchor", "page": e["page"],
                             "grammar": e["grammar"], "phrases": keep_ph},
                            ensure_ascii=False),
                 SOURCE))
            continue
        stats["matched"] += 1
        stats["matched_" + matched_src] += 1
        if len(ids) > 1:
            stats["multi_match"] += 1
            multi[len(ids)] += 1
        for eid in ids:
            for ptype, txt, mean, sctx in keep_ph:
                cur.execute(
                    "INSERT INTO phrases(entry_id, phrase_type, text, meaning,"
                    " source, sense_context) VALUES (?,?,?,?,?,?)",
                    (eid, ptype, txt, mean, SOURCE, sctx))
                stats["rows_" + ptype] += 1
                if mean:
                    stats["rows_with_meaning"] += 1
                if sctx:
                    stats["rows_with_sense_context"] += 1
        if n % 500 == 0:
            con.commit()
            json.dump({"entries_done": n}, open(STATE_PATH, "w"))
    con.commit()
    json.dump({"entries_done": len(entries)}, open(STATE_PATH, "w"))
    skipped.close()
    con.close()
    return stats, multi


# ------------------------------------------------------------------------ cli

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sample", type=int, default=0)
    ap.add_argument("--full", action="store_true")
    ap.add_argument("--restart", action="store_true")
    ap.add_argument("--dump", type=str, default="")
    args = ap.parse_args()

    t0 = time.time()
    doc = pymupdf.open(PDF_PATH)
    entries, cands, keep, text, marks, per_col = parse(doc)
    print(f"parsed {len(entries)} headwords from {len(cands)} candidates "
          f"in {time.time()-t0:.1f}s", file=sys.stderr)

    if args.dump:
        with open(args.dump, "w", encoding="utf-8") as fh:
            for e in entries:
                fh.write(json.dumps(e, ensure_ascii=False) + "\n")

    if args.sample:
        step = max(1, len(entries) // args.sample)
        for e in entries[::step][:args.sample]:
            print(f"\n=== {e['headword']}  (norm={e['headword_norm']}, p{e['page']}, "
                  f"{len(e['phrases'])} phrases)")
            for ptype, txt, mean, sctx in e["phrases"][:6]:
                print(f"   [{ptype}] {txt}" + (f"   :: {mean}" if mean else "")
                      + (f"   <{sctx}>" if sctx else ""))
        return

    if args.full:
        stats, multi = merge(entries, restart=args.restart)
        print(json.dumps(dict(stats), indent=2, ensure_ascii=False))
        print("multi-match histogram:", dict(multi))


if __name__ == "__main__":
    main()
