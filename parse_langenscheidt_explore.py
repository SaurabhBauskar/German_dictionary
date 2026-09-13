#!/usr/bin/env python3
"""
Langenscheidt GWB DaF — Exploration script v4 (final).

Key structural facts found in v3:
  - Dictionary starts page 41 (0-index 40).
  - Body font: ArialMT 7pt / Arial-BoldMT 7pt / Arial-ItalicMT 7pt / ArialMT 4.8pt POS labels.
  - TRUE headwords: Arial-BoldMT 7pt, x0 ≈ 34-36 (left col), x0 ≈ 246-248 (right col).
  - Continuation bold lines (idioms, sense leads): x0 ≈ 38-42 (left), 249-270 (right).
  - Inflection data is INLINE in the headword line: "(gen, pl)" for nouns, "(prät, hat pp)" for verbs.
  - Sense separators: □, B, El, H, 0 appear inline.

This script:
  1. Extracts first 20 TRUE headwords with tight x0 thresholds.
  2. Parses inflection from the headword line itself.
  3. Shows sense structure.
"""

import re
import pdfplumber

PDF_PATH = (
    "/Users/saurabhbauskar/Desktop/German-Dictionary/pdfs/"
    "Langenscheidt_Großwörterbuch_Deutsch_als_Fremdsprache_-_with_--_Dieter_Götz__Arndt_Knieper_--_"
    "Langenscheidt_Monolingual_Standard_Dictionary_German__--_isbn13_9783125140660_--_"
    "1c6b0b89e8f614f9a3f299c5a629ddd8_--_Ann.pdf"
)

COL_BOUNDARY  = 246.0
PAGE_WIDTH    = 473.2

# ── Tight x0 thresholds (true headwords only) ─────────────────────────────────
LEFT_HW_X_MAX  = 37.5   # left column headwords: x0 ∈ [0, 37.5]
RIGHT_HW_X_MAX = 248.5  # right column headwords: x0 ∈ [246, 248.5]

# ── OCR cleanup ───────────────────────────────────────────────────────────────
def ocr_cleanup(text: str) -> str:
    return text.replace("\xad", "")   # remove soft hyphens

# ── Font helpers ──────────────────────────────────────────────────────────────
def is_bold(fontname: str) -> bool:
    return "bold" in fontname.lower()

# ── Char → line grouping ──────────────────────────────────────────────────────
def chars_to_lines(chars, x_min, x_max):
    col = [c for c in chars if x_min <= c["x0"] < x_max]
    if not col:
        return []
    buckets: dict = {}
    for c in col:
        key = round(c["top"] / 2.0) * 2.0
        buckets.setdefault(key, []).append(c)
    lines = []
    for key in sorted(buckets):
        lc = sorted(buckets[key], key=lambda c: c["x0"])
        text = ocr_cleanup("".join(c["text"] for c in lc))
        fnts = [c.get("fontname", "") for c in lc]
        szs  = [c.get("size", 0)     for c in lc]
        lines.append({
            "top":        lc[0]["top"],
            "x0":         lc[0]["x0"],
            "text":       text,
            "first_font": fnts[0] if fnts else "",
            "first_size": szs[0]  if szs  else 0,
        })
    return lines

# ── Headword predicate ────────────────────────────────────────────────────────
def is_headword_line(line, col_side: str) -> bool:
    text = line["text"].strip()
    if not text:
        return False
    # Must start with a letter (ä/ö/ü included, ★/♦ excluded here)
    if not text[0].isalpha():
        return False
    # Must be bold
    if not is_bold(line["first_font"]):
        return False
    # Body size range (7pt ± small OCR variance; exclude 4.8pt POS labels, 16pt section heads)
    sz = line["first_size"]
    if not (6.5 <= sz <= 8.0):
        return False
    # Tight x0 check
    if col_side == "L" and line["x0"] > LEFT_HW_X_MAX:
        return False
    if col_side == "R" and (line["x0"] < COL_BOUNDARY or line["x0"] > RIGHT_HW_X_MAX):
        return False
    # Exclude running headers (contain ■ and a page number digit)
    if "■" in text and any(ch.isdigit() for ch in text):
        return False
    return True

# ── Inflection parsers ────────────────────────────────────────────────────────
# Noun: detect "(gen, pl)" pattern right after gender word
# e.g. "(-(e)s, -e)" or "(-s, -s)" or "(-, -en)" etc.
NOUN_GEN_PL_RE = re.compile(
    r"\((-[a-zäöüsne()/]{0,10}(?:e?s)?(?:es)?,\s*-[a-zäöüsne()/\w]{0,20})\)",
    re.IGNORECASE,
)

# Verb: detect "(prät, hat/ist pp)" — appears after the headword
# e.g. "(aalte sich, hat sich geaalt)" or "(holzte ab, hat abgeholzt)"
VERB_PRÄT_RE = re.compile(
    r"\(([^)]{3,80}(?:hat|ist)\s+\w+[a-z]t(?:en)?\b[^)]{0,20})\)",
    re.IGNORECASE,
)

