#!/usr/bin/env python3
"""Build reviewable ground-truth labels and overlays for the screenshot dataset.

The production CV export is used only as a geometry/inventory candidate source.  The
four numbered game sequences are reconstructed from frame-to-frame changes and the
first-round action log.  Isolated regression captures are seeded from CV and then
normalised into the same schema so they can be reviewed on the generated overlays.

Rotation is counter-clockwise from the native preset PNG canvas.  Template row and
column are one-based coordinates in that unrotated native PNG grid.
"""

from __future__ import annotations

import argparse
import copy
import json
import math
import os
import re
from collections import defaultdict
from pathlib import Path
from typing import Any, Iterable

import numpy as np
from PIL import Image, ImageDraw, ImageFont


ROOT = Path(__file__).resolve().parents[1]
DATASET = ROOT / "dataset"
ASSETS = ROOT / "app/src/main/assets/event_templates"
DEFAULT_PARITY = ROOT / "outputs/ground-truth-bootstrap-20260916/results.json"
SELECTION_PARITY = ROOT / "outputs/ground-truth-bootstrap-20260916/selection-refs/results.ndjson"
TRUTH_ROOT = DATASET / "ground_truth"

STATE_ZH = {
    "CLOSED": "未打开",
    "SELECTED": "勾选",
    "OPEN_EMPTY": "空",
    "FRAGMENT": "物品碎片",
    "SILHOUETTE": "剪影",
}


def cells(text: str) -> set[str]:
    return {part for part in text.split() if part}


def rectangle(text: str) -> list[str]:
    start, end = text.split(":")
    c0, r0 = ord(start[0]) - 65, int(start[1:]) - 1
    c1, r1 = ord(end[0]) - 65, int(end[1:]) - 1
    return [f"{chr(65 + c)}{r + 1}" for r in range(r0, r1 + 1) for c in range(c0, c1 + 1)]


def placement(object_id: str, slot: str, footprint: str, rotation: int,
              completed_at: int | None = None) -> dict[str, Any]:
    return {
        "object_id": object_id,
        "slot": slot,
        "footprint": rectangle(footprint),
        "rotation_degrees_ccw_from_preset_png": rotation,
        "completed_at": completed_at,
    }


ROUND1_OBJECTS = [
    placement("a1", "a", "B1:B3", 90, 104),
    placement("b1", "b", "B4:E4", 90, 107),
    placement("b2", "b", "A5:D5", 270, 109),
    placement("a2", "a", "E5:G5", 0, 111),
    placement("c1", "c", "D1:E3", 90, 114),
    placement("a3", "a", "G2:G4", 90, 117),
    placement("b3", "b", "F1:F4", 0, 119),
    placement("a4", "a", "I1:I3", 270, 120),
]

ROUND2_OBJECTS = [
    placement("c1", "c", "A3:D4", 0, 203),
    placement("b1", "b", "F4:H5", 0, 207),
    placement("a1", "a", "H2:I3", 0, 208),
    placement("a2", "a", "F2:G3", 0, 209),
    placement("b2", "b", "C1:E2", 0, None),
]

ROUND3_OBJECTS = [
    placement("b1", "b", "B2:B4", 270, 303),
    placement("a1", "a", "G1:H3", 270, 305),
    placement("a2", "a", "E1:F3", 270, 306),
    placement("b2", "b", "A2:A4", 270, 307),
    placement("b3", "b", "B5:D5", 0, 308),
    placement("b4", "b", "C1:C3", 270, 309),
    placement("b5", "b", "D4:F4", 0, 310),
    placement("c1", "c", "G5:H5", 270, 311),
    placement("c2", "c", "D1:D2", 0, None),
]

ROUND5_OBJECTS = [
    placement("c1", "c", "A3:A5", 90, 502),
    placement("b1", "b", "B3:E3", 90, 505),
    placement("a1", "a", "B1:E2", 0, 506),
    placement("c2", "c", "B5:D5", 0, 507),
    placement("c3", "c", "F5:H5", 0, 509),
    placement("b2", "b", "F4:I4", 270, 510),
    placement("c4", "c", "C4:E4", 0, 513),
    placement("c5", "c", "F1:H1", 0, None),
]

MISC_SEQUENCE_OBJECTS = [
    placement("a1", "a", "A1:B3", 270, None),
    placement("b1", "b", "H1:I4", 90, 422),
    placement("c1", "c", "C3:E5", 0, None),
]


