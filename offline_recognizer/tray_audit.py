from __future__ import annotations

import argparse
import csv
import json
import statistics
from pathlib import Path
from typing import Sequence

from PIL import Image, ImageDraw

from .pipeline import annotation_font, flat_overlay_name


COLOURS = {
    "board": (0, 220, 200, 255),
    "tray": (255, 0, 220, 255),
    "card": (0, 220, 255, 255),
    "sprite": (70, 255, 90, 255),
    "footprint": (255, 225, 0, 255),
    "count": (255, 145, 0, 255),
    "warning": (255, 45, 45, 255),
}


def _box(region: dict) -> tuple[int, int, int, int]:
    return tuple(int(region[key]) for key in ("left", "top", "right", "bottom"))


def _shape(card: dict) -> str:
    shape = card.get("shape")
    if not shape:
        return "?"
    return f"{shape['columns']}x{shape['rows']}"


def _count(card: dict) -> str:
    value = card.get("remaining_count")
    return "?" if value is None else str(value)


def _record_geometry(record: dict) -> dict[str, float | None]:
    board = record.get("board")
    tray = record.get("tray")
    if not board or not tray:
        return {"cell_px": None, "card_cell_ratio": None, "left_offset_cells": None,
                "vertical_gap_cells": None}
    region = board["region"]
    cell = ((region["right"] - region["left"]) / board["columns"] +
            (region["bottom"] - region["top"]) / board["rows"]) / 2.0
    return {
        "cell_px": cell,
        "card_cell_ratio": ((tray["right"] - tray["left"]) / 3.0) / cell,
        "left_offset_cells": (region["left"] - tray["left"]) / cell,
        "vertical_gap_cells": (tray["top"] - region["bottom"]) / cell,
    }


def _median_mad(values: list[float]) -> tuple[float, float]:
    median = statistics.median(values)
    mad = statistics.median(abs(value - median) for value in values)
    return median, mad


def _geometry_outliers(records: list[dict]) -> tuple[dict[str, tuple[float, float]], dict[str, set[str]]]:
    fields = ("card_cell_ratio", "left_offset_cells", "vertical_gap_cells")
    geometries = {record["source"]: _record_geometry(record) for record in records}
    baselines: dict[str, tuple[float, float]] = {}
    outliers: dict[str, set[str]] = {record["source"]: set() for record in records}
    minimum_tolerance = {
        "card_cell_ratio": 0.14,
        "left_offset_cells": 0.75,
        "vertical_gap_cells": 0.55,
    }
    for field in fields:
        values = [float(geometry[field]) for geometry in geometries.values() if geometry[field] is not None]
        median, mad = _median_mad(values)
        baselines[field] = (median, mad)
        tolerance = max(minimum_tolerance[field], mad * 5.0)
        for source, geometry in geometries.items():
            value = geometry[field]
            if value is not None and abs(float(value) - median) > tolerance:
                outliers[source].add(field)
    return baselines, outliers


def _flags(record: dict, geometry_flags: set[str]) -> list[str]:
    if not record.get("detected"):
        return ["NO_DETECTION"]
    flags: list[str] = []
    cards = record.get("cards", [])
    if len(cards) != 3:
        flags.append("CARD_COUNT")
    for card in cards:
        number = int(card.get("index", 0)) + 1
        if not card.get("is_finished") and card.get("shape") is None:
            flags.append(f"CARD{number}_ACTIVE_SHAPE_MISSING")
        shape = card.get("shape")
        preview = card.get("preview") or {}
        if (not card.get("is_finished") and shape and shape["rows"] != shape["columns"] and
                not preview.get("has_aligned_patch")):
            flags.append(f"CARD{number}_ACTIVE_PREVIEW_MISSING")
        if not card.get("is_finished") and card.get("remaining_count") is None:
            flags.append(f"CARD{number}_COUNT_UNKNOWN")
        if card.get("is_finished") and card.get("remaining_count") != 0:
            flags.append(f"CARD{number}_FINISH_COUNT_CONFLICT")
    flags.extend(f"GEOMETRY_{name.upper()}" for name in sorted(geometry_flags))
    return flags


