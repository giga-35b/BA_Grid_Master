from __future__ import annotations

from collections import deque
import math
from pathlib import Path

import numpy as np
from PIL import Image


BOARD_ROWS = 5
BOARD_COLUMNS = 9
SAMPLES_PER_CELL = 24
CELL_INSET = 1
GRID_LINE_HALF_WIDTH = 0
STRICT_MIN_CHANNEL = 36
STRICT_MAX_CHANNEL = 144
STRICT_MAX_SPREAD = 36
RELAXED_MIN_CHANNEL = 28
RELAXED_MAX_CHANNEL = 165
RELAXED_MAX_SPREAD = 60
BACKGROUND_BRIGHT_QUANTILE = 0.70
RELATIVE_MIN_LUMA_DELTA = 26
RELATIVE_MAX_CHANNEL = 205
THIRD_COLOUR_BRIGHTNESS_CEILING = 185
THIRD_COLOUR_SPREAD = 72
EXPANSION_RADIUS = 1
EXPANSION_STEPS = 4
CONNECT_RADIUS = 3
OUTER_RING_WIDTH = 2
MIN_STRICT_RATIO_PER_TOUCHED_CELL = 0.006
MIN_MEAN_STRICT_RATIO = 0.018
MIN_MEAN_EXPANDED_RATIO = 0.050
MIN_EXPANDED_RATIO_PER_CELL = 0.006
TARGET_STRICT_RATIO = 0.12
TARGET_EXPANDED_RATIO = 0.22
MAX_THIRD_COLOUR_RATIO = 0.22
MIN_CONNECTED_DARK_RATIO = 0.58
OUTER_RING_HARD_LIMIT = 0.68
MIN_INTERNAL_CROSS_RUN = 2
INTERNAL_SEGMENT_INSET = 2
INTERNAL_SIDE_DEPTH = 3
RELIABLE_GAP_SIDE_RATIO = 0.05
UNKNOWN_NEGATIVE_WEIGHT = 0.55
MIN_PERIMETER_TOUCH_RUN = 2
# A two-pixel corner touch is common between adjacent valid silhouettes; require a visibly
# continuous run before applying the strong outside-crossing penalty.
MIN_PERIMETER_CROSS_RUN = 5
PERIMETER_TOUCH_WEIGHT = 0.10
PERIMETER_CROSS_WEIGHT = 0.72
PERIMETER_GRID_LINE_BONUS = 0.05
MAX_PERIMETER_FACTOR = 1.03
PERIMETER_COMPONENT_MARGIN = 4
PERIMETER_COMPONENT_RADIUS = 1
GRID_LINE_SIDE_OFFSET = 3
GRID_LINE_CENTRE_RADIUS = 1
GRID_LINE_CENTRE_GAIN = 2
GRID_LINE_ALONG_OFFSET = 2
GRID_LINE_LONG_INSET = 3
GRID_LINE_MIN_CONTRAST = 24
GRID_LINE_MIN_PROMINENCE = 7
GRID_LINE_MIN_RUN = 17
GRID_LINE_SECONDARY_RUN = 15
GRID_LINE_MIN_HITS = 18
SOFT_FLOOR = 0.03
MIN_ACCEPT_SCORE = 0.65
MAX_DEBUG_PROPOSALS = 30
SELECTION_BEAM_WIDTH = 512
SELECTION_AREA_EXPONENT = 1.25
CANONICAL_LEGAL_SHAPES = ((1, 2), (1, 3), (1, 4), (2, 2), (2, 3), (2, 4), (3, 3))