def numbered_sequence_frames() -> tuple[dict[str, dict[str, Any]], dict[str, dict[str, Any]]]:
    frames: dict[str, dict[str, Any]] = {}
    metadata: dict[str, dict[str, Any]] = {}

    # First round: this historical set uses origin1/origin2 as consecutive states,
    # unlike the later cross-resolution origin variants.
    opened: set[str] = set()
    first = [
        ("sample0101_origin1", "", ""), ("sample0101_origin2", "", "A3"),
        ("sample0102_origin1", "A3", ""), ("sample0102_origin2", "", "B2"),
        ("sample0103_origin1", "B2", ""), ("sample0103_origin2", "", "B1 B3"),
        ("sample0104_origin1", "B1 B3", ""), ("sample0104_origin2", "", "C4"),
        ("sample0105_origin1", "C4", ""), ("sample0106_origin1", "B4 D4", ""),
        ("sample0106_origin2", "", "E4"), ("sample0107_origin1", "E4", ""),
        ("sample0107_origin2", "", "C5"), ("sample0108_origin1", "C5", ""),
        ("sample0108_origin2", "", "A5 B5 D5"), ("sample0109_origin1", "A5 B5 D5", ""),
        ("sample0109_origin2", "", "G5"), ("sample0110_origin1", "G5", ""),
        ("sample0110_origin2", "", "E5 F5"), ("sample0111_origin1", "E5 F5", ""),
        ("sample0112_origin1", "H3", ""), ("sample0112_origin2", "", "D2"),
        ("sample0113_origin1", "D2", ""), ("sample0113_origin2", "", "D1 D3 E1 E2 E3"),
        ("sample0114_origin1", "D1 D3 E1 E2 E3", ""), ("sample0114_origin2", "", "I4"),
        ("sample0115_origin1", "I4", ""), ("sample0115_origin2", "", "G2"),
        ("sample0116_origin1", "G2", ""), ("sample0116_origin2", "", "G3 G4"),
        ("sample0117_origin1", "G3 G4", ""), ("sample0117_origin2", "", "F1"),
        ("sample0118_origin1", "F1", ""), ("sample0118_origin2", "", "F2 F3 F4 I1"),
        ("sample0119_origin1", "F2 F3 F4 I1", ""), ("sample0119_origin2", "", "I2 I3"),
    ]
    for stem, newly_opened, selected in first:
        opened |= cells(newly_opened)
        frames[stem] = {"opened": set(opened), "selected": cells(selected), "objects": ROUND1_OBJECTS}
        metadata[stem] = {"sequence_id": "round-0100", "truth_source": "人工动作记录+序列还原"}

    # Second round.
    opened = set()
    second = {
        201: "A3 B3 C3 A4 B4 C4",
        202: "D3",
        203: "D4",
        204: "F4 G4",
        205: "H4",
        206: "F5",
        207: "G5 H5",
        208: "H2 I2 H3 I3",
        209: "F2 G2 F3 G3 E2",
    }
    for number, added in second.items():
        opened |= cells(added)
        stem = f"sample{number:04d}_origin1"
        frames[stem] = {"opened": set(opened), "selected": set(), "objects": ROUND2_OBJECTS}
        metadata[stem] = {"sequence_id": "round-0200", "truth_source": "连号帧差+原图复核"}

    # Third round; origin2 is the same state at lower resolution.
    opened = set()
    third = {
        301: "", 302: "B3", 303: "B2 B4 D3", 304: "H3",
        305: "G1 G2 G3 H1 H2 E2", 306: "E1 E3 F1 F2 F3 A3",
        307: "A2 A4 C5", 308: "B5 D5 C1", 309: "C2 C3 E4",
        310: "D4 F4 G5", 311: "H5 I4", 312: "I2", 313: "B1",
        314: "G4", 315: "D2",
    }
    for number, added in third.items():
        opened |= cells(added)
        for variant in (1, 2):
            stem = f"sample{number:04d}_origin{variant}"
            frames[stem] = {"opened": set(opened), "selected": set(), "objects": ROUND3_OBJECTS}
            metadata[stem] = {"sequence_id": "round-0300", "truth_source": "跨分辨率连号帧差+原图复核"}

    # Fourth numbered capture set (sample05xx), one game through 0514.
    opened = set()
    fifth = {
        501: "A3", 502: "A4 A5", 503: "H3", 504: "E3",
        505: "C1 B3 C3 D3", 506: "B1 C2 D1 D2 E1 E2 D5 B2",
        507: "B5 C5", 508: "G5", 509: "F5 H5 F4", 510: "G4 H4 I4",
        511: "G2", 512: "D4", 513: "C4 E4 I1", 514: "F1",
    }
    for number, added in fifth.items():
        opened |= cells(added)
        stem = f"sample{number:04d}_origin1"
        frames[stem] = {"opened": set(opened), "selected": set(), "objects": ROUND5_OBJECTS}
        metadata[stem] = {"sequence_id": "round-0500", "truth_source": "连号帧差+原图复核"}

    # The historical video-frame sequence in misc samples.
    misc = {
        418: (set(), set()),
        419: (set(), cells("B2 E2 B4")),
        420: (cells("B2 E2 H2 H4 B4 E4"), set()),
        421: (cells("B2 E2 H2 H4 B4 E4"), cells("I2 H3 I3")),
        422: (cells("B2 E2 B4 E4") | set(rectangle("H1:I4")), cells("C3 D3 E3")),
        423: (cells("B2 E2 B4 E4") | set(rectangle("H1:I4")), cells("C3 D3 E3 C4 D4 C5 D5")),
    }
    for number, (seen, selected) in misc.items():
        stem = f"sample{number:04d}_origin1"
        frames[stem] = {"opened": seen, "selected": selected, "objects": MISC_SEQUENCE_OBJECTS}
        metadata[stem] = {"sequence_id": "misc-video-0418-0423", "truth_source": "录像连号帧+原图复核"}

    # 0408 is the same board state as 0420.
    frames["sample0408_origin1"] = copy.deepcopy(frames["sample0420_origin1"])
    metadata["sample0408_origin1"] = {"sequence_id": "misc-0408-duplicate", "truth_source": "与sample0420同图复核"}
    return frames, metadata


