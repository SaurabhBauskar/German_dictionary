#!/usr/bin/env python3
"""Langenscheidt Großwörterbuch DaF -> dictionary.db (anchor source).

Structure that this parser relies on (verified against the PDF):

  * Dictionary body runs from page 41 to the end; pages 1-40 are front matter.
  * Two columns. The column split is found per page from the widest vertical
    whitespace band between x=150 and x=320, because the scan skew shifts the
    columns by up to ~25pt from page to page (a fixed x=246 boundary is wrong
    for most pages).
  * Inside a column, body lines share a common left indent. Headwords hang
    ~4pt to the left of that indent. So the headword test is
    "starts with a bold 7pt glyph AND x0 < median(body indent) - 2".
    This is scale/skew invariant, unlike a hard-coded x0 threshold.
  * Sense markers (the boxed numbers) are Arial-BoldMT at size ~7.5 while all
    other bold text is exactly 7.0. OCR renders the glyphs as El / B / 0 / H /
    Ei / 1 / U, which is unusable as a text signal, but the 7.5pt size is a
    perfectly reliable one. -> SENSE_MARK
  * Single-character bold 7.0 runs are the "compound words" / "idiom" pointer
    glyphs (OCR'd as Q, ss, K, ...). -> COMPOUND_MARK
  * The frequency star is SimSun 8.5 U+2605, sometimes OCR'd as '*'.
  * Line-wrap hyphens are real U+00AD soft hyphens, so rejoining is exact.

Usage:
    python parse_langenscheidt.py --sample 20      # show sample, write nothing
    python parse_langenscheidt.py --full           # full parse (resumable)
    python parse_langenscheidt.py --full --restart # wipe langenscheidt rows first
"""

from __future__ import annotations

import argparse
import itertools
import json
import os
import re
import sqlite3
import sys
import time
import unicodedata

import pdfplumber

from normalize import normalize_headword
from ocr_repair import Repairer

# --------------------------------------------------------------------------- paths
PROJECT = os.path.dirname(os.path.abspath(__file__))
PDF_PATH = os.path.join(
    PROJECT,
    "pdfs",
    "Langenscheidt_Großwörterbuch_Deutsch_als_Fremdsprache_-_with_--_Dieter_Götz__"
    "Arndt_Knieper_--_Langenscheidt_Monolingual_Standard_Dictionary_German__--_"
    "isbn13_9783125140660_--_1c6b0b89e8f614f9a3f299c5a629ddd8_--_Ann.pdf",
)
DB_PATH = os.path.join(PROJECT, "dictionary.db")
SCHEMA_PATH = os.path.join(PROJECT, "schema.sql")
SKIP_LOG = os.path.join(PROJECT, "parse_langenscheidt_skipped.log")
STATE_PATH = os.path.join(PROJECT, "parse_langenscheidt_state.json")

SOURCE = "langenscheidt"
FIRST_PAGE = 41
# The A-Z body ends on page 1326 ("zwo - Zyste"); 1327 is "Anhang".
# The old LAST_PAGE=1350 swallowed the appendices, and the irregular-verb
# table in particular re-emitted ~150 lemmas that already exist in the body
# ("backen", "beginnen", "bergen", ...). Every one of those cost a duplicate
# key bump and polluted homonym_index. The table is still read, but as word
# forms only — see irregular_verb_forms().
LAST_PAGE = 1326
APPENDIX_FIRST_PAGE = 1327
APPENDIX_LAST_PAGE = 1350

SENSE_MARK = "\x01"      # boxed sense number
COMPOUND_MARK = "\x04"   # compound / derivative pointer glyph

# Glyphs the frequency star survives OCR as. ★ (SimSun 8.5) is the clean
# case; ♦ and * are the same mark read through a different font, and they
# are just as common. Restricting STARS to "★☆*" was the whole of defect 7:
# every ♦-marked core word lost its star, and the ♦ ones that OCR left
# non-bold lost the entire ENTRY, because nothing then looked like a headword.
# Only ever tested against the FIRST visible glyph of a line — a '*' in the
# middle of a line is a footnote or an "* Abb. unter" cross-reference.
STARS = "★☆♦◆*"

REPAIRER = Repairer()

# --------------------------------------------------------------------------- fonts


def _is_bold(c) -> bool:
    return "Bold" in c.get("fontname", "")


def _is_italic(c) -> bool:
    return "Italic" in c.get("fontname", "")


def base_font_size(chars) -> float:
    """Modal body-text size of a page.

    The scan is not typographically uniform: many pages are set in ArialMT
    7.0pt (sense markers 7.5pt, POS labels 4.8pt) while many others are set in
    ArialNarrow 8.5pt (sense markers 9.5pt, POS labels 6.0pt). Hard-coded
    sizes silently detect zero headwords on the second kind of page, so every
    size test below is expressed relative to this value.
    """
    hist = {}
    for c in chars:
        if c["top"] < 35 or not c["text"].strip():
            continue
        s = round(c.get("size", 0) * 2) / 2
        if s < 4 or s > 14:
            continue
        hist[s] = hist.get(s, 0) + 1
    if not hist:
        return 7.0
    return max(hist.items(), key=lambda kv: kv[1])[0]


def _is_sense_glyph(c, base) -> bool:
    s = c.get("size", 0)
    return _is_bold(c) and base + 0.3 <= s <= base + 2.6


def _is_body_bold(c, base) -> bool:
    return _is_bold(c) and c.get("size", 0) < base + 0.3


def _is_small(size, base) -> bool:
    return size <= base - 0.6


# --------------------------------------------------------------------------- layout


def column_split(chars) -> float:
    """Widest vertical whitespace band between the two text columns."""
    occupied = set()
    for c in chars:
        if c["top"] < 35:
            continue
        for b in range(int(c["x0"]), int(c["x1"]) + 1):
            occupied.add(b)
    best = None
    run_start = None
    for x in range(150, 330):
        if x not in occupied:
            if run_start is None:
                run_start = x
        else:
            if run_start is not None:
                if best is None or (x - run_start) > (best[1] - best[0]):
                    best = (run_start, x)
                run_start = None
    if run_start is not None and (best is None or (330 - run_start) > (best[1] - best[0])):
        best = (run_start, 330)
    if best is None or (best[1] - best[0]) < 2:
        return 246.0
    return (best[0] + best[1]) / 2.0


