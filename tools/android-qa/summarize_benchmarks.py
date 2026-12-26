#!/usr/bin/env python3
"""Read exported CompilationMaker JSON objects. Print aggregates only, grouped by app version."""
from __future__ import annotations

import argparse
import json
import math
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median


def read_records(text):
    decoder = json.JSONDecoder()
    pos = 0
    while pos < len(text):
        if text[pos].isspace() or text[pos] == "\ufeff":
            pos += 1
            continue
        value, pos = decoder.raw_decode(text, pos)
        for row in value if isinstance(value, list) else [value]:
            if not isinstance(row, dict) or not ("jobId" in row or row.get("recordType") == "batch_summary"):
                raise ValueError("Expected a job or batch_summary record")
            yield row


def med(rows, field):
    values = [r[field] for r in rows if isinstance(r.get(field), (int, float))]
    return round(median(values), 3) if values else None


def latency(rows, field):
    values = sorted(r[field] for r in rows if isinstance(r.get(field), (int, float)) and r[field] >= 0)
    return {"n": len(values), "median": median(values) if values else None,
            "p95": values[math.ceil(.95 * len(values)) - 1] if values else None}


def percent(n, d):
    return round(100 * n / d, 2) if d else None


def report(records):
    jobs = [row for row in records if "jobId" in row]
    batches = [row for row in records if row.get("recordType") == "batch_summary"]
    successes = [j for j in jobs if j.get("success") and j.get("outcome") == "SUCCEEDED"]
    fresh = [j for j in successes if not j.get("reusedScan")
             and (j.get("finalExport") or {}).get("actualVideoMethod") != "verified_reuse"]
    summary = {
        "jobOutcomes": Counter(j.get("outcome") or "unknown" for j in jobs),
        "noResultReasons": Counter(j.get("noResultReason") or "unknown" for j in jobs if j.get("outcome") == "no_results"),
        "batchOutcomes": Counter(b.get("status") or "unknown" for b in batches),
        "completedBatchThroughputX": [round(b["batchThroughput"], 3) for b in batches
                                      if b.get("status") == "completed" and b.get("batchThroughput") is not None],
        "reusedScanSuccesses": sum(bool(j.get("reusedScan")) for j in successes),
        "reusedOutputSuccesses": sum((j.get("finalExport") or {}).get("actualVideoMethod") == "verified_reuse"
                                     for j in successes),
        "freshSuccesses": len(fresh),
        "freshMedianScanX": med(fresh, "scanThroughput"),
        "freshMedianEndToEndX": med(fresh, "endToEndThroughput"),
        "maxAbsDurationErrorMs": max((abs(j["outputDurationDeltaMs"]) for j in fresh
                                      if j.get("outputDurationDeltaMs") is not None), default=None),
        "maxExportQueueMs": max((j["exportQueueMs"] for j in fresh if j.get("exportQueueMs") is not None), default=None),
        "successfulVideoMethods": Counter((j.get("finalExport") or {}).get("actualVideoMethod") or "unknown"
                                          for j in successes),
        "fastExportReasons": Counter((j.get("finalExport") or {}).get("routeReason") or "unknown"
                                     for j in fresh if j.get("fastExportRequested")),
        "profiles": {},
    }
    for profile in sorted({j.get("profile") or "unknown" for j in jobs}):
        scans = [j for j in jobs if (j.get("profile") or "unknown") == profile
                 and not j.get("reusedScan") and j.get("outcome") in ("SUCCEEDED", "no_results") and j.get("scannerDiagnostics")]
        successful = [j for j in fresh if (j.get("profile") or "unknown") == profile]
        if not scans and not successful:
            continue
        total = Counter()
        for row in scans:
            total.update({k: v for k, v in row["scannerDiagnostics"].items() if isinstance(v, (float, int))})
        overlap = [j for j in scans if "scanDuringRenderMs" in j and "batchScanWorkMs" in j]
        summary["profiles"][profile] = {
            "freshSuccesses": len(successful),
            "freshMedianScanX": med(successful, "scanThroughput"),
            "freshMedianEndToEndX": med(successful, "endToEndThroughput"),
            "freshLatencyMs": {k: latency(successful, k) for k in
                               ("scanAndRefineMs", "exportQueueMs", "exportMs", "totalMs")},
            "completedScansWithDiagnostics": len(scans),
            "ocrCalls": sum(j.get("ocrCallCount", 0) for j in scans),
            "forwardFills": total["refinementForwardFills"],
            "unusedFills": total["refinementForwardFillsUnused"],
            "unusedPct": percent(total["refinementForwardFillsUnused"], total["refinementForwardFills"]),
            "scanWorkDuringRenderPct": percent(sum(j["scanDuringRenderMs"] for j in overlap),
                                               sum(j["batchScanWorkMs"] for j in overlap)),
            "observedTotals": {k: total[k] for k in (
                "ocrWorkMs", "ocrGateWaitMs", "ocrRawTaskMs", "ocrThresholdTaskMs", "ocrExtraInferences",
                "ocrRequestsCompleted", "frameFetchWorkMs", "refinementWallMs", "refinementForwardFillsAvoided",
                "refinementDeferredWindows", "refinementDeferredDrains", "unreadableCounterProbes",
                "ocrCoarseRequests", "ocrBinaryRequests", "ocrRetryRequests", "ocrConfirmationRequests",
                "ocrCoarseInferences", "ocrBinaryInferences", "ocrRetryInferences", "ocrConfirmationInferences",
                "exactPixelHits", "coarsePixelHits", "coarseShapeHits", "thresholdMemoChecks", "thresholdMemoHits",
                "unreadableCounterRetries", "unreadableCounterRecovered",
            ) if k in total},
        }
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path, help="Exported benchmark text files")
    args = parser.parse_args()
    groups = defaultdict(list)
    seen = set()
    duplicates = 0
    for path in args.logs:
        for row in read_records(path.read_text(encoding="utf-8-sig")):
            # Overlapping exports can repeat identical jobs. Preserve retries sharing a work ID.
            identity = json.dumps(row, sort_keys=True, separators=(",", ":"))
            if identity in seen:
                duplicates += 1
                continue
            seen.add(identity)
            groups[row.get("version") or "unknown"].append(row)
    if not groups:
        parser.error("No records found")
    print(json.dumps({"duplicateRecordsIgnored": duplicates,
                      "versions": {v: report(rows) for v, rows in groups.items()}}, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
