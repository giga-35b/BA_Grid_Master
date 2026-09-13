from __future__ import annotations

import argparse
import csv
import fnmatch
import hashlib
import json
from dataclasses import asdict
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

from .dataset_policy import dataset_images
from .pipeline import COLS, ROWS, OfflineRecognizer, Region


IMAGE_SUFFIXES = {".jpg", ".jpeg", ".png"}


def load_expectations(path: Path, dataset: Path) -> dict[str, Region | None]:
    payload = json.loads(path.read_text(encoding="utf-8"))
    result: dict[str, Region | None] = {}
    for group in payload.get("groups", []):
        excluded = set(group.get("exclude", []))
        region = Region(*group["region"])
        for image in dataset_images(dataset, IMAGE_SUFFIXES):
            relative = image.relative_to(dataset).as_posix()
            if image.suffix.lower() in IMAGE_SUFFIXES and fnmatch.fnmatch(relative, group["glob"]) and relative not in excluded:
                result[relative] = region
    for relative, coordinates in payload.get("regions", {}).items():
        result[relative] = Region(*coordinates)
    for relative in payload.get("no_board", []):
        result[relative] = None
    return result


def safe_overlay_name(relative: str) -> str:
    path = Path(relative)
    flat = "__".join(path.with_suffix("").parts)
    digest = hashlib.sha1(relative.encode("utf-8")).hexdigest()[:8]
    return f"{flat}__{digest}.jpg"


