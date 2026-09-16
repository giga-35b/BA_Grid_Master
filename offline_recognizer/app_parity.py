from __future__ import annotations

import argparse
from dataclasses import asdict, is_dataclass
import csv
import json
import os
import shutil
import subprocess
import time
from pathlib import Path
from typing import Iterable, Sequence

from PIL import Image, ImageDraw

from .dataset_policy import dataset_images
from .inventory_count_ocr import InventoryCountOcr
from .parity_manifest import write_manifest
from .pipeline import LEGAL_SHAPES, OfflineRecognizer, annotation_font, flat_overlay_name


IMAGE_SUFFIXES = {".jpg", ".jpeg", ".png"}
ROOT = Path(__file__).resolve().parents[1]
ORACLE_TEST = "com.bagridmaster.app.vision.AppCvParityOracleTest"


def _absolute(paths: Iterable[str | Path]) -> list[Path]:
    return [Path(path).resolve() for path in paths]


def _json_safe(value):
    if is_dataclass(value):
        return _json_safe(asdict(value))
    if isinstance(value, dict):
        return {str(key): _json_safe(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_json_safe(item) for item in value]
    if hasattr(value, "item"):
        try:
            return value.item()
        except (TypeError, ValueError):
            pass
    return value

def _region_dict(region) -> dict:
    return {
        "left": int(region.left), "top": int(region.top),
        "right": int(region.right), "bottom": int(region.bottom),
    }


def _event_overlay_record(audit: dict) -> dict:
    event = audit.get("event") or {}
    return {
        "status": audit.get("status", "NO_DETECTION"),
        "event_id": event.get("event_id"),
        "event_name": event.get("event_name"),
        "event_chinese_name": event.get("event_chinese_name"),
        "score": float(audit.get("event_score", 0.0)),
        "margin": float(audit.get("event_margin", 0.0)),
        "usable_cards": int(audit.get("usable_cards", 0)),
        "supporting_cards": int(audit.get("supporting_cards", 0)),
        "candidates": audit.get("event_candidates", []),
        "cards": [
            {
                "card_index": card["card_index"],
                "usable": card.get("usable", False),
                "best_score": card.get("best_score", 0.0),
                "best_margin": card.get("best_margin", 0.0),
                "assigned_item_index": (card.get("assigned_template") or {}).get("item_index"),
                "assigned_item_name": (card.get("assigned_template") or {}).get("item_name"),
                "inferred_from_event": (card.get("assigned_template") or {}).get("inferred_from_event", False),
                "candidates": card.get("matches", []),
            }
            for card in audit.get("cards", [])
        ],
    }


def _local_recovery_record(result, recognizer: OfflineRecognizer) -> dict | None:
    """Convert only exceptionally strong independent CV results to parity schema."""
    if result.board is None or result.tray is None or len(result.cards) != 3:
        return None
    variants = recognizer.last_board_debug.get("variants", [])
    selected = max(variants, key=lambda value: value.get("score", 0.0), default={})
    shapes = [card.shape for card in result.cards]
    canonical = {
        tuple(sorted(shape)) for shape in shapes if shape is not None
    }
    legal = all(shape is not None and (shape in LEGAL_SHAPES or shape[::-1] in LEGAL_SHAPES)
                for shape in shapes)
    tray_debug = recognizer.last_tray_debug
    accepted = (
        result.board_confidence >= 0.80
        and selected.get("content", 0.0) >= 0.32
        and selected.get("strict_confidence", 0.0) >= 0.85
        and selected.get("anchors", 0) >= 8
        and tray_debug.get("credible", False)
        and legal
        and len(canonical) == 3
    )
    if not accepted:
        return None
    board = result.board
    cell_width = board.width / 9.0
    cell_height = board.height / 5.0
    cards = []
    for card in result.cards:
        footprint = recognizer.relative(card.card_region, .01, .69, .34, .98)
        rows, columns = card.shape
        cards.append({
            "index": card.index,
            "card_region": _region_dict(card.card_region),
            "sprite_region": _region_dict(card.sprite_region),
            "footprint_region": _region_dict(footprint),
            "count_region": _region_dict(card.count_region),
            "shape": {"rows": rows, "columns": columns, "cell_count": rows * columns},
            "is_finished": card.finished,
            "remaining_count": card.remaining_count,
            "confidence": float(max(card.shape_confidence, card.finish_confidence)),
            "preview": None,
            "ocr_backend": "desktop-template",
            "count_text": card.count_text,
            "count_confidence": card.count_confidence,
            "count_evidence": card.count_evidence,
        })
    # This recovery is intentionally geometry/inventory-only.  The independent
    # cell classifier has not yet been calibrated for every board theme, so a
    # recovered board must not promote speculative cell/object states.
    cells = []
    objects = []
    return {
        "schema": "app-cv-parity-v1",
        "source": result.source,
        "width": result.width,
        "height": result.height,
        "detected": True,
        "board": {
            "region": _region_dict(board), "rows": 5, "columns": 9,
            "confidence": result.board_confidence,
            "subpixel": {
                "origin_x": float(board.left), "origin_y": float(board.top),
                "cell_width": cell_width, "cell_height": cell_height,
            },
        },
        "tray": _region_dict(result.tray),
        "detector_label": "independent local recovery",
        "board_content_score": selected.get("content", 0.0),
        "strict_square_fit": {
            "used": True,
            "confidence": selected.get("strict_confidence", 0.0),
            "anchor_count": selected.get("anchors", 0),
        },
        "offline_initial_recovery": {
            "applied": True,
            "reason": "production detection rejected; independent board + three-card rectangle passed strict gates",
            "board_debug": _json_safe(recognizer.last_board_debug),
            "tray_debug": _json_safe(tray_debug),
        },
        "offline_phase_correction": {"applied": False, "reason": "local initial recovery owns geometry"},
        "offline_silhouette_recovery": {"applied": False, "candidates": []},
        "offline_inventory_recovery": {"applied": False, "reason": "local initial recovery owns tray"},
        "cards": cards,
        "cells": cells,
        "fragment_edges": [],
        "objects": objects,
        "recommendations": [],
        "full_completions": [],
        "diagnostics": ["desktop-only stringent initial geometry/inventory recovery; cell states intentionally not promoted"],
    }


def _distinct_card_shapes(cards: list[dict]) -> int:
    shapes = set()
    for card in cards:
        shape = card.get("shape") or {}
        rows, columns = shape.get("rows"), shape.get("columns")
        if isinstance(rows, int) and isinstance(columns, int):
            shapes.add((max(rows, columns), min(rows, columns)))
    return len(shapes)


def _reassign_known_event_cards(event: dict, cards: list[dict], matcher) -> None:
    event_id = event.get("event_id")
    if event.get("status") != "KNOWN_EVENT" or not isinstance(event_id, int):
        return
    old_cards = {int(card["card_index"]): card for card in event.get("cards", [])}
    assigned = []
    for card in cards:
        shape = card.get("shape") or {}
        rows, columns = shape.get("rows"), shape.get("columns")
        item = None
        if isinstance(rows, int) and isinstance(columns, int):
            item = matcher.by_event_size.get((event_id, max(rows, columns), min(rows, columns)))
        old = old_cards.get(int(card["index"]), {})
        assigned.append(old | {
            "card_index": int(card["index"]),
            "usable": old.get("usable", False) and not card.get("is_finished", False),
            "assigned_item_index": item.item_index if item else None,
            "assigned_item_name": item.item_name if item else None,
            "inferred_from_event": bool(item) and (card.get("is_finished", False) or not old.get("usable", False)),
        })
    event["cards"] = assigned


def _recover_failed_detections(records: list[dict]) -> None:
    from .event_template_match import EventTemplateMatcher
    from .silhouette_priority import recover_local_geometry_silhouettes

    matcher = EventTemplateMatcher()
    for index, record in enumerate(records):
        current_cards = record.get("cards", [])
        needs_initial = not record.get("detected")
        suspicious_count = any(
            isinstance(card.get("remaining_count"), int) and card["remaining_count"] > 8
            for card in current_cards
        )
        needs_inventory = (
            record.get("detected")
            and (len(current_cards) != 3 or _distinct_card_shapes(current_cards) != 3 or suspicious_count)
        )
        if not needs_initial and not needs_inventory:
            continue
        recognizer = OfflineRecognizer()
        result = recognizer.analyze(record["source"])
        recovered = _local_recovery_record(result, recognizer)
        if recovered is None:
            record["offline_initial_recovery"] = {
                "applied": False,
                "reason": "independent result did not pass strict board/tray/three-distinct-shape gates",
                "board_debug": _json_safe(recognizer.last_board_debug),
                "tray_debug": _json_safe(recognizer.last_tray_debug),
            }
            continue
        if needs_initial:
            recovered["offline_silhouette_recovery"] = recover_local_geometry_silhouettes(recovered)
            recovered["event_template"] = _event_overlay_record(matcher.match_record(recovered))
            records[index] = recovered
            continue
        record["tray"] = recovered["tray"]
        record["cards"] = recovered["cards"]
        record["offline_silhouette_recovery"] = recover_local_geometry_silhouettes(record)
        record["offline_initial_recovery"] = {
            "applied": True,
            "mode": "inventory-only",
            "reason": "production card dimensions were incomplete or non-distinct; independent three-card rectangle passed strict gates",
            "board_debug": _json_safe(recognizer.last_board_debug),
            "tray_debug": _json_safe(recognizer.last_tray_debug),
        }
        event = record.get("event_template") or {}
        if event.get("status") == "KNOWN_EVENT":
            _reassign_known_event_cards(event, record["cards"], matcher)
        else:
            record["event_template"] = _event_overlay_record(matcher.match_record(record))

    # Production deliberately requires two visible cards.  The desktop experiment also tests the
    # user-specified high-precision exception: exactly two Finish cards plus one strong, unique
    # visible-card match may identify the event and infer the hidden templates by size.
    for record in records:
        if not record.get("detected"):
            continue
        cards = record.get("cards") or []
        if sum(bool(card.get("is_finished")) for card in cards) != 2:
            continue
        audit = matcher.match_record(record)
        if audit.get("status") == "KNOWN_EVENT":
            record["event_template"] = _event_overlay_record(audit)

def export_app_cv(
    images: Sequence[str | Path],
    output_dir: str | Path,
    *,
    stateful: bool = False,
    offline_phase_guard: bool = True,
    offline_silhouette_recovery: bool = True,
    offline_inventory_recovery: bool = True,
    board_match_mode: str = "auto",
) -> list[dict]:
    """Execute the production Kotlin CV stages on desktop and return their NDJSON records."""
    paths = _absolute(images)
    output = Path(output_dir).resolve()
    output.mkdir(parents=True, exist_ok=True)
    manifest = output / "app-parity-inputs.txt"
    ndjson = output / "app-parity.ndjson"
    preview_dir = output / "previews"
    if preview_dir.exists():
        shutil.rmtree(preview_dir)
    preview_dir.mkdir(parents=True)
    manifest.write_text("\n".join(str(path) for path in paths) + "\n", encoding="utf-8")
    if ndjson.exists():
        ndjson.unlink()
    test_results = ROOT / "app" / "build" / "test-results" / "testDebugUnitTest"
    if test_results.exists():
        shutil.rmtree(test_results)
    environment = os.environ.copy()
    environment["BA_GRID_PARITY_INPUT"] = str(manifest)
    environment["BA_GRID_PARITY_OUTPUT"] = str(ndjson)
    environment["BA_GRID_PARITY_STATEFUL"] = str(stateful).lower()
    environment["BA_GRID_PARITY_PHASE_GUARD"] = str(offline_phase_guard).lower()
    environment["BA_GRID_PARITY_SILHOUETTE_RECOVERY"] = str(offline_silhouette_recovery).lower()
    environment["BA_GRID_PARITY_INVENTORY_RECOVERY"] = str(offline_inventory_recovery).lower()
    environment["BA_GRID_PARITY_PREVIEW_DIR"] = str(preview_dir)
    environment["BA_GRID_PARITY_BOARD_MATCH_MODE"] = board_match_mode
    environment["JAVA_TOOL_OPTIONS"] = (environment.get("JAVA_TOOL_OPTIONS", "") +
                                        " -Dfile.encoding=UTF-8").strip()
    command = [
        str(ROOT / "gradlew.bat"),
        ":app:testDebugUnitTest",
        "--tests",
        ORACLE_TEST,
        "--no-daemon",
        "-Dfile.encoding=UTF-8",
    ]
    started = time.perf_counter()
    completed = subprocess.run(command, cwd=ROOT, env=environment, text=True,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (output / "app-parity-gradle.log").write_text(completed.stdout, encoding="utf-8")
    if completed.returncode != 0:
        raise RuntimeError(f"Kotlin App CV exporter failed; see {output / 'app-parity-gradle.log'}")
    if not ndjson.is_file():
        raise RuntimeError("Kotlin App CV exporter completed without an NDJSON result")
    records = [json.loads(line) for line in ndjson.read_text(encoding="utf-8").splitlines() if line]
    if len(records) != len(paths):
        raise RuntimeError(f"Kotlin App CV exporter returned {len(records)} records for {len(paths)} inputs")
    _attach_desktop_counts(records)
    if offline_inventory_recovery:
        _recover_failed_detections(records)
    elapsed_ms = (time.perf_counter() - started) * 1000
    exceptions = ["ML Kit OCR is replaced by desktop count OCR"]
    if offline_phase_guard:
        exceptions.append("desktop-only symmetric outer-boundary and perpendicular-grid phase guard")
    if offline_silhouette_recovery:
        exceptions.append("desktop-only cross-cell silhouette-priority recovery")
    if offline_inventory_recovery:
        exceptions.append("desktop-only relative-lattice inventory recovery")
        exceptions.append("desktop-only stringent initial board/tray recovery after production rejection")
    for record in records:
        record["offline_export_ms"] = elapsed_ms / max(1, len(records))
        additions = []
        if offline_phase_guard:
            additions.append("offline-phase-guard")
        if offline_silhouette_recovery:
            additions.append("offline-silhouette-recovery")
        if offline_inventory_recovery:
            additions.append("offline-inventory-recovery")
            additions.append("offline-initial-detection-recovery")
        record["backend"] = "+".join(["production-kotlin-cv", *additions])
        record["offline_board_match_mode"] = board_match_mode
        record["known_backend_exceptions"] = exceptions
    return records


def _attach_desktop_counts(records: list[dict]) -> None:
    recognizer = InventoryCountOcr()
    for record in records:
        if not record.get("detected"):
            continue
        with Image.open(record["source"]) as source:
            rgb = source.convert("RGB")
            for card in record.get("cards", []):
                region = card["count_region"]
                crop = rgb.crop((region["left"], region["top"], region["right"], region["bottom"]))
                evidence = recognizer.recognize(__import__("numpy").asarray(crop, dtype="float32"))
                card["ocr_backend"] = "desktop-template"
                card["count_text"] = evidence.text
                card["count_confidence"] = evidence.confidence
                card["count_evidence"] = evidence.evidence
                if card["is_finished"]:
                    card["remaining_count"] = 0
                else:
                    card["remaining_count"] = evidence.count
        _reselect_preset_fragments_with_desktop_counts(record)


def _reselect_preset_fragments_with_desktop_counts(record: dict) -> None:
    """Replay preset set-packing after desktop OCR supplies item counts."""
    preset = record.get("offline_preset_board_match") or {}
    if preset.get("source") != "PRESET_CANONICAL":
        return
    size_index = {
        (2, 1): 0, (3, 1): 1, (4, 1): 2, (2, 2): 3,
        (3, 2): 4, (4, 2): 5, (3, 3): 6,
    }
    limits = {}
    for card in record.get("cards", []):
        shape = card.get("shape") or {}
        rows, columns = shape.get("rows"), shape.get("columns")
        count = card.get("remaining_count")
        if isinstance(rows, int) and isinstance(columns, int) and isinstance(count, int):
            item = size_index.get((max(rows, columns), min(rows, columns)))
            if item is not None:
                limits[item] = max(0, count)

    silhouettes = [value for value in preset.get("accepted", [])
                   if value.get("phase") == "SILHOUETTE"]
    occupied = frozenset(cell for value in silhouettes for cell in value.get("cells", []))
    pool = [value for value in preset.get("candidates", [])
            if value.get("phase") == "FRAGMENT"
            and not value.get("rejection_reason")
            and limits.get(int(value.get("item_index", -1)), 45) > 0]
    pool.sort(key=lambda value: float(value.get("score", 0.0)), reverse=True)
    beam = [(0.0, occupied, frozenset(), (0,) * 7, tuple())]
    for value in pool[:96]:
        cells = frozenset(value.get("cells", []))
        observed = frozenset(value.get("observed_cells", []))
        item = int(value.get("item_index", -1))
        if not 0 <= item < 7 or not cells or not observed:
            continue
        expanded = list(beam)
        for score, used, explained, counts, selected in beam:
            if used & cells or counts[item] >= limits.get(item, 45):
                continue
            added = len(observed - explained)
            if added:
                next_counts = list(counts)
                next_counts[item] += 1
                expanded.append((
                    score + (float(value.get("score", 0.0)) - 0.58) * added
                    + 0.05 * max(0, added - 1),
                    used | cells, explained | observed, tuple(next_counts),
                    selected + (value,),
                ))
        beam = sorted(expanded, key=lambda state: state[0], reverse=True)[:512]
    fragments = list(max(beam, key=lambda state: state[0])[4])
    keys = {(value.get("phase"), value.get("item_index"), value.get("origin"),
             value.get("rotation_degrees")) for value in silhouettes + fragments}
    for value in preset.get("candidates", []):
        key = (value.get("phase"), value.get("item_index"), value.get("origin"),
               value.get("rotation_degrees"))
        value["accepted"] = key in keys
        if value.get("phase") == "FRAGMENT" and not value["accepted"] and not value.get("rejection_reason"):
            value["rejection_reason"] = "桌面OCR数量约束或全局占格冲突"
    preset["accepted"] = silhouettes + fragments
    preset["desktop_count_reselection"] = {
        "applied": True,
        "limits": {str(key): value for key, value in limits.items()},
        "selected_fragments": len(fragments),
    }
    selected_shapes = {
        (value.get("origin"), value.get("rotation_degrees"), tuple(value.get("cells", [])))
        for value in fragments
    }
    kept_p_ids = set()
    filtered_objects = []
    for obj in record.get("objects", []):
        object_id = str(obj.get("id", ""))
        if not object_id.startswith("P"):
            filtered_objects.append(obj)
            continue
        local_candidates = ((obj.get("local_match") or {}).get("candidates") or [])
        if not local_candidates:
            continue
        local = local_candidates[0]
        shape = (local.get("origin"), local.get("rotation_degrees"), tuple(local.get("cells", [])))
        if shape in selected_shapes:
            filtered_objects.append(obj)
            kept_p_ids.add(object_id)
    record["objects"] = filtered_objects
    record["recommendations"] = [
        value for value in record.get("recommendations", [])
        if "规范预置模板" not in str(value.get("strategy", ""))
        or str(value.get("strategy", "")).split()[-1] in kept_p_ids
    ]
    record["full_completions"] = [
        value for value in record.get("full_completions", [])
        if not str(value.get("object_id", "")).startswith("P")
        or str(value.get("object_id", "")) in kept_p_ids
    ]


def _decode_mask_rows(rows: list[str], width: int, height: int):
    for y, encoded in enumerate(rows[:height]):
        if not encoded:
            continue
        for token in encoded.split(","):
            if "-" in token:
                start_text, end_text = token.split("-", 1)
                start, end = int(start_text), int(end_text)
            else:
                start = end = int(token)
            yield y, max(0, start), min(width - 1, end)


def _fragment_foreground(r: int, g: int, b: int) -> bool:
    maximum, minimum = max(r, g, b), min(r, g, b)
    chromatic = maximum >= 95 and maximum - minimum >= 48 and (
        max(r, g) - b >= 18 or (r - g >= 25 and b - g >= 20 and r >= 80)
    )
    pale = not chromatic and r >= 125 and g >= 110 and b >= 90 and (
        (r - b >= 8 and r >= g + 1) or
        (r >= 175 and b <= r + 4 and g <= r + 5)
    )
    return chromatic or pale


def _fallback_fragment_foreground_mask(image: Image.Image, record: dict) -> dict:
    """Mirror FragmentPixels for boards recovered after the Kotlin export pass."""
    board = record.get("board") or {}
    region = board.get("region") or {}
    rows, columns = int(board.get("rows") or 0), int(board.get("columns") or 0)
    if rows <= 0 or columns <= 0 or not region:
        return {}
    fragment_cells = {
        (int(cell["row"]), int(cell["column"]))
        for cell in record.get("cells", []) if cell.get("state") == "OPEN_FRAGMENT"
    }
    if not fragment_cells:
        return {}
    samples_per_cell = 24
    width, height = columns * samples_per_cell, rows * samples_per_cell
    left, top, right, bottom = (int(region[key]) for key in ("left", "top", "right", "bottom"))
    pixels = image.convert("RGB").load()
    encoded: list[str] = []
    for y in range(height):
        row = y // samples_per_cell
        py = min(image.height - 1, max(0, int(top + (y + 0.5) * (bottom - top) / height)))
        active = []
        for x in range(width):
            column = x // samples_per_cell
            px = min(image.width - 1, max(0, int(left + (x + 0.5) * (right - left) / width)))
            active.append((row, column) in fragment_cells and _fragment_foreground(*pixels[px, py]))
        ranges: list[str] = []
        x = 0
        while x < width:
            if not active[x]:
                x += 1
                continue
            start = x
            while x + 1 < width and active[x + 1]:
                x += 1
            ranges.append(str(start) if start == x else f"{start}-{x}")
            x += 1
        encoded.append(",".join(ranges))
    return {"width": width, "height": height, "rows_rle": encoded}


def _cell_candidate_box(cells: list[str], board: dict) -> tuple[int, int, int, int] | None:
    if not cells:
        return None
    columns = [ord(label[0]) - 65 for label in cells]
    rows = [int(label[1:]) - 1 for label in cells]
    region = board["region"]
    return (
        round(region["left"] + min(columns) * (region["right"] - region["left"]) / board["columns"]),
        round(region["top"] + min(rows) * (region["bottom"] - region["top"]) / board["rows"]),
        round(region["left"] + (max(columns) + 1) * (region["right"] - region["left"]) / board["columns"]),
        round(region["top"] + (max(rows) + 1) * (region["bottom"] - region["top"]) / board["rows"]),
    )


def render_overlay(image: Image.Image, record: dict, target: Path) -> None:
    overlay = image.convert("RGBA")
    draw = ImageDraw.Draw(overlay)
    font = annotation_font(image.width)
    event = record.get("event_template")
    if event:
        if event.get("status") == "KNOWN_EVENT":
            event_name = event.get("event_chinese_name") or event.get("event_name") or "未知活动"
            headline = f"活动模板：{event_name}  置信度：{event.get('score', 0):.0%}"
        else:
            candidate = next(iter(event.get("candidates", [])), {})
            event_name = candidate.get("event_chinese_name") or candidate.get("event_name") or "无"
            confidence = candidate.get("score", event.get("score", 0))
            headline = f"未匹配到已有活动  （潜在备选：{event_name}  置信度：{confidence:.0%}）"
        lines = [headline]
        cards = {int(card["index"]): card for card in record.get("cards", [])}
        matches = {int(match["card_index"]): match for match in event.get("cards", [])}
        roman = {(2, 1): "I", (3, 1): "II", (4, 1): "III", (2, 2): "IV",
                 (3, 2): "V", (4, 2): "VI", (3, 3): "VII"}
        for index in range(3):
            card = cards.get(index, {})
            shape = card.get("shape") or {}
            dimensions = sorted((shape.get("rows", 0), shape.get("columns", 0)), reverse=True)
            size = f"{dimensions[0]}×{dimensions[1]}" if dimensions[1] else "?"
            if event.get("status") == "KNOWN_EVENT":
                name = matches.get(index, {}).get("assigned_item_name") or "未知物品"
            else:
                name = "Item" + roman.get(tuple(dimensions), "?")
            count = card.get("remaining_count")
            shown_count = "?" if count is None else count
            confidence_suffix = ""
            if event.get("status") == "KNOWN_EVENT":
                selected_event_id = event.get("event_id")
                selected_candidate = next(
                    (candidate for candidate in matches.get(index, {}).get("candidates", [])
                     if candidate.get("event_id") == selected_event_id),
                    None,
                )
                shown_confidence = (
                    "?" if selected_candidate is None
                    else f"{selected_candidate.get('score', 0):.0%}"
                )
                confidence_suffix = f"  置信度：{shown_confidence}"
            lines.append(
                f"物品{chr(97 + index)}：{name}  尺寸：{size}  剩余数量：{shown_count}{confidence_suffix}"
            )
        line_height = max(font.size + 5, 20)
        for line_index, line in enumerate(lines):
            position = (12, 10 + line_index * line_height)
            draw.text(position, line, font=font, fill=(255, 255, 255, 255),
                      stroke_width=3, stroke_fill=(0, 0, 0, 255))
    board = record.get("board")
    if board:
        region = board["region"]
        left, top, right, bottom = (region[key] for key in ("left", "top", "right", "bottom"))
        silhouette = record.get("offline_silhouette_recovery") or {}
        debug_mask = silhouette.get("debug_mask") or {}
        mask_width = int(debug_mask.get("width") or 0)
        mask_height = int(debug_mask.get("height") or 0)
        if mask_width > 0 and mask_height > 0:
            mask_layer = Image.new("RGBA", overlay.size, (0, 0, 0, 0))
            mask_draw = ImageDraw.Draw(mask_layer)
            for rows_rle, colour in (
                (debug_mask.get("relative_rows_rle") or
                 debug_mask.get("expanded_rows_rle") or [], (255, 145, 0, 70)),
                (debug_mask.get("third_colour_rows_rle") or [], (255, 0, 210, 105)),
                (debug_mask.get("strict_rows_rle") or [], (0, 255, 255, 115)),
            ):
                for sample_y, sample_left, sample_right in _decode_mask_rows(
                    rows_rle, mask_width, mask_height
                ):
                    x0 = round(left + sample_left * (right - left) / mask_width)
                    x1 = round(left + (sample_right + 1) * (right - left) / mask_width)
                    y0 = round(top + sample_y * (bottom - top) / mask_height)
                    y1 = round(top + (sample_y + 1) * (bottom - top) / mask_height)
                    mask_draw.rectangle((x0, y0, x1, y1), fill=colour)
            overlay.alpha_composite(mask_layer)
            draw = ImageDraw.Draw(overlay)
        preset = record.get("offline_preset_board_match") or {}
        fragment_mask = preset.get("fragment_foreground_mask") or \
            _fallback_fragment_foreground_mask(image, record)
        fragment_width = int(fragment_mask.get("width") or 0)
        fragment_height = int(fragment_mask.get("height") or 0)
        if fragment_width > 0 and fragment_height > 0:
            fragment_layer = Image.new("RGBA", overlay.size, (0, 0, 0, 0))
            fragment_draw = ImageDraw.Draw(fragment_layer)
            for sample_y, sample_left, sample_right in _decode_mask_rows(
                fragment_mask.get("rows_rle") or [], fragment_width, fragment_height
            ):
                x0 = round(left + sample_left * (right - left) / fragment_width)
                x1 = round(left + (sample_right + 1) * (right - left) / fragment_width)
                y0 = round(top + sample_y * (bottom - top) / fragment_height)
                y1 = round(top + (sample_y + 1) * (bottom - top) / fragment_height)
                fragment_draw.rectangle((x0, y0, x1, y1), fill=(255, 20, 20, 118))
            overlay.alpha_composite(fragment_layer)
            draw = ImageDraw.Draw(overlay)
        draw.rectangle((left, top, right, bottom), outline=(0, 255, 220, 255), width=max(2, image.width // 800))
        rows, columns = board["rows"], board["columns"]
        colours = {
            "CLOSED": (30, 130, 255, 230), "SELECTED": (0, 255, 100, 240),
            "OPEN_EMPTY": (235, 235, 235, 230), "OPEN_FRAGMENT": (255, 160, 0, 240),
            "OPEN_OBJECT": (170, 80, 255, 240), "UNCERTAIN": (255, 40, 80, 240),
        }
        for cell in record.get("cells", []):
            x0 = round(left + cell["column"] * (right - left) / columns)
            x1 = round(left + (cell["column"] + 1) * (right - left) / columns)
            y0 = round(top + cell["row"] * (bottom - top) / rows)
            y1 = round(top + (cell["row"] + 1) * (bottom - top) / rows)
            colour = colours[cell["state"]]
            draw.rectangle((x0, y0, x1, y1), outline=colour, width=max(1, image.width // 1200))
            label = f"{chr(65 + cell['column'])}{cell['row'] + 1} {cell['state'][0]}"
            draw.text((x0 + 3, y0 + 3), label, font=font, fill=colour,
                      stroke_width=2, stroke_fill=(0, 0, 0, 255))
        accepted = silhouette.get("candidates") or []
        proposals = silhouette.get("proposals") or []
        preset_footprints = {frozenset(c.get("cells") or []) for c in preset.get("accepted", [])
                             if c.get("phase") == "SILHOUETTE"}
        for candidate in accepted:
            if frozenset(candidate.get("cells") or []) in preset_footprints:
                continue
            box = _cell_candidate_box(candidate.get("cells") or [], board)
            if box is not None:
                draw.rectangle(box, outline=(30, 255, 100, 255),
                               width=max(2, image.width // 500))
        preset = record.get("offline_preset_board_match") or {}
        preset_accepted = preset.get("accepted") or []
        preset_prefix = "P" if preset.get("source") == "PRESET_CANONICAL" else "F"
        for rank, candidate in enumerate(preset_accepted, 1):
            box = _cell_candidate_box(candidate.get("cells") or [], board)
            if box is None:
                continue
            colour = ((0, 245, 255, 255) if candidate.get("phase") == "SILHOUETTE"
                      else (255, 225, 0, 255))
            draw.rectangle(box, outline=colour, width=max(3, image.width // 450))
            draw.text((box[0] + 5, box[1] + 5), f"{preset_prefix}{rank}", font=font, fill=colour,
                      stroke_width=2, stroke_fill=(0, 0, 0, 255))
        fallback_accepted = []
        if preset.get("source") == "LIVE_LEGACY_FALLBACK":
            seen_footprints = set()
            for obj in record.get("objects", []):
                if str(obj.get("id", "")).startswith("F"):
                    continue
                local = obj.get("local_match") or {}
                candidate = (local.get("candidates") or [None])[0]
                if not local.get("accepted") or not candidate:
                    footprint = obj.get("estimated_footprint") or []
                    if not footprint:
                        continue
                    candidate = {"cells": footprint,
                                 "item_index": (obj.get("possible_item_indices") or [None])[0],
                                 "similarity": obj.get("confidence", 0), "basis": "唯一延伸外框"}
                cells = tuple(candidate.get("cells") or obj.get("estimated_footprint") or [])
                if not cells or cells in seen_footprints:
                    continue
                seen_footprints.add(cells)
                fallback_accepted.append((obj, candidate, list(cells)))
            for rank, (_, candidate, cells) in enumerate(fallback_accepted, 1):
                box = _cell_candidate_box(cells, board)
                if box is None:
                    continue
                draw.rectangle(box, outline=(255, 225, 0, 255),
                               width=max(3, image.width // 450))
                draw.text((box[0] + 5, box[1] + 5), f"F{rank}", font=font,
                          fill=(255, 225, 0, 255), stroke_width=2,
                          stroke_fill=(0, 0, 0, 255))
        shapes = ",".join(debug_mask.get("scanned_shapes") or [])
        repairs = ",".join(debug_mask.get("closed_twin_repairs") or [])
        refinement = record.get("offline_cell_state_refinement") or {}
        selected_repairs = ",".join(refinement.get("selected_downgrades") or [])
        closed_texture_repairs = ",".join(refinement.get("closed_texture_repairs") or [])
        empty_texture_repairs = ",".join(refinement.get("empty_texture_repairs") or [])
        silhouette_background_repairs = ",".join(refinement.get("silhouette_background_repairs") or [])
        silhouette_closed_repairs = ",".join(refinement.get("silhouette_closed_repairs") or [])
        background_prototypes = refinement.get("silhouette_background_prototype_count") or 0
        multi_background_repairs = ",".join(refinement.get("multi_hypothesis_background_repairs") or [])
        multi_closed_repairs = ",".join(refinement.get("multi_hypothesis_closed_repairs") or [])
        background_iterations = refinement.get("background_iteration_count") or 0
        summary_lines = [
            f"剪影优先：扫描尺寸 {shapes or '无'}  采用 {len(accepted)}",
            f"青=严格暗灰  橙=背景相对暗  洋红=独立高色差  红=碎片前景  绿=采用候选  未开格纠错={repairs or '无'}",
            f"格子复核：假勾选={selected_repairs or '无'}  关闭纹理={closed_texture_repairs or '无'}  空格纹理={empty_texture_repairs or '无'}",
            f"剪影背景复核：背景→空={silhouette_background_repairs or '无'}  重复纹理→关闭={silhouette_closed_repairs or '无'}  原型={background_prototypes}",
            f"多假设复核：背景→空={multi_background_repairs or '无'}  自聚类→关闭={multi_closed_repairs or '无'}  迭代={background_iterations}",
            (f"棋盘贴图：{preset.get('source', '未运行')}  请求={record.get('offline_board_match_mode', 'auto')}  "
             f"活动={preset.get('event_name') or '无'}  "
             f"预置采用={len(preset_accepted) if preset_prefix == 'P' else 0}  "
             f"回退采用={(len(preset_accepted) if preset_prefix == 'F' else 0) + len(fallback_accepted)}"),
        ]
        for rank, candidate in enumerate(preset_accepted, 1):
            cells = candidate.get("cells") or []
            region_label = f"{cells[0]}:{cells[-1]}" if cells else "?"
            observed = ",".join(candidate.get("observed_cells") or []) or "无"
            phase = "剪影" if candidate.get("phase") == "SILHOUETTE" else "碎片"
            if phase == "剪影":
                generic = next((c for c in accepted if set(c.get("cells", [])) == set(cells)), {})
                summary_lines.append(
                    f"{preset_prefix}{rank} 剪影 {candidate.get('item_name')} {region_label} "
                    f"结构={generic.get('score', 0):.0%} 轮廓={candidate.get('mask_score', 0):.0%}")
                continue
            summary_lines.append(
                f"{preset_prefix}{rank} {phase} {candidate.get('item_name')} {region_label} "
                f"转{candidate.get('rotation_degrees', 0)}° 分{candidate.get('score', 0):.0%} "
                f"微移=({candidate.get('alignment_offset_x', 0)},{candidate.get('alignment_offset_y', 0)}) "
                f"色/纹/梯={candidate.get('colour_score', 0):.0%}/"
                f"{candidate.get('texture_score', 0):.0%}/{candidate.get('gradient_score', 0):.0%} "
                f"错色={candidate.get('wrong_colour_ratio', 0):.0%} "
                f"延伸={candidate.get('extension_score', 0):.0%} "
                f"描边={candidate.get('contour_score', 0):.0%}/{candidate.get('contour_samples', 0)}点 "
                f"分差={candidate.get('ambiguity_margin', 0):.0%} 实见={observed}"
            )
        for rank, (obj, candidate, cells) in enumerate(fallback_accepted, 1):
            region_label = f"{cells[0]}:{cells[-1]}" if cells else "?"
            summary_lines.append(
                f"F{rank} {candidate.get('basis', '现场回退')} item{candidate.get('item_index')} {region_label} "
                f"分{candidate.get('similarity', 0):.0%} 分差={(obj.get('local_match') or {}).get('margin', 0):.0%}"
            )
        # Keep every rejected/intermediate proposal in JSON, but show each final silhouette once.
        for rank, candidate in enumerate((c for c in accepted
                if frozenset(c.get("cells") or []) not in preset_footprints), 1):
            reason = candidate.get("rejection_reason") or "采用"
            cells = candidate.get("cells") or []
            region_label = f"{cells[0]}:{cells[-1]}" if cells else "?"
            crossed = int(candidate.get("crossed_internal_segments") or 0)
            segments = int(candidate.get("internal_segment_count") or 0)
            perimeter_crossed = int(candidate.get("crossed_outside_segments") or 0)
            perimeter_segments = int(candidate.get("perimeter_segment_count") or 0)
            visible_inside = int(candidate.get("visible_internal_grid_segments") or 0)
            confirmed_outside = int(candidate.get("confirmed_perimeter_grid_segments") or 0)
            summary_lines.append(
                f"S{rank} {region_label} {candidate.get('columns')}x{candidate.get('rows')} "
                f"质量{candidate.get('score', 0):.0%} 内线{crossed}/{segments} "
                f"越界{perimeter_crossed}/{perimeter_segments} "
                f"实线内{visible_inside} 外{confirmed_outside} {reason}"
            )
        line_height = max(font.size + 5, 20)
        summary_y = 10 + (4 * line_height if event else 0)
        for line_index, line in enumerate(summary_lines):
            draw.text((12, summary_y + line_index * line_height), line, font=font,
                      fill=(255, 255, 255, 255), stroke_width=3,
                      stroke_fill=(0, 0, 0, 255))
    tray = record.get("tray")
    if tray:
        draw.rectangle(tuple(tray[key] for key in ("left", "top", "right", "bottom")),
                       outline=(255, 0, 220, 255), width=max(2, image.width // 800))
    for card in record.get("cards", []):
        region = card["count_region"]
        box = tuple(region[key] for key in ("left", "top", "right", "bottom"))
        draw.rectangle(box, outline=(255, 220, 0, 255), width=max(1, image.width // 1200))
        count = "?" if card.get("remaining_count") is None else card["remaining_count"]
        draw.text((box[0] + 3, box[1] + 3), f"x{count}", font=font,
                  fill=(255, 220, 0, 255), stroke_width=2, stroke_fill=(0, 0, 0, 255))
    for item in record.get("objects", []):
        # The accepted footprint already carries its displayed P/F id. Internal object ids use
        # a different numbering order and must not label that same object a second time.
        local = item.get("local_match") or {}
        local_cells = ((local.get("candidates") or [{}])[0].get("cells") or [])
        footprint = item.get("observed_cells", []) if item.get("phase") == "COMPLETED" else local_cells
        if footprint and any(set(c.get("cells", [])) == set(footprint)
                             for c in (record.get("offline_preset_board_match") or {}).get("accepted", [])):
            continue
        colour = (255, 50, 50, 255) if item["phase"] == "COMPLETED" else (255, 160, 0, 255)
        for label in item["observed_cells"]:
            if not board:
                continue
            column, row = ord(label[0]) - 65, int(label[1:]) - 1
            region = board["region"]
            x0 = round(region["left"] + column * (region["right"] - region["left"]) / board["columns"])
            y0 = round(region["top"] + row * (region["bottom"] - region["top"]) / board["rows"])
            draw.text((x0 + 4, y0 + font.size + 5), item["id"], font=font, fill=colour,
                      stroke_width=2, stroke_fill=(0, 0, 0, 255))
    target.parent.mkdir(parents=True, exist_ok=True)
    overlay.convert("RGB").save(target, quality=93)


def write_results(records: list[dict], output_dir: str | Path, dataset_root: Path | None = None) -> dict:
    output = Path(output_dir)
    output.mkdir(parents=True, exist_ok=True)
    manifest = write_manifest(output / "source-manifest.json")
    annotated = output / "annotated"
    rows: list[dict] = []
    for record in records:
        source = Path(record["source"])
        relative = source.relative_to(dataset_root).as_posix() if dataset_root else source.name
        with Image.open(source) as image:
            rgb = image.convert("RGB")
            preset = record.setdefault("offline_preset_board_match", {})
            if not preset.get("fragment_foreground_mask"):
                fallback_mask = _fallback_fragment_foreground_mask(rgb, record)
                if fallback_mask:
                    preset["fragment_foreground_mask"] = fallback_mask
            render_overlay(rgb, record, annotated / flat_overlay_name(relative))
        row = {
            "file": relative,
            "detected": bool(record.get("detected")),
            "board_confidence": record.get("board", {}).get("confidence"),
            "cards": len(record.get("cards", [])),
            "shapes": " ".join(
                "?" if card.get("shape") is None else f"{card['shape']['rows']}x{card['shape']['columns']}"
                for card in record.get("cards", [])
            ),
            "finish": " ".join(str(card["index"] + 1) for card in record.get("cards", []) if card["is_finished"]),
            "uncertain": sum(cell["state"] == "UNCERTAIN" for cell in record.get("cells", [])),
            "completed_objects": sum(item["phase"] == "COMPLETED" for item in record.get("objects", [])),
            "lit_objects": sum(item["phase"] == "LIT" for item in record.get("objects", [])),
            "recommendations": len(record.get("recommendations", [])),
            "offline_export_ms": round(record.get("offline_export_ms", 0.0), 1),
        }
        rows.append(row)
    if rows:
        with (output / "summary.csv").open("w", newline="", encoding="utf-8-sig") as handle:
            writer = csv.DictWriter(handle, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    summary = {
        "schema": "app-cv-parity-v1",
        "backend": records[0].get("backend") if records else "production-kotlin-cv+offline-phase-guard",
        "image_count": len(records),
        "detected": sum(bool(record.get("detected")) for record in records),
        "known_backend_exceptions": records[0].get("known_backend_exceptions", []) if records else [],
        "cv_source_sha256": manifest["combined_sha256"],
        "rows": rows,
    }
    (output / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    (output / "results.json").write_text(json.dumps(records, ensure_ascii=False, indent=2), encoding="utf-8")
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run production Kotlin CV with an optional desktop-only phase guard")
    commands = parser.add_subparsers(dest="command", required=True)
    single = commands.add_parser("analyze")
    single.add_argument("image")
    single.add_argument("--out", default="outputs/offline-recognizer/app-parity-single")
    single.add_argument("--exact-app", action="store_true", help="disable all desktop-only CV recovery layers")
    single.add_argument("--board-match-mode", choices=("auto", "preset", "fallback"), default="auto",
                        help="force the known-event preset matcher or the live legacy fallback")
    dataset = commands.add_parser("dataset")
    dataset.add_argument("--root", default="dataset")
    dataset.add_argument("--out", default="outputs/offline-recognizer/app-parity-dataset")
    dataset.add_argument("--stateful", action="store_true")
    dataset.add_argument("--exact-app", action="store_true", help="disable all desktop-only CV recovery layers")
    dataset.add_argument("--board-match-mode", choices=("auto", "preset", "fallback"), default="auto",
                         help="force the known-event preset matcher or the live legacy fallback")
    args = parser.parse_args(argv)
    if args.command == "analyze":
        records = export_app_cv(
            [args.image], args.out,
            offline_phase_guard=not args.exact_app,
            offline_silhouette_recovery=not args.exact_app,
            offline_inventory_recovery=not args.exact_app,
            board_match_mode=args.board_match_mode,
        )
        write_results(records, args.out)
        print(json.dumps(records[0], ensure_ascii=False, indent=2))
        return 0 if records[0].get("detected") else 2
    root = Path(args.root).resolve()
    images = dataset_images(root, IMAGE_SUFFIXES)
    records = export_app_cv(
        images, args.out, stateful=args.stateful,
        offline_phase_guard=not args.exact_app,
        offline_silhouette_recovery=not args.exact_app,
        offline_inventory_recovery=not args.exact_app,
        board_match_mode=args.board_match_mode,
    )
    summary = write_results(records, args.out, root)
    print(json.dumps({key: value for key, value in summary.items() if key != "rows"}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