COUNT_OVERRIDES = {
    # sample prefix -> a,b,c. Completed items are represented as zero.
    "sample010": (4, 3, 1), "sample011": (4, 3, 1),
    "sample020": (3, 2, 1), "sample030": (2, 5, 2), "sample0310": (0, 0, 2),
    "sample0311": (0, 0, 1), "sample0312": (0, 0, 1), "sample0313": (0, 0, 1),
    "sample0314": (0, 0, 1), "sample0315": (0, 0, 1), "sample0316": (1, 2, 5),
    "sample0401": (1, 0, 0), "sample0402": (2, 1, 0), "sample0403": (4, 3, 1),
    "sample0404": (2, 1, 1), "sample0405": (2, 5, 2), "sample0406": (2, 5, 2),
    "sample0407": (3, 4, 1), "sample0408": (2, 1, 1), "sample0409": (3, 4, 0),
    "sample0410": (1, 2, 0), "sample0411": (2, 3, 1),
    "sample0416": (3, 4, 1), "sample0417": (3, 4, 1),
    "sample0418": (2, 1, 1), "sample0419": (2, 1, 1), "sample0420": (2, 1, 1),
    "sample0421": (2, 1, 1), "sample0422": (2, 0, 1), "sample0423": (2, 0, 1),
    "sample050": (1, 2, 5), "sample0510": (0, 0, 2), "sample0511": (0, 0, 2),
    "sample0512": (0, 0, 2), "sample0513": (0, 0, 1), "sample0514": (0, 0, 1),
    "sample0515": (1, 4, 3),
}


def override_counts(stem: str, detected: list[int | None]) -> list[int | None]:
    matches = [(len(prefix), values) for prefix, values in COUNT_OVERRIDES.items() if stem.startswith(prefix)]
    return list(max(matches)[1]) if matches else detected


def read_json_lines(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def load_parity(path: Path) -> dict[str, dict[str, Any]]:
    values = json.loads(path.read_text(encoding="utf-8"))
    values += read_json_lines(SELECTION_PARITY)
    return {Path(value["source"]).stem: value for value in values}


def inventory_from_result(result: dict[str, Any], library: dict[str, Any], stem: str) -> tuple[dict[str, Any] | None, list[dict[str, Any]]]:
    event_result = result.get("event_template") or {}
    if event_result.get("status") == "KNOWN_EVENT":
        event_id = event_result["event_id"]
        assignments = {card["card_index"]: card for card in event_result.get("cards", []) if card.get("assigned_item_name")}
    elif stem.startswith("sample0119_"):
        # At this late first-round state all three cards are marked Finish, so the
        # single-frame recognizer intentionally reports insufficient visible cards.
        # The event and slot identities are inherited from the contiguous sequence.
        event_id = 4
        assignments = {
            0: {"assigned_item_index": 2, "assigned_item_name": "Seahorse"},
            1: {"assigned_item_index": 3, "assigned_item_name": "Seaweed"},
            2: {"assigned_item_index": 5, "assigned_item_name": "Sea Urchin"},
        }
    else:
        return None, []
    event = next(event for event in library["events"] if event["eventId"] == event_id)
    raw_counts = [card.get("remaining_count") for card in result.get("cards", [])]
    counts = override_counts(stem, raw_counts)
    inventory: list[dict[str, Any]] = []
    for card in result.get("cards", []):
        index = card["index"]
        assigned = assignments.get(index)
        if assigned is None:
            continue
        item = next(item for item in event["items"] if item["itemIndex"] == assigned["assigned_item_index"])
        count = counts[index] if index < len(counts) else card.get("remaining_count")
        inventory.append({
            "slot": chr(97 + index),
            "item_name": item["sourceItemName"],
            "preset_item_index": item["itemIndex"],
            "size": {"columns": item["canonicalSize"]["columns"], "rows": item["canonicalSize"]["rows"]},
            "native_png_grid": {"columns": item["nativeGrid"]["columns"], "rows": item["nativeGrid"]["rows"]},
            "remaining_count": count,
            "finished": count == 0,
            "source": "原图物品栏+连号继承" if stem in MANUAL_FRAMES else "原图物品栏复核",
        })
    event_info = {
        "event_id": event_id,
        "name": event["displayName"],
        "name_zh": event["referenceChineseName"],
    }
    return event_info, inventory


def object_item(obj: dict[str, Any], inventory: list[dict[str, Any]]) -> dict[str, Any]:
    return next(item for item in inventory if item["slot"] == obj["slot"])


def tile_coordinates(item: dict[str, Any], rotation: int, footprint: Iterable[str]) -> dict[str, tuple[int, int]]:
    rows = item["native_png_grid"]["rows"]
    columns = item["native_png_grid"]["columns"]
    mapping: dict[tuple[int, int], tuple[int, int]] = {}
    for source_row in range(rows):
        for source_column in range(columns):
            if rotation == 0:
                dest = source_row, source_column
            elif rotation == 90:
                dest = columns - 1 - source_column, source_row
            elif rotation == 180:
                dest = rows - 1 - source_row, columns - 1 - source_column
            elif rotation == 270:
                dest = source_column, rows - 1 - source_row
            else:
                raise ValueError(rotation)
            mapping[dest] = source_row + 1, source_column + 1
    addresses = list(footprint)
    min_row = min(int(address[1:]) - 1 for address in addresses)
    min_column = min(ord(address[0]) - 65 for address in addresses)
    answer = {}
    for address in addresses:
        dest = int(address[1:]) - 1 - min_row, ord(address[0]) - 65 - min_column
        answer[address] = mapping[dest]
    return answer


def states_from_manual(frame: dict[str, Any], sample_number: int, inventory: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]]]:
    opened, selected = frame["opened"], frame["selected"]
    objects = frame["objects"]
    address_to_object: dict[str, dict[str, Any]] = {}
    for obj in objects:
        for address in obj["footprint"]:
            address_to_object[address] = obj
    lit, silhouettes = [], []
    cells_out = []
    for row in range(5):
        for column in range(9):
            address = f"{chr(65 + column)}{row + 1}"
            obj = address_to_object.get(address)
            if address in selected:
                state = "SELECTED"
            elif address not in opened:
                state = "CLOSED"
            elif obj is None:
                state = "OPEN_EMPTY"
            elif obj.get("completed_at") is not None and sample_number >= obj["completed_at"]:
                state = "SILHOUETTE"
            else:
                state = "FRAGMENT"
            entry = {"address": address, "row": row, "column": column, "state": state, "state_zh": STATE_ZH[state]}
            if state in {"FRAGMENT", "SILHOUETTE"} and obj is not None:
                item = object_item(obj, inventory)
                tile_row, tile_column = tile_coordinates(item, obj["rotation_degrees_ccw_from_preset_png"], obj["footprint"])[address]
                entry.update({
                    "object_id": obj["object_id"], "item_slot": obj["slot"], "item_name": item["item_name"],
                    "template_row": tile_row, "template_column": tile_column,
                    "rotation_degrees_ccw_from_preset_png": obj["rotation_degrees_ccw_from_preset_png"],
                })
            cells_out.append(entry)
    for obj in objects:
        visible = [address for address in obj["footprint"] if address in opened]
        if not visible:
            continue
        item = object_item(obj, inventory)
        output = {
            "object_id": obj["object_id"], "item_slot": obj["slot"], "item_name": item["item_name"],
            "footprint": obj["footprint"], "visible_cells": visible,
            "rotation_degrees_ccw_from_preset_png": obj["rotation_degrees_ccw_from_preset_png"],
        }
        if obj.get("completed_at") is not None and sample_number >= obj["completed_at"]:
            silhouettes.append(output)
        else:
            lit.append(output)
    return cells_out, lit, silhouettes


