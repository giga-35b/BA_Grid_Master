from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
STAGES = {
    "frame_and_viewport": [
        "app/src/main/java/com/bagridmaster/app/vision/FrameBlackBorderDetector.kt",
        "app/src/main/java/com/bagridmaster/app/vision/ActiveViewportDetector.kt",
    ],
    "board_location_and_tray": [
        "app/src/main/java/com/bagridmaster/app/vision/GameVisionDetector.kt",
        "app/src/main/java/com/bagridmaster/app/vision/BoardPhaseEvidence.kt",
        "app/src/main/java/com/bagridmaster/app/vision/InventoryRecognitionRecovery.kt",
    ],
    "card_finish_shape_and_crops": [
        "app/src/main/java/com/bagridmaster/app/vision/GameVisionDetector.kt",
        "app/src/main/java/com/bagridmaster/app/vision/FinishLabelDetector.kt",
        "app/src/main/java/com/bagridmaster/app/vision/FragmentPixels.kt",
    ],
    "cell_state_and_background": [
        "app/src/main/java/com/bagridmaster/app/vision/GameVisionDetector.kt",
        "app/src/main/java/com/bagridmaster/app/vision/BoardVisualModels.kt",
        "app/src/main/java/com/bagridmaster/app/vision/AdaptiveBoundaryContacts.kt",
        "app/src/main/java/com/bagridmaster/app/vision/FragmentPixels.kt",
    ],
    "whole_board_silhouette": [
        "app/src/main/java/com/bagridmaster/app/vision/WholeBoardSilhouetteMatcher.kt",
    ],
    "object_type_and_grouping": [
        "app/src/main/java/com/bagridmaster/app/vision/BoardObjectRecognizer.kt",
        "app/src/main/java/com/bagridmaster/app/vision/FragmentPixels.kt",
        "app/src/test/java/com/bagridmaster/app/vision/OfflineCellStateRefiner.kt",
        "app/src/test/java/com/bagridmaster/app/vision/OfflineSilhouettePriorityRecovery.kt",
    ],
    "template_and_placement": [
        "app/src/main/java/com/bagridmaster/app/vision/LocalTemplateMatcher.kt",
        "app/src/main/java/com/bagridmaster/app/vision/TemplatePreviewNormalizer.kt",
        "app/src/main/java/com/bagridmaster/app/vision/LegalObjectPlacements.kt",
        "app/src/main/java/com/bagridmaster/app/vision/SquarePlacementResolver.kt",
        "app/src/main/java/com/bagridmaster/app/vision/FragmentCompletionPlanner.kt",
        "app/src/test/java/com/bagridmaster/app/vision/OfflinePresetBoardMatcher.kt",
        "app/src/test/java/com/bagridmaster/app/vision/AppCvParityOracleTest.kt",
    ],
}
OCR_EXCEPTION = {
    "app": "MlKitInventoryCountRecognizer",
    "offline": "InventoryCountOcr desktop-template backend",
    "aligned": "card/count crop geometry and Finish-to-zero decision",
    "not_aligned": "text recognition engine and its confidence",
}
CONSTANT = re.compile(r"\b(?:private\s+|internal\s+)?const\s+val\s+(\w+)\s*=\s*([^\r\n]+)")


def build_manifest() -> dict:
    files: dict[str, dict] = {}
    for relative in sorted({path for paths in STAGES.values() for path in paths}):
        path = ROOT / relative
        payload = path.read_bytes()
        text = payload.decode("utf-8")
        files[relative] = {
            "sha256": hashlib.sha256(payload).hexdigest(),
            "constants": {name: value.strip() for name, value in CONSTANT.findall(text)},
        }
    combined = "\n".join(f"{path}:{entry['sha256']}" for path, entry in files.items())
    return {
        "schema": "app-cv-parity-source-v1",
        "guarantee": "The offline baseline compiles and executes these production Kotlin sources directly.",
        "combined_sha256": hashlib.sha256(combined.encode("utf-8")).hexdigest(),
        "stages": STAGES,
        "files": files,
        "known_backend_exception": OCR_EXCEPTION,
    }


def write_manifest(output: str | Path) -> dict:
    manifest = build_manifest()
    Path(output).write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    return manifest


if __name__ == "__main__":
    print(json.dumps(build_manifest(), ensure_ascii=False, indent=2))
