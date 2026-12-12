#!/usr/bin/env python3
"""Evaluate OS 4 display captures. Missing evidence cannot pass a check."""
import argparse
import csv
from math import isfinite
from dataclasses import dataclass
from pathlib import Path
import re
from statistics import mean, stdev


@dataclass(frozen=True)
class Check:
    name: str
    passed: bool
    detail: str


def match_numbers(pattern, text, convert=int):
    return [convert(value) for value in re.findall(pattern, text, re.MULTILINE)]


def check_hardware_capture(text, expected_dbv):
    stages = re.findall(r"^=== (\d+)% ===\n(.*?)(?=^=== |\Z)", text, re.MULTILINE | re.DOTALL)
    checks = [Check("order", [stage for stage, _ in stages] == ["0", "10", "30", "60", "0"],
                    "0 → 10 → 30 → 60 → 0")]
    pcc = []
    for index, (level, body) in enumerate(stages, start=1):
        title = f"stage {index}, opacity {level}%"
        dbv = match_numbers(r"^DBV: (\d+)\s*$", body)
        matrices = re.findall(r"CRTC 203 SDE_DSPP_PCC_V4=\S+ size=144 data=([a-f0-9]{288})\b", body)
        pcc.extend(matrices)
        client = re.findall(r"\busesClientComposition=(\w+)", body)
        device = re.findall(r"\busesDeviceComposition=(\w+)", body)
        dim = re.findall(r"hwc: layer=\S+ composition=SOLID_COLOR \(3\)", body)
        alpha = match_numbers(r"composition: SOLID_COLOR/SOLID_COLOR alpha: (\d+)", body)
        matrix = re.findall(r"colorTransformMatrix=(\[\[.*?\]\])", body)
        values = match_numbers(r"-?\d+(?:\.\d+)?", matrix[0], float) if len(matrix) == 1 else []
        identity = [1.0 if i % 5 == 0 else 0.0 for i in range(16)]
        levels = re.findall(r"\bmReadingModeType=(\d+)\b", body)
        eye_care = ("mReadingModeEnabled=true" in body and levels == ["2"]
                    and "mForceDisableEyeCare=false" in body)
        expected_alpha = int(level) * 255 / 100
        solid_color = (not dim and not alpha) if level == "0" else (
            len(dim) == len(alpha) == 1 and abs(alpha[0] - expected_alpha) <= 1)
        checks.extend([
            Check(f"{title}: DBV", dbv == [expected_dbv] * 2, str(dbv)),
            Check(f"{title}: PCC readable", len(matrices) == 2 and body.count("CRTC 203 ACTIVE=1") == 2,
                  f"{len(matrices)} snapshots"),
            Check(f"{title}: hardware composition", client == ["false"] and device == ["true"],
                  f"client={client}, device={device}"),
            Check(f"{title}: expected shade", solid_color, f"HWC alpha={alpha}"),
            Check(f"{title}: no global transform", values == identity, "identity matrix required"),
            Check(f"{title}: rhythmic eye care", eye_care, "enabled, mode 2, not forced off"),
        ])
    checks.append(Check("PCC unchanged", len(pcc) == 10 and len(set(pcc)) == 1,
                        f"{len(pcc)} snapshots, {len(set(pcc))} distinct"))
    return checks


def check_restore_capture(text, state):
    sections = dict(re.findall(r"^(Baseline|During|After)\n(.*?)(?=^(?:Baseline|During|After)\n|\Z)",
                               text, re.MULTILINE | re.DOTALL))
    checks = [Check("restore: all phases", set(sections) == {"Baseline", "During", "After"},
                    ", ".join(sections))]
    for phase, reason in (("Baseline", "automatic"), ("During", "temporary"), ("After", "automatic")):
        body = sections.get(phase, "")
        reasons = re.findall(r"^\s*mBrightnessReason=([a-z_]+)", body, re.MULTILINE)
        mode = match_numbers(r"^mode (\d+)\s*$", body)
        checks.append(Check(f"restore: {phase} reason and mode", reasons == [reason] and mode == [1],
                            f"reason={reasons}, mode={mode}"))
    adjustments = [re.findall(r"^adjustment (-?\d+(?:\.\d+)?)\s*$", sections.get(phase, ""), re.MULTILINE)
                   for phase in ("Baseline", "During", "After")]
    checks.append(Check("restore: preserved automatic adjustment",
                        all(len(value) == 1 for value in adjustments) and len(set(map(tuple, adjustments))) == 1,
                        str(adjustments)))
    # Auto brightness can legitimately recalibrate for the current light. We check for
    # native ownership, and optionally exact settled DBV when the scene is held constant.
    if state is not None:
        before = match_numbers(r"^DBV (\d+)\s*$", sections.get("Baseline", ""))
        after = match_numbers(r"^DBV (\d+)\s*$", state)
        checks.append(Check("restore: settled DBV", len(before) == 1 and before == after,
                            f"before={before}, after={after}"))
        checks.append(Check("restore: shade removed", "shade absent" in state, "explicit exit observation"))
    return checks