def render_tray_overlay(image: Image.Image, record: dict, target: Path, flags: list[str]) -> None:
    overlay = image.convert("RGBA")
    draw = ImageDraw.Draw(overlay, "RGBA")
    font = annotation_font(image.width)
    line = max(3, image.width // 600)
    board = record.get("board")
    if board:
        draw.rectangle(_box(board["region"]), outline=COLOURS["board"], width=line)
    tray = record.get("tray")
    if tray:
        draw.rectangle(_box(tray), outline=COLOURS["tray"], width=line + 1)
    adjusted_cards = set((record.get("offline_inventory_recovery") or {}).get("sprite_adjusted_cards", []))
    card_labels: list[str] = []
    for card in record.get("cards", []):
        draw.rectangle(_box(card["card_region"]), outline=COLOURS["card"], width=line)
        draw.rectangle(_box(card["sprite_region"]), outline=COLOURS["sprite"], width=line)
        draw.rectangle(_box(card["footprint_region"]), outline=COLOURS["footprint"], width=line)
        draw.rectangle(_box(card["count_region"]), outline=COLOURS["count"], width=line)
        preview = card.get("preview") or {}
        preview_mark = "Y" if preview.get("has_aligned_patch") else "N"
        finish_mark = "Y" if card.get("is_finished") else "N"
        card_number = int(card.get("index", 0)) + 1
        adaptive_mark = "Y" if card_number in adjusted_cards else "N"
        sprite_box = _box(card["sprite_region"])
        card_labels.append(
            f"#{card_number} shape={_shape(card)} count={_count(card)} "
            f"finish={finish_mark} preview={preview_mark} adaptive={adaptive_mark} "
            f"sprite=({sprite_box[0]},{sprite_box[1]})-({sprite_box[2]},{sprite_box[3]})"
        )
    legend = "cyan=card  green=sprite  yellow=shape  orange=count  magenta=tray"
    draw.text((max(8, image.width // 100), max(8, image.height // 100)), legend,
              font=font, fill=(255, 255, 255, 255), stroke_width=3, stroke_fill=(0, 0, 0, 255))
    text_x = max(8, image.width // 100)
    text_y = max(8, image.height // 100) + font.size + 8
    recovery = record.get("offline_inventory_recovery") or {}
    if tray:
        tray_box = _box(tray)
        mode = "replaced" if recovery.get("tray_replaced") else "kept"
        candidates = recovery.get("candidate_count", 0)
        old_score = float(recovery.get("old_score", 0.0))
        new_score = float(recovery.get("new_score", old_score))
        line_summary = (
            f"tray=({tray_box[0]},{tray_box[1]})-({tray_box[2]},{tray_box[3]}) "
            f"{mode} line-candidates={candidates} score={old_score:.2f}->{new_score:.2f}"
        )
        draw.text((text_x, text_y), line_summary, font=font, fill=COLOURS["tray"],
                  stroke_width=3, stroke_fill=(0, 0, 0, 255))
        text_y += font.size + 8
    if flags:
        warning = " | ".join(flags)
        draw.text((text_x, text_y), warning, font=font, fill=COLOURS["warning"],
                  stroke_width=3, stroke_fill=(0, 0, 0, 255))
        text_y += font.size + 8
    for label in card_labels:
        draw.text((text_x, text_y), label, font=font, fill=COLOURS["card"],
                  stroke_width=3, stroke_fill=(0, 0, 0, 255))
        text_y += font.size + 8
    target.parent.mkdir(parents=True, exist_ok=True)
    overlay.convert("RGB").save(target, quality=94)


def audit(results: Path, output: Path, dataset_root: Path | None = None) -> dict:
    records = json.loads(results.read_text(encoding="utf-8"))
    output.mkdir(parents=True, exist_ok=True)
    annotated = output / "annotated"
    annotated.mkdir(parents=True, exist_ok=True)
    if dataset_root is not None:
        dataset_root = dataset_root.resolve()
    baselines, geometry_outliers = _geometry_outliers(records)
    rows: list[dict] = []
    flag_counts: dict[str, int] = {}
    finish_observations = 0
    for record in records:
        source = Path(record["source"])
        relative = source.relative_to(dataset_root).as_posix() if dataset_root else source.name
        geometry = _record_geometry(record)
        flags = _flags(record, geometry_outliers.get(record["source"], set()))
        for flag in flags:
            flag_counts[flag] = flag_counts.get(flag, 0) + 1
        finish_observations += sum(bool(card.get("is_finished")) for card in record.get("cards", []))
        with Image.open(source) as image:
            render_tray_overlay(image.convert("RGB"), record,
                                annotated / flat_overlay_name(relative), flags)
        row = {
            "file": relative,
            "detected": bool(record.get("detected")),
            "cards": len(record.get("cards", [])),
            "shapes": " ".join(_shape(card) for card in record.get("cards", [])),
            "counts": " ".join(_count(card) for card in record.get("cards", [])),
            "finish_cards": " ".join(str(int(card.get("index", 0)) + 1)
                                      for card in record.get("cards", []) if card.get("is_finished")),
            "previews": " ".join("Y" if (card.get("preview") or {}).get("has_aligned_patch") else "N"
                                   for card in record.get("cards", [])),
            "sprite_adjusted_cards": " ".join(
                str(value) for value in
                (record.get("offline_inventory_recovery") or {}).get("sprite_adjusted_cards", [])
            ),
            "cell_px": round(float(geometry["cell_px"]), 3) if geometry["cell_px"] is not None else "",
            "card_cell_ratio": round(float(geometry["card_cell_ratio"]), 3)
            if geometry["card_cell_ratio"] is not None else "",
            "left_offset_cells": round(float(geometry["left_offset_cells"]), 3)
            if geometry["left_offset_cells"] is not None else "",
            "vertical_gap_cells": round(float(geometry["vertical_gap_cells"]), 3)
            if geometry["vertical_gap_cells"] is not None else "",
            "flags": " ".join(flags),
        }
        rows.append(row)
    with (output / "tray-audit.csv").open("w", newline="", encoding="utf-8-sig") as handle:
        writer = csv.DictWriter(handle, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    summary = {
        "schema": "tray-audit-v1",
        "input_results": str(results.resolve()),
        "image_count": len(records),
        "detected": sum(bool(record.get("detected")) for record in records),
        "three_card_results": sum(len(record.get("cards", [])) == 3 for record in records),
        "all_active_shapes_known": sum(all(card.get("is_finished") or card.get("shape") is not None
                                           for card in record.get("cards", [])) for record in records),
        "all_active_counts_known": sum(all(card.get("is_finished") or card.get("remaining_count") is not None
                                           for card in record.get("cards", [])) for record in records),
        "finish_card_observations": finish_observations,
        "sprite_adjusted_records": sum(bool(
            (record.get("offline_inventory_recovery") or {}).get("sprite_adjusted_cards", [])
        ) for record in records),
        "sprite_adjusted_cards": sum(len(
            (record.get("offline_inventory_recovery") or {}).get("sprite_adjusted_cards", [])
        ) for record in records),
        "geometry_baselines": {key: {"median": value[0], "mad": value[1]}
                               for key, value in baselines.items()},
        "flag_counts": flag_counts,
        "flagged_files": [row for row in rows if row["flags"]],
    }
    (output / "tray-audit.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Audit tray/card/sprite/shape/count/Finish regions")
    parser.add_argument("results", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--dataset-root", type=Path)
    args = parser.parse_args(argv)
    summary = audit(args.results, args.out, args.dataset_root)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