def cluster_lines(chars):
    """Group chars into visual lines (tolerance 5pt, which also pulls the
    4.8pt POS label and the frequency star onto the headword line)."""
    chars = sorted(chars, key=lambda c: (c["top"], c["x0"]))
    lines, cur = [], []
    for c in chars:
        if cur and c["top"] - cur[0]["top"] > 5.0:
            lines.append(cur)
            cur = []
        cur.append(c)
    if cur:
        lines.append(cur)
    return [sorted(ln, key=lambda c: c["x0"]) for ln in lines]


def render_line(line_chars, base):
    """Return the line text with sense/compound glyphs replaced by markers.

    runs carry both the raw and the rendered text so that the headword parser
    sees exactly the same markers as the body text does.
    """
    runs = []  # (kind, size, raw_text, rendered_text)
    for key, grp in itertools.groupby(
        line_chars,
        key=lambda c: (
            "S" if _is_sense_glyph(c, base) else "B" if _is_bold(c) else "I" if _is_italic(c) else "R",
            round(c.get("size", 0) * 2) / 2,
        ),
    ):
        kind, size = key
        text = "".join(c["text"] for c in grp)
        if "\u25a1" in text:
            # A literal white square survives OCR on some pages even when the
            # glyph was not lifted to the larger bold size. It never occurs in
            # running text, so it is always a sense boundary.
            text = text.replace("\u25a1", SENSE_MARK)
            runs.append((kind, size, text, text))
            continue
        if kind == "S":
            rendered = SENSE_MARK if text.strip() else " "
        elif kind == "B" and len(text.strip()) == 1 and text.strip() not in "([{":
            rendered = COMPOUND_MARK
        else:
            rendered = text
        runs.append((kind, size, text, rendered))
    return "".join(r[3] for r in runs), runs


def page_columns(page):
    """-> [(side, [line dicts])] in reading order: left column then right."""
    chars = [c for c in page.chars if c["top"] >= 35]
    split = column_split(page.chars)
    base = base_font_size(page.chars)
    result = []
    for side, lo, hi in (("L", -1e9, split), ("R", split, 1e9)):
        col = [c for c in chars if lo <= c["x0"] < hi]
        raw_lines = cluster_lines(col)
        lines = []
        for lc in raw_lines:
            visible = [c for c in lc if c["text"].strip()]
            if not visible:
                continue
            text, runs = render_line(lc, base)
            first = visible[0]
            star = first["text"] in STARS or (
                len(visible) > 1 and visible[0]["text"] in STARS
            )
            # find first char that is not a star / not whitespace
            k = 0
            while k < len(visible) and visible[k]["text"] in STARS:
                k += 1
            anchor = visible[k] if k < len(visible) else visible[0]
            lines.append(
                {
                    "x0": visible[0]["x0"],
                    "top": visible[0]["top"],
                    "text": text,
                    "runs": runs,
                    "chars": lc,
                    "star": star,
                    "bold_start": _is_body_bold(anchor, base),
                    "anchor_x0": anchor["x0"],
                    "base": base,
                }
            )
        result.append((side, lines))
    return result