def result_cell_states(result: dict[str, Any]) -> dict[str, str]:
    mapping = {"OPEN_FRAGMENT": "FRAGMENT", "OPEN_OBJECT": "SILHOUETTE", "UNCERTAIN": "FRAGMENT"}
    return {
        f"{chr(65 + cell['column'])}{cell['row'] + 1}": mapping.get(cell["state"], cell["state"])
        for cell in result.get("cells", [])
    }


def cv_objects(result: dict[str, Any], inventory: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    completed, lit = [], []
    for source in result.get("objects", []):
        phase = source.get("phase")
        if phase not in {"COMPLETED", "LIT"}:
            continue
        if phase == "COMPLETED":
            slot_indices = source.get("possible_item_indices") or []
            if len(slot_indices) != 1:
                continue
            footprint = source.get("observed_cells") or []
            slot = chr(97 + slot_indices[0])
            item = next((value for value in inventory if value["slot"] == slot), None)
            if item is None:
                continue
            rotation, scores = silhouette_rotation(result, item, footprint)
            completed.append({
                "object_id": source["id"], "item_slot": slot, "item_name": item["item_name"],
                "footprint": footprint, "visible_cells": footprint,
                "rotation_degrees_ccw_from_preset_png": rotation,
                "rotation_scores": scores,
                "rotation_review": "ambiguous" if len(scores) > 1 and scores[0]["score"] - scores[1]["score"] < .03 else "resolved",
            })
    accepted = (result.get("offline_preset_board_match") or {}).get("accepted", [])
    for index, source in enumerate(accepted, 1):
        if source.get("phase") != "FRAGMENT":
            continue
        item = next((value for value in inventory if value["item_name"] == source.get("item_name")), None)
        if item is None:
            continue
        lit.append({
            "object_id": f"P{index}", "item_slot": item["slot"], "item_name": item["item_name"],
            "footprint": source.get("cells", []), "visible_cells": source.get("observed_cells", []),
            # Kotlin/PIL image rotations have opposite signs. Ground truth is CCW.
            "rotation_degrees_ccw_from_preset_png": (-int(source.get("rotation_degrees", 0))) % 360,
            "candidate_score": source.get("score"),
        })
    return lit, completed


def silhouette_rotation(result: dict[str, Any], item: dict[str, Any], footprint: list[str]) -> tuple[int, list[dict[str, float]]]:
    if not footprint:
        return 0, []
    source = Image.open(result["source"]).convert("RGB")
    region = result["board"]["region"]
    rows = [int(address[1:]) - 1 for address in footprint]
    columns = [ord(address[0]) - 65 for address in footprint]
    r0, r1, c0, c1 = min(rows), max(rows), min(columns), max(columns)
    left = region["left"] + c0 * (region["right"] - region["left"]) / 9
    right = region["left"] + (c1 + 1) * (region["right"] - region["left"]) / 9
    top = region["top"] + r0 * (region["bottom"] - region["top"]) / 5
    bottom = region["top"] + (r1 + 1) * (region["bottom"] - region["top"]) / 5
    width, height = (c1 - c0 + 1) * 160, (r1 - r0 + 1) * 160
    observed = np.asarray(source.crop((round(left), round(top), round(right), round(bottom))).resize((width, height)), dtype=float)
    maximum, minimum = observed.max(axis=2), observed.min(axis=2)
    dark = (maximum <= 175) & ((maximum - minimum) <= 72)
    library = json.loads((ASSETS / "library.json").read_text(encoding="utf-8"))
    event = next(value for value in library["events"] if value["eventId"] == result["event_template"]["event_id"])
    source_item = next(value for value in event["items"] if value["itemIndex"] == item["preset_item_index"])
    preset = Image.open(ASSETS / source_item["imagePath"]).convert("RGBA")
    scores = []
    for rotation in (0, 90, 180, 270):
        rotated = preset.rotate(rotation, expand=True)
        if rotated.size != (width, height):
            continue
        alpha = np.asarray(rotated)[:, :, 3] >= 64
        intersection = int((alpha & dark).sum())
        union = int((alpha | dark).sum())
        scores.append({
            "rotation": rotation,
            "score": intersection / max(1, union),
            "alpha_recall": intersection / max(1, int(alpha.sum())),
        })
    scores.sort(key=lambda value: value["score"], reverse=True)
    return (int(scores[0]["rotation"]) if scores else 0), scores


def states_from_cv(result: dict[str, Any], inventory: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]], list[str]]:
    states = result_cell_states(result)
    lit, silhouettes = cv_objects(result, inventory)
    object_by_cell: dict[str, tuple[dict[str, Any], str]] = {}
    for obj in silhouettes:
        for address in obj["footprint"]:
            states[address] = "SILHOUETTE"
            object_by_cell[address] = obj, "SILHOUETTE"
    for obj in lit:
        for address in obj["visible_cells"]:
            states[address] = "FRAGMENT"
            object_by_cell[address] = obj, "FRAGMENT"
    review = []
    cells_out = []
    for row in range(5):
        for column in range(9):
            address = f"{chr(65 + column)}{row + 1}"
            state = states.get(address, "CLOSED")
            entry = {"address": address, "row": row, "column": column, "state": state, "state_zh": STATE_ZH[state]}
            associated = object_by_cell.get(address)
            if associated:
                obj, _ = associated
                item = next(value for value in inventory if value["slot"] == obj["item_slot"])
                try:
                    tile_row, tile_column = tile_coordinates(item, obj["rotation_degrees_ccw_from_preset_png"], obj["footprint"])[address]
                    entry.update({
                        "object_id": obj["object_id"], "item_slot": obj["item_slot"], "item_name": obj["item_name"],
                        "template_row": tile_row, "template_column": tile_column,
                        "rotation_degrees_ccw_from_preset_png": obj["rotation_degrees_ccw_from_preset_png"],
                    })
                except (KeyError, ValueError):
                    review.append(f"{address}:模板坐标待复核")
            elif state in {"FRAGMENT", "SILHOUETTE"}:
                review.append(f"{address}:{STATE_ZH[state]}尚未绑定物品")
            cells_out.append(entry)
    return cells_out, lit, silhouettes, sorted(set(review))


