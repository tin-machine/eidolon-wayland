"""Read small PNG icons under the authenticated account's icon search roots."""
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


def launcher_png(path, allowed):
    try:
        path = path.resolve(strict=True)
        if not any(path.is_relative_to(root) for root in allowed):
            return None
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, 'rb') as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or not 24 <= info.st_size <= ICON_MAX_BYTES:
                return None
            data = stream.read(ICON_MAX_BYTES + 1)
    except (OSError, RuntimeError, ValueError):
        return None
    if not 24 <= len(data) <= ICON_MAX_BYTES or data[:16] != b'\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR':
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


def add_launcher_pngs(payload, references, roots, known=(), theme=''):
    allowed = [(root / part).resolve() for root in roots for part in ('icons', 'pixmaps')]
    themes = tuple(dict.fromkeys(
        ([theme] if re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,80}', theme) else []) + ['hicolor', 'Adwaita', 'Yaru']
    ))
    used = len(json.dumps(payload, ensure_ascii=False).encode()) + 1
    remaining = min(160 * 1024, ICON_MAX_PAYLOAD - used)
    for row in payload['entries']:
        if remaining < 150:
            break
        ref = references.get(row['id'])
        if not ref:
            continue
        for candidate in launcher_png_candidates(ref, roots, themes):
            if candidate.is_file():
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
    add_launcher_pngs(payload, {entry.get_id(): entry.get_string("Icon") for entry in entries}, roots, theme=theme)
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(raw) >= scope['MAX_CATALOG_BYTES']:
        raise ValueError("desktop_entry_limit")
    sys.stdout.buffer.write(raw + b'\n')