def mark_headwords(lines):
    """Headword = bold start hanging left of the column's body indent."""
    body_x = sorted(ln["x0"] for ln in lines if not ln["bold_start"] and not ln["star"])
    if len(body_x) >= 4:
        indent = body_x[len(body_x) // 2]
    elif lines:
        indent = min(ln["x0"] for ln in lines) + 4.0
    else:
        return
    for ln in lines:
        ln["is_headword"] = (
            (ln["bold_start"] or ln["star"])
            and ln["anchor_x0"] < indent - 2.0
            and bool(ln["text"].strip())
        )
    for ln in lines:
        if not ln.get("is_headword"):
            _recover_lost_headword(ln, indent)


def _recover_lost_headword(ln, indent) -> bool:
    """Rescue a headword whose leading glyph OCR turned into junk.

    Nothing but the frequency star is allowed to hang left of the body indent,
    so a line whose first BOLD glyph hangs there is a headword even when one
    or two stray characters precede it. Two things produce those strays:

      * the star read as letters — "unangenehm" came out as italic "ir" plus
        the bold lemma, and the whole entry was silently appended to the
        previous one;
      * the initial letter duplicated by the scan ("E" + "Echo", "M" + "Made").

    The two are told apart by whether the stray matches the lemma's own first
    letter. Only the first case gets a star. Measured at ~6 lines per 120
    pages, so this is a small, bounded rescue, not a second headword rule.
    """
    vis = [c for c in ln["chars"] if c["text"].strip()]
    if not vis:
        return False
    base = ln["base"]
    k = 0
    while k < len(vis) and not _is_body_bold(vis[k], base) and vis[k]["text"] not in STARS:
        k += 1
    if k == 0 or k > 2 or k >= len(vis):
        return False
    if vis[k]["x0"] >= indent - 2.0:
        return False
    j = k
    while j < len(vis) and _is_body_bold(vis[j], base):
        j += 1
    if j - k < 3:                       # a real lemma, not a stray bold glyph
        return False

    prefix = "".join(c["text"] for c in vis[:k]).strip()
    for pos, c in enumerate(ln["chars"]):
        if c is vis[k]:
            break
    else:
        return False
    newchars = ln["chars"][pos:]
    text, runs = render_line(newchars, base)
    ln["chars"] = newchars
    ln["runs"] = runs
    ln["text"] = text
    ln["x0"] = ln["anchor_x0"] = vis[k]["x0"]
    ln["bold_start"] = True
    ln["star"] = prefix.lower() != vis[k]["text"].lower()
    ln["is_headword"] = True
    return True


# --------------------------------------------------------------------------- text cleanup

RUNNING_HEADER_RE = re.compile(r"^\s*\d{1,4}\s*[■\-–]|[■\-–]\s*\d{1,4}\s*$")


def join_lines(texts):
    """Rejoin soft-hyphenated line breaks; otherwise join with a space."""
    out = ""
    for t in texts:
        t = t.rstrip()
        if not t:
            continue
        if out.endswith("\xad"):
            out = out[:-1] + t.lstrip()
        elif out:
            out += " " + t.lstrip()
        else:
            out = t.lstrip()
    return out.replace("\xad", "")


def tidy(text: str) -> str:
    text = text.replace("\xad", "")
    text = text.replace("■", " ")
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\s+([,;.:!?])", r"\1", text)
    return text.strip(" \t;,")


# --------------------------------------------------------------------------- headword

POS_VOCAB = {
    "verb": "verb",
    "adjektiv": "adjektiv",
    "adverb": "adverb",
    "substantiv": "substantiv",
    "nomen": "substantiv",
    "präposition": "präposition",
    "praposition": "präposition",
    "konjunktion": "konjunktion",
    "pronomen": "pronomen",
    "partikel": "partikel",
    "artikel": "artikel",
    "numerale": "numerale",
    "zahlwort": "numerale",
    "interjektion": "interjektion",
    "abkürzung": "abkürzung",
    "suffix": "suffix",
    "präfix": "präfix",
}

FUNCTION_WORDS = {
    "sein", "tun", "haben", "werden", "lassen", "gehen", "machen", "kommen",
    "nicht", "kein", "sich", "man", "es", "zu", "auf", "an", "in", "aus",
    "bei", "mit", "von", "vor", "für", "um", "war", "ist", "hat", "wie",
    "und", "oder", "aber", "dass", "wenn", "los", "weh", "da", "so", "wo",
    "gut", "nur", "mehr", "viel", "alle",
}

PHRASE_STARTERS = {
    "in", "auf", "mit", "im", "vor", "zu", "an", "von", "für", "bei", "ohne",
    "um", "nach", "über", "unter", "aus", "gegen", "durch", "zum", "zur",
    "ans", "aufs", "beim", "vom", "am", "jemandem", "jemanden", "jemand",
    "jemandes", "etwas", "sich", "der", "die", "das", "des", "dem", "den",
    "ein", "eine", "einen", "einem", "einer", "eines", "kein", "keine",
}

SUPERS = {"¹": 1, "²": 2, "³": 3, "⁴": 4}


def split_headword(bold_text: str):
    """-> (headword, syllabification, homonym_index, is_star, pos, hom_source).

    hom_source is 'super' when the source printed a ¹²³ superscript, 'digit'
    when OCR flattened one to a trailing plain numeral, None otherwise. It is
    what entries.is_true_homonym is built from — without it a bumped duplicate
    key is indistinguishable from a real homonym.
    """
    raw = bold_text
    # Leading-glyph test only: a star is printed before the lemma, never
    # inside it, and '*' inside bold text is a cross-reference mark.
    star = raw.lstrip()[:1] in STARS if raw.strip() else False
    txt = raw
    for s in "★☆♦◆►▶▸●•■□":
        txt = txt.replace(s, " ")
    txt = txt.replace("|", "")          # Langenscheidt syllable bar
    txt = txt.lstrip("* ").strip()
    txt = re.sub(r"\s+", " ", txt)
    # Boxed info panels ("____ SPRACHGEBRAUCH") are not entries.
    if "___" in txt:
        return "", raw.strip(), 0, star, None, None
    # A bold collocation may run straight on from the headword
    # ("lästig (jemandem) lästig") - the headword never contains a bracket.
    # "Aufbruch(s)stimmung", "Ausfall(s)tor": the bracket is a linking-element
    # infix and the lemma continues after it. Cutting at '(' turned these into
    # second copies of "Aufbruch" / "Ausfall", each costing a duplicate-key
    # bump. Only 1-2 lowercase letters followed by more of the word qualify,
    # so "(jemandem) lästig" and "(-(e)s, -e)" are untouched.
    txt = re.sub(r"\(([a-zäöüß]{1,2})\)(?=[A-Za-zÄÖÜäöüß])", r"\1", txt)
    if txt.startswith("("):
        txt = re.sub(r"^\([^)]*\)\s*", "", txt)
    cut = txt.find("(")
    if cut > 0:
        txt = txt[:cut].strip()
    for mark in (SENSE_MARK, COMPOUND_MARK):
        if mark in txt:
            txt = txt.split(mark)[0].strip()
    if not txt:
        return "", raw.strip(), 0, star, None, None

    # OCR merges the 4.8pt POS label into the headword: "abbauenvERB".
    # Only strip when the suffix has an odd case pattern (vERB / VERB /
    # ADJEKTIV) so that real words like "Hilfsverb" survive untouched.
    pos_from_hw = None
    m = re.search(
        r"(?i)(verb|adjektiv|adverb|nomen|substantiv|pr[aä]position|konjunktion|"
        r"pronomen|partikel|artikel|numerale|interjektion|abk[uü]rzung)[;,.:]?\s*$",
        txt,
    )
    if m and m.start() >= 3:
        suffix = m.group(1)
        weird = (suffix != suffix.lower()) and (
            suffix.isupper() or any(a.islower() and b.isupper()
                                    for a, b in zip(suffix, suffix[1:]))
        )
        prev_ch = txt[m.start() - 1]
        prev_lower = prev_ch.islower() or prev_ch == "/"
        if weird and prev_lower:
            pos_from_hw = POS_VOCAB.get(suffix.lower().replace("ä", "a"), None) \
                or POS_VOCAB.get(suffix.lower())
            txt = txt[: m.start()].rstrip()

    syll = txt

    # homonym: superscript or a trailing plain digit OCR'd from one
    homonym = 0
    hom_source = None
    m = re.search(r"([¹²³⁴])\s*$", txt)
    if m:
        homonym = SUPERS[m.group(1)]
        hom_source = "super"
        txt = txt[: m.start()].rstrip()
    else:
        m = re.match(r"^(.*[^\W\d_])([1-4])$", txt, flags=re.UNICODE)
        if m and len(m.group(1)) >= 2:
            homonym = int(m.group(2))
            hom_source = "digit"
            txt = m.group(1)

    # variant lists: "A, a" / "laufen lassen, laufenlassen" -> first variant
    if "," in txt:
        txt = txt.split(",")[0].strip()

    # syllable typography
    txt = txt.replace("·", "").replace("∙", "").replace("•", "").replace("*", "")

    # Spaces inside a headword are usually OCR'd syllable dots
    # ("Be schäf ti gung"), but a few headwords really are multi-word
    # ("laufen lassen"). Syllables are short, so a genuine multi-word entry is
    # the one with two or more long tokens. NB: headword_norm is unaffected
    # either way, because normalize_headword drops spaces - this only decides
    # the display form.
    # A bold idiom can run straight on from the bold headword with no
    # intervening non-bold run ("Anbetracht in Anbetracht", "Anhieb auf
    # Anhieb"). If the second token is a preposition/determiner/placeholder,
    # the lemma has ended.
    tokens = [t for t in txt.split(" ") if t]
    if (
        len(tokens) > 1
        and len(tokens[0]) >= 5                       # a full lemma, not a syllable
        and any(len(t) >= 5 for t in tokens[1:])      # real words follow, not syllables
        and tokens[1].split("/")[0].lower() in PHRASE_STARTERS
    ):
        # NB: the length guards matter. Without them "un an ge nehm" (a
        # syllabified headword whose 2nd syllable is "an") collapses to "un".
        txt = tokens[0]

    tokens = [t for t in txt.split(" ") if t]
    if len(tokens) > 1:
        long_tokens = sum(1 for t in tokens if len(t) >= 6)
        two_words = len(tokens) == 2 and all(t.lower() in FUNCTION_WORDS for t in tokens)
        if long_tokens < 2 and not two_words:
            txt = "".join(tokens)

    # syllable hyphens: "aa-sen" -> "aasen" (only between two lowercase letters)
    txt = re.sub(r"(?<=[a-zäöüß])-(?=[a-zäöüß])", "", txt)

    return txt.strip(), syll.strip(), homonym, star, pos_from_hw, hom_source


GENDER_RE = re.compile(r"^\(?\s*(der|die|das)\b\)?\s*[;,]?", re.IGNORECASE)

POS_LABEL_RE = re.compile(
    r"(?i)\b(verb|adjektiv|adverb|nomen|substantiv|pr[aä]position|konjunktion|"
    r"pronomen|partikel|artikel|numerale|zahlwort|interjektion|abk[uü]rzung|"
    r"suffix|pr[aä]fix)\b"
)


def _strip_pos_labels(runs, base=7.0):
    """Remove the 4.8-6pt POS-label glyph runs, and only those.

    The OCR sometimes renders ordinary body words at 5-6pt too ("so," in
    "abbaubar adjektiv so, dass ..."), so a blanket size filter silently eats
    real text. Instead each consecutive small-size group has at most one POS
    label removed from it and the remainder is kept.
    """
    out = []
    k = 0
    while k < len(runs):
        kind, size, raw, rendered = runs[k]
        if _is_small(size, base) and kind != "S":
            group = []
            while k < len(runs) and _is_small(runs[k][1], base) and runs[k][0] != "S":
                group.append(runs[k])
                k += 1
            joined = "".join(g[3] for g in group)
            stripped = POS_LABEL_RE.sub("", joined, count=1)
            out.append(stripped)
        else:
            out.append(rendered)
            k += 1
    return "".join(out)


def _looks_like_inflection(text: str) -> bool:
    """Only treat a bracket right after the headword as inflection data.

    "(-(e)s, -e)", "(hat)", "(lief, ist gelaufen)" are inflections;
    "(vor allem im sexuellen Verhalten)" is a usage note and must stay in the
    definition text.
    """
    t = text.strip()
    if not t or len(t) > 90:
        return False
    if re.fullmatch(r"(hat|ist|hat/ist|ist/hat)", t, flags=re.IGNORECASE):
        return True
    if t.startswith("-"):
        return True
    if re.match(r"^-|^\(-", t):
        return True
    if AUX_RE.search(t) and "," in t and len(t.split()) <= 12:
        return True
    if re.match(r"^(Plural|Singular|kein Plural|nur Singular)", t):
        return True
    return False


def extract_inflection(body: str):
    """Pull the inflection bracket off the front of the joined entry body.

    It has to run after the lines are joined: brackets such as
    "(ließ laufen, hat laufen lassen/laufenlassen)" wrap across a line break,
    so they are not complete on the headword line alone.
    """
    head_zone = body.split(SENSE_MARK)[0]
    m = re.match(r"[\s;,\xad]*\(([^()]*(?:\([^()]*\)[^()]*)*)\)", head_zone)
    if m and _looks_like_inflection(m.group(1)):
        return m.group(1).strip(), body[: m.start()] + body[m.end():]
    return None, body


def parse_headword_line(line):
    """Extract headword, pronunciation, POS, gender and the inflection bracket."""
    runs = line["runs"]
    base = line.get("base", 7.0)

    # leading bold 7pt run (may be preceded by the SimSun star run)
    bold_parts = []
    i = 0
    while i < len(runs):
        kind, size, text, _rendered = runs[i]
        if kind == "B" and size < base + 0.3:
            # A sense/compound glyph rendered at body size still ends the
            # headword: "abbiegen [SENSE] jemand/etwas biegt ab".
            if SENSE_MARK in _rendered or COMPOUND_MARK in _rendered:
                cut = min(x for x in (_rendered.find(SENSE_MARK),
                                      _rendered.find(COMPOUND_MARK)) if x >= 0)
                bold_parts.append(_rendered[:cut])
                break
            bold_parts.append(text)
            i += 1
        elif _is_small(size, base) and bold_parts and POS_LABEL_RE.search(text):
            # merged POS label glyphs sitting inside the headword run
            i += 1
        elif not text.strip() or text.strip() in "★☆*":
            i += 1
            if bold_parts:
                if not (i < len(runs) and runs[i][0] == "B" and runs[i][1] < base + 0.3):
                    break
        else:
            break
    bold_text = "".join(bold_parts)
    if not bold_text.strip():
        # OCR occasionally loses the bold attribute on a headword (mostly on
        # starred core entries: "Ei", "Rose", "schwarz", "weit"). The hanging
        # indent still identified the line, so recover the lemma from the
        # plain text: drop the merged POS label, stop at the first bracket or
        # sense marker, keep the first token, and cut it at an internal
        # capital ("schwarzADjEKTivDdie" -> "schwarz").
        tail = _strip_pos_labels(runs[i:], base)
        tail = re.split(r"[\[(\u25c4" + SENSE_MARK + "]", tail)[0]
        tail = tail.replace("\xad", "").strip()
        token = tail.split(" ")[0] if tail else ""
        m = re.match(r"^[A-ZÄÖÜ]?[a-zäöüß0-9\u00b7\-]*", token)
        bold_text = (m.group(0) if m else "").strip()
        if len(bold_text) < 1:
            return None

    headword, syll, homonym, star_in_bold, pos_from_hw, hom_source = split_headword(bold_text)
    if not headword:
        return None

    # Body: drop the tiny POS-label runs, keep soft hyphens for the rejoin step.
    rest = _strip_pos_labels(runs[i:], base)

    # POS label: the tiny (<= 6.3pt) glyph runs on this line
    small = "".join(t for k, s, t, _r in runs if _is_small(s, base) and k != "S")
    small = re.sub(r"[^A-Za-zÄÖÜäöüß]+", " ", small).strip().lower()
    pos = pos_from_hw
    for token in small.split():
        if token in POS_VOCAB:
            pos = POS_VOCAB[token]
            break

    # pronunciation
    pron = None
    m = re.match(r"\s*\[([^\]]{1,40})\]", rest)
    if m:
        pron = m.group(1).replace("|", "/").strip()
        rest = rest[m.end():]

    # gender (rendered italic straight after the headword)
    gender = None
    m = GENDER_RE.match(rest.strip())
    if m:
        gender = m.group(1).lower()
        rest = rest.strip()[m.end():]
    else:
        m = re.match(r"\s*\(?(der|die|das)\)?\s*[;,]", rest)
        if m:
            gender = m.group(1).lower()
            rest = rest[m.end():]

    if pos is None and gender:
        pos = "substantiv"

    return {
        "headword": headword,
        "syllabification": syll,
        "homonym": homonym,
        "hom_source": hom_source,
        "star": line["star"] or star_in_bold,
        "pronunciation": pron,
        "part_of_speech": pos,
        "gender": gender,
        "body": rest,
    }


# --------------------------------------------------------------------------- inflections

AUX_RE = re.compile(r"\b(hat|ist|haben|sein)\b")


def strip_syllables(word: str) -> str:
    w = word.replace("·", "").replace("\xad", "").strip()
    w = re.sub(r"(?<=[a-zäöüß])[ -](?=[a-zäöüß])", "", w)
    return w.strip()


def expand_noun_suffix(stem: str, suffix: str):
    """'-(e)s' + Haus -> ['Hauses', 'Hauss']? no: -> ['Hauses','Haus s'] guarded."""
    out = []
    s = suffix.strip()
    if not s:
        return out
    if not s.startswith("-"):
        # a full form is printed, e.g. "Häu·ser"
        f = strip_syllables(s)
        if f and f not in {"-", "kein"} and len(f) > 1:
            out.append(f)
        return out
    tail = s[1:]
    if tail == "":
        out.append(stem)                       # "(-, -en)" genitive == headword
        return out
    # "(e)s" -> both "es" and "s"
    variants = []
    if "(" in tail:
        variants.append(tail.replace("(", "").replace(")", ""))
        variants.append(re.sub(r"\([^)]*\)", "", tail))
    else:
        variants.append(tail)
    for v in variants:
        v = v.strip()
        if not v or not re.fullmatch(r"[a-zäöüßn]{1,4}", v):
            continue
        out.append(stem + v)
    return out


def noun_forms(headword: str, infl: str):
    """('-(e)s, -e') -> [(form, type), ...]."""
    forms = []
    if not infl:
        return forms
    body = infl.split(";")[0]
    parts = [p.strip() for p in body.split(",")]
    if not parts:
        return forms
    stem = headword
    kinds = ["genitive", "plural"]
    for idx, part in enumerate(parts[:2]):
        if not part or part in {"-"} and idx == 1:
            continue
        kind = kinds[idx]
        if part.lower().startswith("plural"):
            continue
        for alt in re.split(r"\s*/\s*", part):
            alt = alt.strip()
            if not alt or alt.startswith("gesprochen") or " " in alt.strip("-"):
                continue
            for f in expand_noun_suffix(stem, alt):
                forms.append((f, kind))
    return forms


def verb_forms(infl: str):
    """('läuft, lief, ist gelaufen') -> [(form, type), ...]."""
    forms = []
    if not infl or not AUX_RE.search(infl):
        return forms
    parts = [p.strip() for p in infl.split(",") if p.strip()]
    perfect_idx = None
    for k, p in enumerate(parts):
        if AUX_RE.search(p):
            perfect_idx = k
            break
    if perfect_idx is None:
        return forms
    before = parts[:perfect_idx]
    perfect = parts[perfect_idx]

    if len(before) == 1:
        labelled = [(before[0], "preterite")]
    elif len(before) >= 2:
        labelled = [(before[-2], "present_3sg"), (before[-1], "preterite")]
    else:
        labelled = []

    for text, kind in labelled:
        # NB: do NOT use strip_syllables here - it would also swallow the
        # space in separable forms like "schrieb ab".
        t = text.replace("\xad", "").replace("\u00b7", "")
        t = re.sub(r"\b(sich|jemanden|jemandem|etwas|es)\b", " ", t)
        t = re.sub(r"\s+", " ", t).strip()
        if not t:
            continue
        for alt in re.split(r"\s*/\s*", t):
            alt = alt.strip()
            if alt:
                forms.append((alt, kind))

    # participle: "hat sich geaalt" -> "geaalt", "ist abgefahren" -> "abgefahren"
    p = perfect.replace("\xad", "").replace("\u00b7", "")
    p = re.sub(r"\b(hat|ist|haben|sein|sich|jemanden|jemandem|etwas|es)\b", " ", p)
    p = re.sub(r"\s+", " ", p).strip()
    for alt in re.split(r"\s*/\s*", p):
        alt = alt.strip()
        if alt and " " not in alt:
            forms.append((alt, "participle"))
        elif alt:
            forms.append((alt, "participle"))
    return forms


# --------------------------------------------------------------------------- senses

USAGE_LABELS = {
    "gesprochen", "geschrieben", "abwertend", "veraltend", "veraltet", "historisch",
    "admin", "besonders", "meist", "oft", "selten", "humorvoll", "ironisch",
    "vulgär", "derb", "süddeutsch", "norddeutsch", "österreichisch", "schweizerisch",
    "gehoben", "literarisch", "technik", "medizin", "sport", "recht", "militärisch",
    "religion", "musik", "kunst", "politik", "wirtschaft", "biologie", "chemie",
    "physik", "mathematik", "sprachwissenschaft", "landschaftlich", "fachsprachlich",
    "umgangssprachlich", "papierdeutsch", "regional", "veraltend", "poetisch",
}


def split_senses(body: str):
    chunks = body.split(SENSE_MARK)
    lead = tidy(chunks[0])
    rest = [tidy(c) for c in chunks[1:]]
    senses = []
    if rest:
        if len(lead) >= 20:
            senses.append(lead)
        senses.extend(c for c in rest if c)
    else:
        if lead:
            senses.append(lead)
    return senses


def split_definition(text: str):
    text = text.replace(COMPOUND_MARK, " ▸ ")
    text = re.sub(r"\s+", " ", text).strip()
    # usage label(s) at the start
    label = None
    m = re.match(r"^((?:[A-Za-zÄÖÜäöüß]+)(?:\s*,\s*[A-Za-zÄÖÜäöüß]+){0,2})\b", text)
    if m:
        toks = [t.strip().lower() for t in m.group(1).split(",")]
        if toks and all(t in USAGE_LABELS for t in toks):
            label = ", ".join(toks)
            text = text[m.end():].lstrip(" ,;")
    parts = [p.strip() for p in text.split("|")]
    definition = parts[0].strip()
    examples = " | ".join(p for p in parts[1:] if p) or None
    if not definition and examples:
        definition, examples = examples, None
    return definition, examples, label


# --------------------------------------------------------------------------- DB


def open_db(restart: bool):
    fresh = not os.path.exists(DB_PATH)
    conn = sqlite3.connect(DB_PATH)
    conn.execute("PRAGMA foreign_keys = ON")
    conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA synchronous = NORMAL")
    with open(SCHEMA_PATH, encoding="utf-8") as fh:
        conn.executescript(fh.read())
    migrate(conn)
    if restart:
        wipe(conn)
    return conn


def migrate(conn):
    """schema.sql is CREATE TABLE IF NOT EXISTS, so it cannot add a column to
    a database that already exists. Columns added after the first parse have
    to be ALTERed in. is_suppressed belongs to phase2_cleanup, not to this
    parser, but it is re-created here so that re-parsing does not break the
    validator's FTS check before cleanup gets a chance to run again."""
    cols = {r[1] for r in conn.execute("PRAGMA table_info(entries)")}
    if "is_true_homonym" not in cols:
        conn.execute("ALTER TABLE entries ADD COLUMN is_true_homonym INTEGER")
    conn.commit()


def wipe(conn, from_page=None):
    cur = conn.cursor()
    if from_page is None:
        cur.execute("SELECT id FROM entries WHERE source = ?", (SOURCE,))
    else:
        cur.execute(
            "SELECT id FROM entries WHERE source = ? AND source_page >= ?",
            (SOURCE, from_page),
        )
    ids = [r[0] for r in cur.fetchall()]
    for chunk in (ids[k:k + 500] for k in range(0, len(ids), 500)):
        q = ",".join("?" * len(chunk))
        cur.execute(f"DELETE FROM senses WHERE entry_id IN ({q})", chunk)
        cur.execute(f"DELETE FROM word_forms WHERE entry_id IN ({q})", chunk)
        cur.execute(f"DELETE FROM entries WHERE id IN ({q})", chunk)
    conn.commit()
    return len(ids)


def insert_entry(conn, e, stats):
    """Insert, bumping homonym_index on a UNIQUE collision.

    homonym_index carries two unrelated meanings because it is part of the
    uniqueness key. is_true_homonym records which one applies:
      1    the source printed a superscript (or OCR flattened one to a digit)
      0    the index only exists because the key was taken
      NULL homonym_index stayed 0
    A real homonym that ALSO collides keeps is_true_homonym = 1: it is still a
    homonym, it just had to move further up to find a free key.
    """
    cur = conn.cursor()
    homonym = e["homonym"]
    true_hom = 1 if homonym else None
    for _attempt in range(40):
        try:
            cur.execute(
                "INSERT INTO entries (headword, headword_norm, homonym_index,"
                " is_true_homonym, part_of_speech, gender, pronunciation,"
                " syllabification, is_core_vocab, source, source_page)"
                " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (
                    e["headword"], e["headword_norm"], homonym, true_hom,
                    e["part_of_speech"], e["gender"], e["pronunciation"],
                    e["syllabification"], 1 if e["star"] else 0, SOURCE, e["page"],
                ),
            )
            return cur.lastrowid, homonym, true_hom
        except sqlite3.IntegrityError:
            homonym = (homonym or 0) + 1
            if true_hom is None:
                true_hom = 0
            stats["dup_bumped"] += 1
    return None, homonym, true_hom


