"""Send small PNG icons from the authenticated account's icon search roots."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import struct

ICON_MAX_BYTES = 8192
ICON_MAX_DIMENSION = 256
ICON_MAX_PAYLOAD = 512 * 1024


def read_icon_file(path, allowed, limit):
    try:
        path = path.resolve(strict=True)
        if not any(path.is_relative_to(root) for root in allowed):
            return None
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, 'rb') as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= limit:
                return None
            data = stream.read(limit + 1)
            return data if len(data) <= limit else None
    except (OSError, RuntimeError, ValueError):
        return None


def launcher_png(path, allowed):
    data = read_icon_file(path, allowed, ICON_MAX_BYTES)
    if data is None or not 24 <= len(data) or data[:16] != b'\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR':
        return None
    if not all(0 < size <= ICON_MAX_DIMENSION for size in struct.unpack('!II', data[16:24])):
        return None
    return data


def launcher_png_candidates(name, roots, theme):
    if Path(name).is_absolute():
        yield Path(name)
        return
    if re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,190}', name) is None:
        return
    name = name if name.endswith('.png') else name + '.png'
    for candidate in theme:
        for parent in roots:
            root = parent / 'icons' / candidate
            for size in ('48x48', '64x64', '32x32', '24x24', '16x16', '128x128', '256x256'):
                yield root / size / 'apps' / name
                yield root / 'apps' / size.split('x')[0] / name
    for parent in roots:
        yield parent / 'pixmaps' / name
        yield parent / 'icons' / name


def add_launcher_pngs(payload, references, roots, known=(), theme='', themed_icon=None,
                      icon_budget_bytes=160 * 1024):
    allowed = [(root / part).resolve() for root in roots for part in ('icons', 'pixmaps')]
    themes = tuple(dict.fromkeys(
        ([theme] if re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,80}', theme) else []) + ['hicolor', 'Adwaita', 'Yaru']
    ))
    used = len(json.dumps(payload, ensure_ascii=False).encode()) + 1
    remaining = min(icon_budget_bytes, ICON_MAX_PAYLOAD - used)
    for row in payload['entries']:
        if remaining < 150:
            break
        ref = references.get(row['id'])
        if not ref:
            continue
        data = themed_icon(ref, allowed) if themed_icon is not None else None
        if data is None:
            for candidate in launcher_png_candidates(ref, roots, themes):
                if not candidate.is_file():
                    continue
                data = launcher_png(candidate, allowed)
                if data is not None:
                    break
            else:
                continue
        digest = hashlib.sha256(data).hexdigest()
        encoded = None if digest in known else base64.b64encode(data).decode('ascii')
        row_icon = {'icon_hash': digest}
        if encoded is not None:
            row_icon['icon_png'] = encoded
        cost = len(json.dumps(row_icon)) + 2
        if cost <= remaining:
            row.update(row_icon)
            remaining -= cost


def linux_themed_icons(roots, theme):
    # Discover icons and inherited themes without a display server. Gio remains sufficient
    # for catalog discovery on hosts without GTK or the SVG loader.
    try:
        import gi
        gi.require_version('Gtk', '3.0')
        gi.require_version('GdkPixbuf', '2.0')
        from gi.repository import GdkPixbuf, GLib, Gtk
    except (ImportError, ValueError):
        return None

    icons = Gtk.IconTheme.new()
    icons.set_search_path([str(root / subdir) for root in roots for subdir in ('icons', 'pixmaps')])
    if theme:
        icons.set_custom_theme(theme)

    def read(name, allowed):
        path = Path(name)
        if not path.is_absolute():
            if re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,190}', name) is None:
                return None
            themed_name = path.stem if path.suffix in ('.png', '.svg') else name
            info = icons.lookup_icon(themed_name, 48, Gtk.IconLookupFlags(0))
            filename = info.get_filename() if info is not None else None
            if filename is None:
                return None
            path = Path(filename)
        if path.suffix != '.svg':
            return launcher_png(path, allowed)

        source = read_icon_file(path, allowed, 64 * 1024)
        if source is None:
            return None
        try:
            # Feed bytes without a base URI, and bound the raster size before rendering.
            loader = GdkPixbuf.PixbufLoader.new_with_type('svg')

            def size_prepared(loader, width, height):
                extent = max(width, height, 1)
                loader.set_size(max(1, width * 48 // extent), max(1, height * 48 // extent))

            loader.connect('size-prepared', size_prepared)
            try:
                loader.write(source)
            finally:
                loader.close()
            icon = loader.get_pixbuf()
            if icon is None or max(icon.get_width(), icon.get_height()) > 48:
                return None
            ok, png = icon.save_to_bufferv('png', ['compression'], ['9'])
            return png if ok and len(png) <= ICON_MAX_BYTES else None
        except (GLib.Error, ValueError):
            return None

    return read


def print_ubuntu_catalog_with_icons(source):
    import sys

    scope = {'__name__': 'eidolon_desktop_entries'}
    exec(compile(source, '<eidolon-desktop-entries>', 'exec'), scope)
    entries = scope['desktop_entries']()
    payload = scope['catalog'](entries)
    if len(payload['entries']) > scope['MAX_ENTRIES']:
        raise ValueError("desktop_entry_limit")
    from gi.repository import GLib, Gio
    theme = ""
    schemas = Gio.SettingsSchemaSource.get_default()
    if schemas is not None and schemas.lookup("org.gnome.desktop.interface", True) is not None:
        theme = Gio.Settings.new("org.gnome.desktop.interface").get_string("icon-theme")
    roots = [Path(GLib.get_user_data_dir()), *map(Path, GLib.get_system_data_dirs())]
    add_launcher_pngs(payload, {entry.get_id(): entry.get_string("Icon") for entry in entries}, roots,
                      theme=theme, themed_icon=linux_themed_icons(roots, theme), icon_budget_bytes=ICON_MAX_PAYLOAD)
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(raw) >= scope['MAX_CATALOG_BYTES']:
        raise ValueError("desktop_entry_limit")
    sys.stdout.buffer.write(raw + b'\n')
