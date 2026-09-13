import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


WORKSPACE_ROOT = Path(__file__).resolve().parents[1]
TEMPLATE_ROOT = WORKSPACE_ROOT / "offline_recognizer" / "event_templates"
LIBRARY_PATH = TEMPLATE_ROOT / "library.json"
OUTPUT_DIR = TEMPLATE_ROOT / "review_gallery"
FONT_REGULAR = Path("C:/Windows/Fonts/msyh.ttc")
FONT_BOLD = Path("C:/Windows/Fonts/msyhbd.ttc")

CANVAS_WIDTH = 1500
CANVAS_HEIGHT = 820
INFO_WIDTH = 760
MARGIN = 36
PREVIEW_MARGIN = 42


def font(path: Path, size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(str(path), size)


TITLE_FONT = font(FONT_BOLD, 40)
SUBTITLE_FONT = font(FONT_BOLD, 30)
BODY_FONT = font(FONT_REGULAR, 28)
SMALL_FONT = font(FONT_REGULAR, 22)


def checkerboard(width: int, height: int, cell: int = 20) -> Image.Image:
    image = Image.new("RGB", (width, height), "#eef2f7")
    draw = ImageDraw.Draw(image)
    for y in range(0, height, cell):
        for x in range(0, width, cell):
            if (x // cell + y // cell) % 2:
                draw.rectangle((x, y, min(x + cell - 1, width - 1), min(y + cell - 1, height - 1)), fill="#d9e0e8")
    return image


def draw_wrapped(draw: ImageDraw.ImageDraw, text: str, xy: tuple[int, int], max_width: int, line_height: int) -> int:
    x, y = xy
    words = text.split(" ")
    lines: list[str] = []
    current = ""
    for word in words:
        candidate = word if not current else f"{current} {word}"
        if draw.textbbox((0, 0), candidate, font=BODY_FONT)[2] <= max_width:
            current = candidate
        else:
            if current:
                lines.append(current)
            current = word
    if current:
        lines.append(current)
    for line in lines:
        draw.text((x, y), line, font=BODY_FONT, fill="#263548")
        y += line_height
    return y


def render_record(event: dict, item: dict) -> Path:
    output = Image.new("RGB", (CANVAS_WIDTH, CANVAS_HEIGHT), "#f7f9fc")
    draw = ImageDraw.Draw(output)
    draw.rectangle((0, 0, INFO_WIDTH, CANVAS_HEIGHT), fill="#eef4fa")
    draw.line((INFO_WIDTH, 0, INFO_WIDTH, CANVAS_HEIGHT), fill="#9fb1c5", width=3)

    y = MARGIN
    draw.text((MARGIN, y), f"活动 {event['eventId']} · {event['referenceChineseName']}", font=TITLE_FONT, fill="#102a43")
    y += 62
    y = draw_wrapped(draw, event["displayName"], (MARGIN, y), INFO_WIDTH - MARGIN * 2, 38)
    y += 24

    canonical = item["canonicalSize"]
    native = item["nativeGrid"]
    rows = [
        ("物品序号", str(item["itemIndex"])),
        ("规范尺寸", f"{canonical['columns']}×{canonical['rows']}"),
        ("原生画布网格", f"{native['columns']}×{native['rows']}"),
        ("初始朝向", item["initialOrientation"]),
        ("转至规范方向", "需要旋转 90°" if item["needsQuarterTurnForCanonical"] else "无需旋转"),
        ("Wiki 物品名", item.get("sourceItemName") or "—"),
        ("原始文件序号", str(item["sourceFileOrdinal"])),
        ("PNG 像素", f"{item['pixels']['width']}×{item['pixels']['height']}"),
    ]
    for label, value in rows:
        draw.text((MARGIN, y), label, font=BODY_FONT, fill="#60758a")
        draw.text((260, y), value, font=SUBTITLE_FONT, fill="#142b44")
        y += 48

    y += 12
    draw.text((MARGIN, y), "文件名", font=BODY_FONT, fill="#60758a")
    y += 38
    draw.text((MARGIN, y), item["fileName"], font=SMALL_FONT, fill="#263548")
    y += 42
    draw.text((MARGIN, y), f"SHA-256  {item['sha256'][:16]}…", font=SMALL_FONT, fill="#60758a")

    preview_left = INFO_WIDTH + PREVIEW_MARGIN
    preview_top = PREVIEW_MARGIN
    preview_width = CANVAS_WIDTH - preview_left - PREVIEW_MARGIN
    preview_height = CANVAS_HEIGHT - PREVIEW_MARGIN * 2
    output.paste(checkerboard(preview_width, preview_height), (preview_left, preview_top))
    draw.rectangle((preview_left - 1, preview_top - 1, preview_left + preview_width, preview_top + preview_height), outline="#7f93a8", width=2)

    source_path = TEMPLATE_ROOT / item["imagePath"]
    sprite = Image.open(source_path).convert("RGBA")
    scale = min(1.0, preview_width / sprite.width, preview_height / sprite.height)
    rendered_width = round(sprite.width * scale)
    rendered_height = round(sprite.height * scale)
    if scale != 1.0:
        sprite = sprite.resize((rendered_width, rendered_height), Image.Resampling.LANCZOS)
    sprite_x = preview_left + (preview_width - rendered_width) // 2
    sprite_y = preview_top + (preview_height - rendered_height) // 2
    output.paste(sprite, (sprite_x, sprite_y), sprite)

    draw.rectangle((sprite_x, sprite_y, sprite_x + rendered_width - 1, sprite_y + rendered_height - 1), outline="#ed8b00", width=3)
    grid_step = 160 * scale
    for column in range(1, native["columns"]):
        x = round(sprite_x + column * grid_step)
        draw.line((x, sprite_y, x, sprite_y + rendered_height), fill="#00a7a0", width=2)
    for row in range(1, native["rows"]):
        y_line = round(sprite_y + row * grid_step)
        draw.line((sprite_x, y_line, sprite_x + rendered_width, y_line), fill="#00a7a0", width=2)

    draw.text((preview_left + 18, preview_top + 14), "原始 PNG（未旋转、未裁切、未拉伸）", font=SMALL_FONT, fill="#263548", stroke_width=3, stroke_fill="#f7f9fc")

    canonical_key = f"{canonical['columns']}x{canonical['rows']}"
    file_name = f"event_{event['eventId']:02d}__item_{item['itemIndex']:02d}__{canonical_key}__{item['fileName']}"
    destination = OUTPUT_DIR / file_name
    output.save(destination, format="PNG", optimize=True)
    return destination


def main() -> None:
    library = json.loads(LIBRARY_PATH.read_text(encoding="utf-8"))
    OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    rendered: list[Path] = []
    for event in sorted(library["events"], key=lambda entry: entry["eventId"]):
        for item in sorted(event["items"], key=lambda entry: entry["itemIndex"]):
            rendered.append(render_record(event, item))
    if len(rendered) != 35:
        raise RuntimeError(f"Expected 35 review images, rendered {len(rendered)}")
    print(json.dumps({"outputDirectory": str(OUTPUT_DIR), "rendered": len(rendered)}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