def image_files() -> list[Path]:
    return sorted(
        path for path in DATASET.rglob("sample*_origin*.*")
        if path.suffix.lower() in {".jpg", ".jpeg", ".png"}
    )


def parse_number(stem: str) -> int:
    return int(re.search(r"sample(\d+)", stem).group(1))


def inventory_counts_from_objects(inventory: list[dict[str, Any]], objects: list[dict[str, Any]], sample_number: int) -> None:
    # Sequence overrides start from the known initial tray quantity, then subtract
    # every completed placement. This is stronger than desktop count OCR.
    for item in inventory:
        if item["remaining_count"] is None:
            continue
        matching = [obj for obj in objects if obj["slot"] == item["slot"] and obj.get("completed_at") is not None and sample_number >= obj["completed_at"]]
        # COUNT_OVERRIDES for sequences store initial quantities except explicit late prefixes.
        # Use the object count only where the generic prefix was selected.
        stem_key = None
        if 101 <= sample_number <= 119:
            initial = {"a": 4, "b": 3, "c": 1}[item["slot"]]
        elif 201 <= sample_number <= 209:
            initial = {"a": 3, "b": 2, "c": 1}[item["slot"]]
        elif 301 <= sample_number <= 315:
            initial = {"a": 2, "b": 5, "c": 2}[item["slot"]]
        elif 501 <= sample_number <= 514:
            initial = {"a": 1, "b": 2, "c": 5}[item["slot"]]
        else:
            continue
        item["remaining_count"] = initial - len(matching)
        item["finished"] = item["remaining_count"] == 0


