"""Seal outputs in a *fresh*, trusted per-build directory. Does not run builds."""
import argparse
import json
from pathlib import Path
import re

from deep_evidence import digest, INPUTS


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--revision', required=True, help='clean source SHA recorded before compilation')
    parser.add_argument('--profile', required=True, help='expected build identity')
    parser.add_argument('--producer', required=True, type=Path, help='public build metadata JSON object')
    parser.add_argument('directory', type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r'[a-f0-9]{40}|[a-f0-9]{64}', args.revision):
        parser.error('expected full source SHA')
    producer = json.loads(args.producer.read_bytes())
    if not isinstance(producer, dict) or not producer:
        parser.error('missing build metadata')
    inputs = {}
    for name in sorted(INPUTS):
        path = args.directory / name
        if path.is_symlink():
            parser.error('symlink compiler input')
        if path.is_file():
            if not path.stat().st_size:
                parser.error('empty compiler input: ' + name)
            inputs[name] = digest(path)
    if not inputs:
        parser.error('no compiler inputs')
    print(json.dumps(dict(schema=1, profile=args.profile, revision=args.revision,
                          producer=producer, inputs=inputs), sort_keys=True))


if __name__ == '__main__':
    main()
