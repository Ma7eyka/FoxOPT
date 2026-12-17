"""Summarise / compare benchmark reports written by the mod.

Usage: python tools/bench_summary.py run-bench/vulkanneoforge/bench/*.json
Each file becomes one column; the first file is the reference for the delta column.
"""
import json
import sys

FRAME_KEYS = ["avgFps", "frameMsAvg", "frameMsP50", "frameMsP95", "frameMsP99", "frameMsP999", "frameMsMax", "framesOver33ms"]
COUNTERS = ["BARRIERS_EMITTED", "BARRIERS_ELIDED", "PIPELINE_BINDS", "PIPELINE_BINDS_SKIPPED", "DESCRIPTOR_PUSHES",
            "DESCRIPTOR_WRITES", "UNIFORM_SETS_SKIPPED", "VERTEX_BINDS_SKIPPED", "TEXEL_VIEWS_CREATED", "TEXEL_VIEW_CACHE_HITS",
            "DRAWS", "UPLOAD_COPIES", "TERRAIN_UPLOAD_NANOS", "TRANSFER_SUBMITS", "TRANSFER_COPIES"]
TOTALS = ["VK_PIPELINES_CREATED", "PIPELINE_CREATE_NANOS", "SPIRV_COMPILES", "SPIRV_COMPILE_NANOS", "SPIRV_CACHE_HITS"]


def fmt(v):
    if isinstance(v, float):
        return f"{v:,.3f}"
    return f"{v:,}" if isinstance(v, int) else str(v)


def main(paths):
    reports = [json.load(open(p, encoding="utf-8")) for p in paths]
    labels = [r["label"] for r in reports]
    rows = [("startupToTitleMs", [r["startupToTitleMs"] for r in reports]), ("worldLoadMs", [r["worldLoadMs"] for r in reports])]
    for key in TOTALS:
        rows.append((key, [r["totals"].get(key, 0) for r in reports]))
    for seg in ("static", "flight"):
        for key in FRAME_KEYS:
            rows.append((f"{seg}.{key}", [r["segments"][seg][key] for r in reports]))
        for key in COUNTERS:
            vals = [r["segments"][seg]["countersPerFrame"].get(key, 0) for r in reports]
            if any(vals):
                rows.append((f"{seg}.{key}/frame", vals))
    width = max(len(n) for n, _ in rows)
    print("metric".ljust(width), *(l[:16].rjust(16) for l in labels), "delta%".rjust(9))
    for name, vals in rows:
        delta = ""
        if len(vals) > 1 and isinstance(vals[0], (int, float)) and vals[0]:
            delta = f"{(vals[-1] - vals[0]) / vals[0] * 100:+.1f}"
        print(name.ljust(width), *(fmt(v).rjust(16) for v in vals), delta.rjust(9))


if __name__ == "__main__":
    main(sys.argv[1:])