def check_optical_csv(source, tolerance):
    """Use repeated, paired XYZ measurements taken at identical physical DBV."""
    rows = list(csv.DictReader(source))
    if not rows or not {"method", "cycle", "patch", "dbv", "x", "y", "z"} <= rows[0].keys():
        return [Check("optical data", False, "expected method,cycle,patch,dbv,x,y,z")]
    samples = {}
    for row in rows:
        method, patch = row["method"], row["patch"]
        dbv = int(row["dbv"])
        xyz = tuple(float(row[axis]) for axis in ("x", "y", "z"))
        if method not in {"matrix", "layer"} or any(not isfinite(v) or v < 0 for v in xyz):
            return [Check("optical data", False, "invalid method or XYZ")]
        cycle = row["cycle"]
        key = (method, patch)
        if cycle in samples.setdefault(key, {}):
            return [Check("optical data", False, "duplicate method, cycle and patch")]
        samples[key][cycle] = (dbv, xyz)
    dbvs = {sample[0] for group in samples.values() for sample in group.values()}
    patches = sorted({patch for _, patch in samples if patch.isdecimal()}, key=int)
    cycles = set(samples.get(("matrix", "white"), {}))
    if (len(dbvs) != 1 or len(cycles) < 3 or len(patches) < 3
            or any(set(samples.get((method, patch), {})) != cycles
                   for method in ("matrix", "layer") for patch in ["white", *patches])):
        return [Check("optical data", False, "require identical DBV, at least three paired cycles and three dark levels")]

    def ys(method, patch):
        return [xyz[1] for _, xyz in samples[(method, patch)].values()]

    white = {method: mean(ys(method, "white")) for method in ("matrix", "layer")}
    relative = abs(white["layer"] / white["matrix"] - 1) if white["matrix"] else float("inf")
    checks = [Check("optical: matched white", relative <= tolerance,
                    f"matrix={white['matrix']:.4f}, layer={white['layer']:.4f}, error={relative:.2%}")]

    def separable(method, left, right):
        low, high = ys(method, left), ys(method, right)
        # Compare against measured repeatability, not digital pixel values.
        return mean(high) - mean(low) > 3 * max(stdev(low), stdev(high))

    resolved = [(left, right) for left, right in zip(patches, patches[1:]) if separable("matrix", left, right)]
    lost = [(left, right) for left, right in resolved if not separable("layer", left, right)]
    checks.append(Check("optical: useful baseline", len(resolved) >= 2, f"{len(resolved)} dark pairs resolved"))
    checks.append(Check("optical: resolved dark pairs preserved", bool(resolved) and not lost, f"lost={lost}"))

    def uv(method):
        values = list(samples[(method, "white")].values())
        x, y, z = (mean(xyz[i] for _, xyz in values) for i in range(3))
        den = x + 15 * y + 3 * z
        return (4 * x / den, 9 * y / den) if den else (float("nan"), float("nan"))

    checks.append(Check("optical: chromaticity measured", all(isfinite(v) for m in ("matrix", "layer") for v in uv(m)),
                        f"white u′v′ matrix={uv('matrix')}, layer={uv('layer')}"))
    return checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hwc", type=Path)
    parser.add_argument("--dbv", type=int, default=435)
    parser.add_argument("--restore", type=Path)
    parser.add_argument("--settled", type=Path)
    parser.add_argument("--optical", type=Path)
    parser.add_argument("--white-tolerance", type=float, default=0.02)
    args = parser.parse_args()
    checks = []
    if args.hwc:
        checks.extend(check_hardware_capture(args.hwc.read_text(), args.dbv))
    if args.restore:
        checks.extend(check_restore_capture(args.restore.read_text(), args.settled.read_text() if args.settled else None))
    if args.optical:
        with args.optical.open(newline="") as source:
            checks.extend(check_optical_csv(source, args.white_tolerance))
    if not checks:
        parser.error("provide at least one evidence input")
    for check in checks:
        print(f"{'PASS' if check.passed else 'FAIL'}  {check.name}  {check.detail}")
    if not args.optical:
        print("PENDING  Equal-luminance optical comparison")
    print("PENDING  Global layer allocation, HDR, lockscreen and AOD on a release build")
    return int(not all(check.passed for check in checks))


if __name__ == "__main__":
    raise SystemExit(main())
