#!/usr/bin/env python3
"""PONS Großwörterbuch DaF -> dictionary.db (enrichment source on top of Langenscheidt).

Structure verified against the PDF (native digital, single column, one font):

  * Body runs from page 78 to 2509 (pages 1-77 are front matter / grammar tables).
  * The whole book is ArialUnicodeMS at 8.9pt.  There is NO bold and no size
    variation except 7.9pt, which is used for (a) homonym superscript digits and
    (b) subject-area labels (SPORT, WIRTSCH., MED., ...).  So neither font name
    nor size can be used to find headwords.
  * The ONE reliable structural signal is colour: headwords, inflection brackets,
    valency patterns and idioms are printed in dark blue (colour int 10629 =
    #002985); running text is black (0).  Red (#FF0000) is used only for the
    "‣" cross-reference arrow.
  * PyMuPDF blocks correspond exactly to dictionary entries / paragraphs.  An
    entry starts where a block's FIRST line begins with a blue span.  Blue runs
    that begin a *later* line of a block are wrapped continuations of compound
    lists ("◆ -korb, -suppe, ...") and must NOT be treated as headwords.
  * A block whose first line is black is the continuation of the entry that ran
    over from the previous page; it is appended to that entry.
  * Because every page is laid out identically there is no per-page threshold to
    compute; the colour test was checked on all 2432 body pages and every single
    one yields entries (0 zero-yield pages).

  * PONS marks vowel quantity with a combining macron below (U+0331) or dot
    below (U+0323), sometimes precomposed (ỵ, ṭ, ṛ, ṣ).  These MUST be removed
    before normalize_headword() or the merge key differs from Langenscheidt's.
    normalize.py is a fixed contract and is NOT modified; the stripping happens
    here, in PONS-specific preprocessing.

Usage:
    python parse_pons.py --sample 20         # show sample, write nothing
    python parse_pons.py --full              # full parse + merge (resumable)
    python parse_pons.py --full --restart    # delete source='pons' rows first
    python parse_pons.py --ocr-report        # OCR repair candidates only
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import sys
import time
import unicodedata
from collections import Counter, defaultdict

import pymupdf

from normalize import normalize_headword

PROJECT = os.path.dirname(os.path.abspath(__file__))
PDF_PATH = os.path.join(
    PROJECT, "pdfs", "pons_-_grosswoerterbuch_deutsch_als_fremdsprach1.pdf"
)
DB_PATH = os.path.join(PROJECT, "dictionary.db")
SKIP_LOG = os.path.join(PROJECT, "parse_pons_skipped.log")
STATE_PATH = os.path.join(PROJECT, "parse_pons_state.json")
OCR_REPORT = os.path.join(PROJECT, "ocr_repair_candidates.tsv")

SOURCE = "pons"
FIRST_PAGE = 78          # 1-based
LAST_PAGE = 2509
BLUE = 10629             # #002985 headword / lemma colour
SMALL = 8.4              # anything below this is a 7.9pt superscript or label

# --------------------------------------------------------------------- text prep

_QUANTITY_MARKS = {0x0331, 0x0323, 0x0304}  # macron below, dot below, macron


def strip_quantity_marks(text: str) -> str:
    """Remove PONS vowel-length/stress marks (combining or precomposed)."""
    if not text:
        return text
    out = []
    for ch in unicodedata.normalize("NFD", text):
        if ord(ch) in _QUANTITY_MARKS:
            continue
        out.append(ch)
    return unicodedata.normalize("NFC", "".join(out))


def norm(text: str) -> str:
    return normalize_headword(strip_quantity_marks(text))


# --------------------------------------------------------------------- constants

POS_PATTERNS = [
    (r"\bAdj\.", "adjektiv"),
    (r"\bAdv\.", "adverb"),
    (r"\bPräp\.", "präposition"),
    (r"\bKonj\.", "konjunktion"),
    (r"\bPartikel\b", "partikel"),
    (r"\bPron\.", "pronomen"),
    (r"\bInterj\.", "interjektion"),
    (r"\bNum\.", "numerale"),
    (r"\bAbkürzung\b", "abkürzung"),
]

AUX = {
    "hat", "ist", "hat/ist", "ist/hat", "haben", "sein", "am", "sich",
    "sie", "er", "es", "du", "ich", "wir", "ihr", "auch", "o.", "usw.",
}

# separable particles / clitics that are not worth indexing on their own
PARTICLES = {
    "ab", "an", "auf", "aus", "bei", "da", "dar", "durch", "ein", "empor",
    "fort", "her", "heran", "herauf", "heraus", "herum", "herunter", "hervor",
    "hin", "hinab", "hinauf", "hinaus", "hinein", "hinter", "los", "mit",
    "nach", "nieder", "über", "um", "unter", "vor", "voran", "voraus",
    "vorbei", "weg", "weiter", "wieder", "zu", "zurecht", "zurück",
    "zusammen", "zwischen", "frei", "statt", "teil", "wahr", "acht",
}

ARTICLES = {"der", "die", "das", "der/die", "die/der", "das/der", "der/das"}

GENDER_MAP = {"der": "maskulinum", "die": "femininum", "das": "neutrum"}


# --------------------------------------------------------------------- extraction


def page_entries(page, pageno):
    """Yield raw entry dicts for one page.

    Returns (entries, leading_continuation_lines).  The continuation lines belong
    to the entry that started on the previous page.
    """
    blocks = [b for b in page.get_text("dict")["blocks"] if b["type"] == 0 and b["lines"]]
    # top-to-bottom, left-to-right (single column, but be safe)
    blocks.sort(key=lambda b: (round(b["bbox"][1], 1), round(b["bbox"][0], 1)))

    entries = []
    leading = []
    leading_spans = []
    for b in blocks:
        lines = b["lines"]
        first = lines[0]
        spans = first["spans"]
        line_texts = ["".join(s["text"] for s in l["spans"]) for l in lines]
        line_spans = [[(sp["text"], sp["color"]) for sp in l["spans"]] for l in lines]
        if not spans or spans[0]["color"] != BLUE or not spans[0]["text"].strip():
            # continuation of the previous entry
            if entries:
                entries[-1]["lines"].extend(line_texts)
                entries[-1]["spans"].extend(line_spans)
            else:
                leading.extend(line_texts)
                leading_spans.extend(line_spans)
            continue
        # Leading blue run = headword (+ optional homonym digit + optional article).
        # Black spans that are pure separators (", ", " / ", ", a. ") are part of
        # the headword group: "Kammerjäger, Kammerjägerin", "nah/nahe".
        run = ""
        homonym = 0
        consumed = 0
        for s in spans:
            txt = s["text"]
            if s["color"] != BLUE:
                if re.fullmatch(r"[\s,/]*(a\.)?[\s,/]*", txt) and txt.strip() != "":
                    run += txt
                    consumed += len(txt)
                    continue
                break
            if s["size"] < SMALL and txt.strip().isdigit():
                homonym = int(txt.strip())
                run += " "
                consumed += len(txt)
                continue
            run += txt
            consumed += len(txt)
        run = run.rstrip(" ,/")
        entries.append(
            {
                "page": pageno,
                "run": run,
                "rest0": "".join(s["text"] for s in spans)[consumed:],
                "homonym": homonym,
                "lines": line_texts,
                "spans": line_spans,
            }
        )
    return entries, (leading, leading_spans)


# --------------------------------------------------------------------- parsing

_BRACKET_RE = re.compile(r"<([^<>]{0,200})>")
_SENSE_RE = re.compile(r"^\s*(\d{1,2})\.\s")
_ROMAN_RE = re.compile(r"^\s*(I{1,3}V?|IV|VI{0,3})\.\s")
_REL_RE = re.compile(r"\(([^()]{0,80})\)")


def split_variants(run: str):
    """'Dia·kon, a. Dia·kon' / 'nah/na·he' -> (main, [variants])."""
    run = run.strip()
    run = re.sub(r"\s+", " ", run)
    parts = []
    for chunk in run.split(","):
        chunk = chunk.strip()
        chunk = re.sub(r"^a\.\s*", "", chunk)  # "a." = auch (alternative spelling)
        if not chunk:
            continue
        parts.extend([p.strip() for p in chunk.split("/") if p.strip()])
    if not parts:
        return "", []
    return parts[0], parts[1:]


def parse_headword(raw_entry):
    run = raw_entry["run"].strip()
    gender = None
    m = re.search(r"\s(der|die|das)(/(der|die|das))?\s*$", run)
    if m:
        art = m.group(0).strip()
        gender = GENDER_MAP.get(art.split("/")[0])
        run = run[: m.start()].strip()
    # a stray trailing homonym digit written inline
    m = re.search(r"\s(\d)\s*$", run)
    if m and raw_entry["homonym"] == 0:
        raw_entry["homonym"] = int(m.group(1))
        run = run[: m.start()].strip()
    main, variants = split_variants(run)
    return main, variants, gender


def expand_suffix(base: str, token: str):
    """'-(e)s' -> [base+'es', base+'s']; '-e' -> [base+'e']; '-' -> [base]."""
    token = token.strip()
    if not token or token in {"-", "–"}:
        return [base]
    if not token.startswith("-"):
        return []
    tail = token[1:]
    variants = [""]
    i = 0
    while i < len(tail):
        if tail[i] == "(":
            j = tail.find(")", i)
            if j == -1:
                break
            opt = tail[i + 1 : j]
            variants = [v + opt for v in variants] + [v for v in variants]
            i = j + 1
        else:
            variants = [v + tail[i] for v in variants]
            i += 1
    return [base + v for v in variants if v]


def bracket_forms(base: str, content: str, pos_hint: str):
    """Turn the <> content into (form, form_type) pairs."""
    out = []
    content = content.strip()
    if not content:
        return out
    low = content.lower()
    if "nicht steig" in low or "unveränderlich" in low or "kein plur" in low:
        return out
    slots = [s.strip() for s in content.split(",")]
    is_verb = bool(re.search(r"\b(hat|ist|hat/ist|ist/hat)\b", low))
    is_adj = content.strip().startswith(("am ", "-er")) or " am " in content or pos_hint == "adjektiv"
    if is_verb:
        types = ["present_2sg", "preterite", "participle", "form", "form"]
    elif is_adj and not slots[0].startswith("-"):
        types = ["comparative", "superlative", "form", "form"]
    else:
        types = ["genitive", "plural", "form", "form"]
    for i, slot in enumerate(slots):
        ftype = types[i] if i < len(types) else "form"
        if slot.startswith("-") or slot in {"-", ""}:
            for f in expand_suffix(base, slot):
                out.append((f, ftype))
            continue
        toks = [t for t in re.split(r"\s+", slot) if t]
        if is_verb and len(toks) == 2 and toks[1].islower() and toks[0].lower() not in AUX:
            # separable verb: "sagst vorher" -> "sagst" + joined "vorhersagst"
            joined = toks[1] + toks[0]
            if len(joined) >= 4:
                out.append((joined, ftype))
            toks = [toks[0]]
        for t in toks:
            tl = t.lower().strip(".,;:")
            if tl in AUX or tl in PARTICLES:
                continue
            if len(tl) < 3:
                continue
            if not re.match(r"^[\wäöüßÄÖÜ/()-]+$", t):
                continue
            for piece in t.split("/"):
                piece = piece.strip("()")
                if len(piece) >= 3:
                    out.append((piece, ftype))
    return out


_VALENCY_START = re.compile(
    r"^(jmd\.|jmdm\.|jmdn\.|jmd\./etwas|etwas|ein Tier|jemand|man)(\s|/|$)", re.IGNORECASE
)


def extract_marked_runs(span_lines):
    """Blue runs that follow a '\u25aa' bullet: valency patterns and idioms.

    The bullet is always black, the pattern that follows it always blue, so the
    pair is unambiguous.  A blue run that is NOT preceded by a bullet (the
    headword itself, an inflection bracket, a compound list) is ignored.
    """
    out = []
    for spans in span_lines:
        run = ""
        armed = False
        for text, color in spans:
            if color == BLUE:
                if armed:
                    run += text
                continue
            if run:
                out.append(run.strip())
                run = ""
            armed = text.rstrip().endswith("\u25aa")
        if run:
            out.append(run.strip())
    return [r for r in out if r]


def classify_valency(runs, headword: str, pos: str):
    """Split '\u25aa'-marked blue runs into valency patterns and idioms."""
    valency, idioms = [], []
    stem = headword.lower()[:4]
    for r in runs:
        r = r.strip(" :;,")
        if not r or len(r) > 120:
            continue
        if _VALENCY_START.match(r) and (
            "/" in r or " " in r
        ) and (stem in r.lower() or pos == "verb"):
            valency.append(r)
        else:
            idioms.append(r)
    return valency, idioms


def detect_pos(text: str, bracket: str, gender) -> str:
    for pat, pos in POS_PATTERNS:
        if re.search(pat, text[:200]):
            return pos
    if re.search(r"\b(mit OBJ|ohne OBJ|mit SICH|VERB)\b", text[:300]):
        return "verb"
    if bracket and re.search(r"\b(hat|ist)\b", bracket):
        return "verb"
    if gender:
        return "substantiv"
    return None


def extract_relations(text: str):
    syn, ant = [], []
    for m in _REL_RE.finditer(text):
        inner = m.group(1)
        for sym, bucket in (("≈", syn), ("↔", ant)):
            if sym not in inner:
                continue
            tail = inner.split(sym, 1)[1].strip()
            for part in re.split(r"[,/]| oder ", tail):
                part = part.strip(" .;:")
                if not part or len(part.split()) > 3 or len(part) < 2:
                    continue
                if not re.match(r"^[\wäöüßÄÖÜ][\wäöüßÄÖÜ \-]*$", part):
                    continue
                bucket.append(part)
    return syn, ant


def split_senses(lines):
    """Return list of dicts: sense_number, definition, examples."""
    senses = []
    cur = None
    section = ""
    pending_examples = []
    for ln in lines:
        t = ln.strip()
        if not t:
            continue
        rm = _ROMAN_RE.match(t)
        if rm:
            section = rm.group(1) + ". "
            rest = t[rm.end():].strip()
            if rest:
                if cur is None:
                    cur = {"n": len(senses) + 1, "def": section + rest, "ex": []}
                else:
                    senses.append(cur)
                    cur = {"n": len(senses) + 1, "def": section + rest, "ex": []}
            continue
        sm = _SENSE_RE.match(t)
        if sm:
            if cur is not None:
                senses.append(cur)
            cur = {
                "n": len(senses) + 1,
                "def": section + t[sm.end():].strip(),
                "ex": [],
            }
            continue
        if t.startswith("▪"):
            if cur is None:
                cur = {"n": 1, "def": "", "ex": []}
            cur["ex"].append(t.lstrip("▪ ").strip())
            continue
        t = t.split("\u25c6")[0].strip()
        if not t:
            continue
        if cur is None:
            cur = {"n": 1, "def": t, "ex": []}
        else:
            cur["def"] = (cur["def"] + " " + t).strip()
    if cur is not None:
        senses.append(cur)
    for i, s in enumerate(senses, 1):
        s["n"] = i
    return [s for s in senses if s["def"] or s["ex"]]


# --------------------------------------------------------------- defect 5
# Splitting a PONS sense into definition + example.
#
# PONS gives examples NO styling: same colour, same font, same size as the
# definition, and no punctuation between them.  The only usable signal is
# orthographic.  German capitalises nouns and sentence-initial words and
# nothing else, so a capitalised token that CANNOT be a noun is almost always
# the start of an example sentence.
#
# TRIG is therefore a closed list of function words (articles, pronouns,
# prepositions, conjunctions, interrogatives, finite auxiliaries, adverbs).
# Words that double as nouns are deliberately EXCLUDED even though they are
# frequent sentence starters, because they cost precision:
#   waren (Waren=goods), wegen (Wege), morgen (Morgen), sein (Sein),
#   mein/meine, habe (Habe), muss (Muss), soll (Soll), mehr (Mehr),
#   lassen (Lassen), viel (Viel).
#
# This is a PRECISION-first rule.  It fires on ~17% of PONS senses and leaves
# the rest run-together, which is the honest outcome: a definition whose
# example starts with a noun ("Begünstigung im Amt ist verboten.") is not
# recoverable from the source and is left alone rather than guessed at.
TRIG = set("""
der die das den dem des ein eine einen einem einer eines
ich du er sie es wir man dein unser
dieser diese dieses diesen diesem jeder jede jedes alle alles viele manche
bei in im am an auf mit nach für von vor zu zum zur durch über unter aus seit
gegen ohne um während trotz statt zwischen neben hinter
als wenn weil dass ob obwohl damit denn und aber oder sondern
wie was wer wen wem wo wann warum wieso welche welcher welches
hat haben hatte hatten ist sind wird werden wurde wurden
kann kannst können konnte müssen musste sollen sollte will wollen wollte darf dürfen
nicht nur auch schon noch immer jetzt gestern dort hier dann damals
so sehr erst bald leider eigentlich vielleicht natürlich plötzlich
""".split())

# a capitalised token, only after whitespace or a closing bracket/punctuation
_SPLIT_RE = re.compile(r"(?<=[\s\)\],;:])([A-ZÄÖÜ][a-zäöüß]+)")
# the example side must actually contain a finished sentence
_SENT_END = re.compile(r"[a-zäöüßA-ZÄÖÜ0-9\u201c\"\u00bb)][.!?](\s|$)")


def split_def_example(text):
    """Return (definition, example_or_None). Conservative: no split = no guess."""
    t = (text or "").strip()
    if not t:
        return t, None
    for m in _SPLIT_RE.finditer(t):
        if m.group(1).lower() not in TRIG:
            continue
        left, right = t[: m.start()].strip(), t[m.start() :].strip()
        # a definition is never one word; an example is never two
        if len(left.split()) < 2 or len(right.split()) < 4:
            continue
        se = _SENT_END.search(right)
        if not se or se.start() < 12:
            continue
        return left, right
    return t, None


_HEAD_CLEAN_RE = re.compile(
    r"^\s*(\[[^\]]*\]\s*)?"                      # phonetics
    r"((der|die|das)(/(der|die|das))?\s*)?"      # article
    r"(<[^<>]*>\s*)?"                            # inflection bracket
)


def clean_text(text):
    """FTS-safe sense text: no NULs / control chars, no absurdly long rows."""
    if text is None:
        return None
    t = text.replace("\x00", "")
    t = "".join(ch for ch in t if ch >= " " or ch in "\t")
    t = re.sub(r"[ \t]+", " ", t).strip()
    if len(t) > 4000:
        t = t[:4000].rsplit(" ", 1)[0]
    return t


def parse_entry(raw):
    main, variants, gender = parse_headword(raw)
    if not main:
        return None
    text = " ".join(raw["lines"])
    line0 = raw["lines"][0]
    rest0 = raw.get("rest0", line0)
    bracket = ""
    bm = _BRACKET_RE.search(rest0[:160])
    if bm:
        bracket = bm.group(1)
    pos = detect_pos(rest0 + " " + text[:200], bracket, gender)
    if gender is None:
        gm = re.search(r"^\s*(?:\[[^\]]*\]\s*)?(der|die|das)\b", rest0)
        if gm:
            gender = GENDER_MAP[gm.group(1)]
            if pos is None:
                pos = "substantiv"

    headword_display = strip_quantity_marks(main)
    plain = headword_display.replace("·", "").replace("­", "")
    syllab = headword_display if "·" in headword_display else None

    forms = []
    base_for_suffix = plain
    if bracket:
        forms.extend(bracket_forms(base_for_suffix, bracket, pos))
    syn, ant = extract_relations(text)
    marked = extract_marked_runs(raw.get("spans") or [])
    valency, idioms = classify_valency(marked, plain, pos)

    # body lines: line 0 minus the grammar head
    body0 = _HEAD_CLEAN_RE.sub("", rest0).strip()
    body_lines = ([body0] if body0 else []) + raw["lines"][1:]
    senses = split_senses(body_lines)

    return {
        "page": raw["page"],
        "headword": plain,
        "headword_norm": norm(plain),
        "display": headword_display,
        "homonym": raw["homonym"],
        "pos": pos,
        "gender": gender,
        "syllabification": syllab,
        "variants": [strip_quantity_marks(v) for v in variants],
        "forms": forms,
        "synonyms": syn,
        "antonyms": ant,
        "senses": senses,
        "valency": valency,
        "idioms": idioms,
        "raw": text,
    }


def iter_entries(doc, first, last, skiplog=None):
    carry = None
    for pno in range(first, last + 1):
        page = doc[pno - 1]
        raws, (leading, leading_spans) = page_entries(page, pno)
        if leading and carry is not None:
            carry["lines"].extend(leading)
            carry["spans"].extend(leading_spans)
        for raw in raws:
            if carry is not None:
                yield carry
            carry = raw
        if not raws and leading and carry is None and skiplog is not None:
            skiplog.write(f"p{pno}\tORPHAN_CONTINUATION\t{' '.join(leading)[:200]}\n")
    if carry is not None:
        yield carry


# --------------------------------------------------------------------- database


def open_db():
    con = sqlite3.connect(DB_PATH)
    con.execute("PRAGMA foreign_keys = ON")
    con.execute("PRAGMA journal_mode = WAL")
    con.execute("PRAGMA synchronous = NORMAL")
    return con


def restart(con):
    cur = con.cursor()
    cur.execute("SELECT id FROM entries WHERE source=?", (SOURCE,))
    ids = [r[0] for r in cur.fetchall()]
    cur.execute("DELETE FROM word_forms WHERE source=?", (SOURCE,))
    cur.execute("DELETE FROM relations WHERE source=?", (SOURCE,))
    cur.execute("DELETE FROM phrases WHERE source=?", (SOURCE,))
    cur.execute("DELETE FROM senses WHERE source=?", (SOURCE,))
    cur.execute("DELETE FROM unmatched_enrichment WHERE source=?", (SOURCE,))
    if ids:
        cur.executemany("DELETE FROM entries WHERE id=?", [(i,) for i in ids])
    con.commit()
    if os.path.exists(STATE_PATH):
        os.remove(STATE_PATH)
    print(f"restart: removed {len(ids)} pons entries and all pons child rows")


def load_anchor_index(con):
    """headword_norm -> {homonym_index: entry_id} for the anchor source."""
    idx = defaultdict(dict)
    for eid, hn, hi in con.execute(
        "SELECT id, headword_norm, homonym_index FROM entries WHERE source!=?",
        (SOURCE,),
    ):
        if hi not in idx[hn]:
            idx[hn][hi] = eid
    return idx


def reindex_fts(con):
    """Provisional index; phase2_cleanup rebuilds it authoritatively later.

    is_suppressed is added by phase2_cleanup, not by schema.sql, so the column
    may not exist yet.  When it does, honour it: indexing suppressed rows here
    makes validate_db's entries_fts check fail mid-pipeline for no real reason.
    """
    cols = {r[1] for r in con.execute("PRAGMA table_info(entries)")}
    where = " WHERE e.is_suppressed = 0" if "is_suppressed" in cols else ""
    con.execute("INSERT INTO entries_fts(entries_fts) VALUES('delete-all')")
    con.execute(
        """
        INSERT INTO entries_fts(rowid, headword, headword_norm, definitions)
        SELECT e.id, e.headword, e.headword_norm,
               COALESCE((SELECT group_concat(s.definition, ' ')
                         FROM senses s WHERE s.entry_id = e.id), '')
        FROM entries e"""
        + where
    )
    con.commit()


# --------------------------------------------------------------------- main run


def run_full(restart_flag=False, limit_pages=None):
    doc = pymupdf.open(PDF_PATH)
    con = open_db()
    if restart_flag:
        restart(con)

    state = {}
    if os.path.exists(STATE_PATH):
        state = json.load(open(STATE_PATH))
    start_page = state.get("next_page", FIRST_PAGE)
    stats = Counter(state.get("stats", {}))
    if start_page > FIRST_PAGE:
        print(f"resuming at page {start_page}")

    last = LAST_PAGE if limit_pages is None else min(LAST_PAGE, start_page + limit_pages - 1)
    anchor = load_anchor_index(con)
    # PONS entries created in this run also become anchors for later duplicates
    pons_index = defaultdict(dict)
    for eid, hn, hi in con.execute(
        "SELECT id, headword_norm, homonym_index FROM entries WHERE source=?", (SOURCE,)
    ):
        pons_index[hn][hi] = eid

    skiplog = open(SKIP_LOG, "a", encoding="utf-8")
    cur = con.cursor()
    t0 = time.time()
    pages_with_entries = set()
    batch_page = start_page

    def attach_forms(entry_id, parsed):
        rows = []
        seen = set()
        for form, ftype in parsed["forms"]:
            fn = norm(form)
            if not fn or (fn, ftype) in seen:
                continue
            seen.add((fn, ftype))
            rows.append((form, fn, entry_id, ftype, SOURCE))
        for v in parsed["variants"]:
            vp = v.replace("·", "")
            fn = norm(vp)
            if fn and (fn, "variant") not in seen:
                seen.add((fn, "variant"))
                rows.append((vp, fn, entry_id, "variant", SOURCE))
        if rows:
            cur.executemany(
                "INSERT OR IGNORE INTO word_forms(form, form_norm, entry_id, form_type, source)"
                " VALUES (?,?,?,?,?)",
                rows,
            )
            stats["word_forms"] += cur.rowcount if cur.rowcount > 0 else 0

    def attach_senses(entry_id, parsed):
        """Write this PONS entry's senses to entry_id with source='pons'.

        Used for BOTH PONS-only entries and matched anchor entries.  Sense
        numbering restarts at 1 within PONS; existing source='langenscheidt'
        senses are never read or touched.  `source` is what separates the two
        sets and the UI groups by it, so a duplicated sense_number is expected
        and is not a collision (there is no UNIQUE on (entry_id, sense_number)).
        """
        rows = []
        for s in parsed["senses"]:
            definition = s["def"] or " ".join(s["ex"])
            extra = list(s["ex"])
            definition, pulled = split_def_example(definition)
            if pulled:
                extra.insert(0, pulled)
                stats["sense_example_split"] += 1
            if not definition:
                definition = extra.pop(0) if extra else " "
            rows.append(
                (entry_id, s["n"], clean_text(definition),
                 clean_text("; ".join(extra)) if extra else None, None, SOURCE)
            )
        if not rows:
            definition, pulled = split_def_example(parsed["raw"][:600])
            if pulled:
                stats["sense_example_split"] += 1
            rows = [(entry_id, 1, clean_text(definition) or " ",
                     clean_text(pulled), None, SOURCE)]
            stats["sense_fallback_from_raw"] += 1
        cur.executemany(
            "INSERT INTO senses(entry_id, sense_number, definition, examples,"
            " usage_label, source) VALUES (?,?,?,?,?,?)",
            rows,
        )
        stats["senses"] += len(rows)

    def attach_phrases(entry_id, parsed):
        rows = [
            (entry_id, "valency", v, None, SOURCE)
            for v in dict.fromkeys(parsed["valency"])
        ]
        if rows:
            cur.executemany(
                "INSERT INTO phrases(entry_id, phrase_type, text, meaning, source)"
                " VALUES (?,?,?,?,?)",
                rows,
            )
            stats["valency"] += len(rows)

    def attach_relations(entry_id, parsed):
        rows = [(entry_id, "synonym", s, SOURCE) for s in dict.fromkeys(parsed["synonyms"])]
        rows += [(entry_id, "antonym", a, SOURCE) for a in dict.fromkeys(parsed["antonyms"])]
        if rows:
            cur.executemany(
                "INSERT INTO relations(entry_id, relation_type, target_word, source)"
                " VALUES (?,?,?,?)",
                rows,
            )
            stats["synonyms"] += sum(1 for r in rows if r[1] == "synonym")
            stats["antonyms"] += sum(1 for r in rows if r[1] == "antonym")

    for raw in iter_entries(doc, start_page, last, skiplog):
        page = raw["page"]
        if page != batch_page:
            # commit at page boundaries; checkpoint
            con.commit()
            json.dump(
                {"next_page": page, "stats": dict(stats)}, open(STATE_PATH, "w")
            )
            batch_page = page
            if page % 100 == 0:
                el = time.time() - t0
                print(f"  page {page}/{last}  entries={stats['entries_seen']}  {el:.0f}s")
        try:
            parsed = parse_entry(raw)
        except Exception as exc:  # noqa: BLE001
            skiplog.write(f"p{page}\tEXC {exc}\t{raw['run'][:80]}\n")
            stats["skipped"] += 1
            continue
        if parsed is None or not parsed["headword_norm"]:
            skiplog.write(f"p{page}\tNO_HEADWORD\t{' '.join(raw['lines'])[:200]}\n")
            stats["skipped"] += 1
            continue
        if parsed["headword"].startswith("-") or len(parsed["headword_norm"]) < 1:
            skiplog.write(f"p{page}\tSUFFIX_FRAGMENT\t{parsed['headword']}\n")
            stats["skipped"] += 1
            continue
        stats["entries_seen"] += 1
        pages_with_entries.add(page)

        hn = parsed["headword_norm"]
        hi = parsed["homonym"]
        target = anchor.get(hn, {}).get(hi)
        if target is None and hi == 0 and hn in anchor:
            # anchor may only have numbered homonyms; do not merge across them
            target = None
        if target is not None:
            stats["matched"] += 1
            attach_forms(target, parsed)
            attach_relations(target, parsed)
            attach_phrases(target, parsed)
            # The PONS definitions themselves are kept too (additive: the
            # anchor's own source='langenscheidt' senses stay untouched).
            attach_senses(target, parsed)
            stats["matched_with_senses"] += 1 if parsed["senses"] else 0
            if parsed["syllabification"]:
                cur.execute("SELECT syllabification FROM entries WHERE id=?", (target,))
                prev = (cur.fetchone() or [None])[0] or ""
                if prev == parsed["syllabification"]:
                    stats["syllab_already_identical"] += 1
                else:
                    if not prev.strip():
                        stats["syllab_was_empty"] += 1
                    elif "\u00b7" in prev:
                        stats["syllab_was_dotted"] += 1
                    elif "-" in prev:
                        stats["syllab_was_hyphen"] += 1
                    elif " " in prev.strip():
                        stats["syllab_was_space"] += 1
                    else:
                        stats["syllab_was_degenerate"] += 1
                    cur.execute(
                        "UPDATE entries SET syllabification=? WHERE id=?",
                        (parsed["syllabification"], target),
                    )
                    stats["syllab_overwritten"] += 1
        else:
            stats["unmatched"] += 1
            existing = pons_index.get(hn, {}).get(hi)
            if existing is not None:
                # duplicate PONS headword (same homonym slot) - keep as enrichment
                cur.execute(
                    "INSERT INTO unmatched_enrichment(headword, headword_norm, payload, source)"
                    " VALUES (?,?,?,?)",
                    (
                        parsed["headword"], hn,
                        json.dumps(
                            {
                                "page": page, "reason": "duplicate_pons_headword",
                                "synonyms": parsed["synonyms"],
                                "antonyms": parsed["antonyms"],
                                "forms": parsed["forms"],
                                "senses": parsed["senses"],
                            },
                            ensure_ascii=False,
                        ),
                        SOURCE,
                    ),
                )
                stats["unmatched_enrichment"] += 1
                # still attach forms/relations to the first PONS entry
                attach_forms(existing, parsed)
                attach_relations(existing, parsed)
                attach_phrases(existing, parsed)
                continue
            try:
                # is_true_homonym: hi is nonzero ONLY when PONS actually printed
                # a superscript digit on the headword (7.9pt blue digit, or an
                # inline trailing digit).  This parser never bumps the index to
                # dodge a UNIQUE collision - it reuses the existing row instead -
                # so a nonzero hi here is always a real, printed homonym.
                # hi == 0 -> NULL, the question does not arise.
                cur.execute(
                    "INSERT INTO entries(headword, headword_norm, homonym_index,"
                    " is_true_homonym, part_of_speech, gender, pronunciation,"
                    " syllabification, is_core_vocab, source, source_page)"
                    " VALUES (?,?,?,?,?,?,?,?,0,?,?)",
                    (
                        parsed["headword"], hn, hi, (1 if hi > 0 else None),
                        parsed["pos"], parsed["gender"],
                        None, parsed["syllabification"], SOURCE, page,
                    ),
                )
            except sqlite3.IntegrityError:
                cur.execute(
                    "SELECT id FROM entries WHERE headword=? AND homonym_index=? AND source=?",
                    (parsed["headword"], hi, SOURCE),
                )
                row = cur.fetchone()
                eid = row[0] if row else None
                if eid is None:
                    skiplog.write(f"p{page}\tINSERT_FAIL\t{parsed['headword']}\n")
                    stats["skipped"] += 1
                    continue
            else:
                eid = cur.lastrowid
                stats["entries_created"] += 1
            pons_index[hn][hi] = eid
            attach_senses(eid, parsed)
            hwn = norm(parsed["headword"])
            cur.execute(
                "INSERT OR IGNORE INTO word_forms(form, form_norm, entry_id, form_type, source)"
                " VALUES (?,?,?,?,?)",
                (parsed["headword"], hwn, eid, "headword", SOURCE),
            )
            attach_forms(eid, parsed)
            attach_relations(eid, parsed)
            attach_phrases(eid, parsed)

    con.commit()
    skiplog.close()
    json.dump({"next_page": last + 1, "stats": dict(stats)}, open(STATE_PATH, "w"))

    zero_pages = [p for p in range(start_page, last + 1) if p not in pages_with_entries]
    print("\n--- PONS parse complete ---")
    for k, v in sorted(stats.items()):
        print(f"  {k:32s} {v}")
    print(f"  zero-yield pages               {len(zero_pages)} {zero_pages[:20]}")
    print("re-indexing FTS ...")
    reindex_fts(con)
    con.close()


# --------------------------------------------------------------------- sample


def run_sample(n=20, pages=None):
    doc = pymupdf.open(PDF_PATH)
    con = open_db()
    anchor = load_anchor_index(con)
    pages = pages or [78, 300, 700, 1100, 1500, 1900, 2300, 2505]
    n = max(n, 1)
    shown = 0
    per = max(1, -(-n // len(pages)))
    for p in pages:
        raws, _ = page_entries(doc[p - 1], p)
        for raw in raws[:per]:
            e = parse_entry(raw)
            if not e:
                continue
            m = anchor.get(e["headword_norm"], {}).get(e["homonym"])
            print("=" * 78)
            print(f"p{e['page']}  {e['display']}  (hom={e['homonym']})")
            print(f"  headword      : {e['headword']}   norm={e['headword_norm']}")
            print(f"  syllabification: {e['syllabification']}")
            print(f"  pos/gender    : {e['pos']} / {e['gender']}")
            print(f"  variants      : {e['variants']}")
            print(f"  forms         : {e['forms']}")
            print(f"  synonyms      : {e['synonyms']}")
            print(f"  antonyms      : {e['antonyms']}")
            print(f"  anchor match  : {'entry#' + str(m) if m else 'NONE -> new pons entry'}")
            for sn in e["senses"][:4]:
                # show exactly what run_full will store (defect 5 split applied)
                d, pulled = split_def_example(sn["def"])
                exs = ([pulled] if pulled else []) + list(sn["ex"])
                print(f"   [{sn['n']}] def : {d[:150]}")
                if pulled:
                    print(f"        SPLIT-> ex: {pulled[:150]}")
                if sn["ex"]:
                    print(f"        ex: {'; '.join(sn['ex'])[:140]}")
            shown += 1
            if shown >= n:
                con.close()
                return
    con.close()


# --------------------------------------------------------------------- OCR report


def ocr_report():
    """Langenscheidt OCR i->j / g->q candidates confirmed against PONS.

    REPORT ONLY - nothing is written to the database.
    """
    con = open_db()
    doc = pymupdf.open(PDF_PATH)
    print("collecting PONS headword set ...")
    pons = set()
    for pno in range(FIRST_PAGE, LAST_PAGE + 1):
        raws, _ = page_entries(doc[pno - 1], pno)
        for raw in raws:
            main, variants, _ = parse_headword(raw)
            for w in [main] + variants:
                n = norm(w.replace("·", ""))
                if n:
                    pons.add(n)
    print(f"  {len(pons)} PONS lemma keys")

    rows = []
    q = con.execute(
        "SELECT id, headword, headword_norm, source_page FROM entries WHERE source!='pons'"
    ).fetchall()
    for eid, hw, hn, page in q:
        if hn in pons:
            continue
        cands = set()
        # j -> i  and  q -> g   (non-'qu' q only)
        variants = {hn}
        for _ in range(3):
            new = set()
            for v in variants:
                for i, ch in enumerate(v):
                    if ch == "j":
                        new.add(v[:i] + "i" + v[i + 1:])
                    if ch == "q" and v[i + 1: i + 2] != "u":
                        new.add(v[:i] + "g" + v[i + 1:])
            variants |= new
        for v in variants - {hn}:
            if v in pons:
                cands.add(v)
        for c in sorted(cands):
            rows.append((eid, hw, hn, c, page))
    with open(OCR_REPORT, "w", encoding="utf-8") as fh:
        fh.write("entry_id\tlangenscheidt_headword\tlangenscheidt_norm\tpons_suggestion\tls_page\n")
        for r in rows:
            fh.write("\t".join(str(x) for x in r) + "\n")
    print(f"wrote {len(rows)} candidates -> {OCR_REPORT}")
    con.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sample", type=int, nargs="?", const=20)
    ap.add_argument("--full", action="store_true")
    ap.add_argument("--restart", action="store_true")
    ap.add_argument("--pages", type=int, default=None, help="limit page count (debug)")
    ap.add_argument("--ocr-report", action="store_true")
    a = ap.parse_args()
    if a.sample:
        run_sample(a.sample)
    elif a.full:
        run_full(restart_flag=a.restart, limit_pages=a.pages)
    elif a.ocr_report:
        ocr_report()
    else:
        ap.print_help()


if __name__ == "__main__":
    main()
