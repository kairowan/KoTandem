"""Compare matched release runs or check per-run latency and peak memory targets."""
import argparse
import json
import math
from pathlib import Path
from statistics import median

METRICS = ("requests_per_second", "p99_ms", "rss_after_kib", "ready_ms")
DIAGNOSTICS = ("socket_timing", "gc_timing", "profile_locks", "profile_commit_window", "event_loop_comparison", "rust_probe", "combined_profile_rename")
CONDITIONS = ("target", "storage", "variant", "workers", "client", "requests", "warmup_per_worker")


def measurements(rows):
    for row in rows:
        if any(field in row for field in DIAGNOSTICS):
            raise ValueError("Timing and lock diagnostics cannot be used for performance gates")
        yield row


def assess(rows, baseline):
    if baseline == "native":
        raise ValueError("Select a distinct baseline executable")
    runs = {"native": {}, baseline: {}}
    conditions = set()
    for row in measurements(rows):
        if row["backend"] not in runs:
            continue
        series = runs[row["backend"]]
        number = row["round"]
        if number in series or row["variant"] != "release":
            raise ValueError("Expected one release measurement per backend and round")
        for key in METRICS:
            value = row[key]
            if type(value) not in (float, int) or not math.isfinite(value) or value <= 0:
                raise ValueError(f"Missing or invalid measurement: {key}")
        conditions.add(tuple(row[key] for key in CONDITIONS) + (
            tuple(row.get("client_cpus") or ()), tuple(row.get("service_cpus") or ()),
            row.get("idle_seconds", 0), row.get("gc_trigger_percent"), row.get("pool_size"), row.get("malloc_arenas"), row.get("rust_workers"),
        ))
        series[number] = row
    current, reference = runs["native"], runs[baseline]
    if (len(conditions) != 1 or len(current) < 4 or current.keys() != reference.keys()
            or set(current) != set(range(1, len(current) + 1))):
        raise ValueError("Require at least four complete, matching rounds")
    pairs = {key: (median(row[key] for row in reference.values()),
                   median(row[key] for row in current.values())) for key in METRICS}
    # Allow absolute headroom on small measurements from shared CI hosts.
    failures = []
    qps, tail, rss = (pairs[key] for key in METRICS[:3])
    if qps[1] < qps[0] * 0.75:
        failures.append("requests_per_second")
    if tail[1] > max(tail[0] * 1.35, tail[0] + 0.5):
        failures.append("p99_ms")
    if rss[1] > max(rss[0] * 1.25, rss[0] + 8192):
        failures.append("rss_after_kib")
    return {"rounds": len(current), "baseline_then_current": pairs, "regressions": failures}


def check_targets(rows, backend):
    """Require every selected run to meet both strict limits, using the reported P99 and Linux VmHWM."""
    runs = 0
    worst = {}
    failures = set()
    for row in measurements(rows):
        if row["backend"] != backend:
            continue
        if row["variant"] != "release" or row["requests"] <= 0:
            raise ValueError("Expected a nonempty release run")
        runs += 1
        peak = row.get("rss_high_water_kib")
        if type(peak) is not int or peak <= 0:
            raise ValueError("Missing or invalid VmHWM")
        worst["peak_bytes"] = max(worst.get("peak_bytes", 0), peak * 1024)
        if peak * 1024 >= 30_000_000:
            failures.add("peak_bytes")
        tails = {"p99_ms": row["p99_ms"]}
        if "load_seconds" in row or "latency_ms" in row:
            if any(row[key] != 0 for key in ("errors", "other_errors", "readiness_failures")):
                failures.add("workload_errors")
            for phase in ("read", "write"):
                tails[phase + "_p99_ms"] = row["latency_ms"][phase]["p99"]
        for key, value in tails.items():
            if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
                raise ValueError(f"Missing or invalid measurement: {key}")
            worst[key] = max(worst.get(key, 0), value)
            if value >= 1:
                failures.add(key)
    if not runs:
        raise ValueError("No measurements for the requested backend")
    return {"backend": backend, "runs": runs, "worst": worst, "failures": sorted(failures)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--baseline", default="baseline")
    mode.add_argument("--targets-for", metavar="BACKEND",
                      help="check every selected release run for P99 < 1 ms and peak RSS < 30 MB")
    args = parser.parse_args()
    with args.report.open(encoding="utf-8") as report:
        rows = (json.loads(line) for line in report)
        if args.targets_for is not None:
            result = check_targets(rows, args.targets_for)
        else:
            result = assess(rows, args.baseline)
    print(json.dumps(result))
    if result.get("regressions") or result.get("failures"):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