# --------------------------------------------------------------------------- driver


def iter_entries(pdf, first, last, log):
    """Yield assembled raw entries in reading order across columns and pages."""
    current = None
    for pageno in range(first, last + 1):
        try:
            page = pdf.pages[pageno - 1]
            cols = page_columns(page)
        except Exception as exc:                                   # noqa: BLE001
            log.write(f"PAGE {pageno}\tPAGE_ERROR\t{exc!r}\n")
            continue
        for _side, lines in cols:
            mark_headwords(lines)
            for ln in lines:
                txt = ln["text"].strip()
                if not txt:
                    continue
                if ln["top"] < 40 and RUNNING_HEADER_RE.search(txt):
                    continue
                if ln.get("is_headword"):
                    if current:
                        yield current
                    current = {"line": ln, "page": pageno, "body": []}
                elif current:
                    current["body"].append(ln["text"])
                else:
                    log.write(f"PAGE {pageno}\tORPHAN_LINE\t{txt[:160]!r}\n")
        if pageno % 25 == 0:
            yield {"__progress__": pageno}
    if current:
        yield current


def run(first, last, sample=0, restart=False, resume=False):
    log = open(SKIP_LOG, "a" if resume else "w", encoding="utf-8")
    conn = None
    if not sample:
        conn = open_db(restart)
        if resume and not restart:
            removed = wipe(conn, from_page=first)
            print(f"resume: removed {removed} entries from page >= {first}")

    stats = {
        "entries": 0, "senses": 0, "forms": 0, "core": 0,
        "homonyms_true": 0, "homonyms_bumped": 0, "homonym_from_digit": 0,
        "zero_sense": 0, "skipped": 0, "dup_bumped": 0, "pages": 0,
        "ocr_repaired_hw": 0, "ocr_repaired_form": 0, "irregular_forms": 0,
    }
    samples = []
    t0 = time.time()

    with pdfplumber.open(PDF_PATH) as pdf:
        for raw in iter_entries(pdf, first, last, log):
            if "__progress__" in raw:
                pageno = raw["__progress__"]
                stats["pages"] = pageno
                if conn:
                    conn.commit()
                    json.dump({"last_page": pageno}, open(STATE_PATH, "w"))
                el = time.time() - t0
                print(
                    f"  page {pageno}/{last}  entries={stats['entries']}"
                    f"  senses={stats['senses']}  forms={stats['forms']}"
                    f"  {el:.0f}s",
                    flush=True,
                )
                continue

            ln = raw["line"]
            try:
                parsed = parse_headword_line(ln)
            except Exception as exc:                               # noqa: BLE001
                parsed = None
                log.write(f"PAGE {raw['page']}\tPARSE_ERROR {exc!r}\t{ln['text'][:200]!r}\n")
            if not parsed:
                stats["skipped"] += 1
                log.write(f"PAGE {raw['page']}\tNO_HEADWORD\t{ln['text'][:200]!r}\n")
                continue

            hw = parsed["headword"]
            repaired = REPAIRER.repair(hw)
            if repaired != hw:
                stats["ocr_repaired_hw"] += 1
                log.write(f"PAGE {raw['page']}\tOCR_REPAIR\t{hw!r} -> {repaired!r}\n")
                hw = repaired
            norm = normalize_headword(hw)
            if not norm or len(norm) > 80 or not re.search(r"[a-zäöüß]", norm):
                stats["skipped"] += 1
                log.write(f"PAGE {raw['page']}\tBAD_NORM {hw!r}\t{ln['text'][:200]!r}\n")
                continue

            body = join_lines([parsed["body"]] + raw["body"])
            infl, body = extract_inflection(body)
            senses = split_senses(body)

            entry = {
                "headword": hw,
                "headword_norm": norm,
                "homonym": parsed["homonym"],
                "hom_source": parsed["hom_source"],
                "part_of_speech": parsed["part_of_speech"],
                "gender": parsed["gender"],
                "pronunciation": parsed["pronunciation"],
                "syllabification": parsed["syllabification"],
                "star": parsed["star"],
                "page": raw["page"],
            }

            # word forms
            forms = [(hw, "headword")]
            if infl:
                if AUX_RE.search(infl):
                    forms += verb_forms(infl)
                elif parsed["gender"] or (parsed["part_of_speech"] == "substantiv"):
                    forms += noun_forms(hw, infl)

            if sample:
                samples.append((entry, infl, forms, senses))
                if len(samples) >= sample:
                    break
                continue

            eid, used_hom, used_true = insert_entry(conn, entry, stats)
            if eid is None:
                stats["skipped"] += 1
                log.write(f"PAGE {raw['page']}\tINSERT_FAILED\t{hw!r}\n")
                continue

            stats["entries"] += 1
            if entry["star"]:
                stats["core"] += 1
            if used_true == 1:
                stats["homonyms_true"] += 1
            elif used_true == 0:
                stats["homonyms_bumped"] += 1
            if parsed["hom_source"] == "digit":
                stats["homonym_from_digit"] += 1
            if not senses:
                stats["zero_sense"] += 1
                log.write(f"PAGE {raw['page']}\tZERO_SENSE\t{hw!r}\t{body[:160]!r}\n")

            cur = conn.cursor()
            for n, s in enumerate(senses, 1):
                definition, examples, label = split_definition(s)
                if not definition:
                    continue
                cur.execute(
                    "INSERT INTO senses (entry_id, sense_number, definition,"
                    " examples, usage_label, source) VALUES (?,?,?,?,?,?)",
                    (eid, n, definition[:4000], examples, label, SOURCE),
                )
                stats["senses"] += 1

            seen = set()
            for form, ftype in forms:
                form = form.strip(" ,;.")
                if not form or len(form) > 60:
                    continue
                if " " not in form:
                    fixed = REPAIRER.repair(form)
                    if fixed != form:
                        stats["ocr_repaired_form"] += 1
                        form = fixed
                fnorm = normalize_headword(form)
                if not fnorm or (fnorm, ftype) in seen:
                    continue
                seen.add((fnorm, ftype))
                try:
                    cur.execute(
                        "INSERT OR IGNORE INTO word_forms (form, form_norm,"
                        " entry_id, form_type, source) VALUES (?,?,?,?,?)",
                        (form, fnorm, eid, ftype, SOURCE),
                    )
                    if cur.rowcount:
                        stats["forms"] += 1
                except sqlite3.IntegrityError:
                    pass

        if not sample:
            irregular_verb_forms(pdf, conn, stats, log)

    if sample:
        show_samples(samples)
        log.close()
        return stats

    conn.commit()
    build_fts(conn)
    conn.commit()
    conn.close()
    log.close()
    return stats


