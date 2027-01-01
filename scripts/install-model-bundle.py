#!/usr/bin/env python3
"""Download, verify, safely extract, and stage a pinned model Release bundle."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = 'ericyeh92094/securetalkmobile'
API = f'https://api.github.com/repos/{REPOSITORY}'
NOTICE_NAME = 'MODEL-BUNDLE-NOTICE.txt'


def sha256(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(4 * 1024 * 1024), b''):
            value.update(chunk)
    return value.hexdigest()


def fetch(url, destination):
    request = urllib.request.Request(url, headers={'User-Agent': 'SecureTalkMobile-model-installer'})
    with urllib.request.urlopen(request, timeout=60) as response, destination.open('wb') as output:
        shutil.copyfileobj(response, output, length=4 * 1024 * 1024)


def verify_file(path, record):
    if not path.is_file() or path.stat().st_size != record['size']:
        raise ValueError(f'Missing file or size mismatch: {path.name}')
    if sha256(path) != record['sha256']:
        raise ValueError(f'SHA-256 mismatch: {path.name}')


def download_bundle(version, cache):
    tag = f'models-v{version}'
    release_url = f'{API}/releases/tags/{tag}'
    request = urllib.request.Request(release_url, headers={
        'Accept': 'application/vnd.github+json',
        'User-Agent': 'SecureTalkMobile-model-installer',
    })
    with urllib.request.urlopen(request, timeout=30) as response:
        release = json.load(response)
    if release.get('tag_name') != tag or release.get('draft') or not release.get('published_at'):
        raise ValueError(f'No published model bundle release for {tag}.')
    if not release.get('assets'):
        raise ValueError('Model release has no assets.')
    assets = {asset['name']: asset['browser_download_url'] for asset in release.get('assets', [])}
    manifest_name = 'model-bundle-manifest.json'
    if manifest_name not in assets:
        raise ValueError('Model bundle release is missing its manifest.')
    cache.mkdir(parents=True, exist_ok=True)
    manifest_path = cache / manifest_name
    fetch(assets[manifest_name], manifest_path)
    manifest = json.loads(manifest_path.read_text())
    if (manifest.get('format_version') != 1 or manifest.get('repository') != REPOSITORY
            or manifest.get('version') != version
            or manifest.get('release_tag') != tag or manifest.get('license') != 'MIT'):
        raise ValueError('Bundle manifest repository, version, tag, or license is invalid.')
    for part in manifest.get('parts', []):
        name = part.get('name', '')
        if name not in assets or Path(name).name != name:
            raise ValueError(f'Release is missing a safe archive part: {name}')
        destination = cache / name
        if destination.exists():
            try:
                verify_file(destination, part)
                continue
            except ValueError:
                destination.unlink()
        fetch(assets[name], destination)
        verify_file(destination, part)
    return manifest, cache


def verify_model_records(manifest):
    expected = json.loads((ROOT / 'docs/models.json').read_text())['files']
    expected_by_path = {
        item['name']: {'sha256': item['sha256'], 'size': item['size']}
        for item in expected
    }
    notice_path = ROOT / 'docs/MODEL-BUNDLE-NOTICE.txt'
    expected_by_path[NOTICE_NAME] = {
        'sha256': sha256(notice_path),
        'size': notice_path.stat().st_size,
    }
    records = manifest.get('files', [])
    packaged = {item['path']: item for item in records}
    if len(packaged) != len(records):
        raise ValueError('Duplicate file entries in model bundle manifest.')
    if set(packaged) != set(expected_by_path) | {NOTICE_NAME}:
        raise ValueError('Bundle file inventory does not match the repository model manifest.')
    for name, record in expected_by_path.items():
        if (packaged[name].get('sha256') != record['sha256']
                or packaged[name].get('size') != record['size']):
            raise ValueError(f'Bundle file is not pinned by this checkout: {name}')


def assemble_archive(manifest, cache, archive_path):
    archive_record = manifest.get('archive', {})
    if (archive_record.get('name') != f"securetalk-models-{manifest['version']}.zip"
            or not 0 < archive_record.get('size', 0) <= 5 * 1024**3
            or not re.fullmatch(r'[0-9a-f]{64}', archive_record.get('sha256', ''))):
        raise ValueError('Invalid archive metadata in model bundle manifest.')
    parts = manifest.get('parts', [])
    if not 1 <= len(parts) <= 10:
        raise ValueError('Model bundle has no archive parts.')
    total = 0
    for index, part in enumerate(parts, 1):
        expected_name = f"securetalk-models-{manifest['version']}.zip.{index:03d}"
        if (part.get('name') != expected_name or not 0 < part.get('size', 0) <= 1024**3
                or not re.fullmatch(r'[0-9a-f]{64}', part.get('sha256', ''))):
            raise ValueError(f'Invalid model archive part record: {expected_name}')
        verify_file(cache / expected_name, part)
        total += part['size']
    if total != archive_record['size']:
        raise ValueError('Archive part sizes do not sum to the manifest archive size.')
    with archive_path.open('wb') as output:
        for part in parts:
            with (cache / part['name']).open('rb') as stream:
                shutil.copyfileobj(stream, output, length=4 * 1024 * 1024)
    if archive_path.stat().st_size != archive_record['size'] or sha256(archive_path) != archive_record['sha256']:
        archive_path.unlink(missing_ok=True)
        raise ValueError('Reassembled model ZIP failed size/SHA-256 verification.')


def safe_extract(archive_path, destination, manifest):
    expected = {item['path']: item for item in manifest['files']}
    with zipfile.ZipFile(archive_path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or set(names) != set(expected):
            raise ValueError('ZIP inventory does not match the trusted manifest.')
        for info in archive.infolist():
            name = info.filename
            path = PurePosixPath(name)
            mode = info.external_attr >> 16
            if (path.is_absolute() or '..' in path.parts or '\\' in name
                    or (mode & 0o170000) == 0o120000 or info.is_dir()):
                raise ValueError(f'Unsafe archive entry: {name}')
            target = destination.joinpath(*path.parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(info) as source, target.open('wb') as output:
                shutil.copyfileobj(source, output, length=4 * 1024 * 1024)
            verify_file(target, expected[name])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version', required=True, help='Pinned model release version, e.g. 1.0.0')
    parser.add_argument('--platform', choices=['all', 'ios', 'android'], default='all')
    parser.add_argument('--cache', type=Path, default=ROOT / '.model-cache')
    parser.add_argument('--offline', action='store_true', help='Use previously downloaded manifest/parts only')
    parser.add_argument('--dry-run', action='store_true', help='Verify bundle but do not stage app model files')
    args = parser.parse_args()
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,63}', args.version):
        raise ValueError('Invalid version string.')

    cache = args.cache.resolve() / f'models-v{args.version}'
    if args.offline:
        manifest_path = cache / 'model-bundle-manifest.json'
        manifest = json.loads(manifest_path.read_text())
        if (manifest.get('format_version') != 1
                or manifest.get('repository') != REPOSITORY or manifest.get('version') != args.version
                or manifest.get('release_tag') != f'models-v{args.version}'
                or manifest.get('license') != 'MIT'):
            raise ValueError('Cached bundle manifest is not pinned to this repository/version.')
    else:
        manifest, cache = download_bundle(args.version, cache)
    verify_model_records(manifest)

    with tempfile.TemporaryDirectory(prefix='securetalk-models-') as temp:
        temp = Path(temp)
        archive_path = temp / manifest['archive']['name']
        extracted = temp / 'models'
        extracted.mkdir()
        try:
            assemble_archive(manifest, cache, archive_path)
            safe_extract(archive_path, extracted, manifest)
        finally:
            archive_path.unlink(missing_ok=True)
        command = [sys.executable, str(ROOT / 'scripts/prepare-assets.py'),
                   '--source', str(extracted), '--platform', args.platform]
        if args.dry_run:
            command.append('--dry-run')
        subprocess.run(command, cwd=ROOT, check=True)


if __name__ == '__main__':
    try:
        main()
    except (OSError, KeyError, ValueError, json.JSONDecodeError,
            urllib.error.URLError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
