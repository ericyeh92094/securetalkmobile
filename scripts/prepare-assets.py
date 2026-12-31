#!/usr/bin/env python3
"""Validate externally supplied assets before staging ignored app resources."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
PART_SIZE = 1000 * 1024 * 1024


def digest(path):
    result = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(2 * 1024 * 1024), b''):
            result.update(chunk)
    return result.hexdigest()


def stage(source, destination, expected):
    destination.parent.mkdir(parents=True, exist_ok=True)
    if source.resolve() == destination.resolve():
        return
    if destination.exists() and digest(destination) == expected:
        return
    temporary = destination.with_name(destination.name + '.tmp')
    shutil.copyfile(source, temporary)
    temporary.replace(destination)


def split_model(source, android):
    size = source.stat().st_size
    if not PART_SIZE < size <= 2 * PART_SIZE:
        raise ValueError('Qwen model must fit the existing two-part asset layout.')
    destinations = [
        android / 'qwen3_assets_1/src/main/assets/qwen3/small.bin.part_aa',
        android / 'qwen3_assets_2/src/main/assets/qwen3/small.bin.part_ab',
    ]
    with source.open('rb') as stream:
        for destination in destinations:
            destination.parent.mkdir(parents=True, exist_ok=True)
            temporary = destination.with_name(destination.name + '.tmp')
            with temporary.open('wb') as output:
                remaining = PART_SIZE
                while remaining:
                    chunk = stream.read(min(remaining, 2 * 1024 * 1024))
                    if not chunk:
                        break
                    output.write(chunk)
                    remaining -= len(chunk)
            temporary.replace(destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path)
    parser.add_argument('--platform', choices=['all', 'ios', 'android'], default='all')
    parser.add_argument('--asr-only', action='store_true')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    files = json.loads((ROOT / 'docs/models.json').read_text())['files']
    verified = []
    for item in files:
        if args.asr_only and item['group'] == 'summary':
            continue
        source = args.source / item['name']
        if item['name'] == 'tokens.txt' and not source.exists():
            source = args.source / 'tokens 2.txt'
        if not source.is_file():
            raise ValueError(f'Missing asset: {source}. See docs/MODELS.md.')
        if digest(source) != item['sha256']:
            raise ValueError(f'SHA-256 mismatch: {source}; no assets have been staged.')
        verified.append((item, source))
    # Validate the complete set before making any changes.
    if not args.asr_only:
        model = args.source / 'qwen3/small.bin'
        if not PART_SIZE < model.stat().st_size <= 2 * PART_SIZE:
            raise ValueError('Qwen model does not fit the two asset packs.')
    if args.dry_run:
        print(f'Validated {len(verified)} assets; no files written.')
        return
    ios = ROOT / 'ios-swift/SecureTalkiOS'
    android = ROOT / 'android/SherpaOnnx'
    for item, source in verified:
        name = item['name']
        if args.platform in ['all', 'ios']:
            destination = ios / ('tokens 2.txt' if name == 'tokens.txt' else name)
            stage(source, destination, item['sha256'])
        if args.platform in ['all', 'android']:
            if item['group'] == 'asr':
                directory = android / 'asr_assets/src/main/assets'
                stage(source, directory / name, item['sha256'])
                if name == 'tokens.txt':
                    stage(source, directory / 'tokens 2.txt', item['sha256'])
            elif name == 'qwen3/small.bin':
                split_model(source, android)
            else:
                stage(source, android / 'qwen3_assets_1/src/main/assets' / name,
                      item['sha256'])
    print(f'Staged {len(verified)} validated assets for {args.platform}.')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
