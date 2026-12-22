"""Regression tests for the measurement rules of the experiment runners (no Docker, no k6).

Run: python3 -m unittest discover -s perf -p 'test_*.py'
"""
import sys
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
