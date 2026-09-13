from __future__ import annotations

import json
import types
import unittest
from pathlib import Path

from .event_template_match import DEFAULT_LIBRARY, EventTemplateMatcher


ROOT = Path(__file__).resolve().parents[1]
RESULTS = ROOT / "outputs" / "offline-recognizer" / "bounded-line-tray-full-v4-20260913" / "results.json"


class EventTemplateLibraryTest(unittest.TestCase):
    def test_library_has_one_item_for_every_event_and_legal_size(self) -> None:
        library = json.loads(DEFAULT_LIBRARY.read_text(encoding="utf-8"))
        expected = [(2, 1), (3, 1), (4, 1), (2, 2), (3, 2), (4, 2), (3, 3)]
        self.assertEqual(5, len(library["events"]))
        for event in library["events"]:
            actual = [
                (item["canonicalSize"]["columns"], item["canonicalSize"]["rows"])
                for item in event["items"]
            ]
            self.assertEqual(expected, actual)
            self.assertTrue(all((DEFAULT_LIBRARY.parent / item["imagePath"]).is_file() for item in event["items"]))


class EventTemplateDecisionTest(unittest.TestCase):
    @staticmethod
    def fake_matcher(card_scores: list[tuple[float, float]]) -> EventTemplateMatcher:
        matcher = EventTemplateMatcher.__new__(EventTemplateMatcher)
        matcher.event_meta = {
            0: {"event_id": 0, "event_slug": "e0", "event_name": "e0", "event_chinese_name": "e0"},
            1: {"event_id": 1, "event_slug": "e1", "event_name": "e1", "event_chinese_name": "e1"},
        }
        matcher.by_event_size = {}

        def score_card(self: EventTemplateMatcher, record: dict, card: dict) -> dict:
            first, second = card_scores[int(card["index"])]
            matches = [
                {"event_id": 0, "score": first},
                {"event_id": 1, "score": second},
            ]
            matches.sort(key=lambda value: value["score"], reverse=True)
            return {
                "card_index": int(card["index"]),
                "shape": {"columns": 2, "rows": 1},
                "matches": matches,
                "best_score": matches[0]["score"],
                "best_margin": matches[0]["score"] - matches[1]["score"],
            }

        matcher._score_card = types.MethodType(score_card, matcher)
        return matcher

    @staticmethod
    def record(count: int) -> dict:
        return {
            "source": "synthetic",
            "detected": True,
            "cards": [
                {"index": index, "shape": {"columns": 2, "rows": 1}, "is_finished": False}
                for index in range(count)
            ],
        }

    def test_two_consistent_cards_confirm_known_event(self) -> None:
        result = self.fake_matcher([(0.82, 0.40), (0.79, 0.43)]).match_record(self.record(2))
        self.assertEqual("KNOWN_EVENT", result["status"])
        self.assertEqual(0, result["event"]["event_id"])

    def test_only_one_visible_card_never_confirms_event(self) -> None:
        result = self.fake_matcher([(0.90, 0.30)]).match_record(self.record(1))
        self.assertEqual("INSUFFICIENT_VISIBLE_CARDS", result["status"])

    def test_new_event_requires_two_individually_weak_cards(self) -> None:
        weak = self.fake_matcher([(0.45, 0.40), (0.46, 0.41)]).match_record(self.record(2))
        mixed = self.fake_matcher([(0.70, 0.42), (0.46, 0.41)]).match_record(self.record(2))
        self.assertEqual("NEW_EVENT", weak["status"])
        self.assertEqual("AMBIGUOUS", mixed["status"])


@unittest.skipUnless(RESULTS.is_file(), "full parity result is not present")
class EventTemplateIntegrationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.matcher = EventTemplateMatcher()
        cls.records = json.loads(RESULTS.read_text(encoding="utf-8"))

    def match_suffix(self, suffix: str) -> dict:
        record = next(value for value in self.records if value["source"].replace("\\", "/").endswith(suffix))
        return self.matcher.match_record(record)

    def test_named_activity_samples(self) -> None:
        cases = {
            "regressions/multicolor-rectangular-items-20260902.jpg": 0,
            "regressions/new-theme-color-blocks-20260910.jpg": 3,
            "202608292110_1st_round/Screenshot_2026-08-29-21-06-10-167_com.YostarJP..jpg": 4,
        }
        for suffix, event_id in cases.items():
            with self.subTest(suffix=suffix):
                result = self.match_suffix(suffix)
                self.assertEqual("KNOWN_EVENT", result["status"])
                self.assertEqual(event_id, result["event"]["event_id"])

    def test_finish_card_is_inferred_only_after_joint_event_confirmation(self) -> None:
        result = self.match_suffix(
            "202608292110_1st_round/Screenshot_2026-08-29-21-09-53-968_com.YostarJP..jpg"
        )
        inferred = [card for card in result["cards"] if card["assigned_template"] and card["assigned_template"]["inferred_from_event"]]
        self.assertEqual("KNOWN_EVENT", result["status"])
        self.assertTrue(inferred)
        self.assertTrue(all(card["is_finished"] and not card["usable"] for card in inferred))


if __name__ == "__main__":
    unittest.main()
