from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]
loader = SourceFileLoader("eidolon_spatial", str(SCRIPTS / "termux" / "eidolon-spatial"))
spatial = module_from_spec(spec_from_loader(loader.name, loader))
loader.exec_module(spatial)


class EidolonSpatialTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.spool = Path(self.temporary.name) / "spool"

    def run_cli(self, *argv):
        return spatial.main(["--spool-dir", str(self.spool), *argv])

    def test_notify_writes_valid_request_atomically(self):
        self.assertEqual(self.run_cli("notify", "build", "done"), 0)
        found, invalid = spatial.entries(self.spool)
        self.assertEqual(invalid, 0)
        self.assertEqual(len(found), 1)
        path, request = found[0]
        self.assertEqual(request["schema"], 1)
        self.assertEqual(request["kind"], "notify")
        self.assertEqual(request["text"], "build done")
        self.assertEqual(request["ttl_seconds"], 30)
        self.assertEqual(list(self.spool.glob("*.tmp")), [])
        if os.name == "posix":
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(self.spool.stat().st_mode), 0o700)

    def test_pin_from_file_keeps_title_and_japanese_text(self):
        note = Path(self.temporary.name) / "notes.md"
        note.write_text("# メモ\nあとで確認する\n", encoding="utf-8")
        self.assertEqual(self.run_cli("pin", str(note), "--color", "pink"), 0)
        _path, request = spatial.entries(self.spool)[0][0]
        self.assertEqual(request["kind"], "pin")
        self.assertEqual(request["title"], "notes.md")
        self.assertIn("あとで確認する", request["text"])
        self.assertEqual(request["color"], "pink")
        self.assertIsNone(request["ttl_seconds"])

    def test_pin_from_text_and_clear_by_id_prefix(self):
        self.assertEqual(self.run_cli("pin", "--text", "買い物リスト"), 0)
        self.assertEqual(self.run_cli("notify", "別の通知"), 0)
        found, _invalid = spatial.entries(self.spool)
        pin = next(request for _path, request in found if request["kind"] == "pin")
        self.assertEqual(self.run_cli("clear", "--id", pin["id"][:8]), 0)
        remaining, _invalid = spatial.entries(self.spool)
        self.assertEqual([request["kind"] for _path, request in remaining], ["notify"])
        self.assertEqual(self.run_cli("clear"), 0)
        self.assertEqual(spatial.entries(self.spool)[0], [])

    def test_invalid_requests_are_rejected_without_writing(self):
        self.assertEqual(self.run_cli("notify", "x" * (spatial.NOTIFY_TEXT_LIMIT + 1)), 2)
        self.assertEqual(self.run_cli("notify", "bad\x01text"), 2)
        self.assertEqual(self.run_cli("pin", "--text", "   "), 2)
        self.assertEqual(self.run_cli("notify", "ok", "--ttl", "0"), 2)
        self.assertEqual(spatial.entries(self.spool)[0], [])

    def test_oversized_pin_file_is_rejected(self):
        note = Path(self.temporary.name) / "big.txt"
        note.write_bytes(b"x" * (spatial.PIN_FILE_LIMIT + 1))
        self.assertEqual(self.run_cli("pin", str(note)), 2)
        self.assertEqual(spatial.entries(self.spool)[0], [])

    def test_spool_is_pruned_to_the_entry_limit(self):
        for index in range(spatial.MAX_SPOOL_ENTRIES + 3):
            spatial.submit(self.spool, "notify", f"notice {index}")
        found, invalid = spatial.entries(self.spool)
        self.assertEqual(invalid, 0)
        self.assertEqual(len(found), spatial.MAX_SPOOL_ENTRIES)
        texts = [request["text"] for _path, request in found]
        self.assertNotIn("notice 0", texts)
        self.assertIn(f"notice {spatial.MAX_SPOOL_ENTRIES + 2}", texts)

    def test_broken_spool_files_are_counted_not_fatal(self):
        self.spool.mkdir(parents=True)
        (self.spool / "broken.json").write_text("{not json", encoding="utf-8")
        (self.spool / "wrong.json").write_text(
            json.dumps({"schema": 99, "kind": "notify", "id": "x", "text": "y"}),
            encoding="utf-8",
        )
        self.assertEqual(self.run_cli("notify", "still works"), 0)
        found, invalid = spatial.entries(self.spool)
        self.assertEqual(len(found), 1)
        self.assertEqual(invalid, 2)
        self.assertEqual(self.run_cli("list"), 0)


if __name__ == "__main__":
    unittest.main()
