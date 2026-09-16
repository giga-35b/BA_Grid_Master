from __future__ import annotations

import argparse
import hashlib
import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

import numpy as np
from PIL import Image, ImageDraw

from .pipeline import annotation_font, flat_overlay_name


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_LIBRARY = ROOT / "offline_recognizer" / "event_templates" / "library.json"
CELL_PIXELS = 16
MASK_THRESHOLD = 64


@dataclass(frozen=True)
class TemplateItem:
    event_id: int
    event_slug: str
    event_name: str
    event_chinese_name: str
    item_index: int
    columns: int
    rows: int
    item_name: str
    image_path: Path


def _canonical_size(card: dict) -> tuple[int, int] | None:
    shape = card.get("shape") or {}
    rows = shape.get("rows")
    columns = shape.get("columns")
    if not isinstance(rows, int) or not isinstance(columns, int):
        return None
    return max(rows, columns), min(rows, columns)


def _rgba(image: Image.Image) -> np.ndarray:
    return np.asarray(image.convert("RGBA"), dtype=np.uint8).copy()


def _components(mask: np.ndarray) -> list[np.ndarray]:
    height, width = mask.shape
    remaining = mask.copy()
    result: list[np.ndarray] = []
    for start_y, start_x in zip(*np.nonzero(remaining)):
        if not remaining[start_y, start_x]:
            continue
        stack = [(int(start_y), int(start_x))]
        remaining[start_y, start_x] = False
        points: list[tuple[int, int]] = []
        while stack:
            y, x = stack.pop()
            points.append((y, x))
            for dy in (-1, 0, 1):
                for dx in (-1, 0, 1):
                    if dx == 0 and dy == 0:
                        continue
                    ny, nx = y + dy, x + dx
                    if 0 <= ny < height and 0 <= nx < width and remaining[ny, nx]:
                        remaining[ny, nx] = False
                        stack.append((ny, nx))
        result.append(np.asarray(points, dtype=np.int32))
    return sorted(result, key=len, reverse=True)


