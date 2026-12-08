import base64
import hashlib
import struct
import tempfile
from pathlib import Path
import unittest
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from launcher_icons import add_launcher_pngs, launcher_png, linux_themed_icons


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


    def test_linux_icon_theme_inherits_svg_and_renders_without_a_display(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            paths = root / "icons"
            theme = paths / "Example"
            inherited = paths / "Parent"
            theme.mkdir(parents=True)
            icon_dir = inherited / "scalable" / "apps"
            icon_dir.mkdir(parents=True)
            section = "[scalable/apps]\nSize=48\nType=Scalable\n"
            (theme / "index.theme").write_text(
                "[Icon Theme]\nName=Example\nInherits=Parent\nDirectories=scalable/apps\n" + section
            )
            (inherited / "index.theme").write_text("[Icon Theme]\nName=Parent\nDirectories=scalable/apps\n" + section)
            image = ('<svg xmlns="http://www.w3.org/2000/svg" width="800" height="400">'
                     '<rect width="800" height="400" fill="navy"/></svg>')
            (icon_dir / "utilities-terminal.svg").write_text(image)
            external = root / "external.svg"
            external.write_text(image)
            (icon_dir / "out-of-root.svg").symlink_to(external)

            read = linux_themed_icons([root], "Example")
            if read is None:
                self.skipTest("GTK 3 is unavailable")
            from gi.repository import GdkPixbuf
            if not any('svg' in f.get_extensions() for f in GdkPixbuf.Pixbuf.get_formats()):
                self.skipTest("The GTK SVG loader is unavailable")
            payload = {"entries": [{"id": "terminal"}, {"id": "outside"}]}
            add_launcher_pngs(payload, {"terminal": "utilities-terminal", "outside": "out-of-root"},
                              [root], theme="Example", themed_icon=read)
            terminal, outside = payload["entries"]
            data = base64.b64decode(terminal["icon_png"])
            self.assertEqual(struct.unpack("!II", data[16:24]), (48, 24))
            self.assertEqual(terminal["icon_hash"], hashlib.sha256(data).hexdigest())
            self.assertNotIn("icon_png", outside)
