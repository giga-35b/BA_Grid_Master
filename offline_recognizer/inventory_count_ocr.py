from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont


@dataclass(frozen=True)
class CountOcrResult:
    count: int | None
    text: str
    confidence: float
    evidence: str


def _components(mask: np.ndarray) -> list[tuple[np.ndarray, np.ndarray]]:
    height, width = mask.shape
    seen = np.zeros_like(mask, dtype=bool)
    result: list[tuple[np.ndarray, np.ndarray]] = []
    for start_y, start_x in zip(*np.nonzero(mask)):
        if seen[start_y, start_x]:
            continue
        stack = [(int(start_y), int(start_x))]
        seen[start_y, start_x] = True
        ys: list[int] = []
        xs: list[int] = []
        while stack:
            y, x = stack.pop()
            ys.append(y)
            xs.append(x)
            for dy in (-1, 0, 1):
                for dx in (-1, 0, 1):
                    if not (dx or dy):
                        continue
                    ny, nx = y + dy, x + dx
                    if 0 <= ny < height and 0 <= nx < width and mask[ny, nx] and not seen[ny, nx]:
                        seen[ny, nx] = True
                        stack.append((ny, nx))
        result.append((np.asarray(ys), np.asarray(xs)))
    return result


def _dilate(mask: np.ndarray, radius: int = 1) -> np.ndarray:
    padded = np.pad(mask, radius)
    height, width = mask.shape
    result = np.zeros_like(mask)
    for dy in range(radius * 2 + 1):
        for dx in range(radius * 2 + 1):
            result |= padded[dy:dy + height, dx:dx + width]
    return result


def _normalize(mask: np.ndarray, target_width: int = 30, target_height: int = 44) -> np.ndarray:
    points = np.nonzero(mask)
    if not len(points[0]):
        return np.zeros((target_height, target_width), dtype=bool)
    crop = mask[points[0].min():points[0].max() + 1, points[1].min():points[1].max() + 1]
    available_width, available_height = target_width - 4, target_height - 4
    scale = min(available_width / crop.shape[1], available_height / crop.shape[0])
    width = max(1, round(crop.shape[1] * scale))
    height = max(1, round(crop.shape[0] * scale))
    resized = np.asarray(
        Image.fromarray((crop * 255).astype(np.uint8)).resize((width, height), Image.Resampling.NEAREST)
    ) >= 128
    result = np.zeros((target_height, target_width), dtype=bool)
    left = (target_width - width) // 2
    top = (target_height - height) // 2
    result[top:top + height, left:left + width] = resized
    return result


def _font_candidates() -> list[ImageFont.FreeTypeFont | ImageFont.ImageFont]:
    paths = [
        Path("C:/Windows/Fonts/arialbd.ttf"),
        Path("C:/Windows/Fonts/segoeuib.ttf"),
        Path("C:/Windows/Fonts/msyhbd.ttc"),
        Path("C:/Windows/Fonts/meiryob.ttc"),
        Path("C:/Windows/Fonts/YuGothB.ttc"),
        Path("C:/Windows/Fonts/NotoSansJP-VF.ttf"),
    ]
    fonts: list[ImageFont.FreeTypeFont | ImageFont.ImageFont] = []
    for path in paths:
        if path.exists():
            for size in (42, 48, 54):
                try:
                    fonts.append(ImageFont.truetype(str(path), size=size))
                except OSError:
                    pass
    try:
        fonts.append(ImageFont.truetype("DejaVuSans-Bold.ttf", size=48))
    except OSError:
        pass
    return fonts or [ImageFont.load_default()]


def _templates() -> dict[int, list[np.ndarray]]:
    templates: dict[int, list[np.ndarray]] = {digit: [] for digit in range(10)}
    for font in _font_candidates():
        for digit in range(10):
            canvas = Image.new("L", (80, 96), 0)
            draw = ImageDraw.Draw(canvas)
            draw.text((8, 2), str(digit), font=font, fill=255, stroke_width=0)
            mask = np.asarray(canvas) >= 96
            templates[digit].append(_normalize(mask))
    return templates