def _screenshot_template_mask(array: np.ndarray) -> np.ndarray:
    """Python equivalent of FragmentPixels.templateMask for square/raw card crops."""
    height, width = array.shape[:2]
    if width < 8 or height < 8:
        return np.zeros((height, width), dtype=bool)
    inset = max(2, min(width, height) // 12)
    perimeter = np.concatenate(
        [
            array[inset, inset : width - inset, :3],
            array[height - 1 - inset, inset : width - inset, :3],
            array[inset : height - inset, inset, :3],
            array[inset : height - inset, width - 1 - inset, :3],
        ],
        axis=0,
    ).astype(np.int16)
    if not len(perimeter):
        return np.zeros((height, width), dtype=bool)
    centre = np.median(perimeter, axis=0)
    inliers = perimeter[np.max(np.abs(perimeter - centre), axis=1) <= 64]
    rgb = array[:, :, :3].astype(np.int16)
    if len(inliers) >= len(perimeter) * 0.60:
        low = inliers.min(axis=0) - 8
        high = inliers.max(axis=0) + 8
        mask = (array[:, :, 3] >= 128) & np.any((rgb < low) | (rgb > high), axis=2)
    else:
        # Some themes surround the sprite panel with several strong frame colours,
        # so no single perimeter colour owns 60%.  Fall back to a small set of
        # dominant full-panel colour modes and keep pixels outside that background
        # family.  This is used only after the original perimeter model rejects.
        quantized = (rgb // 24).reshape(-1, 3)
        keys = quantized[:, 0] * 121 + quantized[:, 1] * 11 + quantized[:, 2]
        unique, counts = np.unique(keys, return_counts=True)
        centres = []
        covered = 0
        target = rgb.shape[0] * rgb.shape[1] * 0.55
        flat_rgb = rgb.reshape(-1, 3)
        for position in np.argsort(counts)[::-1][:16]:
            members = flat_rgb[keys == unique[position]]
            centres.append(np.median(members, axis=0))
            covered += len(members)
            if covered >= target:
                break
        distances = np.min(
            np.max(np.abs(rgb[:, :, None, :] - np.asarray(centres)[None, None, :, :]), axis=3),
            axis=2,
        )
        mask = (array[:, :, 3] >= 128) & (distances > 32)
    components = _components(mask)
    if not components:
        return mask
    largest_size = len(components[0])
    clean = np.zeros_like(mask)
    for index, component in enumerate(components):
        ys, xs = component[:, 0], component[:, 1]
        touches = bool(
            np.any(xs < 2)
            or np.any(xs >= width - 2)
            or np.any(ys < 2)
            or np.any(ys >= height - 2)
        )
        if index == 0 or (not touches and len(component) >= max(6, largest_size // 30)):
            clean[ys, xs] = True
    return clean


def _masked_image(array: np.ndarray, mask: np.ndarray) -> Image.Image:
    result = array.copy()
    result[:, :, 3] = np.where(mask, 255, 0).astype(np.uint8)
    return Image.fromarray(result, mode="RGBA")


def _observed_image(record: dict, card: dict) -> Image.Image | None:
    if card.get("is_finished"):
        return None
    preview = card.get("preview") or {}
    aligned = preview.get("aligned_path")
    if aligned and Path(aligned).is_file():
        with Image.open(aligned) as image:
            return image.convert("RGBA")
    region = card.get("sprite_region") or {}
    try:
        box = tuple(int(region[key]) for key in ("left", "top", "right", "bottom"))
    except (KeyError, TypeError, ValueError):
        return None
    source = Path(record["source"])
    if not source.is_file() or box[2] <= box[0] or box[3] <= box[1]:
        return None
    with Image.open(source) as image:
        crop = _rgba(image.crop(box))
    mask = _screenshot_template_mask(crop)
    if np.count_nonzero(mask) < 24:
        return None
    return _masked_image(crop, mask)


def _axis_angle(image: Image.Image) -> float:
    alpha = _rgba(image)[:, :, 3]
    ys, xs = np.nonzero(alpha >= MASK_THRESHOLD)
    if len(xs) < 2:
        return 0.0
    x = xs.astype(np.float64) - xs.mean()
    y = ys.astype(np.float64) - ys.mean()
    xx = float(np.dot(x, x))
    yy = float(np.dot(y, y))
    xy = float(np.dot(x, y))
    return math.degrees(math.atan2(2.0 * xy, xx - yy) / 2.0)


def _normalise(image: Image.Image, columns: int, rows: int, rotation: float) -> np.ndarray | None:
    rotated = image.rotate(rotation, resample=Image.Resampling.BICUBIC, expand=True)
    array = _rgba(rotated)
    ys, xs = np.nonzero(array[:, :, 3] >= MASK_THRESHOLD)
    if len(xs) < 24:
        return None
    crop = rotated.crop((int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1))
    target_width = columns * CELL_PIXELS
    target_height = rows * CELL_PIXELS
    scale = min((target_width - 2) / crop.width, (target_height - 2) / crop.height)
    if not math.isfinite(scale) or scale <= 0:
        return None
    resized = crop.resize(
        (max(1, round(crop.width * scale)), max(1, round(crop.height * scale))),
        Image.Resampling.LANCZOS,
    )
    canvas = Image.new("RGBA", (target_width, target_height))
    canvas.alpha_composite(
        resized,
        ((target_width - resized.width) // 2, (target_height - resized.height) // 2),
    )
    return _rgba(canvas).astype(np.float32) / 255.0


def _variants(image: Image.Image, columns: int, rows: int) -> list[np.ndarray]:
    if columns == rows:
        rotations: Iterable[float] = (0.0, 90.0, 180.0, 270.0)
    else:
        angle = _axis_angle(image)
        rotations = (angle, -angle, angle + 180.0, -angle + 180.0)
    result: list[np.ndarray] = []
    signatures: set[bytes] = set()
    for rotation in rotations:
        normalised = _normalise(image, columns, rows, rotation)
        if normalised is None:
            continue
        signature = (normalised[:, :, 3] >= 0.5).astype(np.uint8).tobytes()
        if signature not in signatures:
            signatures.add(signature)
            result.append(normalised)
    return result


def _shift(array: np.ndarray, dx: int, dy: int) -> np.ndarray:
    result = np.zeros_like(array)
    src_left = max(0, -dx)
    src_right = array.shape[1] - max(0, dx)
    src_top = max(0, -dy)
    src_bottom = array.shape[0] - max(0, dy)
    if src_right <= src_left or src_bottom <= src_top:
        return result
    result[
        src_top + dy : src_bottom + dy,
        src_left + dx : src_right + dx,
    ] = array[src_top:src_bottom, src_left:src_right]
    return result


def _dilate(mask: np.ndarray) -> np.ndarray:
    result = mask.copy()
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            result = np.maximum(result, _shift(mask[:, :, None], dx, dy)[:, :, 0])
    return result


def _correlation(left: np.ndarray, right: np.ndarray, weights: np.ndarray) -> float:
    valid = weights > 0.20
    if np.count_nonzero(valid) < 24:
        return 0.0
    l = left[valid]
    r = right[valid]
    w = weights[valid]
    l = l - np.average(l, weights=w)
    r = r - np.average(r, weights=w)
    denominator = math.sqrt(float(np.sum(w * l * l) * np.sum(w * r * r)))
    if denominator <= 1e-8:
        return 0.0
    return max(0.0, min(1.0, float(np.sum(w * l * r)) / denominator))


def _palette(image: np.ndarray) -> np.ndarray:
    alpha = image[:, :, 3]
    valid = alpha >= 0.25
    histogram = np.zeros((6, 6, 4), dtype=np.float64)
    if not np.any(valid):
        return histogram.ravel()
    rgb = image[:, :, :3]
    total = np.maximum(rgb.sum(axis=2), 1e-5)
    red = np.clip((rgb[:, :, 0] / total * 6).astype(int), 0, 5)
    green = np.clip((rgb[:, :, 1] / total * 6).astype(int), 0, 5)
    value = np.clip((rgb.max(axis=2) * 4).astype(int), 0, 3)
    np.add.at(histogram, (red[valid], green[valid], value[valid]), alpha[valid])
    histogram /= max(histogram.sum(), 1e-8)
    return histogram.ravel()


def _pair_score(
    observed: np.ndarray,
    reference: np.ndarray,
    observed_palette: np.ndarray | None = None,
    reference_palette: np.ndarray | None = None,
) -> dict[str, float]:
    observed_alpha = observed[:, :, 3]
    reference_alpha = reference[:, :, 3]
    observed_mask = observed_alpha >= 0.35
    reference_mask = reference_alpha >= 0.35
    tolerant_recall = (
        np.count_nonzero(observed_mask & (_dilate(reference_alpha) >= 0.25))
        / max(1, np.count_nonzero(observed_mask))
    )
    tolerant_precision = (
        np.count_nonzero(reference_mask & (_dilate(observed_alpha) >= 0.25))
        / max(1, np.count_nonzero(reference_mask))
    )
    mask_score = (
        2.0 * tolerant_recall * tolerant_precision
        / max(1e-8, tolerant_recall + tolerant_precision)
    )
    weights = np.minimum(observed_alpha, reference_alpha)
    rgb_observed = observed[:, :, :3]
    rgb_reference = reference[:, :, :3]
    chroma_observed = rgb_observed / np.maximum(rgb_observed.sum(axis=2, keepdims=True), 1e-5)
    chroma_reference = rgb_reference / np.maximum(rgb_reference.sum(axis=2, keepdims=True), 1e-5)
    valid = weights > 0.20
    if np.count_nonzero(valid) < 24:
        chroma_score = 0.0
    else:
        distance = np.linalg.norm(chroma_observed - chroma_reference, axis=2)
        chroma_score = math.exp(-5.0 * float(np.average(distance[valid], weights=weights[valid])))
    luminance_observed = rgb_observed.mean(axis=2)
    luminance_reference = rgb_reference.mean(axis=2)
    texture_score = _correlation(luminance_observed, luminance_reference, weights)
    gradient_observed = np.hypot(
        np.diff(luminance_observed, axis=1, append=luminance_observed[:, -1:]),
        np.diff(luminance_observed, axis=0, append=luminance_observed[-1:, :]),
    )
    gradient_reference = np.hypot(
        np.diff(luminance_reference, axis=1, append=luminance_reference[:, -1:]),
        np.diff(luminance_reference, axis=0, append=luminance_reference[-1:, :]),
    )
    edge_score = _correlation(gradient_observed, gradient_reference, weights)
    palette_score = float(
        np.minimum(
            observed_palette if observed_palette is not None else _palette(observed),
            reference_palette if reference_palette is not None else _palette(reference),
        ).sum()
    )
    score = (
        mask_score * 0.34
        + chroma_score * 0.24
        + texture_score * 0.22
        + edge_score * 0.10
        + palette_score * 0.10
    )
    return {
        "score": float(score),
        "mask": float(mask_score),
        "chroma": float(chroma_score),
        "texture": float(texture_score),
        "edge": float(edge_score),
        "palette": float(palette_score),
    }


class EventTemplateMatcher:
    def __init__(self, library_path: str | Path = DEFAULT_LIBRARY):
        self.library_path = Path(library_path).resolve()
        self.library_root = self.library_path.parent
        self.library = json.loads(self.library_path.read_text(encoding="utf-8"))
        self.items: list[TemplateItem] = []
        for event in self.library["events"]:
            for item in event["items"]:
                size = item["canonicalSize"]
                self.items.append(
                    TemplateItem(
                        event_id=int(event["eventId"]),
                        event_slug=event["slug"],
                        event_name=event["displayName"],
                        event_chinese_name=event["referenceChineseName"],
                        item_index=int(item["itemIndex"]),
                        columns=int(size["columns"]),
                        rows=int(size["rows"]),
                        item_name=item["sourceItemName"],
                        image_path=(self.library_root / item["imagePath"]).resolve(),
                    )
                )
        self.by_event_size = {(item.event_id, item.columns, item.rows): item for item in self.items}
        self.event_meta = {
            int(event["eventId"]): {
                "event_id": int(event["eventId"]),
                "event_slug": event["slug"],
                "event_name": event["displayName"],
                "event_chinese_name": event["referenceChineseName"],
            }
            for event in self.library["events"]
        }
        self.reference_variants: dict[tuple[int, int], list[np.ndarray]] = {}

    def _reference(self, item: TemplateItem) -> list[np.ndarray]:
        key = (item.event_id, item.item_index)
        if key not in self.reference_variants:
            with Image.open(item.image_path) as image:
                self.reference_variants[key] = _variants(
                    image.convert("RGBA"), item.columns, item.rows
                )
        return self.reference_variants[key]

    def _score_card(self, record: dict, card: dict) -> dict | None:
        size = _canonical_size(card)
        observed_image = _observed_image(record, card)
        if size is None or observed_image is None:
            return None
        columns, rows = size
        preview = card.get("preview") or {}
        if preview.get("aligned_path"):
            observed_variants = [
                value
                for rotation in (0.0, 180.0)
                if (value := _normalise(observed_image, columns, rows, rotation)) is not None
            ]
        else:
            observed_variants = _variants(observed_image, columns, rows)
        if not observed_variants:
            return None
        matches = []
        for event_id in sorted(self.event_meta):
            item = self.by_event_size.get((event_id, columns, rows))
            if item is None:
                continue
            best: dict[str, float] | None = None
            for observed in observed_variants:
                observed_palette = _palette(observed)
                for reference in self._reference(item):
                    reference_palette = _palette(reference)
                    for dx, dy in ((0, 0), (-1, 0), (1, 0), (0, -1), (0, 1)):
                        shifted = _shift(reference, dx, dy)
                        score = _pair_score(
                            observed, shifted, observed_palette, reference_palette
                        )
                        if best is None or score["score"] > best["score"]:
                            best = score | {"dx": dx, "dy": dy}
            assert best is not None
            matches.append(
                best
                | {
                    "event_id": event_id,
                    "event_slug": item.event_slug,
                    "event_chinese_name": item.event_chinese_name,
                    "item_index": item.item_index,
                    "item_name": item.item_name,
                    "template_path": str(item.image_path),
                }
            )
        matches.sort(key=lambda value: value["score"], reverse=True)
        return {
            "card_index": int(card["index"]),
            "shape": {"columns": columns, "rows": rows},
            "matches": matches,
            "best_score": matches[0]["score"],
            "best_margin": matches[0]["score"] - matches[1]["score"],
        }

    def match_record(self, record: dict) -> dict:
        result = {
            "source": record.get("source"),
            "detected": bool(record.get("detected")),
            "status": "NO_DETECTION",
            "usable_cards": 0,
            "supporting_cards": 0,
            "event": None,
            "event_score": 0.0,
            "event_margin": 0.0,
            "cards": [],
        }
        if not record.get("detected"):
            return result
        scored_by_index: dict[int, dict] = {}
        for card in record.get("cards", []):
            scored = self._score_card(record, card)
            if scored is not None:
                scored_by_index[int(card["index"])] = scored
        result["usable_cards"] = len(scored_by_index)
        event_rows = []
        for event_id, meta in self.event_meta.items():
            scores = []
            for scored in scored_by_index.values():
                match = next(value for value in scored["matches"] if value["event_id"] == event_id)
                scores.append(match["score"])
            supporting = sum(score >= CARD_SUPPORT_SCORE for score in scores)
            event_score = float(np.mean(sorted(scores, reverse=True)[:3])) if scores else 0.0
            event_rows.append(meta | {"score": event_score, "supporting_cards": supporting})
        event_rows.sort(key=lambda value: value["score"], reverse=True)
        best_event = event_rows[0] if event_rows else None
        event_margin = (
            best_event["score"] - event_rows[1]["score"] if len(event_rows) > 1 else 0.0
        )
        independently_unknown = sum(
            scored["best_score"] < CARD_NEW_EVENT_MAX_SCORE for scored in scored_by_index.values()
        )
        finished_count = sum(bool(card.get("is_finished")) for card in record.get("cards", []))
        normal_confirmation = (
            len(scored_by_index) >= MIN_EVENT_CARDS
            and bool(best_event)
            and best_event["supporting_cards"] >= MIN_EVENT_CARDS
            and best_event["score"] >= EVENT_ACCEPT_SCORE
            and event_margin >= EVENT_ACCEPT_MARGIN
        )
        two_finish_confirmation = (
            finished_count == 2
            and len(scored_by_index) == 1
            and bool(best_event)
            and best_event["supporting_cards"] == 1
            and best_event["score"] >= TWO_FINISH_EVENT_ACCEPT_SCORE
            and event_margin >= TWO_FINISH_EVENT_ACCEPT_MARGIN
        )
        if normal_confirmation or two_finish_confirmation:
            result["status"] = "KNOWN_EVENT"
            result["event"] = best_event
            result["supporting_cards"] = best_event["supporting_cards"]
            result["confirmation_mode"] = (
                "TWO_FINISH_ONE_VISIBLE" if two_finish_confirmation else "MULTI_VISIBLE"
            )
        elif len(scored_by_index) >= MIN_EVENT_CARDS and independently_unknown >= MIN_EVENT_CARDS:
            result["status"] = "NEW_EVENT"
        elif len(scored_by_index) < MIN_EVENT_CARDS:
            result["status"] = "INSUFFICIENT_VISIBLE_CARDS"
        else:
            result["status"] = "AMBIGUOUS"
        result["event_score"] = best_event["score"] if best_event else 0.0
        result["event_margin"] = event_margin
        result["event_candidates"] = event_rows

        selected_event = result["event"]["event_id"] if result["event"] else None
        for card in record.get("cards", []):
            card_index = int(card["index"])
            scored = scored_by_index.get(card_index)
            size = _canonical_size(card)
            assigned = None
            if selected_event is not None and size is not None:
                item = self.by_event_size.get((selected_event, *size))
                if item is not None:
                    assigned = {
                        "event_id": item.event_id,
                        "item_index": item.item_index,
                        "item_name": item.item_name,
                        "template_path": str(item.image_path),
                        "inferred_from_event": scored is None,
                    }
            result["cards"].append(
                {
                    "card_index": card_index,
                    "shape": card.get("shape"),
                    "is_finished": bool(card.get("is_finished")),
                    "usable": scored is not None,
                    "best_score": scored["best_score"] if scored else 0.0,
                    "best_margin": scored["best_margin"] if scored else 0.0,
                    "matches": scored["matches"][:3] if scored else [],
                    "assigned_template": assigned,
                }
            )
        return result


def match_results(results_path: str | Path, library_path: str | Path = DEFAULT_LIBRARY) -> dict:
    path = Path(results_path).resolve()
    records = json.loads(path.read_text(encoding="utf-8"))
    matcher = EventTemplateMatcher(library_path)
    samples = [matcher.match_record(record) for record in records]
    statuses: dict[str, int] = {}
    events: dict[str, int] = {}
    for sample in samples:
        statuses[sample["status"]] = statuses.get(sample["status"], 0) + 1
        if sample["event"]:
            key = str(sample["event"]["event_id"])
            events[key] = events.get(key, 0) + 1
    return {
        "schema": "event-template-match-v1",
        "results_path": str(path),
        "library_path": str(Path(library_path).resolve()),
        "library_sha256": hashlib.sha256(Path(library_path).read_bytes()).hexdigest(),
        "thresholds": {
            "card_support_score": CARD_SUPPORT_SCORE,
            "new_event_max_card_score": CARD_NEW_EVENT_MAX_SCORE,
            "minimum_event_cards": MIN_EVENT_CARDS,
            "event_accept_score": EVENT_ACCEPT_SCORE,
            "event_accept_margin": EVENT_ACCEPT_MARGIN,
            "two_finish_event_accept_score": TWO_FINISH_EVENT_ACCEPT_SCORE,
            "two_finish_event_accept_margin": TWO_FINISH_EVENT_ACCEPT_MARGIN,
        },
        "summary": {"sample_count": len(samples), "statuses": statuses, "events": events},
        "samples": samples,
    }


def _thumbnail(path: str | Path, maximum: tuple[int, int]) -> Image.Image | None:
    if not path or not Path(path).is_file():
        return None
    with Image.open(path) as image:
        result = image.convert("RGBA")
    result.thumbnail(maximum, Image.Resampling.LANCZOS)
    return result


def render_audit(results_path: Path, report: dict, output: Path, dataset_root: Path) -> None:
    records = json.loads(results_path.read_text(encoding="utf-8"))
    by_source = {sample["source"]: sample for sample in report["samples"]}
    annotated = output / "annotated"
    annotated.mkdir(parents=True, exist_ok=True)
    for record in records:
        source = Path(record["source"])
        sample = by_source[str(source)]
        with Image.open(source) as original:
            image = original.convert("RGBA")
        font = annotation_font(image.width)
        small_font = annotation_font(max(900, image.width // 2))
        side_width = max(620, image.width // 3)
        canvas = Image.new("RGBA", (image.width + side_width, max(image.height, 720)), (28, 32, 42, 255))
        canvas.alpha_composite(image, (0, 0))
        draw = ImageDraw.Draw(canvas)
        status = sample["status"]
        event = sample.get("event") or {}
        event_label = event.get("event_chinese_name") or "-"
        heading = (
            f"preset={status} event={event_label} "
            f"score={sample['event_score']:.3f} margin={sample['event_margin']:.3f} "
            f"visible={sample['usable_cards']} support={sample['supporting_cards']}"
        )
        draw.rectangle((0, 0, min(image.width, 1500), font.size * 2 + 14), fill=(0, 0, 0, 185))
        draw.text((8, 5), heading, font=font, fill=(235, 255, 245, 255), stroke_width=2, stroke_fill=(0, 0, 0, 255))
        for card in record.get("cards", []):
            region = card.get("sprite_region") or {}
            if all(key in region for key in ("left", "top", "right", "bottom")):
                draw.rectangle(
                    tuple(region[key] for key in ("left", "top", "right", "bottom")),
                    outline=(50, 255, 210, 255),
                    width=max(2, image.width // 900),
                )
        panel_left = image.width + 18
        y = 18
        draw.text((panel_left, y), "Preset template audit", font=font, fill=(255, 255, 255, 255))
        y += font.size + 20
        for card_result in sample["cards"]:
            shape = card_result.get("shape") or {}
            shape_label = f"{shape.get('columns', '?')}x{shape.get('rows', '?')}"
            assigned = card_result.get("assigned_template") or {}
            best = (card_result.get("matches") or [{}])[0]
            label = (
                f"#{card_result['card_index'] + 1} {shape_label} "
                f"finish={'Y' if card_result['is_finished'] else 'N'} "
                f"best={best.get('event_chinese_name', '-')}:{card_result['best_score']:.3f} "
                f"assigned={assigned.get('item_name', '-')}"
            )
            draw.text((panel_left, y), label, font=small_font, fill=(220, 240, 255, 255))
            y += small_font.size + 8
            original_card = next(
                (card for card in record.get("cards", []) if int(card["index"]) == card_result["card_index"]),
                None,
            )
            observed = _observed_image(record, original_card) if original_card else None
            if observed:
                observed.thumbnail((250, 150), Image.Resampling.LANCZOS)
                canvas.alpha_composite(observed, (panel_left, y))
            reference_path = assigned.get("template_path") or best.get("template_path")
            reference = _thumbnail(reference_path, (250, 150))
            if reference:
                canvas.alpha_composite(reference, (panel_left + 285, y))
            y += 175
            candidates = "  ".join(
                f"E{match['event_id']} {match['score']:.3f}"
                for match in card_result.get("matches", [])
            )
            draw.text((panel_left, y - 24), candidates, font=small_font, fill=(255, 220, 120, 255))
        try:
            relative = source.resolve().relative_to(dataset_root.resolve()).as_posix()
        except ValueError:
            relative = source.name
        target = annotated / flat_overlay_name(relative)
        canvas.convert("RGB").save(target, quality=93)


CARD_SUPPORT_SCORE = 0.60
CARD_NEW_EVENT_MAX_SCORE = 0.52
MIN_EVENT_CARDS = 2
EVENT_ACCEPT_SCORE = 0.64
EVENT_ACCEPT_MARGIN = 0.055
TWO_FINISH_EVENT_ACCEPT_SCORE = 0.80
TWO_FINISH_EVENT_ACCEPT_MARGIN = 0.18


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Match detected inventory artwork to event presets")
    parser.add_argument("results", type=Path)
    parser.add_argument("--library", type=Path, default=DEFAULT_LIBRARY)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--dataset-root", type=Path, default=ROOT / "dataset")
    args = parser.parse_args(argv)
    args.out.mkdir(parents=True, exist_ok=True)
    report = match_results(args.results, args.library)
    report_path = args.out / "event-template-match.json"
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    render_audit(args.results.resolve(), report, args.out.resolve(), args.dataset_root.resolve())
    print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
