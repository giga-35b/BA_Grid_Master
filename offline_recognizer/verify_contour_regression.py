"""Check named regressions in exported results; never use these expectations in recognition."""
from __future__ import annotations
import argparse
import json
from pathlib import Path


def rectangle(start: str, end: str) -> frozenset[str]:
    return frozenset(f"{chr(c)}{r}" for c in range(ord(start[0]), ord(end[0]) + 1)
                     for r in range(int(start[1:]), int(end[1:]) + 1))


def check(root: Path) -> dict:
    assertions = []
    totals = {}
    for mode in ("preset", "fallback"):
        records = json.loads((root / mode / "results.json").read_text(encoding="utf-8"))
        samples = {Path(r["source"]).stem: r for r in records}
        baseline_path = root.parent / ("preset-alpha-core-full-final-20260915" if mode == "preset"
                                       else "live-guided-fallback-full-20260915") / "results.json"
        if baseline_path.exists():
            for old in json.loads(baseline_path.read_text(encoding="utf-8")):
                name = Path(old["source"]).stem
                new = samples[name]
                old_s = {frozenset(c["cells"]) for c in old.get("offline_silhouette_recovery", {}).get("candidates", [])}
                new_s = {frozenset(c["cells"]) for c in new.get("offline_silhouette_recovery", {}).get("candidates", [])}
                assertions.append({"mode": mode, "sample": name, "check": "generic silhouettes unchanged",
                                   "passed": old_s == new_s})
                if mode == "preset":
                    old_f = {(c["item_name"], frozenset(c["cells"])) for c in old.get("offline_preset_board_match", {}).get("accepted", []) if c["phase"] == "FRAGMENT"}
                    new_f = {(c["item_name"], frozenset(c["cells"])) for c in new.get("offline_preset_board_match", {}).get("accepted", []) if c["phase"] == "FRAGMENT"}
                    assertions.append({"mode": mode, "sample": name, "check": "baseline preset footprints retained",
                                       "passed": old_f <= new_f})
                else:
                    def local_frames(record):
                        return [(frozenset(o["local_match"]["candidates"][0]["cells"]),
                                 frozenset(o["possible_item_indices"]))
                                for o in record.get("objects", []) if o["phase"] == "LIT"
                                and (o.get("local_match") or {}).get("accepted")]
                    old_frames, new_frames = local_frames(old), local_frames(new)
                    retained = all(any(box == next_box and bool(next_ids) and next_ids <= ids
                                       for next_box, next_ids in new_frames) for box, ids in old_frames)
                    assertions.append({"mode": mode, "sample": name,
                                       "check": "baseline fallback footprints retained; identities only narrowed",
                                       "passed": retained})
        totals[mode] = {"inputs": len(records), "detected": sum(bool(r.get("detected")) for r in records),
                        "matcher_executed": sum(bool(r.get("offline_preset_board_match")) for r in records)}
        for name, cell in (("0313", "B1"), ("0314", "G4"), ("0315", "G4")):
            r = samples[f"sample{name}_origin1"]
            state = next(c["state"] for c in r["cells"] if c["column"] == ord(cell[0]) - 65
                         and c["row"] == int(cell[1:]) - 1)
            assertions.append({"mode": mode, "sample": name, "check": f"{cell}=OPEN_EMPTY",
                               "passed": state == "OPEN_EMPTY", "actual": state})
        targets = (("0408", "C3", "E5"), ("0420", "C3", "E5")) if mode == "preset" else (
            ("0201", "A3", "D4"), ("0202", "A3", "D4"),
            ("0204", "F4", "H5"), ("0205", "F4", "H5"))
        for name, start, end in targets:
            r = samples[f"sample{name}_origin1"]
            footprints = {frozenset(c["cells"]) for c in r.get("offline_preset_board_match", {}).get("accepted", [])
                          if c["phase"] == "FRAGMENT"}
            if mode == "fallback":
                for obj in r.get("objects", []):
                    if obj["phase"] != "LIT":
                        continue
                    local = obj.get("local_match") or {}
                    if local.get("accepted"):
                        footprints.add(frozenset(local["candidates"][0]["cells"]))
                    if obj.get("estimated_footprint"):
                        footprints.add(frozenset(obj["estimated_footprint"]))
            assertions.append({"mode": mode, "sample": name, "check": f"{start}:{end}",
                               "passed": rectangle(start, end) in footprints})
        for name, cell in (("0303", "D3"), ("0304", "D3"), ("0305", "D3"), ("0306", "D3"), ("0311", "I4")):
            r = samples[f"sample{name}_origin1"]
            observed = {cell for c in r.get("offline_preset_board_match", {}).get("accepted", [])
                        if c["phase"] == "FRAGMENT" for cell in c["observed_cells"]}
            assertions.append({"mode": mode, "sample": name, "check": f"background {cell} not matched",
                               "passed": cell not in observed})
    report = {"totals": totals, "assertions": assertions, "passed": all(a["passed"] for a in assertions)}
    (root / "regression-checks.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("output_root", type=Path)
    result = check(parser.parse_args().output_root)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    raise SystemExit(0 if result["passed"] else 1)
