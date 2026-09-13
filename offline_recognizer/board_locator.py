from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np


ROWS = 5
COLS = 9


@dataclass(frozen=True)
class Box:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top


@dataclass(frozen=True)
class Line:
    index: int
    position: int
    prominence: float
    displacement: int


@dataclass(frozen=True)
class StrictFit:
    box: Box
    confidence: float
    anchors: int
    cell: float


@dataclass(frozen=True)
class Variant:
    phase: int
    box: Box
    strict: StrictFit | None
    content: float
    horizontal_border: float
    vertical_border: float
    boundary_mean: float
    score: float


def luma(rgb: np.ndarray) -> np.ndarray:
    return rgb[..., 0] * (77 / 256) + rgb[..., 1] * (150 / 256) + rgb[..., 2] * (29 / 256)


def point_gray(rgb: np.ndarray, scale: int) -> np.ndarray:
    """Match the Android detector's centre-point downsample instead of BOX blur."""
    height, width = rgb.shape[:2]
    out_h, out_w = height // scale, width // scale
    ys = np.arange(out_h) * scale + scale // 2
    xs = np.arange(out_w) * scale + scale // 2
    return luma(rgb[np.ix_(ys, xs)])


def projection_x(gray: np.ndarray, top: int, bottom: int) -> np.ndarray:
    top = max(1, min(gray.shape[0] - 2, top))
    bottom = max(top, min(gray.shape[0] - 2, bottom))
    band = gray[top:bottom + 1]
    result = np.zeros(gray.shape[1], dtype=np.float64)
    result[1:-1] = np.mean(
        np.abs(band[:, :-2] - band[:, 2:])
        + np.abs(band[:, 1:-1] - (band[:, :-2] + band[:, 2:]) / 2),
        axis=0,
    )
    return result


def projection_y(gray: np.ndarray, left: int, right: int) -> np.ndarray:
    left = max(1, min(gray.shape[1] - 2, left))
    right = max(left, min(gray.shape[1] - 2, right))
    band = gray[:, left:right + 1]
    result = np.zeros(gray.shape[0], dtype=np.float64)
    result[1:-1] = np.mean(
        np.abs(band[:-2] - band[2:])
        + np.abs(band[1:-1] - (band[:-2] + band[2:]) / 2),
        axis=1,
    )
    return result


def local_max(values: np.ndarray, center: int, radius: int = 1) -> float:
    return float(np.max(values[max(0, center - radius):min(len(values), center + radius + 1)]))


