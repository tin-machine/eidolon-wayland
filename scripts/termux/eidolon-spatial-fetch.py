"""空間CLI（#201）の転送用: spoolの依頼を検証してJSONで返す。

Eidolonアプリが認証済みSSH接続上で one-shot exec する想定
（shelf取得と同じ型）。spoolは信頼境界の外にあるため、ファイル単位の
検査と依頼内容の再検証を行い、本文を診断へ出さない。

使い方:
  eidolon-spatial-fetch.py            依頼を最大16件、JSON 1件で返す
  eidolon-spatial-fetch.py ack <id>…  受け取り済みの依頼ファイルを消す
"""
import json
import os
from pathlib import Path
import re
import sys
import time

SCHEMA = 1
COLORS = ("teal", "violet", "yellow", "pink", "green", "gray")
MAX_FETCH = 16
MAX_OUTPUT_BYTES = 256 * 1024
MAX_FILE_BYTES = 128 * 1024
NOTIFY_TEXT_LIMIT = 2000
PIN_TEXT_LIMIT = 16000
FILENAME = re.compile(r"(\d+)-([0-9a-f]{32})\.json")
ID_PATTERN = re.compile(r"[0-9a-f]{32}")


def spool_dir():
    env = os.environ.get("EIDOLON_SPATIAL_SPOOL")
    if env:
        return Path(env)
    data_home = os.environ.get("XDG_DATA_HOME")
    base = Path(data_home) if data_home else Path.home() / ".local" / "share"
    return base / "eidolon" / "spatial-spool"


def valid_request(request, filename_id):
    if not isinstance(request, dict) or request.get("schema") != SCHEMA:
        return False
    if request.get("id") != filename_id:
        return False
    kind = request.get("kind")
    if kind not in ("notify", "pin"):
        return False
    text = request.get("text")
    limit = NOTIFY_TEXT_LIMIT if kind == "notify" else PIN_TEXT_LIMIT
    if not isinstance(text, str) or not text.strip() or len(text) > limit:
        return False
    if any(ord(char) < 0x20 and char not in "\n\t" for char in text):
        return False
    if request.get("color", "teal") not in COLORS:
        return False
    ttl = request.get("ttl_seconds")
    if ttl is not None and not (isinstance(ttl, int) and 1 <= ttl <= 86400):
        return False
    created_at_ms = request.get("created_at_ms")
    if not isinstance(created_at_ms, int) or created_at_ms <= 0:
        return False
    return True


def read_request(path, filename_id):
    fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    try:
        info = os.fstat(fd)
        if info.st_uid != os.getuid() or info.st_size > MAX_FILE_BYTES:
            return None
        data = os.read(fd, MAX_FILE_BYTES + 1)
    finally:
        os.close(fd)
    if len(data) > MAX_FILE_BYTES:
        return None
    try:
        request = json.loads(data.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        return None
    return request if valid_request(request, filename_id) else None


def is_expired(request, now_ms):
    ttl = request.get("ttl_seconds")
    return ttl is not None and now_ms >= request["created_at_ms"] + ttl * 1000


def fetch(directory, now_ms=None):
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    requests = []
    expired = 0
    invalid = 0
    if directory.is_dir():
        candidates = []
        for path in directory.iterdir():
            match = FILENAME.fullmatch(path.name)
            if match:
                candidates.append((int(match.group(1)), match.group(2), path))
        for _created, filename_id, path in sorted(candidates):
            try:
                request = read_request(path, filename_id)
            except OSError:
                request = None
            if request is None:
                invalid += 1
                continue
            if is_expired(request, now_ms):
                expired += 1
                try:
                    path.unlink()
                except OSError:
                    pass
                continue
            if len(requests) < MAX_FETCH:
                requests.append(request)
    result = {"schema": SCHEMA, "requests": requests, "expired": expired, "invalid": invalid}
    while requests and len(json.dumps(result, ensure_ascii=False).encode()) > MAX_OUTPUT_BYTES:
        requests.pop()
    return result


def ack(directory, ids):
    removed = 0
    if not directory.is_dir():
        return removed
    wanted = set(ids)
    for path in directory.iterdir():
        match = FILENAME.fullmatch(path.name)
        if match and match.group(2) in wanted:
            try:
                path.unlink()
                removed += 1
            except OSError:
                pass
    return removed


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    directory = spool_dir()
    if argv and argv[0] == "ack":
        ids = argv[1:]
        if not ids or len(ids) > 64 or any(not ID_PATTERN.fullmatch(i) for i in ids):
            print(json.dumps({"schema": SCHEMA, "error": "invalid_ack"}))
            return 2
        print(json.dumps({"schema": SCHEMA, "removed": ack(directory, ids)}))
        return 0
    if argv:
        print(json.dumps({"schema": SCHEMA, "error": "invalid_argument"}))
        return 2
    print(json.dumps(fetch(directory), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