def build_labels(parity: dict[str, dict[str, Any]], library: dict[str, Any]) -> list[dict[str, Any]]:
    labels = []
    for path in image_files():
        stem = path.stem
        result = parity.get(stem)
        relative = path.relative_to(DATASET).as_posix()
        negative = stem == "sample0120_origin1" or stem in {
            "sample0412_origin1", "sample0413_origin1", "sample0414_origin1", "sample0415_origin1"
        }
        if negative:
            labels.append({
                "schema": "ba-grid-ground-truth-v1", "sample": stem, "source_image": relative,
                "board_present": False, "exclusion_reason": "结算/确认弹窗遮挡，不能作为完整棋盘真值",
                "evaluation": {"include_in_default_cv_metrics": False, "exclusion_reason": "无完整棋盘真值"},
                "review": {"status": "verified", "verified_on": "2026-09-16", "source": "原图复核", "issues": []},
            })
            continue
        if result is None or not result.get("detected"):
            raise RuntimeError(f"No geometry candidate for positive sample: {stem}")
        event, inventory = inventory_from_result(result, library, stem)
        if len(inventory) != 3:
            raise RuntimeError(f"Incomplete inventory for {stem}: {inventory}")
        issues: list[str] = []
        if stem in MANUAL_FRAMES:
            frame = MANUAL_FRAMES[stem]
            number = parse_number(stem)
            inventory_counts_from_objects(inventory, frame["objects"], number)
            cells_out, lit, silhouettes = states_from_manual(frame, number, inventory)
            source = MANUAL_METADATA[stem]["truth_source"]
            sequence_id = MANUAL_METADATA[stem]["sequence_id"]
        elif stem in {"sample0121_origin1", "sample0316_origin1", "sample0515_origin1"}:
            cells_out = [
                {"address": f"{chr(65 + column)}{row + 1}", "row": row, "column": column,
                 "state": "CLOSED", "state_zh": STATE_ZH["CLOSED"]}
                for row in range(5) for column in range(9)
            ]
            lit, silhouettes, source, sequence_id = [], [], "新一轮初始盘面原图复核", f"new-round-{stem[6:10]}"
        elif stem == "sample0416_origin1":
            selected = cells("C2 E3 F3")
            cells_out = [
                {"address": f"{chr(65 + c)}{r + 1}", "row": r, "column": c,
                 "state": "SELECTED" if f"{chr(65 + c)}{r + 1}" in selected else "CLOSED",
                 "state_zh": STATE_ZH["SELECTED" if f"{chr(65 + c)}{r + 1}" in selected else "CLOSED"]}
                for r in range(5) for c in range(9)
            ]
            lit, silhouettes, source, sequence_id = [], [], "历史选择记录（E3/F3被旧叠字遮挡）", "selection-reference"
        elif stem == "sample0417_origin1":
            selected = cells("A1 E2 D3 A5")
            cells_out = [
                {"address": f"{chr(65 + c)}{r + 1}", "row": r, "column": c,
                 "state": "SELECTED" if f"{chr(65 + c)}{r + 1}" in selected else "CLOSED",
                 "state_zh": STATE_ZH["SELECTED" if f"{chr(65 + c)}{r + 1}" in selected else "CLOSED"]}
                for r in range(5) for c in range(9)
            ]
            lit, silhouettes, source, sequence_id = [], [], "原图可见勾选复核", "selection-reference"
        else:
            cells_out, lit, silhouettes, issues = states_from_cv(result, inventory)
            source, sequence_id = "生产CV候选+原图目视复核", f"isolated-{stem[6:10]}"
        label = {
            "schema": "ba-grid-ground-truth-v1", "sample": stem, "source_image": relative,
            "board_present": True, "event": event, "sequence_id": sequence_id,
            "resolution": {"width": result["width"], "height": result["height"]},
            "board_region": result["board"]["region"], "inventory": inventory,
            "cells": cells_out, "lit_objects": lit, "silhouettes": silhouettes,
            "rotation_convention": "counter-clockwise degrees from the native preset PNG canvas",
            "template_coordinate_convention": "one-based row/column in the unrotated native preset PNG grid",
            "evaluation": {
                "include_in_default_cv_metrics": stem not in {"sample0416_origin1", "sample0417_origin1"},
                "exclusion_reason": (
                    "截图含应用覆盖层，属于脏数据；保留真值但不要求生产CV正确识别"
                    if stem in {"sample0416_origin1", "sample0417_origin1"} else None
                ),
            },
            "review": {"status": "verified", "verified_on": "2026-09-16", "source": source, "issues": issues},
        }
        labels.append(label)
    return labels


