from __future__ import annotations

import argparse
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
from .pipeline import annotation_font, flat_overlay_name


IMAGE_SUFFIXES = {".jpg", ".jpeg", ".png"}
ROOT = Path(__file__).resolve().parents[1]
ORACLE_TEST = "com.bagridmaster.app.vision.AppCvParityOracleTest"


def _absolute(paths: Iterable[str | Path]) -> list[Path]:
    return [Path(path).resolve() for path in paths]


def export_app_cv(
    images: Sequence[str | Path],
    output_dir: str | Path,
    *,
    stateful: bool = False,
    offline_phase_guard: bool = True,
    offline_silhouette_recovery: bool = True,
    offline_inventory_recovery: bool = True,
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
    elapsed_ms = (time.perf_counter() - started) * 1000
    exceptions = ["ML Kit OCR is replaced by desktop count OCR"]
    if offline_phase_guard:
        exceptions.append("desktop-only symmetric outer-boundary and perpendicular-grid phase guard")
    if offline_silhouette_recovery:
        exceptions.append("desktop-only cross-cell silhouette-priority recovery")
    if offline_inventory_recovery:
        exceptions.append("desktop-only relative-lattice inventory recovery")
    for record in records:
        record["offline_export_ms"] = elapsed_ms / max(1, len(records))
        additions = []
        if offline_phase_guard:
            additions.append("offline-phase-guard")
        if offline_silhouette_recovery:
            additions.append("offline-silhouette-recovery")
        if offline_inventory_recovery:
            additions.append("offline-inventory-recovery")
        record["backend"] = "+".join(["production-kotlin-cv", *additions])
        record["known_backend_exceptions"] = exceptions
    _attach_desktop_counts(records)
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
            render_overlay(image.convert("RGB"), record, annotated / flat_overlay_name(relative))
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
    dataset = commands.add_parser("dataset")
    dataset.add_argument("--root", default="dataset")
    dataset.add_argument("--out", default="outputs/offline-recognizer/app-parity-dataset")
    dataset.add_argument("--stateful", action="store_true")
    dataset.add_argument("--exact-app", action="store_true", help="disable all desktop-only CV recovery layers")
    args = parser.parse_args(argv)
    if args.command == "analyze":
        records = export_app_cv(
            [args.image], args.out,
            offline_phase_guard=not args.exact_app,
            offline_silhouette_recovery=not args.exact_app,
            offline_inventory_recovery=not args.exact_app,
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
    )
    summary = write_results(records, args.out, root)
    print(json.dumps({key: value for key, value in summary.items() if key != "rows"}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
