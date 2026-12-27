#!/usr/bin/env python3
"""Which meaning each Duden phrase is filed under. Needs no PDF and no database.

    .venv/bin/python test_parse_duden.py
"""

import unittest

from parse_duden import extract_phrases


def filed(headword, body):
    return [(text, sense) for kind, text, _, sense in extract_phrases(headword, body)
            if kind == "collocation"]


class SenseContext(unittest.TestCase):
    def test_last_phrase_of_a_sense_stays_with_that_sense(self):
        self.assertEqual(
            filed("laufen", " a) sich schnell fortbewegen: er kam gelaufen; mit jmdm. um die Wette l."
                            " b) zu Fuß gehen: nach Hause l.; er lief hin und her."),
            [("er kam gelaufen", "sich schnell fortbewegen"),
             ("mit jmdm. um die Wette laufen", "sich schnell fortbewegen"),
             ("nach Hause laufen", "zu Fuß gehen"),
             ("er lief hin und her", "zu Fuß gehen")])

    def test_definition_with_a_semicolon_is_kept_whole(self):
        self.assertEqual(
            filed("Kirche", " 1. Gebäude für den Gottesdienst; Gotteshaus: eine alte Kirche."),
            [("eine alte Kirche", "Gebäude für den Gottesdienst; Gotteshaus")])

    def test_new_sense_without_a_definition_does_not_inherit_the_old_one(self):
        self.assertEqual(
            filed("Minute", " 1. Zeitraum: er wartet eine Minute. 2. /eine Winkeleinheit/: ein Grad hat 60 Minuten."),
            [("er wartet eine Minute", "Zeitraum"),
             ("ein Grad hat 60 Minuten", None)])

    def test_figurative_use_stays_under_the_same_sense(self):
        self.assertEqual(
            filed("Klaue", " Kralle: scharfe Klauen; übertr.: in den Klauen des Todes."),
            [("scharfe Klauen", "Kralle"), ("in den Klauen des Todes", "Kralle")])

    def test_abbreviation_does_not_cut_a_definition_in_half(self):
        self.assertEqual(
            filed("Schüssel", " tieferes, offenes Gefäß, bes. zum Auftragen von Speisen: eine flache S."),
            [("eine flache Schüssel", "tieferes, offenes Gefäß, bes. zum Auftragen von Speisen")])

        self.assertEqual(
            filed("Tasche", " Behälter aus Leder, Stoff o. ä. zum Tragen: eine volle T."),
            [("eine volle Tasche", "Behälter aus Leder, Stoff o. ä. zum Tragen")])


if __name__ == "__main__":
    unittest.main()
