"""端末出力と無関係な GL 更新を遅延に取り込まないことを確認する。"""
from pathlib import Path
import runpy
import unittest


match_frames = runpy.run_path(str(Path(__file__).resolve().parents[1] / "quest-foot-latency"))["match_frames"]


class FootLatencyTests(unittest.TestCase):
    def setUp(self):
        times = [n * 1_000_000_000 for n in range(1, 11)]
        self.data = dict(rows=64, cols=186, times=times, hide=0, show=11_000_000_000)
        self.frames = [(t + 10_000_000, t + 35_000_000) for t in [0, *times, self.data["show"]]]

    def test_measures_to_queue_completion_and_ignores_other_thread(self):
        report = match_frames(self.data, [self.frames[::2], self.frames])
        self.assertEqual(report["samples_ms"], [35.0] * 10)
        self.assertEqual(report["median_ms"], 35.0)

    def test_ambiguous_incomplete_and_unrelated_sequences_are_rejected(self):
        early = self.frames.copy()
        early[3] = early[2]
        for candidates in [[self.frames, self.frames], [self.frames[:-1]], [early]]:
            with self.subTest(candidates=candidates), self.assertRaises(ValueError):
                match_frames(self.data, candidates)