IRREGULAR_ROW_RE = re.compile(
    r"^([a-zäöüß][a-zäöüß\-]{2,})\s+(.+?)\s+(\S+)\s+(?:hat|ist)(?:/(?:hat|ist))?\s+(\S+)\s*\**$"
)


def irregular_verb_forms(pdf, conn, stats, log):
    """Read the "Unregelmäßige Verben" appendix table as word forms.

    Those pages used to be parsed as entries, which re-emitted ~150 lemmas
    that the A-Z body already had and cost a duplicate-key bump each. The
    table itself is good data though — it is the cleanest present-3sg /
    preterite / participle list in the book — so it is read here and attached
    to the EXISTING entry for each infinitive. Nothing is created: an
    infinitive with no entry is logged and dropped.
    """
    cur = conn.cursor()
    for pageno in range(APPENDIX_FIRST_PAGE, APPENDIX_LAST_PAGE + 1):
        try:
            text = pdf.pages[pageno - 1].extract_text() or ""
        except Exception as exc:                                   # noqa: BLE001
            log.write(f"PAGE {pageno}\tAPPENDIX_ERROR\t{exc!r}\n")
            continue
        if "Unregelmäßige Verben" not in text:
            continue
        for line in text.split("\n"):
            m = IRREGULAR_ROW_RE.match(line.strip())
            if not m:
                continue
            inf, present, preterite, participle = m.groups()
            norm = normalize_headword(inf)
            row = cur.execute(
                "SELECT id FROM entries WHERE headword_norm = ? AND source = ?"
                " ORDER BY homonym_index LIMIT 1",
                (norm, SOURCE),
            ).fetchone()
            if not row:
                log.write(f"PAGE {pageno}\tIRREGULAR_NO_ENTRY\t{inf!r}\n")
                continue
            eid = row[0]
            pairs = [(preterite, "preterite"), (participle, "participle")]
            for alt in re.split(r"\s*/\s*", present):
                pairs.append((alt, "present_3sg"))
            for form, ftype in pairs:
                form = form.strip(" ,;.*")
                if not form or len(form) > 60 or " " in form:
                    continue
                fnorm = normalize_headword(form)
                if not fnorm:
                    continue
                cur.execute(
                    "INSERT OR IGNORE INTO word_forms (form, form_norm, entry_id,"
                    " form_type, source) VALUES (?,?,?,?,?)",
                    (form, fnorm, eid, ftype, SOURCE),
                )
                if cur.rowcount:
                    stats["forms"] += 1
                    stats["irregular_forms"] += 1
    conn.commit()


