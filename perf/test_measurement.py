"""Regression tests for the measurement rules of the experiment runners (no Docker, no k6).

Run: python3 -m unittest discover -s perf -p 'test_*.py'
"""
import json
import shutil
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import concurrency  # noqa: E402
import performance  # noqa: E402
import resilience  # noqa: E402

CALL_S = 0.15


class ResourceSamples(unittest.TestCase):
    def test_a_stage_without_samples_is_not_stable(self):
        stats = performance.window_stats([{"t": 1.0, "error": "URLError"}], 0, 60)
        self.assertEqual(["no_samples"], performance.saturated(stats))

    def test_a_stage_needs_80_percent_of_the_2s_samples(self):
        self.assertFalse(performance.enough_samples({"samples": 0}, 60))
        self.assertFalse(performance.enough_samples({"samples": 23}, 60))
        self.assertTrue(performance.enough_samples({"samples": 24}, 60))
        self.assertTrue(performance.enough_samples({"samples": 7}, 15))


class Aggregation(unittest.TestCase):
    """summarize() over copies of the recorded Phase 5 runs, one of them with missing resource samples."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.evidence = Path(directory.name)
        self.runs = self.evidence / "runs"
        self.runs.mkdir()
        self.recorded = performance.ROOT / "docs" / "experiments" / "phase5"
        for path in (self.recorded / "runs").glob("*-r[0-9].json"):
            shutil.copy(path, self.runs)

    def summarize(self):
        with mock.patch.object(performance, "RUNS", self.runs), \
                mock.patch.object(performance, "EVIDENCE", self.evidence):
            return performance.summarize()

    def with_samples(self, run, stage, samples):
        """Rewrites one stage as run_one records it for this number of samples in its window."""
        path = self.runs / f"{run}.json"
        record = json.loads(path.read_text())
        s = record["stages"][stage]
        s["resources"] = dict(s["resources"], samples=samples) if samples else {"samples": 0}
        s["saturated"] = performance.saturated(s["resources"])
        if not performance.enough_samples(s["resources"], s["seconds"]):
            record["valid"] = False
            record["reasons"].append(f"resource_samples_{stage}")
        path.write_text(json.dumps(record))

    def test_the_recorded_runs_summarize_to_the_recorded_verdicts(self):
        recorded = json.loads((self.recorded / "results.json").read_text())
        cells = self.summarize()["cells"]
        self.assertEqual(recorded["cells"]["spike"]["spike_tail"], cells["spike"]["spike_tail"])
        self.assertEqual(recorded["cells"]["stress"]["stress_first_saturation"],
                         cells["stress"]["stress_first_saturation"])

    def test_a_spike_run_without_samples_is_not_judged(self):
        for stage in ("base", "tail"):
            with self.subTest(stage):
                self.setUp()
                self.with_samples("spike-r1", stage, 0)
                verdicts = self.summarize()["cells"]["spike"]["spike_tail"]
                self.assertIsNone(verdicts[0]["recovered"])
                self.assertEqual([f"resource_samples_{stage}"], verdicts[0]["not_judged"])
                self.assertIsNotNone(verdicts[1]["recovered"])

    def test_a_stress_run_with_too_few_samples_is_not_judged_stable(self):
        self.with_samples("stress-r1", "s1", 23)
        self.with_samples("stress-r2", "s1", 24)
        verdicts = self.summarize()["cells"]["stress"]["stress_first_saturation"]
        self.assertEqual(["resource_samples_s1"], verdicts[0]["not_judged"])
        self.assertIsNone(verdicts[0]["first_unstable_stage"])
        self.assertNotIn("not_judged", verdicts[1])


class FaultTimes(unittest.TestCase):
    def events(self, module, plan_name):
        def slow(*args, **kwargs):
            time.sleep(CALL_S)
            return {"id": "x"}

        with mock.patch.object(module, plan_name, return_value=[(0, "fail503"), (0.3, "clear")]), \
                mock.patch.object(resilience, "wiremock", side_effect=slow), \
                mock.patch.object(resilience, "clear_faults", side_effect=slow):
            started = time.time()
            scheduler = module.FaultScheduler("recovery", started)
            scheduler.start()
            scheduler.join(timeout=5)
            return started, scheduler.finish()

    def test_a_fault_is_recorded_when_its_call_completed(self):
        for module, plan in ((performance, "timeline"), (resilience, "timeline"), (concurrency, "faults")):
            with self.subTest(module.__name__):
                started, events = self.events(module, plan)
                self.assertEqual(["fail503", "clear"], [e["action"] for e in events])
                for e in events:
                    self.assertGreaterEqual(e["at"] - started - e["offset_s"], CALL_S - 0.01)
                    self.assertGreaterEqual(e["lag_ms"], CALL_S * 1000 - 10)
                    self.assertGreaterEqual(e["call_ms"], CALL_S * 1000 - 10)


if __name__ == "__main__":
    unittest.main()
