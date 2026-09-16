from __future__ import annotations

from pathlib import Path

import numpy as np
from PIL import Image

from .silhouette_priority import recover_local_geometry_silhouettes


def _record(source: Path) -> dict:
    return {
        "source": str(source),
        "board": {
            "region": {"left": 0, "top": 0, "right": 216, "bottom": 120},
            "rows": 5,
            "columns": 9,
        },
        "cards": [
            {"shape": {"rows": 2, "columns": 3}},
            {"shape": {"rows": 1, "columns": 3}},
            {"shape": {"rows": 1, "columns": 2}},
        ],
    }


def test_local_geometry_fallback_recovers_whole_silhouette(tmp_path: Path) -> None:
    pixels = np.full((120, 216, 3), 220, dtype=np.uint8)
    pixels[31:64, 78:137] = (92, 96, 94)
    source = tmp_path / "silhouette.png"
    Image.fromarray(pixels, "RGB").save(source)

    result = recover_local_geometry_silhouettes(_record(source))

    expected = {f"{column}{row}" for row in (2, 3) for column in ("D", "E", "F")}
    assert result["debug_mask"]["scanned_shapes"] == ["3x2", "2x3", "3x1", "1x3", "2x1", "1x2"]
    assert any(set(candidate["cells"]) == expected for candidate in result["candidates"])


def test_local_geometry_fallback_rejects_uniform_background(tmp_path: Path) -> None:
    source = tmp_path / "background.png"
    Image.fromarray(np.full((120, 216, 3), 220, dtype=np.uint8), "RGB").save(source)

    result = recover_local_geometry_silhouettes(_record(source))

    assert result["candidates"] == []


def test_internal_grid_segments_keep_adjacent_vertical_silhouettes_separate(
    tmp_path: Path,
) -> None:
    pixels = np.full((120, 216, 3), 220, dtype=np.uint8)
    # Two independent 1x3 bodies cross their own horizontal cell boundaries, but leave the
    # three unit segments on the vertical boundary between them visible.
    pixels[27:93, 4:20] = (92, 96, 94)
    pixels[27:93, 28:44] = (88, 94, 91)
    source = tmp_path / "adjacent.png"
    Image.fromarray(pixels, "RGB").save(source)

    result = recover_local_geometry_silhouettes(_record(source))
    accepted = {tuple(candidate["cells"]) for candidate in result["candidates"]}

    assert ("A2", "A3", "A4") in accepted
    assert ("B2", "B3", "B4") in accepted
    assert ("A2", "B2", "A3", "B3", "A4", "B4") not in accepted
    merged = next(
        candidate for candidate in result["proposals"]
        if set(candidate["cells"]) == {"A2", "B2", "A3", "B3", "A4", "B4"}
    )
    assert merged["reliable_gap_segments"] == 3
    assert "内部线段" in merged["rejection_reason"]


def test_visible_grid_line_rejects_oversized_candidate_and_seals_perimeter(
    tmp_path: Path,
) -> None:
    pixels = np.full((120, 216, 3), 220, dtype=np.uint8)
    pixels[8:16, 4:68] = (92, 96, 94)
    pixels[8:16, 76:92] = (92, 96, 94)
    pixels[3:21, 71:74] = (24, 30, 36)
    source = tmp_path / "visible-line.png"
    Image.fromarray(pixels, "RGB").save(source)
    record = _record(source)
    record["cards"] = [
        {"shape": {"rows": 1, "columns": 4}},
        {"shape": {"rows": 1, "columns": 3}},
        {"shape": {"rows": 1, "columns": 2}},
    ]

    result = recover_local_geometry_silhouettes(record)
    accepted = next(
        candidate for candidate in result["candidates"]
        if set(candidate["cells"]) == {"A1", "B1", "C1"}
    )
    rejected = next(
        candidate for candidate in result["proposals"]
        if set(candidate["cells"]) == {"A1", "B1", "C1", "D1"}
    )

    assert accepted["confirmed_perimeter_grid_segments"] > 0
    assert accepted["crossed_outside_segments"] == 0
    assert rejected["visible_internal_grid_segments"] > 0
    assert "实际网格线" in rejected["rejection_reason"]


def test_background_relative_foreground_keeps_weak_tinted_endpoint(
    tmp_path: Path,
) -> None:
    pixels = np.full((120, 216, 3), (224, 218, 210), dtype=np.uint8)
    # The brown endpoint is too chromatic for the relaxed neutral-grey rule, while the rest
    # remains a strict core. The local-background channel must keep the whole 4x1 body.
    pixels[53:67, 76:103] = (170, 116, 82)
    pixels[53:67, 103:164] = (92, 96, 94)
    source = tmp_path / "relative-endpoint.png"
    Image.fromarray(pixels, "RGB").save(source)

    record = _record(source)
    record["cards"][0]["shape"] = {"rows": 1, "columns": 4}
    result = recover_local_geometry_silhouettes(record)

    expected = {"D3", "E3", "F3", "G3"}
    candidate = next(item for item in result["candidates"] if set(item["cells"]) == expected)
    assert candidate["crossed_internal_segments"] == 3
    assert candidate["internal_segment_count"] == 3
    assert candidate["minimum_expanded_dark_ratio"] > 0.0
