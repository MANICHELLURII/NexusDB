"""Summarize k6 trials and report the spread of measured latencies."""
import argparse
import json
from pathlib import Path
from statistics import median


def values(trial, metric):
    return trial.get(metric, {}).get("values", {})


def count(trial, metric):
    return values(trial, metric).get("count", 0)


def spread(values):
    return {"median": round(median(values), 2), "min": round(min(values), 2), "max": round(max(values), 2)}


def aggregate(trials, seconds):
    result = {"trials": len(trials), "iterations": sum(count(trial, "iterations") for trial in trials)}
    for name in ("metadata_ms", "upload_ms", "download_ms"):
        observations = [values(trial, name) for trial in trials if count(trial, name)]
        if observations:
            result[name] = {
                "samples": sum(item["count"] for item in observations),
                **{key: spread([item[key] for item in observations]) for key in ("med", "p(95)", "p(99)")},
            }
    for name in ("uploaded_bytes", "downloaded_bytes"):
        volume = [count(trial, name) for trial in trials]
        if any(volume):
            result[name.replace("_bytes", "_mib_per_s")] = spread([n / (1024 ** 2 * seconds) for n in volume])
    for name in ("rate_limited", "service_unavailable", "unexpected_responses", "integrity_errors",
                 "lost_updates", "observed_conflicts", "verified_downloads", "dropped_iterations"):
        result[name] = sum(count(trial, name) for trial in trials)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--seconds", type=int, required=True, help="Configured active load duration")
    args = parser.parse_args()
    if args.seconds < 1:
        parser.error("--seconds must be positive")
    groups = {}
    for path in sorted(args.directory.glob("*-*-*.json")):
        if path.stat().st_size == 0:
            continue
        trial = json.loads(path.read_bytes().decode("utf-8-sig"))
        if trial.get("test_run_duration_ms", 0) > 0:
            groups.setdefault(path.stem.rsplit("-", 1)[0], []).append(trial)
    print(json.dumps({case: aggregate(trials, args.seconds) for case, trials in groups.items()}, indent=2))


if __name__ == "__main__":
    main()