def build_fts(conn):
    cur = conn.cursor()
    # entries_fts is contentless (content=''), so a plain DELETE is rejected;
    # the special 'delete-all' command is the supported way to clear it.
    cur.execute("INSERT INTO entries_fts (entries_fts) VALUES ('delete-all')")
    cur.execute(
        "SELECT e.id, e.headword, e.headword_norm,"
        " (SELECT group_concat(s.definition, ' ') FROM senses s WHERE s.entry_id = e.id)"
        " FROM entries e"
    )
    rows = cur.fetchall()
    cur.executemany(
        "INSERT INTO entries_fts (rowid, headword, headword_norm, definitions)"
        " VALUES (?,?,?,?)",
        [(r[0], r[1], r[2], r[3] or "") for r in rows],
    )
    print(f"  fts rows: {len(rows)}")


def show_samples(samples):
    print("=" * 78)
    print(f"SAMPLE — {len(samples)} entries")
    print("=" * 78)
    for k, (e, infl, forms, senses) in enumerate(samples, 1):
        print(f"\n[{k:02d}] {e['headword']!r}   norm={e['headword_norm']!r}")
        meta = []
        if e["homonym"]:
            meta.append(f"homonym={e['homonym']}({e.get('hom_source')})")
        if e["part_of_speech"]:
            meta.append(f"pos={e['part_of_speech']}")
        if e["gender"]:
            meta.append(f"gender={e['gender']}")
        if e["pronunciation"]:
            meta.append(f"pron=[{e['pronunciation']}]")
        if e["star"]:
            meta.append("CORE★")
        meta.append(f"pg={e['page']}")
        print("     " + "  ".join(meta))
        print(f"     syll={e['syllabification']!r}")
        if infl:
            print(f"     infl=({infl})")
        print(f"     forms={[(f, t) for f, t in forms]}")
        for n, s in enumerate(senses, 1):
            d, ex, lab = split_definition(s)
            print(f"     [{n}] {('<' + lab + '> ') if lab else ''}{d[:150]}")
            if ex:
                print(f"         ex: {ex[:150]}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sample", type=int, default=0)
    ap.add_argument("--full", action="store_true")
    ap.add_argument("--restart", action="store_true")
    ap.add_argument("--resume", action="store_true")
    ap.add_argument("--first", type=int, default=FIRST_PAGE)
    ap.add_argument("--last", type=int, default=LAST_PAGE)
    args = ap.parse_args()

    first = args.first
    if args.resume and os.path.exists(STATE_PATH):
        first = max(FIRST_PAGE, json.load(open(STATE_PATH))["last_page"] - 1)
        print(f"resuming at page {first}")

    if not args.sample and not args.full:
        ap.error("pass --sample N or --full")

    stats = run(first, args.last, sample=args.sample,
                restart=args.restart, resume=args.resume)
    if args.full:
        print("\n" + "=" * 60)
        for k, v in stats.items():
            print(f"  {k:20s} {v}")
        print("  ocr repair classes:")
        for k, v in sorted(REPAIRER.stats.items(), key=lambda kv: -kv[1]):
            print(f"    {k:14s} {v}")
        print(f"    ambiguous (skipped) {REPAIRER.ambiguous}")


if __name__ == "__main__":
    main()
