from __future__ import annotations

import argparse
import csv
import json
from pathlib import Path
from typing import Sequence

import numpy as np
from PIL import Image

from .app_parity import IMAGE_SUFFIXES, export_app_cv, render_overlay
from .dataset_policy import dataset_images
from .pipeline import OfflineRecognizer, flat_overlay_name


def _region_delta(app: dict | None, python: object | None) -> int | None:
    if app is None or python is None:
        return None
    values = (python.left, python.top, python.right, python.bottom)
    return max(abs(app[key] - value) for key, value in zip(("left", "top", "right", "bottom"), values))


def _object_signature(objects: list[dict]) -> set[tuple]:
    return {
        (item["phase"], tuple(sorted(item["observed_cells"])), tuple(item["possible_item_indices"]))
        for item in objects
    }


def run(images: Sequence[Path], output: Path, dataset_root: Path | None = None) -> dict:
    output.mkdir(parents=True, exist_ok=True)
    app_records = export_app_cv(images, output / "app", offline_phase_guard=False)
    recognizer = OfflineRecognizer()
    rows: list[dict] = []
    annotated = output / "annotated"
    for image_path, app in zip(images, app_records):
        python = recognizer.analyze(image_path)
        relative = image_path.relative_to(dataset_root).as_posix() if dataset_root else image_path.name
        with Image.open(image_path) as source:
            render_overlay(source.convert("RGB"), app, annotated / (flat_overlay_name(relative, "app-marked")))
            recognizer.write_outputs(source.convert("RGB"), python, annotated,
                                     flat_overlay_name(relative, "python-marked"), False)
        app_detected = bool(app.get("detected"))
        python_detected = python.board is not None
        app_cells = {(cell["row"], cell["column"]): cell["state"] for cell in app.get("cells", [])}
        python_cells = {(cell.row, cell.column): cell.state for cell in python.cells}
        cell_agreement = None
        if app_cells and python_cells:
            cell_agreement = sum(app_cells[key] == python_cells.get(key) for key in app_cells) / len(app_cells)
        app_shapes = [None if card["shape"] is None else
                      (card["shape"]["rows"], card["shape"]["columns"]) for card in app.get("cards", [])]
        python_shapes = [card.shape for card in python.cards]
        app_finish = [card["is_finished"] for card in app.get("cards", [])]
        python_finish = [card.finished for card in python.cards]
        app_objects = _object_signature(app.get("objects", []))
        python_objects = {
            (item.phase, tuple(sorted(item.cells)), tuple(item.possible_items)) for item in python.objects
        }
        app_recommendations = {(item["row"], item["column"]) for item in app.get("recommendations", [])}
        rows.append({
            "file": relative,
            "detection_equal": app_detected == python_detected,
            "app_detected": app_detected,
            "python_detected": python_detected,
            "board_max_edge_delta_px": _region_delta(
                app.get("board", {}).get("region") if app_detected else None, python.board),
            "tray_max_edge_delta_px": _region_delta(app.get("tray"), python.tray),
            "card_shapes_equal": app_shapes == python_shapes,
            "finish_equal": app_finish == python_finish,
            "cell_state_agreement": cell_agreement,
            "objects_equal": app_objects == python_objects,
            "app_recommendations": " ".join(f"{chr(65 + col)}{row + 1}" for row, col in sorted(app_recommendations)),
            "python_has_no_solver": True,
        })
    if rows:
        with (output / "summary.csv").open("w", newline="", encoding="utf-8-sig") as handle:
            writer = csv.DictWriter(handle, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    comparable = [row for row in rows if row["cell_state_agreement"] is not None]
    summary = {
        "schema": "app-python-parity-audit-v1",
        "meaning": "App is the executable baseline; Python is experimental and may diverge.",
        "image_count": len(rows),
        "detection_equal": sum(row["detection_equal"] for row in rows),
        "card_shapes_equal": sum(row["card_shapes_equal"] for row in rows),
        "finish_equal": sum(row["finish_equal"] for row in rows),
        "mean_cell_state_agreement": float(np.mean([row["cell_state_agreement"] for row in comparable]))
        if comparable else None,
        "objects_equal": sum(row["objects_equal"] for row in rows),
        "rows": rows,
    }
    (output / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Compare experimental Python CV with the executable App CV baseline")
    parser.add_argument("images", nargs="*")
    parser.add_argument("--root")
    parser.add_argument("--out", default="outputs/offline-recognizer/parity-audit")
    args = parser.parse_args(argv)
    root = Path(args.root).resolve() if args.root else None
    images = [Path(path).resolve() for path in args.images]
    if root:
        images += dataset_images(root, IMAGE_SUFFIXES)
    if not images:
        parser.error("provide image paths or --root")
    summary = run(images, Path(args.out), root)
    print(json.dumps({key: value for key, value in summary.items() if key != "rows"}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