def parse_headword_line(text: str):
    """
    Parse a headword line to extract:
      - headword (the first bold word before any space+POS or bracket)
      - pronunciation  [...]
      - gender (der/die/das) or POS keyword
      - noun gen/pl from parentheses
      - verb prät/perfect from parentheses
    Returns a dict.
    """
    result = {
        "raw":          text,
        "headword":     "",
        "pronunciation": "",
        "gender":       "",
        "noun_gen_pl":  "",
        "verb_prät":    "",
        "verb_perf":    "",
    }

    # Extract pronunciation [...]
    pron_m = re.search(r"\[([^\]]+)\]", text)
    if pron_m:
        result["pronunciation"] = pron_m.group(1).strip()

    # Extract the headword: everything up to first whitespace + POS marker, bracket, or paren
    # Strip trailing POS labels like "adjektiv", "verb", "VERB", etc.
    hw_match = re.match(
        r"^([^\s\[(,;]+(?:\s*[-\d¹²³]+)?)",  # word + optional superscript
        text
    )
    if hw_match:
        result["headword"] = hw_match.group(1).strip()

    # Gender
    gender_m = re.search(r"\b(der|die|das)\b", text[:60])
    if gender_m:
        result["gender"] = gender_m.group(1)

    # Noun gen/pl
    noun_m = NOUN_GEN_PL_RE.search(text[:120])
    if noun_m:
        result["noun_gen_pl"] = noun_m.group(1).strip()

    # Verb inflection
    verb_m = VERB_PRÄT_RE.search(text[:120])
    if verb_m:
        raw_infl = verb_m.group(1).strip()
        # Split on comma before hat/ist
        parts = re.split(r",\s*", raw_infl, maxsplit=1)
        result["verb_prät"] = parts[0].strip() if parts else raw_infl
        result["verb_perf"] = parts[1].strip() if len(parts) > 1 else ""

    return result

# ── Sense cleanup ─────────────────────────────────────────────────────────────
SENSE_ARTIFACT_RE = re.compile(
    r"(?<!\w)(□|El\b|[0O]\b|B\b|H\b)(?!\w)",
)

def clean_sense(text: str) -> str:
    text = SENSE_ARTIFACT_RE.sub("[SENSE]", text)
    return text.strip()

# ── Main extraction ───────────────────────────────────────────────────────────
headwords = []

def process_column(lines, col_side: str, page_num: int):
    i = 0
    while i < len(lines) and len(headwords) < 20:
        ln = lines[i]
        if not is_headword_line(ln, col_side):
            i += 1
            continue

        hw_raw = ln["text"].strip()
        parsed = parse_headword_line(hw_raw)

        # Skip running header lines that slipped through
        if "■" in hw_raw:
            i += 1
            continue

        # Collect body lines until next headword (max 30 lines)
        body_lines = []
        j = i + 1
        while j < len(lines) and len(body_lines) < 30:
            nxt = lines[j]
            if is_headword_line(nxt, col_side) and "■" not in nxt["text"]:
                break
            body_lines.append(nxt["text"].strip())
            j += 1

        # Join and clean sense text
        body_text = " ".join(t for t in body_lines if t)
        sense_text = clean_sense(body_text)

        headwords.append({
            "headword":     parsed["headword"],
            "pronunciation":parsed["pronunciation"],
            "gender":       parsed["gender"],
            "noun_gen_pl":  parsed["noun_gen_pl"],
            "verb_prät":    parsed["verb_prät"],
            "verb_perf":    parsed["verb_perf"],
            "raw_hw_line":  hw_raw,
            "sense_preview":sense_text[:180],
            "page":         page_num,
            "col":          col_side,
        })
        i = j


with pdfplumber.open(PDF_PATH) as pdf:
    for pn in range(40, 130):          # pages 41-130 (0-indexed)
        if len(headwords) >= 20:
            break
        page = pdf.pages[pn]
        chars = page.chars
        left_lines  = chars_to_lines(chars, 0,            COL_BOUNDARY)
        right_lines = chars_to_lines(chars, COL_BOUNDARY, PAGE_WIDTH)
        process_column(left_lines,  "L", pn + 1)
        if len(headwords) < 20:
            process_column(right_lines, "R", pn + 1)


# ── Report ────────────────────────────────────────────────────────────────────
print("=" * 70)
print("Langenscheidt GWB DaF — First 20 dictionary headwords (clean)")
print("=" * 70)
print()

for idx, hw in enumerate(headwords, 1):
    print(f"[{idx:02d}] HEADWORD   : {hw['headword']!r}")
    if hw["pronunciation"]:
        print(f"     Pronunc.  : [{hw['pronunciation']}]")
    if hw["gender"]:
        print(f"     Gender    : {hw['gender']}")
    if hw["noun_gen_pl"]:
        print(f"     Noun infl : ({hw['noun_gen_pl']})  ← gen, pl")
    if hw["verb_prät"]:
        print(f"     Verb Prät.: {hw['verb_prät']}")
    if hw["verb_perf"]:
        print(f"     Verb Perf.: {hw['verb_perf']}")
    print(f"     Raw HW line: {hw['raw_hw_line'][:90]!r}")
    if hw["sense_preview"]:
        print(f"     Sense text : {hw['sense_preview'][:140]!r}")
    print(f"     (pg {hw['page']}, col {hw['col']})")
    print()

# ── Spot-check: show x0 of first 50 left-col lines on page 41 ────────────────
print("=" * 70)
print("SPOT CHECK: x0 distribution — page 41, left column")
print("=" * 70)
with pdfplumber.open(PDF_PATH) as pdf:
    page = pdf.pages[40]
    left_lines = chars_to_lines(page.chars, 0, COL_BOUNDARY)
    print(f"\n{'HW?':<4} {'x0':>6}  {'sz':>5}  {'font':<22}  text[:55]")
    print("-" * 90)
    for ln in left_lines[:55]:
        hw = "[HW]" if is_headword_line(ln, "L") else "    "
        print(
            f"{hw}  {ln['x0']:6.1f}  {ln['first_size']:5.1f}  "
            f"{ln['first_font'][:22]:<22}  {ln['text'][:55]!r}"
        )

print("\nDone.")
