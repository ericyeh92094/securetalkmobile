#!/usr/bin/env python3
"""Verify model assets, package them for a GitHub Release, and split the ZIP."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = 'ericyeh92094/securetalkmobile'
PART_SIZE = 1024 * 1024 * 1024
NOTICE_NAME = 'MODEL-BUNDLE-NOTICE.txt'
NOTICE_PATH = ROOT / 'docs/MODEL-BUNDLE-NOTICE.txt'


def sha256(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(4 * 1024 * 1024), b''):
            value.update(chunk)
    return value.hexdigest()


def load_model_manifest():
    data = json.loads((ROOT / 'docs/models.json').read_text())
    return data['files']


def split_file(path, output_dir, version):
    result = []
    with path.open('rb') as stream:
        index = 1
        while True:
            name = f'securetalk-models-{version}.zip.{index:03d}'
            part = output_dir / name
            remaining = PART_SIZE
            with part.open('wb') as output:
                while remaining:
                    chunk = stream.read(min(remaining, 4 * 1024 * 1024))
                    if not chunk:
                        break
                    output.write(chunk)
                    remaining -= len(chunk)
            if part.stat().st_size == 0:
                part.unlink()
                break
            result.append({
                'name': name,
                'size': part.stat().st_size,
                'sha256': sha256(part),
            })
            index += 1
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path,
                        help='Directory containing manifest-relative model paths')
    parser.add_argument('--version', required=True,
                        help='Release version, for example 1.0.0')
    parser.add_argument('--output', type=Path,
                        help='Output directory (default: model-dist/<version>)')
    args = parser.parse_args()
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,63}', args.version):
        raise ValueError('Invalid version string.')

    source = args.source.resolve(strict=True)
    if not source.is_dir():
        raise ValueError(f'Not a source directory: {source}')
    output = (args.output or ROOT / 'model-dist' / args.version).resolve()
    if output == source or source in output.parents or output in source.parents:
        raise ValueError('Output and source directories must be separate.')
    if output.exists() and any(output.iterdir()):
        raise ValueError(f'Output directory must be empty: {output}')
    output.mkdir(parents=True, exist_ok=True)

    expected = load_model_manifest()
    files = []
    for item in expected:
        relative = PurePosixPath(item['name'])
        if relative.is_absolute() or '..' in relative.parts:
            raise ValueError(f'Unsafe model manifest path: {relative}')
        path = source.joinpath(*relative.parts)
        if item['name'] == 'tokens.txt' and not path.exists():
            path = source / 'tokens 2.txt'
        current = path
        has_symlink = False
        while current != source and source in current.parents:
            has_symlink |= current.is_symlink()
            current = current.parent
        if has_symlink or not path.is_file():
            raise ValueError(f'Missing or symlinked model asset: {path}')
        actual = sha256(path)
        if actual != item['sha256'] or path.stat().st_size != item['size']:
            raise ValueError(f'SHA-256 mismatch: {path}; package not created.')
        files.append({
            'path': relative.as_posix(),
            'source': path,
            'size': path.stat().st_size,
            'sha256': actual,
        })

    model = next(f for f in files if f['path'] == 'qwen3/small.bin')
    if not 1024**3 < model['size'] <= 2 * 1024**3:
        raise ValueError('Qwen model size does not match the two-part Android layout.')

    archive_name = f'securetalk-models-{args.version}.zip'
    archive_path = output / archive_name
    notice_bytes = NOTICE_PATH.read_bytes()
    with zipfile.ZipFile(archive_path, 'w', compression=zipfile.ZIP_STORED,
                         allowZip64=True) as archive:
        for item in files:
            archive.write(item['source'], item['path'])
        archive.write(NOTICE_PATH, NOTICE_NAME)

    archive_sha = sha256(archive_path)
    parts = split_file(archive_path, output, args.version)
    archive_size = archive_path.stat().st_size
    archive_path.unlink()
    file_records = [
        {key: value for key, value in item.items() if key != 'source'}
        for item in files
    ]
    manifest = {
        'format_version': 1,
        'repository': REPOSITORY,
        'license': 'MIT',
        'license_basis': 'Repository maintainer declaration; see MODEL-BUNDLE-NOTICE.txt',
        'version': args.version,
        'release_tag': f'models-v{args.version}',
        'created_utc': datetime.now(timezone.utc).isoformat(),
        'archive': {
            'name': archive_name,
            'size': archive_size,
            'sha256': archive_sha,
        },
        'parts': parts,
        'files': file_records + [{
            'path': NOTICE_NAME,
            'size': len(notice_bytes),
            'sha256': hashlib.sha256(notice_bytes).hexdigest(),
        }],
    }
    manifest_path = output / 'model-bundle-manifest.json'
    manifest_path.write_text(json.dumps(manifest, indent=2) + '\n')
    print(f'Created {archive_size:,}-byte model bundle in {output}')
    print(f'Archive SHA-256: {archive_sha}')
    print(f'Release tag: {manifest["release_tag"]}; parts: {len(parts)}')
    print(f'Manifest: {manifest_path}')


if __name__ == '__main__':
    try:
        main()
    except (OSError, KeyError, ValueError, json.JSONDecodeError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