class InventoryCountOcr:
    """Small, dependency-free OCR specialized for the tray's ``xN`` count badge."""

    def __init__(self) -> None:
        self.templates = _templates()

    @staticmethod
    def _glyph_score(observed: np.ndarray, template: np.ndarray) -> float:
        if not observed.any() or not template.any():
            return 0.0
        observed_near = _dilate(observed, 1)
        template_near = _dilate(template, 1)
        recall = np.count_nonzero(observed & template_near) / np.count_nonzero(observed)
        precision = np.count_nonzero(template & observed_near) / np.count_nonzero(template)
        return float((recall + precision) / 2)

    def _classify(self, glyph: np.ndarray) -> tuple[int, float]:
        normalized = _normalize(glyph)
        scores = {
            digit: max(self._glyph_score(normalized, template) for template in variants)
            for digit, variants in self.templates.items()
        }
        ordered = sorted(scores.items(), key=lambda item: item[1], reverse=True)
        digit, best = ordered[0]
        margin = best - ordered[1][1]
        confidence = np.clip((best - 0.48) * 1.9 + margin * 1.4, 0.0, 0.99)
        return digit, float(confidence)

    def recognize(self, patch_rgb: np.ndarray) -> CountOcrResult:
        if patch_rgb.size == 0 or min(patch_rgb.shape[:2]) < 8:
            return CountOcrResult(None, "", 0.0, "数量区过小")
        patch = patch_rgb.astype(np.float32)
        gray = patch[..., 0] * (77 / 256) + patch[..., 1] * (150 / 256) + patch[..., 2] * (29 / 256)
        chroma = patch.max(axis=2) - patch.min(axis=2)
        height, width = gray.shape
        upper = float(np.quantile(gray, 0.82))
        threshold = min(188.0, upper - 24.0)
        mask = (gray <= threshold) & ((chroma <= 62) | (gray <= 112))
        border_y = max(1, round(height * 0.08))
        border_x = max(1, round(width * 0.04))
        mask[:border_y] = False
        mask[-border_y:] = False
        mask[:, :border_x] = False
        mask[:, -border_x:] = False

        candidates: list[tuple[int, int, np.ndarray, bool]] = []
        for ys, xs in _components(mask):
            x0, x1 = int(xs.min()), int(xs.max()) + 1
            y0, y1 = int(ys.min()), int(ys.max()) + 1
            component_width, component_height = x1 - x0, y1 - y0
            if not (height * 0.25 <= component_height <= height * 0.84):
                continue
            regular_width = width * 0.035 <= component_width <= width * 0.38
            vertical_coverage = len(np.unique(ys)) / component_height
            narrow_one = (
                component_width >= 2
                and component_width / component_height <= 0.22
                and component_height >= height * 0.38
                and (x0 + x1) / 2 >= width * 0.62
                and vertical_coverage >= 0.72
            )
            if not regular_width and not narrow_one:
                continue
            if len(ys) < max(5, height * width * 0.002):
                continue
            if (x0 + x1) / 2 < width * 0.28:
                continue
            glyph = np.zeros((component_height, component_width), dtype=bool)
            glyph[ys - y0, xs - x0] = True
            candidates.append((x0, x1, glyph, narrow_one))

        if not candidates:
            return CountOcrResult(None, "", 0.0, f"未找到数字候选；阈值={threshold:.0f}")

        recognized: list[tuple[int, int, int, float]] = []
        for x0, x1, glyph, narrow_one in sorted(candidates, key=lambda item: item[0]):
            classified_digit, confidence = self._classify(glyph)
            digit = classified_digit
            if narrow_one:
                one_template_score = max(
                    self._glyph_score(_normalize(glyph), template)
                    for template in self.templates[1]
                )
                if one_template_score < 0.42:
                    continue
                digit = 1
                confidence = max(
                    confidence if classified_digit == 1 else 0.0,
                    min(0.86, 0.45 + one_template_score * 0.42),
                )
            if confidence >= 0.34:
                recognized.append((x0, x1, digit, confidence))
        if not recognized:
            return CountOcrResult(None, "", 0.0, "存在字符块，但与数字模板不吻合")

        # The game badge is xN and the observed inventory range is one digit.  The
        # leading x resembles an 8 in several fonts, so only the rightmost glyph is
        # allowed to carry count semantics.
        chosen = [recognized[-1]]
        text = "".join(str(item[2]) for item in chosen)
        count = int(text)
        confidence = float(min(item[3] for item in chosen))
        if count > 45:
            return CountOcrResult(None, text, confidence * 0.35, "数字超过棋盘容量，拒绝")
        return CountOcrResult(count, f"x{text}", confidence, f"轻量模板 OCR；{len(candidates)} 个字符候选")
