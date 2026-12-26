import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from summarize_benchmarks import main, read_records, report


class SummaryTest(unittest.TestCase):
    def setUp(self):
        self.job = dict(version="0.17.90", jobId="private-id", sourceCorrelationId="private-source",
                        profile="FAST_REUSE", success=True, outcome="SUCCEEDED", scanThroughput=14.0,
                        endToEndThroughput=9.0, batchScanWorkMs=320, scanDuringRenderMs=80,
                        finalExport={"actualVideoMethod": "copy"},
                        scannerDiagnostics={"refinementForwardFills": 10, "refinementForwardFillsUnused": 4})

    def test_object_stream_array_and_incomplete_input(self):
        encoded = json.dumps(self.job, indent=2)
        self.assertEqual([self.job] * 3, list(read_records("\ufeff" + encoded + "\n\n" + encoded + "[" + encoded + "]")))
        with self.assertRaises(ValueError):
            list(read_records(encoded + "{"))

    def test_failed_cancelled_and_reused_inputs_do_not_inflate_fresh_rates(self):
        skipped = [dict(self.job, outcome=k, success=False, scanThroughput=99, scannerDiagnostics={})
                   for k in ("cancelled", "no_results", "FAILED")]
        reuse = dict(self.job, scanThroughput=90, finalExport={"actualVideoMethod": "verified_reuse"})
        result = report([self.job, reuse, *skipped, dict(recordType="batch_summary", status="cancelled",
                                                        batchThroughput=60)])
        self.assertEqual(1, result["freshSuccesses"])
        self.assertEqual(14.0, result["freshMedianScanX"])
        self.assertEqual([], result["completedBatchThroughputX"])
        self.assertEqual(40, result["profiles"]["FAST_REUSE"]["unusedPct"])
        self.assertEqual(25, result["profiles"]["FAST_REUSE"]["scanWorkDuringRenderPct"])

    def test_reused_marks_are_separate_from_new_scans_and_latency(self):
        rows = [dict(self.job, totalMs=n) for n in range(1, 21)]
        rows.append(dict(self.job, totalMs=9999, reusedScan=True, scanThroughput=999, ocrCallCount=50))
        summary = report(rows)
        self.assertEqual(1, summary["reusedScanSuccesses"])
        self.assertEqual(20, summary["freshSuccesses"])
        profile = summary["profiles"]["FAST_REUSE"]
        self.assertEqual(20, profile["completedScansWithDiagnostics"])
        self.assertEqual(0, profile["ocrCalls"])
        self.assertEqual({"n": 20, "median": 10.5, "p95": 19}, profile["freshLatencyMs"]["totalMs"])

    def test_overlapping_files_are_deduplicated_without_collapsing_retries(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "logs.txt"
            path.write_text(json.dumps([self.job, dict(self.job, startedAt=100)]), encoding="utf-8")
            out = io.StringIO()
            with patch.object(sys, "argv", ["summary", str(path), str(path)]), contextlib.redirect_stdout(out):
                main()
            self.assertNotIn("private-", out.getvalue())
            summary = json.loads(out.getvalue())
            self.assertEqual(2, summary["duplicateRecordsIgnored"])
            self.assertEqual(2, summary["versions"]["0.17.90"]["freshSuccesses"])


if __name__ == "__main__":
    unittest.main()
