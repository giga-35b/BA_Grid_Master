from __future__ import annotations

import argparse
import json
from pathlib import Path

from PIL import Image

from .pipeline import OfflineRecognizer, flat_overlay_name


def main() -> int:
    parser = argparse.ArgumentParser(description="Run focused offline-recognizer smoke cases")
    parser.add_argument("--manifest", default="offline_recognizer/smoke_cases.json")
    parser.add_argument("--out", default="outputs/offline-recognizer/smoke")
    parser.add_argument("--case", help="Run only one named case")
    args = parser.parse_args()

    manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    if args.case:
        manifest = [case for case in manifest if case["name"] == args.case]
        if not manifest:
            raise SystemExit(f"Unknown smoke case: {args.case}")

    output = Path(args.out)
    output.mkdir(parents=True, exist_ok=True)
    recognizer = OfflineRecognizer()
    rows = []
    for case in manifest:
        result = recognizer.analyze(case["image"])
        with Image.open(case["image"]) as source:
            recognizer.write_outputs(source.convert("RGB"), result, output / "annotated", flat_overlay_name(case["image"]), False)
        actual = [card.remaining_count for card in result.cards]
        expected = case.get("expected_counts")
        actual_silhouettes = [sorted(item.cells) for item in result.silhouettes]
        required_silhouettes = [sorted(item) for item in case.get("required_silhouettes", [])]
        expected_silhouettes = case.get("expected_silhouettes")
        count_passed = expected is None or actual == expected
        required_passed = all(item in actual_silhouettes for item in required_silhouettes)
        silhouette_passed = expected_silhouettes is None or sorted(actual_silhouettes) == sorted(sorted(item) for item in expected_silhouettes)
        passed = result.board is not None and count_passed and required_passed and silhouette_passed
        rows.append({
            "name": case["name"],
            "image": case["image"],
            "expected_counts": expected,
            "actual_counts": actual,
            "required_silhouettes": required_silhouettes,
            "expected_silhouettes": expected_silhouettes,
            "actual_silhouettes": actual_silhouettes,
            "passed": passed,
            "elapsed_ms": result.elapsed_ms,
        })
        print(f"{case['name']}: counts={actual} silhouettes={actual_silhouettes} {'PASS' if passed else 'FAIL'}")
    summary = {"passed": sum(row["passed"] for row in rows), "total": len(rows), "cases": rows}
    (output / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0 if summary["passed"] == summary["total"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