def recover_local_geometry_silhouettes(record: dict) -> dict:
    """Exact-parameter desktop port for records recovered after the JVM pass.

    It is intentionally limited to the local initial/inventory recovery branch. Normal records
    continue to use OfflineSilhouettePriorityRecovery.kt as the executable source of truth.
    """
    board = record.get("board") or {}
    region = board.get("region") or {}
    if board.get("rows") != BOARD_ROWS or board.get("columns") != BOARD_COLUMNS:
        return {"applied": False, "candidates": [], "proposals": [], "debug_mask": None}
    with Image.open(Path(record["source"])) as source:
        rgb = np.asarray(source.convert("RGB"), dtype=np.int16)
    sample_rgb = _sample_board(rgb, region)
    maximum = sample_rgb.max(axis=2)
    minimum = sample_rgb.min(axis=2)
    spread = maximum - minimum
    strict = ((maximum >= STRICT_MIN_CHANNEL) & (maximum <= STRICT_MAX_CHANNEL) &
              (spread <= STRICT_MAX_SPREAD))
    relaxed = ((maximum >= RELAXED_MIN_CHANNEL) & (maximum <= RELAXED_MAX_CHANNEL) &
               (spread <= RELAXED_MAX_SPREAD))
    # _sample_board returns int16 to keep the colour-distance work compact, but the
    # luminance coefficients overflow that range. Promote before multiplication so
    # this fallback stays numerically identical to Kotlin Int arithmetic.
    luminance_rgb = sample_rgb.astype(np.int32, copy=False)
    luminance = (luminance_rgb[:, :, 0] * 299 + luminance_rgb[:, :, 1] * 587 +
                 luminance_rgb[:, :, 2] * 114 + 500) // 1000
    relative = np.zeros_like(relaxed)
    for row in range(BOARD_ROWS):
        for column in range(BOARD_COLUMNS):
            y0, y1 = row * SAMPLES_PER_CELL, (row + 1) * SAMPLES_PER_CELL
            x0, x1 = column * SAMPLES_PER_CELL, (column + 1) * SAMPLES_PER_CELL
            interior = luminance[y0 + CELL_INSET:y1 - CELL_INSET,
                                 x0 + CELL_INSET:x1 - CELL_INSET]
            # Match Kotlin's deterministic order statistic exactly. Selecting the median
            # of values >= the 70th-percentile cutoff is not equivalent when a theme has
            # large flat colour plateaus and can pull the estimate down to the foreground.
            ordered = np.sort(interior, axis=None)
            bright_start = min(len(ordered) - 1, int(len(ordered) * BACKGROUND_BRIGHT_QUANTILE))
            background = float(ordered[(bright_start + len(ordered) - 1) // 2])
            relative[y0:y1, x0:x1] = (
                (maximum[y0:y1, x0:x1] <= RELATIVE_MAX_CHANNEL) &
                (luminance[y0:y1, x0:x1] <= background - RELATIVE_MIN_LUMA_DELTA)
            )
    crossing = relaxed | relative
    third = ((maximum < THIRD_COLOUR_BRIGHTNESS_CEILING) &
             ((spread > THIRD_COLOUR_SPREAD) | (maximum < RELAXED_MIN_CHANNEL)))
    y_grid, x_grid = np.indices(strict.shape)
    near_grid = ((x_grid % SAMPLES_PER_CELL <= GRID_LINE_HALF_WIDTH) |
                 (x_grid % SAMPLES_PER_CELL >= SAMPLES_PER_CELL - 1 - GRID_LINE_HALF_WIDTH) |
                 (y_grid % SAMPLES_PER_CELL <= GRID_LINE_HALF_WIDTH) |
                 (y_grid % SAMPLES_PER_CELL >= SAMPLES_PER_CELL - 1 - GRID_LINE_HALF_WIDTH))
    strict[near_grid] = False
    expanded = crossing.copy()
    expanded[near_grid] = False
    third[near_grid] = False
    envelopes = _scan_envelopes(record.get("cards") or [])
    raw = []
    for height, width in envelopes:
        for top in range(BOARD_ROWS - height + 1):
            for left in range(BOARD_COLUMNS - width + 1):
                raw.append(_score_candidate(strict, expanded, third, crossing, sample_rgb,
                                            top, left, height, width))
    ranked = sorted(raw, key=lambda item: (
        not bool(item["rejection_reason"]), item["structure_score"], item["score"],
        len(item["cells"]),
    ), reverse=True)
    accepted = [candidate | {"accepted": True}
                for candidate in _select_non_overlapping(
                    [item for item in ranked if not item["rejection_reason"]]
                )]
    accepted.sort(key=lambda item: item["score"], reverse=True)
    accepted_keys = {tuple(candidate["cells"]): candidate for candidate in accepted}
    proposals = list(accepted)
    for candidate in ranked:
        if len(proposals) >= MAX_DEBUG_PROPOSALS:
            break
        if tuple(candidate["cells"]) in accepted_keys:
            continue
        chosen = accepted_keys.get(tuple(candidate["cells"]))
        if chosen is not None:
            continue
        elif not candidate["rejection_reason"]:
            proposals.append(candidate | {"rejection_reason": "与全局更优候选组合占格冲突"})
        else:
            proposals.append(candidate)
    return {
        "applied": bool(accepted),
        "source": "python-exact-parameter-port-after-local-geometry-recovery",
        "candidates": accepted,
        "proposals": proposals,
        "debug_mask": {
            "width": BOARD_COLUMNS * SAMPLES_PER_CELL,
            "height": BOARD_ROWS * SAMPLES_PER_CELL,
            "strict_rows_rle": _encode_rows(strict),
            "expanded_rows_rle": _encode_rows(expanded),
            "relative_rows_rle": _encode_rows(relative),
            "third_colour_rows_rle": _encode_rows(third),
            "scanned_shapes": [f"{width}x{height}" for height, width in envelopes],
            "closed_twin_repairs": [],
        },
    }


def _sample_board(rgb: np.ndarray, region: dict) -> np.ndarray:
    width = BOARD_COLUMNS * SAMPLES_PER_CELL
    height = BOARD_ROWS * SAMPLES_PER_CELL
    xs = np.floor(region["left"] + (np.arange(width) + 0.5) *
                  (region["right"] - region["left"]) / width).astype(np.int32)
    ys = np.floor(region["top"] + (np.arange(height) + 0.5) *
                  (region["bottom"] - region["top"]) / height).astype(np.int32)
    xs = np.clip(xs, 0, rgb.shape[1] - 1)
    ys = np.clip(ys, 0, rgb.shape[0] - 1)
    return rgb[ys[:, None], xs[None, :]]


def _dilate(source: np.ndarray, radius: int) -> np.ndarray:
    padded = np.pad(source, radius, constant_values=False)
    result = np.zeros_like(source)
    height, width = source.shape
    for dy in range(2 * radius + 1):
        for dx in range(2 * radius + 1):
            result |= padded[dy:dy + height, dx:dx + width]
    return result



def _scan_envelopes(cards: list[dict]) -> list[tuple[int, int]]:
    recognised = []
    for card in cards:
        shape = card.get("shape") or {}
        rows, columns = shape.get("rows"), shape.get("columns")
        if not isinstance(rows, int) or not isinstance(columns, int):
            continue
        pair = (min(rows, columns), max(rows, columns))
        if pair not in recognised:
            recognised.append(pair)
    shapes = recognised if len(recognised) == 3 else list(CANONICAL_LEGAL_SHAPES)
    result = []
    for short_side, long_side in shapes:
        variants = [(short_side, long_side)]
        if short_side != long_side:
            variants.append((long_side, short_side))
        for variant in variants:
            if variant not in result:
                result.append(variant)
    return result


def _cell_ratio(mask: np.ndarray, row: int, column: int) -> float:
    y0 = row * SAMPLES_PER_CELL + CELL_INSET
    y1 = (row + 1) * SAMPLES_PER_CELL - CELL_INSET
    x0 = column * SAMPLES_PER_CELL + CELL_INSET
    x1 = (column + 1) * SAMPLES_PER_CELL - CELL_INSET
    return float(mask[y0:y1, x0:x1].mean())


def _connected_evidence(mask: np.ndarray, top: int, left: int, height: int, width: int):
    y0, y1 = top * SAMPLES_PER_CELL, (top + height) * SAMPLES_PER_CELL
    x0, x1 = left * SAMPLES_PER_CELL, (left + width) * SAMPLES_PER_CELL
    original = mask[y0:y1, x0:x1]
    bridged = _dilate(original, CONNECT_RADIUS)
    labels = np.full(bridged.shape, -1, dtype=np.int16)
    components = []
    for start_y, start_x in zip(*np.nonzero(bridged & (labels < 0))):
        if labels[start_y, start_x] >= 0:
            continue
        label = len(components)
        queue = deque([(int(start_y), int(start_x))])
        labels[start_y, start_x] = label
        count = 0
        while queue:
            y, x = queue.popleft()
            if original[y, x]:
                count += 1
            for yy, xx in ((y, x + 1), (y, x - 1), (y + 1, x), (y - 1, x)):
                if 0 <= yy < bridged.shape[0] and 0 <= xx < bridged.shape[1] and \
                        bridged[yy, xx] and labels[yy, xx] < 0:
                    labels[yy, xx] = label
                    queue.append((yy, xx))
        components.append(count)
    total = int(original.sum())
    if total == 0 or not components:
        return 0.0, 0
    largest = int(np.argmax(components))
    ys, xs = np.nonzero(original & (labels == largest))
    touched = {(int(y) // SAMPLES_PER_CELL, int(x) // SAMPLES_PER_CELL)
               for y, x in zip(ys, xs)}
    return components[largest] / total, len(touched)


def _outer_ring_ratio(mask: np.ndarray, top: int, left: int, height: int, width: int) -> float:
    y0 = top * SAMPLES_PER_CELL + CELL_INSET
    y1 = (top + height) * SAMPLES_PER_CELL - CELL_INSET
    x0 = left * SAMPLES_PER_CELL + CELL_INSET
    x1 = (left + width) * SAMPLES_PER_CELL - CELL_INSET
    crop = mask[y0:y1, x0:x1]
    ring = np.zeros_like(crop)
    ring[:OUTER_RING_WIDTH, :] = True
    ring[-OUTER_RING_WIDTH:, :] = True
    ring[:, :OUTER_RING_WIDTH] = True
    ring[:, -OUTER_RING_WIDTH:] = True
    return float(crop[ring].mean()) if ring.any() else 0.0


def _longest_run(values: list[bool]) -> int:
    best = current = 0
    for value in values:
        current = current + 1 if value else 0
        best = max(best, current)
    return best


def _rgb_distance(first: np.ndarray, second: np.ndarray) -> int:
    return int(np.abs(first.astype(np.int32) - second.astype(np.int32)).sum() // 3)


def _reliable_line_evidence(values: list[bool]) -> bool:
    best = current = hits = 0
    for present in values:
        if present:
            hits += 1
            current += 1
            best = max(best, current)
        else:
            current = 0
    return best >= GRID_LINE_MIN_RUN or (
        best >= GRID_LINE_SECONDARY_RUN and hits >= GRID_LINE_MIN_HITS
    )


def _visible_vertical_grid_line(rgb: np.ndarray, boundary_x: int, row: int) -> bool:
    if boundary_x <= GRID_LINE_SIDE_OFFSET or             boundary_x >= rgb.shape[1] - GRID_LINE_SIDE_OFFSET:
        return False
    evidence = []
    for y in range(row * SAMPLES_PER_CELL + GRID_LINE_LONG_INSET,
                   (row + 1) * SAMPLES_PER_CELL - GRID_LINE_LONG_INSET):
        left = rgb[y, boundary_x - GRID_LINE_SIDE_OFFSET]
        right = rgb[y, boundary_x + GRID_LINE_SIDE_OFFSET]
        centre_contrast = 0
        for offset in range(-GRID_LINE_CENTRE_RADIUS, GRID_LINE_CENTRE_RADIUS + 1):
            centre = rgb[y, boundary_x + offset]
            centre_contrast = max(
                centre_contrast,
                min(_rgb_distance(centre, left), _rgb_distance(centre, right)),
            )
        transverse = centre_contrast * GRID_LINE_CENTRE_GAIN
        along = (
            _rgb_distance(
                rgb[y - GRID_LINE_ALONG_OFFSET, boundary_x - GRID_LINE_SIDE_OFFSET],
                rgb[y + GRID_LINE_ALONG_OFFSET, boundary_x - GRID_LINE_SIDE_OFFSET],
            ) +
            _rgb_distance(
                rgb[y - GRID_LINE_ALONG_OFFSET, boundary_x + GRID_LINE_SIDE_OFFSET],
                rgb[y + GRID_LINE_ALONG_OFFSET, boundary_x + GRID_LINE_SIDE_OFFSET],
            )
        ) // 2
        evidence.append(
            transverse >= GRID_LINE_MIN_CONTRAST and
            transverse >= along + GRID_LINE_MIN_PROMINENCE
        )
    return _reliable_line_evidence(evidence)


def _visible_horizontal_grid_line(rgb: np.ndarray, boundary_y: int, column: int) -> bool:
    if boundary_y <= GRID_LINE_SIDE_OFFSET or             boundary_y >= rgb.shape[0] - GRID_LINE_SIDE_OFFSET:
        return False
    evidence = []
    for x in range(column * SAMPLES_PER_CELL + GRID_LINE_LONG_INSET,
                   (column + 1) * SAMPLES_PER_CELL - GRID_LINE_LONG_INSET):
        top = rgb[boundary_y - GRID_LINE_SIDE_OFFSET, x]
        bottom = rgb[boundary_y + GRID_LINE_SIDE_OFFSET, x]
        centre_contrast = 0
        for offset in range(-GRID_LINE_CENTRE_RADIUS, GRID_LINE_CENTRE_RADIUS + 1):
            centre = rgb[boundary_y + offset, x]
            centre_contrast = max(
                centre_contrast,
                min(_rgb_distance(centre, top), _rgb_distance(centre, bottom)),
            )
        transverse = centre_contrast * GRID_LINE_CENTRE_GAIN
        along = (
            _rgb_distance(
                rgb[boundary_y - GRID_LINE_SIDE_OFFSET, x - GRID_LINE_ALONG_OFFSET],
                rgb[boundary_y - GRID_LINE_SIDE_OFFSET, x + GRID_LINE_ALONG_OFFSET],
            ) +
            _rgb_distance(
                rgb[boundary_y + GRID_LINE_SIDE_OFFSET, x - GRID_LINE_ALONG_OFFSET],
                rgb[boundary_y + GRID_LINE_SIDE_OFFSET, x + GRID_LINE_ALONG_OFFSET],
            )
        ) // 2
        evidence.append(
            transverse >= GRID_LINE_MIN_CONTRAST and
            transverse >= along + GRID_LINE_MIN_PROMINENCE
        )
    return _reliable_line_evidence(evidence)


def _dominant_candidate_component(source: np.ndarray, top: int, left: int,
                                  height: int, width: int) -> np.ndarray:
    start_x = max(0, left * SAMPLES_PER_CELL - PERIMETER_COMPONENT_MARGIN)
    end_x = min(source.shape[1], (left + width) * SAMPLES_PER_CELL +
                PERIMETER_COMPONENT_MARGIN)
    start_y = max(0, top * SAMPLES_PER_CELL - PERIMETER_COMPONENT_MARGIN)
    end_y = min(source.shape[0], (top + height) * SAMPLES_PER_CELL +
                PERIMETER_COMPONENT_MARGIN)
    original = source[start_y:end_y, start_x:end_x]
    bridged = _dilate(original, PERIMETER_COMPONENT_RADIUS)
    labels = np.full(bridged.shape, -1, dtype=np.int32)
    inside_counts = []
    component = 0
    local_inside_x0 = left * SAMPLES_PER_CELL - start_x
    local_inside_x1 = (left + width) * SAMPLES_PER_CELL - start_x
    local_inside_y0 = top * SAMPLES_PER_CELL - start_y
    local_inside_y1 = (top + height) * SAMPLES_PER_CELL - start_y
    for seed_y, seed_x in zip(*np.nonzero(bridged)):
        if labels[seed_y, seed_x] >= 0:
            continue
        queue = deque([(int(seed_y), int(seed_x))])
        labels[seed_y, seed_x] = component
        inside_count = 0
        while queue:
            y, x = queue.popleft()
            if original[y, x] and local_inside_x0 <= x < local_inside_x1 and                     local_inside_y0 <= y < local_inside_y1:
                inside_count += 1
            for dy, dx in ((0, 1), (0, -1), (1, 0), (-1, 0)):
                yy, xx = y + dy, x + dx
                if 0 <= yy < bridged.shape[0] and 0 <= xx < bridged.shape[1] and                         bridged[yy, xx] and labels[yy, xx] < 0:
                    labels[yy, xx] = component
                    queue.append((yy, xx))
        inside_counts.append(inside_count)
        component += 1
    result = np.zeros_like(source, dtype=bool)
    if not inside_counts:
        return result
    dominant = int(np.argmax(inside_counts))
    result[start_y:end_y, start_x:end_x] = labels == dominant
    return result


def _internal_boundary_evidence(rgb: np.ndarray, crossing: np.ndarray,
                                top: int, left: int, height: int, width: int,
                                ratios: dict[tuple[int, int], float]) -> tuple[int, int, int, int, int]:
    total = crossed = reliable_gaps = unknown = 0
    visible_grid_lines = 0

    def classify(run: int, first: tuple[int, int], second: tuple[int, int],
                 grid_line_visible: bool) -> None:
        nonlocal total, crossed, reliable_gaps, unknown, visible_grid_lines
        total += 1
        if grid_line_visible:
            visible_grid_lines += 1
            reliable_gaps += 1
        elif run >= MIN_INTERNAL_CROSS_RUN:
            crossed += 1
        elif ratios.get(first, 0.0) >= RELIABLE_GAP_SIDE_RATIO and \
                ratios.get(second, 0.0) >= RELIABLE_GAP_SIDE_RATIO:
            reliable_gaps += 1
        else:
            unknown += 1

    for boundary_column in range(left + 1, left + width):
        x = boundary_column * SAMPLES_PER_CELL
        for row in range(top, top + height):
            values = []
            for y in range(row * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET,
                           (row + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET):
                has_left = bool(crossing[y, x - INTERNAL_SIDE_DEPTH:x].any())
                has_right = bool(crossing[y, x:x + INTERNAL_SIDE_DEPTH].any())
                has_bridge = bool(crossing[max(0, y - 1):y + 2, x - 1:x + 2].any())
                values.append(has_left and has_right and has_bridge)
            classify(_longest_run(values), (row, boundary_column - 1),
                     (row, boundary_column),
                     _visible_vertical_grid_line(rgb, x, row))
    for boundary_row in range(top + 1, top + height):
        y = boundary_row * SAMPLES_PER_CELL
        for column in range(left, left + width):
            values = []
            for x in range(column * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET,
                           (column + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET):
                has_top = bool(crossing[y - INTERNAL_SIDE_DEPTH:y, x].any())
                has_bottom = bool(crossing[y:y + INTERNAL_SIDE_DEPTH, x].any())
                has_bridge = bool(crossing[y - 1:y + 2, max(0, x - 1):x + 2].any())
                values.append(has_top and has_bottom and has_bridge)
            classify(_longest_run(values), (boundary_row - 1, column),
                     (boundary_row, column),
                     _visible_horizontal_grid_line(rgb, y, column))
    return total, crossed, reliable_gaps, unknown, visible_grid_lines


def _perimeter_evidence(rgb: np.ndarray, mask: np.ndarray, top: int, left: int,
                        height: int, width: int) -> tuple[int, int, int, int]:
    total = touched = crossed = confirmed_grid_lines = 0

    def add(inside_values: list[bool], cross_values: list[bool], has_outside: bool,
            grid_line_visible: bool) -> None:
        nonlocal total, touched, crossed, confirmed_grid_lines
        total += 1
        if _longest_run(inside_values) >= MIN_PERIMETER_TOUCH_RUN:
            touched += 1
        if has_outside and grid_line_visible:
            confirmed_grid_lines += 1
        if has_outside and not grid_line_visible and                 _longest_run(cross_values) >= MIN_PERIMETER_CROSS_RUN:
            crossed += 1

    for column in range(left, left + width):
        x_range = range(column * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET,
                        (column + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET)
        for boundary_y, outside_above, has_outside in (
            (top * SAMPLES_PER_CELL, True, top > 0),
            ((top + height) * SAMPLES_PER_CELL, False, top + height < BOARD_ROWS),
        ):
            inside_values, cross_values = [], []
            for x in x_range:
                inside = bool(mask[boundary_y:boundary_y + INTERNAL_SIDE_DEPTH, x].any()) \
                    if outside_above else bool(mask[boundary_y - INTERNAL_SIDE_DEPTH:boundary_y, x].any())
                outside = False if not has_outside else (
                    bool(mask[boundary_y - INTERNAL_SIDE_DEPTH:boundary_y, x].any())
                    if outside_above else bool(mask[boundary_y:boundary_y + INTERNAL_SIDE_DEPTH, x].any())
                )
                # Strong outside crossing requires foreground on the grid-line sample itself.
                bridge = bool(mask[boundary_y, x]) if boundary_y < mask.shape[0] else False
                inside_values.append(inside and bridge)
                cross_values.append(inside and outside and bridge)
            add(inside_values, cross_values, has_outside,
                has_outside and _visible_horizontal_grid_line(rgb, boundary_y, column))
    for row in range(top, top + height):
        y_range = range(row * SAMPLES_PER_CELL + INTERNAL_SEGMENT_INSET,
                        (row + 1) * SAMPLES_PER_CELL - INTERNAL_SEGMENT_INSET)
        for boundary_x, outside_left, has_outside in (
            (left * SAMPLES_PER_CELL, True, left > 0),
            ((left + width) * SAMPLES_PER_CELL, False, left + width < BOARD_COLUMNS),
        ):
            inside_values, cross_values = [], []
            for y in y_range:
                inside = bool(mask[y, boundary_x:boundary_x + INTERNAL_SIDE_DEPTH].any()) \
                    if outside_left else bool(mask[y, boundary_x - INTERNAL_SIDE_DEPTH:boundary_x].any())
                outside = False if not has_outside else (
                    bool(mask[y, boundary_x - INTERNAL_SIDE_DEPTH:boundary_x].any())
                    if outside_left else bool(mask[y, boundary_x:boundary_x + INTERNAL_SIDE_DEPTH].any())
                )
                bridge = bool(mask[y, boundary_x]) if boundary_x < mask.shape[1] else False
                inside_values.append(inside and bridge)
                cross_values.append(inside and outside and bridge)
            add(inside_values, cross_values, has_outside,
                has_outside and _visible_vertical_grid_line(rgb, boundary_x, row))
    return total, touched, crossed, confirmed_grid_lines


def _geometric_mean(*terms: tuple[float, float]) -> float:
    return math.exp(sum(weight * math.log(max(SOFT_FLOOR, min(1.0, value)))
                        for value, weight in terms))


def _select_non_overlapping(candidates: list[dict]) -> list[dict]:
    states: dict[int, tuple[float, list[dict]]] = {0: (0.0, [])}
    # Internal unit segments are a hard gate before selection. After that gate, a mild
    # super-linear area term keeps one coherent silhouette from being outvoted by a tiling
    # of its own valid sub-rectangles.
    def candidate_utility(item: dict) -> float:
        return item["score"] * len(item["cells"]) ** SELECTION_AREA_EXPONENT

    for candidate in sorted(candidates, key=candidate_utility, reverse=True):
        mask = 0
        for label in candidate["cells"]:
            column, row = ord(label[0]) - 65, int(label[1:]) - 1
            mask |= 1 << (row * BOARD_COLUMNS + column)
        additions = []
        for occupied, (utility, chosen) in list(states.items()):
            if occupied & mask:
                continue
            additions.append((occupied | mask,
                              utility + candidate_utility(candidate),
                              chosen + [candidate]))
        for occupied, utility, chosen in additions:
            previous = states.get(occupied)
            if previous is None or utility > previous[0]:
                states[occupied] = (utility, chosen)
        if len(states) > SELECTION_BEAM_WIDTH:
            states = dict(sorted(states.items(), key=lambda item: item[1][0], reverse=True)
                          [:SELECTION_BEAM_WIDTH])
    return max(states.values(), key=lambda item: item[0])[1]


def _score_candidate(strict, expanded, third, crossing, rgb, top, left, height, width) -> dict:
    cells = [(row, column) for row in range(top, top + height)
             for column in range(left, left + width)]
    strict_ratios = [_cell_ratio(strict, *cell) for cell in cells]
    expanded_ratios = [_cell_ratio(expanded, *cell) for cell in cells]
    third_ratios = [_cell_ratio(third, *cell) for cell in cells]
    mean_strict = float(np.mean(strict_ratios))
    mean_expanded = float(np.mean(expanded_ratios))
    minimum_expanded = min(expanded_ratios)
    maximum_third = max(third_ratios)
    mean_third = float(np.mean(third_ratios))
    connected_ratio, touched_cells = _connected_evidence(expanded, top, left, height, width)
    outer_ring = _outer_ring_ratio(expanded, top, left, height, width)
    strict_touched = sum(value >= MIN_STRICT_RATIO_PER_TOUCHED_CELL for value in strict_ratios)
    supported = [cell for cell, ratio in zip(cells, expanded_ratios)
                 if ratio >= MIN_EXPANDED_RATIO_PER_CELL]
    row_coverage = len({row for row, _ in supported}) / height
    column_coverage = len({column for _, column in supported}) / width
    total_segments, crossed_segments, reliable_gaps, unknown_segments, \
        visible_grid_lines = _internal_boundary_evidence(
            rgb, crossing, top, left, height, width, dict(zip(cells, expanded_ratios))
        )
    perimeter_component = _dominant_candidate_component(
        expanded, top, left, height, width
    )
    perimeter_segments, touched_perimeter, crossed_outside, confirmed_grid_lines = \
        _perimeter_evidence(rgb, perimeter_component, top, left, height, width)
    strict_strength = min(1.0, mean_strict / TARGET_STRICT_RATIO)
    expanded_strength = min(1.0, mean_expanded / TARGET_EXPANDED_RATIO)
    touched_strength = touched_cells / len(cells)
    third_strength = max(0.0, min(1.0, 1.0 - mean_third / MAX_THIRD_COLOUR_RATIO))
    outer_strength = max(0.0, min(1.0, 1.0 - outer_ring / OUTER_RING_HARD_LIMIT))
    coverage_strength = (row_coverage + column_coverage) * 0.5
    line_strength = crossed_segments / max(1, total_segments)
    structure_score = min(line_strength, touched_strength, coverage_strength)
    negative_evidence = max(reliable_gaps / max(1, total_segments),
                            unknown_segments / max(1, total_segments) * UNKNOWN_NEGATIVE_WEIGHT)
    soft_score = _geometric_mean(
        (strict_strength, .28), (expanded_strength, .18),
        (min(1.0, connected_ratio), .18), (third_strength, .18),
        (outer_strength, .18),
    )
    perimeter_touch_rate = touched_perimeter / max(1, perimeter_segments)
    perimeter_cross_rate = crossed_outside / max(1, perimeter_segments)
    perimeter_grid_rate = confirmed_grid_lines / max(1, perimeter_segments)
    perimeter_factor = min(
        MAX_PERIMETER_FACTOR,
        max(0.0, 1.0 - PERIMETER_TOUCH_WEIGHT * perimeter_touch_rate) *
        max(0.0, 1.0 - PERIMETER_CROSS_WEIGHT * perimeter_cross_rate) *
        (1.0 + PERIMETER_GRID_LINE_BONUS * perimeter_grid_rate),
    )
    score = min(
        1.0,
        structure_score ** 2 * soft_score * perimeter_factor *
        (1.0 - negative_evidence) ** 3,
    )
    if mean_strict < MIN_MEAN_STRICT_RATIO:
        rejection = "严格暗灰核心不足"
    elif mean_expanded < MIN_MEAN_EXPANDED_RATIO:
        rejection = "扩张暗灰占比不足"
    elif minimum_expanded < MIN_EXPANDED_RATIO_PER_CELL:
        rejection = "至少一格没有暗灰支持"
    elif strict_touched < min(2, len(cells)):
        rejection = "严格暗灰未跨至少两格"
    elif row_coverage < 1.0 or column_coverage < 1.0:
        rejection = "暗灰没有覆盖物品的全部行列"
    elif mean_third > MAX_THIRD_COLOUR_RATIO:
        rejection = "包络整体存在过多第三类深色"
    elif visible_grid_lines:
        rejection = f"内部仍检出{visible_grid_lines}段实际网格线"
    elif reliable_gaps:
        rejection = f"内部线段存在{reliable_gaps}段可靠断裂"
    elif unknown_segments:
        rejection = f"内部线段有{unknown_segments}段未确认剪影跨越"
    elif connected_ratio < MIN_CONNECTED_DARK_RATIO:
        rejection = "暗灰主体连通度不足"
    elif touched_cells < len(cells):
        rejection = "最大暗灰主体未触及全部格"
    elif outer_ring > OUTER_RING_HARD_LIMIT:
        rejection = "外围环带暗色过多"
    elif score < MIN_ACCEPT_SCORE:
        rejection = "联合分不足"
    else:
        rejection = ""
    labels = [f"{chr(65 + column)}{row + 1}" for row, column in cells]
    return {
        "cells": labels, "rows": height, "columns": width,
        "mean_dark_ratio": mean_expanded, "mean_strict_dark_ratio": mean_strict,
        "minimum_expanded_dark_ratio": minimum_expanded,
        "maximum_third_colour_ratio": maximum_third,
        "mean_third_colour_ratio": mean_third,
        "connected_dark_ratio": connected_ratio, "touched_cells": touched_cells,
        "outer_ring_dark_ratio": outer_ring, "prior_open_evidence_cells": 0,
        "cell_expanded_ratios": expanded_ratios,
        "internal_segment_count": total_segments,
        "crossed_internal_segments": crossed_segments,
        "reliable_gap_segments": reliable_gaps,
        "unknown_internal_segments": unknown_segments,
        "structure_score": structure_score, "soft_score": soft_score,
        "visible_internal_grid_segments": visible_grid_lines,
        "confirmed_perimeter_grid_segments": confirmed_grid_lines,
        "negative_evidence": negative_evidence,
        "perimeter_segment_count": perimeter_segments,
        "touched_perimeter_segments": touched_perimeter,
        "crossed_outside_segments": crossed_outside,
        "score": score, "accepted": False, "rejection_reason": rejection,
    }


def _encode_rows(mask: np.ndarray) -> list[str]:
    encoded = []
    for row in mask:
        ranges = []
        x = 0
        while x < len(row):
            if not row[x]:
                x += 1
                continue
            start = x
            while x + 1 < len(row) and row[x + 1]:
                x += 1
            ranges.append(str(start) if start == x else f"{start}-{x}")
            x += 1
        encoded.append(",".join(ranges))
    return encoded
