#!/usr/bin/env python3
"""Check source-only repository contents without altering the Git index."""
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
FORBIDDEN_SUFFIXES = {'.onnx', '.so', '.dylib', '.a', '.o', '.apk', '.aab',
                      '.ipa', '.jks', '.keystore', '.p12', '.mobileprovision', '.log'}
FORBIDDEN_DIRS = {'build', '.gradle', '.cxx', '.idea', 'DerivedData', 'xcuserdata'}


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT)


def main():
    failures = []
    paths = set(git('ls-files', '-c', '-o', '--exclude-standard', '-z').split(b'\0'))
    checked = 0
    for raw in sorted(paths):
        if not raw:
            continue
        relative = Path(raw.decode('utf-8'))
        path = ROOT / relative
        if path.is_symlink():
            resolved = path.resolve()
            if (path.readlink().is_absolute() or not resolved.is_file()
                    or ROOT not in resolved.parents):
                failures.append(f'Broken/nonportable source symlink: {relative}')
                continue
        if not path.is_file():  # Pending deletions are intentional during restructuring.
            continue
        checked += 1
        if (path.suffix in FORBIDDEN_SUFFIXES or '.bin' in path.suffixes
                or relative.name in {'keystore.properties', 'local.properties', '.DS_Store'}
                or any(p in FORBIDDEN_DIRS or p.startswith('build-')
                       for p in relative.parts[:-1])):
            failures.append(f'Generated/model/private file: {relative}')
        if path.stat().st_size > 50 * 1024 * 1024:
            failures.append(f'File exceeds 50 MiB: {relative}')
        if path.stat().st_size < 1024 * 1024:
            content = path.read_bytes()
            if re.search(rb'^-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----',
                         content, re.MULTILINE):
                failures.append(f'Private key: {relative}')
    ignored = [
        'build-ios/CMakeCache.txt', 'build-android-arm64-v8a/CMakeCache.txt',
        'android/SherpaOnnx/app/release/app-release.aab',
        'android/SherpaOnnx/qwen3_assets_1/src/main/assets/qwen3/small.bin.part_aa',
        'ios-swift/SecureTalkiOS/qwen3/small.bin',
        'ios-swift/SecureTalkiOS/tokens 2.txt', 'android/SherpaOnnx/keystore.properties',
    ]
    for path in ignored:
        if subprocess.run(['git', 'check-ignore', '--no-index', '-q', path], cwd=ROOT).returncode:
            failures.append(f'Missing ignore rule: {path}')
    for path in ['build-ios.sh', 'build-android-arm64-v8a.sh',
                 'android/SherpaOnnx/gradle/wrapper/gradle-wrapper.jar']:
        if not (ROOT / path).is_file():
            failures.append(f'Missing build tool: {path}')
        elif subprocess.run(['git', 'check-ignore', '--no-index', '-q', path], cwd=ROOT).returncode == 0:
            failures.append(f'Build tool is ignored: {path}')
    if failures:
        print('\n'.join(failures), file=sys.stderr)
        return 1
    print(f'Repository check passed ({checked} source/configuration files).')
    return 0


if __name__ == '__main__':
    sys.exit(main())
