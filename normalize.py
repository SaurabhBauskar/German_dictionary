"""Shared normalization for the German dictionary project.

IMPORTANT: All three parsers (Langenscheidt, PONS, Duden) MUST use
`normalize_headword` so that `entries.headword_norm`, `word_forms.form_norm`
and the merge keys agree exactly.

Rules (fixed contract):
  - lowercase (Unicode-aware)
  - remove syllabification separators: spaces, middle dots, soft hyphens,
    interpuncts, bullets, asterisks, ZWSP
  - strip the frequency star and other decoration
  - strip homonym superscripts (¹²³ and trailing plain digits are handled
    by the caller, not here)
  - KEEP umlauts and ß exactly as they are (no ae/oe/ue/ss transliteration)
"""

import re
import unicodedata

# Characters that are pure typography inside a headword and carry no meaning.
_STRIP_CHARS = (
    " \t\n\r"
    "­"  # soft hyphen
    "·"  # middle dot
    "‐‑"  # hyphen, non-breaking hyphen (syllable dots OCR'd as hyphens)
    "•‧∙⋅"  # bullets / hyphenation point / dot operators
    "​‌‍﻿"  # zero-width
    "ˈˌ"  # stress marks
    "*"
    "★☆"  # ★ ☆ frequency markers
    "■□▪▫"  # ■ □ leftovers
    "´’'`"  # stray apostrophes/accents from OCR
    "."
    "–—"  # en/em dash
)

_SUPERSCRIPTS = "¹²³⁰⁴⁵⁶⁷⁸⁹"

_TRANS = {ord(ch): None for ch in _STRIP_CHARS}
_TRANS.update({ord(ch): None for ch in _SUPERSCRIPTS})

_ALLOWED_EXTRA = "-/"  # kept: real hyphens are resolved before normalization


def normalize_headword(text: str) -> str:
    """Normalize a headword or an inflected form into a lookup key.

    Umlauts and ß are preserved. Everything is lowercased and all
    syllabification typography is removed.
    """
    if not text:
        return ""
    # Normalize composed/decomposed umlauts to a single canonical form.
    text = unicodedata.normalize("NFC", text)
    text = text.translate(_TRANS)
    text = text.lower()
    # Remove any remaining punctuation except letters/digits/hyphen/slash.
    text = re.sub(r"[^\w\-/äöüß]", "", text, flags=re.UNICODE)
    # A hyphen that survived (prefix/suffix entries like "ab-") is kept,
    # but collapse runs and trim edges of slashes.
    text = re.sub(r"-{2,}", "-", text)
    return text.strip()


# Backwards-compatible alias used by the word_forms writer.
normalize_form = normalize_headword


if __name__ == "__main__":
    tests = [
        ("aa len", "aalen"),
        ("ab ar tig", "abartig"),
        ("ab·bren·nen", "abbrennen"),
        ("ab*bekommen", "abbekommen"),
        ("★ Be schäf ti gung", "beschäftigung"),
        ("Straße", "straße"),
        ("Häuser", "häuser"),
        ("be schei den¹", "bescheiden"),
    ]
    for src, want in tests:
        got = normalize_headword(src)
        print(("ok  " if got == want else "FAIL"), repr(src), "->", repr(got))
