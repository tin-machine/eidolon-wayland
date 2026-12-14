#!/usr/bin/env python3
"""Check one completed GL readback in an EidolonOutline log from a single PoC panel."""
import argparse
from pathlib import Path

BACKENDS = {"BITMAP", "SDF", "MTSDF", "STROKER", "MORPH"}


def validate(log, same_color):
    rows = {}
    last_complete = None
    for line in log.splitlines():
        if 'pixels backend=' in line:
            fields = dict(item.split('=', 1) for item in line.split('pixels ', 1)[1].split())
            rows[(fields['backend'], int(fields['mode']))] = fields
        if 'verification complete' in line:
            last_complete, rows = rows, {}
    expected = {(backend, mode) for backend in BACKENDS for mode in range(3)}
    if last_complete is None or set(last_complete) != expected:
        raise ValueError("single-panel verify record is incomplete")
    for backend in BACKENDS:
        variants = [last_complete[(backend, mode)] for mode in range(3)]
        for row in variants:
            if int(row['aa']) <= 0 or int(row['ink']) <= 0 or int(row['emptyColor']) or int(row['marginInk']):
                raise ValueError(f"{backend} mode {row['mode']}: invalid coverage or transparent background")
        if len({row['alpha'] for row in variants}) != 1:
            raise ValueError(f"{backend}: alpha changed between A/B/C")
        expected_colors = 1 if same_color else 3
        if len({row['rgb'] for row in variants}) != expected_colors:
            raise ValueError(f"{backend}: unexpected A/B/C colors")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('log', type=Path)
    parser.add_argument('--same-color', action='store_true', help='expect equal text and outline colors (or width 0)')
    args = parser.parse_args()
    validate(args.log.read_text(), args.same_color)
    print('15 readbacks OK')
