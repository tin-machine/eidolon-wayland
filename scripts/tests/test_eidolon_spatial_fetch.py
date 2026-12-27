from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import json
import os
from pathlib import Path
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]
loader = SourceFileLoader(
    "eidolon_spatial_fetch", str(SCRIPTS / "termux" / "eidolon-spatial-fetch.py"),
)
fetch_module = module_from_spec(spec_from_loader(loader.name, loader))
loader.exec_module(fetch_module)

NOW_MS = 1_767_225_600_000


def write_request(spool, index, **overrides):
    request_id = "%032x" % index
    request = {
        "schema": 1,
        "id": request_id,
        "kind": "notify",
        "text": f"notice {index}",
        "color": "teal",
        "ttl_seconds": 30,
        "created_at": NOW_MS // 1000,
        "created_at_ms": NOW_MS,
        "source": {"host": "termux"},
    }
    request.update(overrides)
    path = spool / f"{NOW_MS + index}-{request_id}.json"
    path.write_text(json.dumps(request, ensure_ascii=False), encoding="utf-8")
    return path, request


class EidolonSpatialFetchTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.spool = Path(self.temporary.name) / "spool"
        self.spool.mkdir()

    def test_fetch_returns_valid_requests_oldest_first(self):
        write_request(self.spool, 2)
        write_request(self.spool, 1)
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(result["expired"], 0)
        self.assertEqual(result["invalid"], 0)
        self.assertEqual(
            [request["text"] for request in result["requests"]],
            ["notice 1", "notice 2"],
        )

    def test_expired_requests_are_deleted_and_counted(self):
        path, _request = write_request(
            self.spool, 1, created_at_ms=NOW_MS - 31_000,
        )
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(result["requests"], [])
        self.assertEqual(result["expired"], 1)
        self.assertFalse(path.exists())

    def test_invalid_requests_are_counted_and_kept(self):
        write_request(self.spool, 1, schema=2)
        write_request(self.spool, 2, kind="chart")
        write_request(self.spool, 3, text="x" * 2001)
        broken = self.spool / f"{NOW_MS}-{'a' * 32}.json"
        broken.write_text("{not json", encoding="utf-8")
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(result["requests"], [])
        self.assertEqual(result["invalid"], 4)
        self.assertEqual(len(list(self.spool.iterdir())), 4)

    def test_filename_id_mismatch_is_invalid(self):
        path, request = write_request(self.spool, 1)
        renamed = self.spool / f"{NOW_MS}-{'b' * 32}.json"
        path.rename(renamed)
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(result["requests"], [])
        self.assertEqual(result["invalid"], 1)

    def test_fetch_is_capped(self):
        for index in range(fetch_module.MAX_FETCH + 4):
            write_request(self.spool, index)
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(len(result["requests"]), fetch_module.MAX_FETCH)

    def test_ack_removes_only_named_requests(self):
        _path, first = write_request(self.spool, 1)
        write_request(self.spool, 2)
        self.assertEqual(fetch_module.ack(self.spool, [first["id"]]), 1)
        result = fetch_module.fetch(self.spool, now_ms=NOW_MS)
        self.assertEqual(
            [request["text"] for request in result["requests"]], ["notice 2"],
        )

    def test_main_rejects_invalid_ack_ids(self):
        os.environ["EIDOLON_SPATIAL_SPOOL"] = str(self.spool)
        self.addCleanup(os.environ.pop, "EIDOLON_SPATIAL_SPOOL", None)
        self.assertEqual(fetch_module.main(["ack", "../../etc/passwd"]), 2)
        self.assertEqual(fetch_module.main(["bogus"]), 2)
        self.assertEqual(fetch_module.main([]), 0)


if __name__ == "__main__":
    unittest.main()