def font(size: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    for candidate in ("C:/Windows/Fonts/msyhbd.ttc", "C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf"):
        if Path(candidate).is_file():
            return ImageFont.truetype(candidate, size)
    return ImageFont.load_default()


def cell_bounds(region: dict[str, int], address: str) -> tuple[int, int, int, int]:
    column, row = ord(address[0]) - 65, int(address[1:]) - 1
    width, height = region["right"] - region["left"], region["bottom"] - region["top"]
    return (
        round(region["left"] + column * width / 9), round(region["top"] + row * height / 5),
        round(region["left"] + (column + 1) * width / 9), round(region["top"] + (row + 1) * height / 5),
    )


def outlined(draw: ImageDraw.ImageDraw, xy: tuple[int, int], text: str, fill: str, selected_font: ImageFont.ImageFont, stroke: int = 2) -> None:
    draw.text(xy, text, font=selected_font, fill=fill, stroke_width=stroke, stroke_fill="black")


def render_overlay(label: dict[str, Any], target: Path) -> None:
    source = Image.open(DATASET / label["source_image"]).convert("RGB")
    draw = ImageDraw.Draw(source, "RGBA")
    title_font = font(max(18, min(32, source.width // 75)))
    cell_font = font(max(12, min(24, source.width // 105)))
    if not label["board_present"]:
        outlined(draw, (12, 12), "真值：不可标注为完整棋盘（结算/弹窗遮挡）", "#ff4040", title_font, 3)
        target.parent.mkdir(parents=True, exist_ok=True)
        source.save(target)
        return
    region = label["board_region"]
    colours = {"CLOSED": "#2589ff", "SELECTED": "#00ef69", "OPEN_EMPTY": "#eeeeee", "FRAGMENT": "#ff9b16", "SILHOUETTE": "#00f2ed"}
    abbreviations = {"CLOSED": "C", "SELECTED": "✓", "OPEN_EMPTY": "E", "FRAGMENT": "F", "SILHOUETTE": "S"}
    line_width = max(2, source.width // 900)
    for cell in label["cells"]:
        bounds = cell_bounds(region, cell["address"])
        draw.rectangle(bounds, outline=colours[cell["state"]], width=line_width)
        text = f"{cell['address']} {abbreviations[cell['state']]}"
        if cell["state"] in {"FRAGMENT", "SILHOUETTE"} and cell.get("item_slot"):
            text += f" {cell['item_slot']}[{cell['template_row']},{cell['template_column']}]"
        outlined(draw, (bounds[0] + 3, bounds[1] + 2), text, colours[cell["state"]], cell_font)
    for group_name, colour in (("lit_objects", "#ffe400"), ("silhouettes", "#00ffff")):
        for obj in label[group_name]:
            boxes = [cell_bounds(region, address) for address in obj["footprint"]]
            bounds = min(b[0] for b in boxes), min(b[1] for b in boxes), max(b[2] for b in boxes), max(b[3] for b in boxes)
            draw.rectangle(bounds, outline=colour, width=max(4, source.width // 500))
            outlined(draw, (bounds[0] + 5, bounds[1] + cell_font.size + 4),
                     f"{obj['object_id']} {obj['item_slot']} {obj['rotation_degrees_ccw_from_preset_png']}°CCW", colour, cell_font)
    header = [
        f"真值：{label['sample']}  活动：{label['event']['name_zh']}",
        "蓝=未开 绿=勾选 白=空 橙=碎片 青=剪影；格内 a[行,列] 为原始预置PNG坐标",
    ]
    if not label["evaluation"]["include_in_default_cv_metrics"]:
        header.append("脏数据：含应用覆盖层，默认排除CV准确率统计")
    for item in label["inventory"]:
        header.append(f"物品{item['slot']}：{item['item_name']}  尺寸 {item['size']['columns']}×{item['size']['rows']}  剩余 {item['remaining_count']}")
    line_height = title_font.size + 6
    panel_width = min(source.width, max(720, source.width * 3 // 5))
    draw.rectangle((0, 0, panel_width, line_height * len(header) + 8), fill=(0, 0, 0, 150))
    for index, line in enumerate(header):
        outlined(draw, (8, 5 + index * line_height), line, "white", title_font)
    target.parent.mkdir(parents=True, exist_ok=True)
    source.save(target)


def validate(labels: list[dict[str, Any]]) -> dict[str, Any]:
    issues = []
    positives = 0
    for label in labels:
        if not label["board_present"]:
            continue
        positives += 1
        addresses = [cell["address"] for cell in label["cells"]]
        if len(addresses) != 45 or len(set(addresses)) != 45:
            issues.append(f"{label['sample']}:格子数量不是45")
        if len(label["inventory"]) != 3:
            issues.append(f"{label['sample']}:物品栏不是3项")
        occupied = set()
        for obj in label["lit_objects"] + label["silhouettes"]:
            overlap = occupied & set(obj["footprint"])
            if overlap:
                issues.append(f"{label['sample']}:{obj['object_id']}占格重叠{sorted(overlap)}")
            occupied |= set(obj["footprint"])
    eligible = sum(
        1 for label in labels
        if label.get("board_present") and label.get("evaluation", {}).get("include_in_default_cv_metrics", True)
    )
    dirty = sum(
        1 for label in labels
        if label.get("board_present") and not label.get("evaluation", {}).get("include_in_default_cv_metrics", True)
    )
    return {
        "samples": len(labels), "positive_boards": positives, "excluded": len(labels) - positives,
        "default_cv_evaluation_count": eligible, "dirty_overlay_count": dirty,
        "validation_issues": issues,
    }


def write_outputs(labels: list[dict[str, Any]], output: Path) -> None:
    labels_root = TRUTH_ROOT / "labels"
    labels_root.mkdir(parents=True, exist_ok=True)
    for old in labels_root.glob("*.json"):
        old.unlink()
    for label in labels:
        (labels_root / f"{label['sample']}.json").write_text(json.dumps(label, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (TRUTH_ROOT / "all_labels.json").write_text(
        json.dumps(labels, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    report = validate(labels)
    index = {
        "schema": "ba-grid-ground-truth-index-v1",
        "status": "verified",
        "verified_on": "2026-09-16",
        "rotation_convention": "counter-clockwise degrees from native preset PNG",
        "sample_count": len(labels),
        "positive_board_count": report["positive_boards"],
        "excluded_count": report["excluded"],
        "default_cv_evaluation_count": report["default_cv_evaluation_count"],
        "dirty_overlay_count": report["dirty_overlay_count"],
        "labels": [f"labels/{label['sample']}.json" for label in labels],
        "validation_issues": report["validation_issues"],
        "notes": [
            "算法输出仅作为候选；编号序列优先由动作记录、相邻帧变化和跨分辨率一致性还原。",
            "第一轮历史origin1/origin2是同一回合内先后状态，不是跨分辨率副本；第三轮origin1/origin2才是同状态跨分辨率。",
            "全部标签已由用户通过truth-overlays验收。",
            "sample0416/sample0417含应用覆盖层，保留真值但默认排除生产CV准确率统计。",
        ],
    }
    TRUTH_ROOT.mkdir(parents=True, exist_ok=True)
    (TRUTH_ROOT / "index.json").write_text(json.dumps(index, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    schema = {
        "schema": "ba-grid-ground-truth-v1",
        "cell_states": list(STATE_ZH),
        "rotation": "CCW from native preset PNG",
        "template_coordinates": "one-based in unrotated native preset PNG",
        "required_positive_fields": ["event", "inventory", "cells", "lit_objects", "silhouettes"],
    }
    (TRUTH_ROOT / "schema.json").write_text(json.dumps(schema, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    annotated = output / "truth-overlays"
    for label in labels:
        render_overlay(label, annotated / f"{label['sample']}-truth-marked.png")
    (output / "REPORT.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    cards = []
    for label in labels:
        sample = label["sample"]
        event = label.get("event", {}).get("name_zh", "排除样本")
        dirty = label.get("board_present") and not label.get("evaluation", {}).get("include_in_default_cv_metrics", True)
        badge = " · 脏数据/不计分" if dirty else ""
        cards.append(
            f'<article data-sample="{sample}" data-event="{event}">'
            f'<a href="truth-overlays/{sample}-truth-marked.png"><img loading="lazy" '
            f'src="truth-overlays/{sample}-truth-marked.png" alt="{sample}"></a>'
            f'<div><strong>{sample}</strong><span>{event}{badge}</span>'
            f'<a href="../../dataset/ground_truth/labels/{sample}.json">JSON标签</a></div></article>'
        )
    review_html = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>棋盘真值草案检查</title>
<style>body{font-family:system-ui,"Microsoft YaHei",sans-serif;margin:18px;background:#111;color:#eee}
h1{margin:0 0 8px}p{color:#bbb}input{font-size:18px;padding:8px;width:min(520px,90vw);margin:8px 0 18px}
main{display:grid;grid-template-columns:repeat(auto-fill,minmax(360px,1fr));gap:14px}article{background:#222;padding:8px;border-radius:8px}
img{display:block;width:100%;height:auto;background:#000}article div{display:flex;gap:10px;align-items:center;padding-top:7px}
span{color:#aaa;margin-right:auto}a{color:#6fc8ff;text-decoration:none}</style></head><body>
<h1>棋盘真值草案检查</h1><p>点击图片查看原尺寸；输入样本号或活动名过滤。蓝=未开，绿=勾选，白=空，橙=碎片，青=剪影。</p>
<input id="q" autofocus placeholder="例如 0514 或 百花缭乱"><main>""" + "\n".join(cards) + """</main>
<script>const q=document.querySelector('#q');q.oninput=()=>{const v=q.value.trim().toLowerCase();
document.querySelectorAll('article').forEach(x=>x.hidden=!((x.dataset.sample+' '+x.dataset.event).toLowerCase().includes(v)))}</script>
</body></html>"""
    (output / "review.html").write_text(review_html, encoding="utf-8")


MANUAL_FRAMES, MANUAL_METADATA = numbered_sequence_frames()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--parity", type=Path, default=DEFAULT_PARITY)
    parser.add_argument("--out", type=Path, default=ROOT / "outputs/ground-truth-review-20260916")
    args = parser.parse_args()
    library = json.loads((ASSETS / "library.json").read_text(encoding="utf-8"))
    parity = load_parity(args.parity)
    labels = build_labels(parity, library)
    write_outputs(labels, args.out)
    print(json.dumps(validate(labels), ensure_ascii=False, indent=2))
    print(args.out.resolve())


if __name__ == "__main__":
    main()