def annotation_font(image_width: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    # The old overlays used Pillow's roughly 10 px default font. Keep the audit labels
    # at least twice that size, and scale gently on native tablet screenshots.
    size = max(20, round(image_width / 100))
    for candidate in (
        "C:/Windows/Fonts/msyh.ttc",
        "C:/Windows/Fonts/msyhbd.ttc",
        "C:/Windows/Fonts/simhei.ttf",
        "C:/Windows/Fonts/arial.ttf",
        "DejaVuSans.ttf",
    ):
        try:
            return ImageFont.truetype(candidate, size)
        except OSError:
            pass
    return ImageFont.load_default()


def draw_region(draw: ImageDraw.ImageDraw, region: Region, colour: tuple[int, int, int], width: int) -> None:
    draw.rectangle((region.left, region.top, region.right, region.bottom), outline=colour, width=width)
    for column in range(1, COLS):
        x = round(region.left + region.width * column / COLS)
        draw.line((x, region.top, x, region.bottom), fill=colour, width=max(1, width // 2))
    for row in range(1, ROWS):
        y = round(region.top + region.height * row / ROWS)
        draw.line((region.left, y, region.right, y), fill=colour, width=max(1, width // 2))


def write_overlay(image_path: Path, output: Path, relative: str, expected: Region | None,
                  actual: Region | None, status: str, detail: str) -> None:
    image = Image.open(image_path).convert("RGB")
    draw = ImageDraw.Draw(image)
    font = annotation_font(image.width)
    line_width = max(3, round(image.width / 800))
    if expected is not None:
        draw_region(draw, expected, (0, 255, 80), line_width)
    if actual is not None:
        draw_region(draw, actual, (255, 50, 50), line_width)
    label = f"{status} | green=expected red=actual | {detail}"
    box = draw.textbbox((0, 0), label, font=font, stroke_width=2)
    pad = max(6, font.size // 3) if hasattr(font, "size") else 6
    draw.rectangle((8, 8, min(image.width - 8, box[2] + 8 + 2 * pad), box[3] + 8 + 2 * pad), fill=(0, 0, 0))
    draw.text((8 + pad, 8 + pad), label, font=font, fill=(255, 255, 255), stroke_width=2, stroke_fill=(0, 0, 0))
    output.mkdir(parents=True, exist_ok=True)
    image.save(output / safe_overlay_name(relative), quality=93)


def metrics(expected: Region, actual: Region) -> dict[str, float | int | bool]:
    expected_cell = (expected.width / COLS + expected.height / ROWS) / 2
    actual_cell_x = actual.width / COLS
    actual_cell_y = actual.height / ROWS
    center_dx = ((actual.left + actual.right) - (expected.left + expected.right)) / 2
    center_dy = ((actual.top + actual.bottom) - (expected.top + expected.bottom)) / 2
    edge_error = max(abs(actual.left - expected.left), abs(actual.top - expected.top),
                     abs(actual.right - expected.right), abs(actual.bottom - expected.bottom))
    cell_error = max(abs(actual_cell_x - expected.width / COLS), abs(actual_cell_y - expected.height / ROWS))
    phase_rows = round(center_dy / expected_cell)
    phase_columns = round(center_dx / expected_cell)
    # A downstream cell crop should stay within roughly one tenth of a cell and its
    # scale within five percent. Whole-row/column aliases are always failures.
    passed = edge_error <= expected_cell * 0.10 and cell_error <= expected_cell * 0.05 and phase_rows == 0 and phase_columns == 0
    return {
        "expected_cell_px": round(expected_cell, 3),
        "actual_cell_x_px": round(actual_cell_x, 3),
        "actual_cell_y_px": round(actual_cell_y, 3),
        "center_dx_px": round(center_dx, 3),
        "center_dy_px": round(center_dy, 3),
        "max_edge_error_px": edge_error,
        "cell_size_error_px": round(cell_error, 3),
        "phase_rows": phase_rows,
        "phase_columns": phase_columns,
        "geometry_pass": passed,
    }


def run(dataset: Path, expectations_path: Path, output: Path, overlays: str) -> dict:
    expectations = load_expectations(expectations_path, dataset)
    images = dataset_images(dataset, IMAGE_SUFFIXES)
    missing = [path.relative_to(dataset).as_posix() for path in images if path.relative_to(dataset).as_posix() not in expectations]
    if missing:
        raise RuntimeError(f"Missing board expectations for {len(missing)} images: {missing}")
    recognizer = OfflineRecognizer()
    rows: list[dict] = []
    annotated = output / "annotated"
    for index, image_path in enumerate(images, 1):
        relative = image_path.relative_to(dataset).as_posix()
        expected = expectations[relative]
        with Image.open(image_path) as source:
            rgb = __import__("numpy").asarray(source.convert("RGB"), dtype=__import__("numpy").float32)
        actual, confidence = recognizer.locate_board(rgb)
        row = {
            "file": relative,
            "expected_board": expected is not None,
            "detected_board": actual is not None,
            "confidence": round(confidence, 4),
            "expected_region": "" if expected is None else ",".join(map(str, asdict(expected).values())),
            "actual_region": "" if actual is None else ",".join(map(str, asdict(actual).values())),
        }
        if expected is None:
            row.update({"negative_correct": actual is None, "geometry_pass": actual is None})
            status = "PASS negative" if actual is None else "FAIL false positive"
            detail = "no board expected"
        elif actual is None:
            row.update({"negative_correct": "", "geometry_pass": False})
            status = "FAIL missed board"
            detail = f"expected={row['expected_region']}"
        else:
            row.update({"negative_correct": "", **metrics(expected, actual)})
            status = "PASS" if row["geometry_pass"] else "FAIL geometry"
            detail = f"edge={row['max_edge_error_px']}px phase=({row['phase_columns']},{row['phase_rows']}) cellErr={row['cell_size_error_px']}px"
        rows.append(row)
        should_draw = overlays == "all" or (overlays == "failures" and not row["geometry_pass"])
        if should_draw:
            write_overlay(image_path, annotated, relative, expected, actual, status, detail)
        print(f"[{index:02d}/{len(images)}] {status}: {relative}")
    fields = []
    for row in rows:
        for key in row:
            if key not in fields:
                fields.append(key)
    output.mkdir(parents=True, exist_ok=True)
    with (output / "summary.csv").open("w", newline="", encoding="utf-8-sig") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        writer.writerows(rows)
    positives = [row for row in rows if row["expected_board"]]
    negatives = [row for row in rows if not row["expected_board"]]
    summary = {
        "images": len(rows),
        "expected_positive": len(positives),
        "expected_negative": len(negatives),
        "positive_detected": sum(row["detected_board"] for row in positives),
        "negative_rejected": sum(not row["detected_board"] for row in negatives),
        "geometry_passed": sum(bool(row["geometry_pass"]) for row in positives),
        "row_phase_errors": sum(abs(row.get("phase_rows", 0)) >= 1 for row in positives),
        "column_phase_errors": sum(abs(row.get("phase_columns", 0)) >= 1 for row in positives),
        "rows": rows,
    }
    (output / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    return summary


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit only 9x5 board localization geometry")
    parser.add_argument("--dataset", default="dataset")
    parser.add_argument("--expectations", default="offline_recognizer/board_expectations.json")
    parser.add_argument("--out", default="outputs/offline-recognizer/board-audit")
    parser.add_argument("--overlays", choices=("none", "failures", "all"), default="failures")
    args = parser.parse_args()
    summary = run(Path(args.dataset), Path(args.expectations), Path(args.out), args.overlays)
    print(json.dumps({key: value for key, value in summary.items() if key != "rows"}, ensure_ascii=False, indent=2))
    return 0 if summary["positive_detected"] == summary["expected_positive"] and summary["negative_rejected"] == summary["expected_negative"] and summary["geometry_passed"] == summary["expected_positive"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