def lattice_score(values: np.ndarray, start: int, spacing: int, count: int) -> float:
    lines = sum(local_max(values, start + i * spacing) for i in range(count)) / count
    inside = sum(local_max(values, start + i * spacing + spacing // 2) for i in range(count - 1)) / max(1, count - 1)
    return lines - 0.42 * inside


def median(values: list[float]) -> float:
    return float(np.median(np.asarray(values, dtype=np.float64))) if values else 0.0


def robust_fit(points: list[int]) -> tuple[float, float]:
    slopes = [(points[j] - points[i]) / (j - i) for i in range(len(points)) for j in range(i + 1, len(points))]
    spacing = median(slopes)
    return median([point - i * spacing for i, point in enumerate(points)]), spacing


def line_observation(gray: np.ndarray, expected: int, start: int, end: int,
                     vertical: bool, radius: int, index: int) -> Line:
    height, width = gray.shape
    limit = width if vertical else height
    lo, hi = max(2, expected - radius), min(limit - 3, expected + radius)
    scores: list[float] = []
    positions: list[int] = []
    for position in range(lo, hi + 1):
        if vertical:
            axis = np.arange(max(2, start), min(height - 2, end) + 1, 5)
            center = gray[axis, position]
            before = gray[axis, position - 2]
            after = gray[axis, position + 2]
        else:
            axis = np.arange(max(2, start), min(width - 2, end) + 1, 5)
            center = gray[position, axis]
            before = gray[position - 2, axis]
            after = gray[position + 2, axis]
        if center.size == 0:
            continue
        score = float(np.mean(np.abs(before - after) + np.abs(center - (before + after) / 2) + (255 - center) * 0.24))
        scores.append(score)
        positions.append(position)
    if not scores:
        clipped = max(2, min(limit - 3, expected))
        return Line(index, clipped, 0.0, clipped - expected)
    best_i = int(np.argmax(scores))
    baseline = median(scores)
    prominence = max(0.0, (scores[best_i] - baseline) / (abs(baseline) + 1.0))
    return Line(index, positions[best_i], prominence, positions[best_i] - expected)


def refine_rough(gray: np.ndarray, left: float, top: float, spacing: float) -> Box:
    radius = max(3, round(max(1.0, spacing / max(1.0, spacing)) * 4))
    # Android uses downsample scale * 4. The caller passes full-resolution estimates,
    # so derive the equivalent bounded radius from cell scale.
    radius = max(4, min(20, round(spacing * 0.055)))
    xs = [line_observation(gray, round(left + i * spacing), round(top), round(top + ROWS * spacing), True, radius, i).position for i in range(COLS + 1)]
    ys = [line_observation(gray, round(top + i * spacing), round(left), round(left + COLS * spacing), False, radius, i).position for i in range(ROWS + 1)]
    ox, sx = robust_fit(xs)
    oy, sy = robust_fit(ys)
    frame = Box(round(ox), round(oy), round(ox + COLS * sx), round(oy + ROWS * sy))
    cell = min(frame.width / COLS, frame.height / ROWS)
    return Box(
        round(frame.left + cell * 0.07),
        round(frame.top + cell * 0.01),
        round(frame.right - cell * 0.14),
        round(frame.bottom - cell * 0.02),
    )


def weighted_center_votes(lines: list[Line], midpoint: float, spacing: float) -> list[float]:
    votes: list[float] = []
    for line in lines:
        distance = abs(line.index - midpoint)
        weight = 3 if distance <= 1.5 else 2 if distance <= 2.5 else 1
        votes.extend([line.position + (midpoint - line.index) * spacing] * weight)
    return votes


def count_cross_anchors(gray: np.ndarray, vertical: list[Line], horizontal: list[Line],
                        x0: float, y0: float, spacing: float) -> int:
    height, width = gray.shape
    arm = max(2, min(6, round(spacing * 0.10)))
    count = 0
    for vline in vertical:
        for hline in horizontal:
            x = max(arm, min(width - arm - 1, round(x0 + vline.index * spacing)))
            y = max(arm, min(height - arm - 1, round(y0 + hline.index * spacing)))
            center = gray[y, x]
            lr = (gray[y, x - arm] + gray[y, x + arm]) / 2
            tb = (gray[y - arm, x] + gray[y + arm, x]) / 2
            diagonal = (gray[y - arm, x - arm] + gray[y - arm, x + arm] + gray[y + arm, x - arm] + gray[y + arm, x + arm]) / 4
            if abs(center - lr) + abs(diagonal - lr) >= 10 and abs(center - tb) + abs(diagonal - tb) >= 10:
                count += 1
    return count


def fit_strict_square(gray: np.ndarray, seed: Box) -> StrictFit | None:
    seed_x = seed.width / COLS
    seed_y = seed.height / ROWS
    seed_cell = (seed_x + seed_y) / 2
    if seed_cell < 8 or abs(seed_x - seed_y) > seed_cell * 0.22:
        return None
    radius = max(3, min(24, round(seed_cell * 0.22)))
    vertical = [line_observation(gray, round(seed.left + i * seed_x), seed.top, seed.bottom, True, radius, i) for i in range(1, COLS)]
    horizontal = [line_observation(gray, round(seed.top + i * seed_y), seed.left, seed.right, False, radius, i) for i in range(1, ROWS)]
    vertical = [line for line in vertical if line.prominence >= 0.035]
    horizontal = [line for line in horizontal if line.prominence >= 0.035]
    if len(vertical) < 4 or len(horizontal) < 3 or max(x.index for x in vertical) - min(x.index for x in vertical) < 4 or max(x.index for x in horizontal) - min(x.index for x in horizontal) < 2:
        return None
    spacings = [seed_cell]
    for lines in (vertical, horizontal):
        for a in range(len(lines)):
            for b in range(a + 1, len(lines)):
                spacing = (lines[b].position - lines[a].position) / (lines[b].index - lines[a].index)
                if seed_cell * 0.84 <= spacing <= seed_cell * 1.16:
                    spacings.append(spacing)
    best: StrictFit | None = None
    for spacing in spacings:
        x0 = median([line.position - line.index * spacing for line in vertical])
        y0 = median([line.position - line.index * spacing for line in horizontal])
        tolerance = max(1.5, spacing * 0.055)
        vin = [line for line in vertical if abs(line.position - (x0 + line.index * spacing)) <= tolerance]
        hin = [line for line in horizontal if abs(line.position - (y0 + line.index * spacing)) <= tolerance]
        if len(vin) < 4 or len(hin) < 3 or max(x.index for x in vin) - min(x.index for x in vin) < 4 or max(x.index for x in hin) - min(x.index for x in hin) < 2:
            continue
        center_x = median(weighted_center_votes(vin, COLS / 2, spacing))
        center_y = median(weighted_center_votes(hin, ROWS / 2, spacing))
        refined_x0 = center_x - COLS * spacing / 2
        refined_y0 = center_y - ROWS * spacing / 2
        residuals = [abs(line.position - (center_x + (line.index - COLS / 2) * spacing)) for line in vin]
        residuals += [abs(line.position - (center_y + (line.index - ROWS / 2) * spacing)) for line in hin]
        residual_quality = max(0.0, min(1.0, 1 - float(np.mean(residuals)) / tolerance))
        coverage = (len(vin) / 8 + len(hin) / 4) / 2
        anchors = count_cross_anchors(gray, vin, hin, refined_x0, refined_y0, spacing)
        confidence = min(0.99, coverage * 0.43 + residual_quality * 0.37 + min(1.0, anchors / 12) * 0.20)
        if anchors < 4 or confidence < 0.72:
            continue
        fit = StrictFit(Box(round(refined_x0), round(refined_y0), round(refined_x0 + COLS * spacing), round(refined_y0 + ROWS * spacing)), confidence, anchors, spacing)
        if best is None or fit.confidence > best.confidence:
            best = fit
    return best


def enforce_square(seed: Box, width: int, height: int) -> Box:
    cell = max(8.0, (seed.width / COLS + seed.height / ROWS) / 2)
    half_w, half_h = COLS * cell / 2, ROWS * cell / 2
    center_x = max(half_w, min(width - half_w, (seed.left + seed.right) / 2))
    center_y = max(half_h, min(height - half_h, (seed.top + seed.bottom) / 2))
    return Box(round(center_x - half_w), round(center_y - half_h), round(center_x + half_w), round(center_y + half_h))


def board_quality(rgb: np.ndarray, box: Box) -> float:
    row_white: list[float] = []
    row_colour: list[float] = []
    for row in range(ROWS):
        whites: list[float] = []
        colours: list[float] = []
        for col in range(COLS):
            left = round(box.left + col * box.width / COLS)
            right = round(box.left + (col + 1) * box.width / COLS)
            top = round(box.top + row * box.height / ROWS)
            bottom = round(box.top + (row + 1) * box.height / ROWS)
            step_x = max(2, (right - left) // 7)
            step_y = max(2, (bottom - top) // 6)
            patch = rgb[top + step_y:bottom - step_y // 2:step_y, left + step_x:right - step_x // 2:step_x]
            if patch.size == 0:
                whites.append(1.0)
                colours.append(0.0)
                continue
            maximum, minimum = patch.max(2), patch.min(2)
            whites.append(float(np.mean((minimum >= 205) & (maximum - minimum <= 34))))
            colours.append(float(np.mean((maximum - minimum >= 18) | (maximum < 205))))
        row_white.append(float(np.mean(whites)))
        row_colour.append(float(np.mean(colours)))
    header_penalty = max(0.0, row_white[0] - float(np.mean(row_white[1:])))
    return max(0.0, min(1.0, float(np.mean(row_colour)) - float(np.mean(row_white)) * 0.45 - header_penalty * 1.8))


def boundary_evidence(gray: np.ndarray, box: Box, cell: float) -> tuple[float, float, float]:
    radius = max(2, min(14, round(cell * 0.10)))
    horizontal = [line_observation(gray, y, box.left, box.right, False, radius, i) for i, y in enumerate((box.top, box.bottom))]
    vertical = [line_observation(gray, x, box.top, box.bottom, True, radius, i) for i, x in enumerate((box.left, box.right))]
    def pair_score(lines: list[Line]) -> float:
        strengths = [min(1.0, line.prominence / 0.16) * max(0.0, 1 - abs(line.displacement) / (radius + 1)) for line in lines]
        return math.sqrt(max(0.0, strengths[0] * strengths[1]))
    hscore = pair_score(horizontal)
    vscore = pair_score(vertical)
    mean = float(np.mean([min(1.0, line.prominence / 0.16) for line in horizontal + vertical]))
    return hscore, vscore, mean


def locate_board(rgb: np.ndarray) -> tuple[Box | None, float, dict]:
    height, width = rgb.shape[:2]
    scale = max(1, math.ceil(width / 600))
    small = point_gray(rgb, scale)
    sh, sw = small.shape
    vertical_projection = projection_x(small, round(sh * 0.18), round(sh * 0.84))
    horizontal_projection = projection_y(small, round(sw * 0.39), round(sw * 0.96))
    best: tuple[float, int, int, int] | None = None
    for spacing in range(max(8, round(sh * 0.050)), max(9, round(sh * 0.125)) + 1):
        x0, x1 = max(2, round(sw * 0.34)), min(round(sw * 0.64), sw - COLS * spacing - 2)
        y0, y1 = max(2, round(sh * 0.14)), min(round(sh * 0.36), sh - ROWS * spacing - 2)
        if x0 > x1 or y0 > y1:
            continue
        left = max(range(x0, x1 + 1), key=lambda x: lattice_score(vertical_projection, x, spacing, COLS + 1))
        top = max(range(y0, y1 + 1), key=lambda y: lattice_score(horizontal_projection, y, spacing, ROWS + 1))
        score = lattice_score(vertical_projection, left, spacing, COLS + 1) + lattice_score(horizontal_projection, top, spacing, ROWS + 1)
        if best is None or score > best[0]:
            best = (score, left, top, spacing)
    if best is None or best[0] < 10.0:
        return None, 0.0, {"reason": "rough_lattice", "rough_score": None if best is None else best[0]}

    full_gray = luma(rgb)
    variants: list[Variant] = []
    for phase in (0, -1, 1):
        _, left, top, spacing = best
        rough = refine_rough(full_gray, left * scale, (top + phase * spacing) * scale, spacing * scale)
        if rough.left < 0 or rough.top < 0 or rough.right > width or rough.bottom > height:
            continue
        strict = fit_strict_square(full_gray, rough)
        box = strict.box if strict else enforce_square(rough, width, height)
        if box.left < 0 or box.top < 0 or box.right > width or box.bottom > height:
            continue
        content = board_quality(rgb, box)
        cell = strict.cell if strict else (box.width / COLS + box.height / ROWS) / 2
        hborder, vborder, boundary_mean = boundary_evidence(full_gray, box, cell)
        strict_confidence = strict.confidence if strict else 0.0
        anchor_score = min(1.0, (strict.anchors if strict else 0) / 16)
        # Horizontal paired boundaries are the direct antidote to a one-row alias:
        # an internal grid line may look strong as the top, but the extrapolated sixth
        # line outside the board will not form the matching bottom boundary.
        score = content * 0.30 + hborder * 0.30 + vborder * 0.08 + boundary_mean * 0.08 + strict_confidence * 0.16 + anchor_score * 0.08
        variants.append(Variant(phase, box, strict, content, hborder, vborder, boundary_mean, score))
    if not variants:
        return None, 0.0, {"reason": "no_refined_variants", "rough_score": best[0]}
    base = next((item for item in variants if item.phase == 0), variants[0])
    alternatives = [item for item in variants if item is not base]
    selected = base
    for alternative in sorted(alternatives, key=lambda item: item.score, reverse=True):
        base_anchors = base.strict.anchors if base.strict else 0
        alternative_anchors = alternative.strict.anchors if alternative.strict else 0
        base_fit = base.strict.confidence if base.strict else 0.0
        alternative_fit = alternative.strict.confidence if alternative.strict else 0.0
        border_is_consistent = alternative.horizontal_border >= base.horizontal_border - 0.08
        materially_better_content = alternative.content >= base.content + 0.055
        materially_better_grid = (
            alternative_anchors >= base_anchors + 6
            and alternative_fit >= base_fit + 0.035
            and alternative.content >= base.content - 0.18
        )
        grid_is_not_weaker = (
            alternative_anchors >= base_anchors - 1
            and alternative_fit >= base_fit - 0.02
        )
        # Adjacent-row comparison is a bounded alias correction, not a fresh global
        # search. Never leave the raw phase merely because controls below the board
        # are more colourful; both outer horizontal boundaries must remain plausible,
        # and a content-only win may not discard an otherwise stronger internal grid.
        if border_is_consistent and (
            (materially_better_content and grid_is_not_weaker) or materially_better_grid
        ):
            selected = alternative
            break
    # Board-only rejection: require a coherent square-grid fit plus actual board-like
    # content. This avoids counting arbitrary UI panels as a successful board merely
    # because ten and six roughly periodic edges exist somewhere in the image.
    if selected.strict is None or selected.content < 0.26 or selected.horizontal_border < 0.12:
        return None, 0.0, {
            "reason": "validation",
            "rough_score": best[0],
            "selected": selected.__dict__,
            "variants": [item.__dict__ for item in variants],
        }
    confidence = max(0.25, min(0.99, ((best[0] - 12) / 42) * 0.55 + selected.score * 0.45))
    debug = {
        "reason": "ok",
        "rough_score": best[0],
        "selected_phase": selected.phase,
        "selected_score": selected.score,
        "variants": [
            {
                "phase": item.phase,
                "box": item.box.__dict__,
                "content": item.content,
                "horizontal_border": item.horizontal_border,
                "vertical_border": item.vertical_border,
                "boundary_mean": item.boundary_mean,
                "score": item.score,
                "strict_confidence": item.strict.confidence if item.strict else 0.0,
                "anchors": item.strict.anchors if item.strict else 0,
            }
            for item in variants
        ],
    }
    return selected.box, confidence, debug
