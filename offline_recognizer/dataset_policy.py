from __future__ import annotations

import re
from pathlib import Path


# Files kept under dataset/ as UI references but excluded from recognition runs.
EXCLUDED_DATASET_SAMPLES = frozenset({
    "selection_states/selection_only_3_cells.jpg",
    "selection_states/selection_only_4_cells.jpg",
})

# Images retained for board/no-board regression but without a meaningful silhouette target.
SILHOUETTE_EVALUATION_NOT_APPLICABLE = frozenset({
    "202608292110_1st_round/Screenshot_2026-08-29-21-11-21-376_com.YostarJP..jpg",
})


def is_excluded_dataset_sample(path: Path, root: Path) -> bool:
    # A sibling *_origin image is the CV input; *_marked is only human truth.
    if re.search(r"_marked\d*$", path.stem, re.IGNORECASE):
        return True
    try:
        relative = path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return False
    return relative in EXCLUDED_DATASET_SAMPLES


def dataset_images(root: Path, suffixes: set[str]) -> list[Path]:
    return sorted(
        path for path in root.rglob("*")
        if path.suffix.lower() in suffixes and not is_excluded_dataset_sample(path, root)
    )

def silhouette_evaluation_is_applicable(path: Path, root: Path) -> bool:
    try:
        relative = path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return True
    return relative not in SILHOUETTE_EVALUATION_NOT_APPLICABLE
