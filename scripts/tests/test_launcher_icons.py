import base64
import hashlib
import struct
import tempfile
from pathlib import Path
import unittest
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from launcher_icons import add_launcher_pngs, launcher_png


class LauncherIconTests(unittest.TestCase):
    def test_theme_selection_content_hash_and_cache_hint(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            icon = root / "icons" / "Example" / "48x48" / "apps" / "editor.png"
            icon.parent.mkdir(parents=True)
            # The host only bounds and fingerprints the header. Android validates decoding.
            data = b'\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR' + struct.pack('!II', 48, 48)
            icon.write_bytes(data)
            digest = hashlib.sha256(data).hexdigest()
            payload = {"entries": [{"id": "editor"}]}
            add_launcher_pngs(payload, {"editor": "editor"}, [root], theme="Example")
            self.assertEqual(payload["entries"][0]["icon_hash"], digest)
            self.assertEqual(base64.b64decode(payload["entries"][0]["icon_png"]), data)
            payload = {"entries": [{"id": "editor"}]}
            add_launcher_pngs(payload, {"editor": "editor"}, [root], [digest], theme="Example")
            self.assertEqual(payload, {"entries": [{"id": "editor", "icon_hash": digest}]})
            icon.write_bytes(data[:16] + struct.pack('!II', 99999, 48))
            self.assertIsNone(launcher_png(icon, [root]))
            self.assertIsNone(launcher_png(icon, [root / "elsewhere"]))
