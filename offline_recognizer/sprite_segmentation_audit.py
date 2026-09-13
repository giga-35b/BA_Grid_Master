from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Sequence

from PIL import Image, ImageDraw

from .pipeline import annotation_font, flat_overlay_name


CARD_COLOURS = (
    (255, 70, 70, 255),
    (60, 220, 110, 255),
    (80, 150, 255, 255),
)
PANEL_BG = (28, 32, 40, 255)
TEXT = (244, 247, 252, 255)
MUTED = (176, 184, 198, 255)
TILE_BG_A = (226, 230, 238, 255)
TILE_BG_B = (196, 203, 216, 255)


def _box(region: dict) -> tuple[int, int, int, int]:
    return tuple(int(region[key]) for key in ("left", "top", "right", "bottom"))


def _shape(card: dict) -> tuple[int, int] | None:
    shape = card.get("shape")
    if not shape:
        return None
    return int(shape["rows"]), int(shape["columns"])


def _checker(size: tuple[int, int], cell: int = 12) -> Image.Image:
    image = Image.new("RGBA", size, TILE_BG_A)
    draw = ImageDraw.Draw(image)
    for y in range(0, size[1], cell):
        for x in range(0, size[0], cell):
            if (x // cell + y // cell) % 2:
                draw.rectangle((x, y, min(size[0], x + cell), min(size[1], y + cell)),
                               fill=TILE_BG_B)
    return image


def _fit(image: Image.Image, maximum: tuple[int, int]) -> Image.Image:
    copy = image.convert("RGBA")
    copy.thumbnail(maximum, Image.Resampling.LANCZOS)
    return copy


def _paste_patch(canvas: Image.Image, patch: Image.Image, left: int, top: int,
                 maximum: tuple[int, int], outline: tuple[int, int, int, int]) -> tuple[int, int]:
    fitted = _fit(patch, maximum)
    background = _checker(fitted.size)
    background.alpha_composite(fitted)
    canvas.alpha_composite(background, (left, top))
    ImageDraw.Draw(canvas).rectangle(
        (left, top, left + fitted.width - 1, top + fitted.height - 1),
        outline=outline,
        width=max(2, maximum[0] // 90),
    )
    return fitted.size


def _render(source: Image.Image, record: dict, target: Path) -> dict:
    width, height = source.size
    font = annotation_font(width)
    small = annotation_font(max(1200, round(width * 0.78)))
    margin = max(18, width // 100)
    tile_size = max(88, min(132, round(height / 10.5)))
    panel_width = max(620, 4 * tile_size + 5 * margin)
    cards = record.get("cards", [])

    section_heights: list[int] = []
    for card in cards:
        shape = _shape(card)
        preview = card.get("preview") or {}
        paths = preview.get("tile_paths") or []
        if shape and shape[0] != shape[1] and paths:
            rows = max(1, int(preview.get("rows") or min(shape)))
            section_heights.append(font.size + margin * 2 + rows * (tile_size + margin // 2))
        else:
            section_heights.append(font.size + margin * 2 + min(260, round(height * 0.22)))
    panel_height = margin + sum(section_heights) + margin * max(0, len(cards) - 1) + margin
    canvas_height = max(height, panel_height)
    canvas = Image.new("RGBA", (width + panel_width, canvas_height), PANEL_BG)
    canvas.alpha_composite(source.convert("RGBA"), (0, 0))
    draw = ImageDraw.Draw(canvas, "RGBA")
    line_width = max(3, width // 650)

    for index, card in enumerate(cards):
        colour = CARD_COLOURS[index % len(CARD_COLOURS)]
        draw.rectangle(_box(card["sprite_region"]), outline=colour, width=line_width)

    panel_left = width
    y = margin
    split_cards = 0
    split_tiles = 0
    whole_cards = 0
    unavailable = 0
    for index, card in enumerate(cards):
        colour = CARD_COLOURS[index % len(CARD_COLOURS)]
        shape = _shape(card)
        shape_text = "unknown" if shape is None else f"{shape[1]}x{shape[0]}"
        preview = card.get("preview") or {}
        rotation = preview.get("rotation_degrees")
        region = _box(card["sprite_region"])
        count = card.get("remaining_count")
        header = (
            f"Card {index + 1}  shape={shape_text}  count={count if count is not None else '?'}"
            f"  crop=({region[0]},{region[1]})-({region[2]},{region[3]})"
        )
        draw.rectangle((panel_left + margin, y + 3, panel_left + margin + 12, y + font.size - 3),
                       fill=colour)
        draw.text((panel_left + margin + 22, y), header, font=small, fill=TEXT)
        y += font.size + margin // 2

        tile_paths = [Path(path) for path in preview.get("tile_paths") or []]
        is_square = shape is not None and shape[0] == shape[1]
        if is_square or card.get("is_finished") or shape is None:
            label = "square: whole crop" if is_square else (
                "Finish: whole crop" if card.get("is_finished") else "shape unavailable: whole crop"
            )
            draw.text((panel_left + margin, y), label, font=small, fill=MUTED)
            y += small.size + 6
            crop = source.crop(region)
            _paste_patch(canvas, crop, panel_left + margin, y,
                         (panel_width - 2 * margin, min(260, round(height * 0.22))), colour)
            y += min(260, round(height * 0.22))
            whole_cards += 1
        elif tile_paths and all(path.is_file() for path in tile_paths):
            rows = max(1, int(preview.get("rows") or min(shape)))
            columns = max(1, int(preview.get("columns") or max(shape)))
            draw.text((panel_left + margin, y),
                      f"normalized tiles  rotation={rotation} deg  order=row-major",
                      font=small, fill=MUTED)
            y += small.size + 6
            for tile_index, path in enumerate(tile_paths):
                row = tile_index // columns
                column = tile_index % columns
                with Image.open(path) as patch:
                    _paste_patch(
                        canvas,
                        patch.convert("RGBA"),
                        panel_left + margin + column * (tile_size + margin // 2),
                        y + row * (tile_size + margin // 2),
                        (tile_size, tile_size),
                        colour,
                    )
                draw.text(
                    (panel_left + margin + column * (tile_size + margin // 2) + 4,
                     y + row * (tile_size + margin // 2) + 4),
                    str(tile_index + 1),
                    font=small,
                    fill=colour,
                    stroke_width=2,
                    stroke_fill=(0, 0, 0, 255),
                )
            y += rows * (tile_size + margin // 2)
            split_cards += 1
            split_tiles += len(tile_paths)
        else:
            draw.text((panel_left + margin, y), "segmentation unavailable: whole crop",
                      font=small, fill=(255, 180, 80, 255))
            y += small.size + 6
            crop = source.crop(region)
            _paste_patch(canvas, crop, panel_left + margin, y,
                         (panel_width - 2 * margin, min(260, round(height * 0.22))), colour)
            y += min(260, round(height * 0.22))
            unavailable += 1
        y += margin

    target.parent.mkdir(parents=True, exist_ok=True)
    canvas.convert("RGB").save(target, quality=94)
    return {
        "source": record["source"],
        "cards": len(cards),
        "split_cards": split_cards,
        "split_tiles": split_tiles,
        "whole_cards": whole_cards,
        "unavailable": unavailable,
    }


def audit(results: Path, output: Path, dataset_root: Path | None = None) -> dict:
    records = json.loads(results.read_text(encoding="utf-8"))
    annotated = output / "annotated"
    annotated.mkdir(parents=True, exist_ok=True)
    root = dataset_root.resolve() if dataset_root else None
    rows = []
    for record in records:
        if not record.get("detected"):
            continue
        source_path = Path(record["source"])
        relative = source_path.relative_to(root).as_posix() if root and source_path.is_relative_to(root) else source_path.name
        with Image.open(source_path) as image:
            rows.append(_render(image.convert("RGB"), record,
                                annotated / flat_overlay_name(relative)))
    summary = {
        "schema": "sprite-segmentation-audit-v1",
        "input_results": str(results.resolve()),
        "image_count": len(rows),
        "card_count": sum(row["cards"] for row in rows),
        "split_cards": sum(row["split_cards"] for row in rows),
        "split_tiles": sum(row["split_tiles"] for row in rows),
        "whole_cards": sum(row["whole_cards"] for row in rows),
        "unavailable": sum(row["unavailable"] for row in rows),
        "records": rows,
    }
    output.mkdir(parents=True, exist_ok=True)
    (output / "sprite-segmentation-audit.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    return summary


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Render current Kotlin sprite crops and normalized tiles")
    parser.add_argument("results", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--dataset-root", type=Path)
    args = parser.parse_args(argv)
    summary = audit(args.results, args.out, args.dataset_root)
    print(json.dumps({key: value for key, value in summary.items() if key != "records"},
                     ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
