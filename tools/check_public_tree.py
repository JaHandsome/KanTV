#!/usr/bin/env python3
"""Fail closed on common private files, personal paths and deployment defaults; never print values."""
from __future__ import annotations
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys

PRIVATE_FILE = re.compile(r'(^|/)(\.env(?:\..*)?|settings\.json|hub_client_token\.txt|[^/]*\.(?:jks|keystore|p12|apk|aab))$')
PRIVATE_DIR = re.compile(r'(^|/)(?:\.signing|\.private|\.archive|deliveries|runtime|bundled-default)(/|$)|^server/data/')
PERSONAL_PATH = re.compile(r'/Users/[A-Za-z0-9_.-]{2,}(?:/|\b)|/volume\d+/')
PRIVATE_IP = re.compile(r'(?<![\d.])(?:10\.(?:\d{1,3}\.){2}\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})(?![\d.])')
SECRET = re.compile(r'-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----|\bgh[pousr]_[A-Za-z0-9]{25,}|\bgithub_pat_[A-Za-z0-9_]{35,}|\bAKIA[A-Z0-9]{16}|\bsk-(?:proj-)?[A-Za-z0-9_-]{32,}')
EXAMPLE_IPS = {'10.0.2.2', '192.168.1.10', '192.168.1.100', '192.168.1.2'}
# Only complete quoted standards in the policy module are exempt; the rest of
# the same line still goes through the normal private-address scan.
RFC1918_CONFIG_LITERAL = re.compile(
    r'''(?<![\w'"\\])(['"])(?:10\.0\.0\.0/8|172\.16\.0\.0/12|192\.168\.0\.0/16)\1(?![\w'"\\])''')
LEGACY_FFMPEG_AAR_PATHS = {
    'app/libs/media3-decoder-ffmpeg-1.11.0-mp3.aar',
    'app/libs/media3-decoder-ffmpeg-1.11.0.aar',
}
LEGACY_FFMPEG_AAR_SHA256 = 'f0ddd7d528320d508713be055e7fa69b24529fecc89d2ee0746916eceefeff38'


def public_paths(root: Path, *, export_candidate: bool = False) -> list[str]:
    result = subprocess.run(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'],
                            cwd=root, capture_output=True, check=False)
    if result.returncode:
        raise RuntimeError('public check requires a Git checkout')
    names = sorted(set(filter(None, result.stdout.decode().split('\0'))))
    if not export_candidate:
        return [name for name in names if (root/name).is_file()]
    ignored = subprocess.run(['git', 'check-ignore', '--no-index', '-z', '--stdin'], cwd=root,
                             input=('\0'.join(names)+'\0').encode(), capture_output=True, check=False)
    if ignored.returncode not in (0, 1):
        raise RuntimeError('cannot determine ignored private files')
    excluded = set(ignored.stdout.decode().split('\0'))
    return [name for name in names if name not in excluded and (root/name).is_file()]


def staged_entries(root: Path, *, export_candidate: bool = False) -> list[tuple[str, str]]:
    """Return sorted (path, blob_oid) pairs from the Git index (excluding gitlinks)."""
    result = subprocess.run(
        ['git', 'ls-files', '-z', '--stage'],
        cwd=root,
        capture_output=True,
        check=False,
    )
    if result.returncode:
        raise RuntimeError('public check requires a Git checkout')
    entries: list[tuple[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for record in result.stdout.decode('utf-8').split('\0'):
        if not record:
            continue
        meta, name = record.split('\t', 1)
        mode, oid, _stage = meta.split(' ', 2)
        if mode == '160000':
            continue
        key = (name, oid)
        if key not in seen:
            seen.add(key)
            entries.append(key)
    entries.sort()
    if not export_candidate or not entries:
        return entries
    names = sorted({name for name, _ in entries})
    ignored = subprocess.run(
        ['git', 'check-ignore', '--no-index', '-z', '--stdin'],
        cwd=root,
        input=('\0'.join(names) + '\0').encode('utf-8'),
        capture_output=True,
        check=False,
    )
    if ignored.returncode not in (0, 1):
        raise RuntimeError('cannot determine ignored private files')
    excluded = set(ignored.stdout.decode('utf-8').split('\0'))
    return [(name, oid) for name, oid in entries if name not in excluded]


def read_git_blobs(root: Path, oids: list[str]) -> dict[str, bytes]:
    """Read staged blob objects from Git without touching working-tree files."""
    blobs: dict[str, bytes] = {}
    unique_oids = sorted(set(oids))
    chunk_size = 128
    for start in range(0, len(unique_oids), chunk_size):
        chunk = unique_oids[start : start + chunk_size]
        result = subprocess.run(
            ['git', 'cat-file', '--batch'],
            cwd=root,
            input=('\n'.join(chunk) + '\n').encode('ascii'),
            capture_output=True,
            check=False,
        )
        if result.returncode:
            raise RuntimeError('failed to read staged Git blobs')
        out = result.stdout
        offset = 0
        for expected_oid in chunk:
            nl = out.find(b'\n', offset)
            if nl == -1:
                raise RuntimeError(f'truncated git cat-file output for {expected_oid}')
            header = out[offset:nl].decode('ascii', errors='replace')
            parts = header.split(' ')
            if len(parts) != 3 or parts[1] != 'blob':
                raise RuntimeError(f'unexpected git object header for {expected_oid}: {header}')
            oid, _obj_type, size_str = parts
            size = int(size_str)
            data_start = nl + 1
            data_end = data_start + size
            if data_end + 1 > len(out) or out[data_end : data_end + 1] != b'\n':
                raise RuntimeError(f'malformed git cat-file payload for {oid}')
            blobs[oid] = out[data_start:data_end]
            offset = data_end + 1
        if offset != len(out):
            raise RuntimeError('unexpected trailing bytes in git cat-file output')
    return blobs


def staged_files(root: Path, *, export_candidate: bool = False) -> list[tuple[str, bytes]]:
    """Return sorted (path, staged_blob_bytes) pairs from the Git index."""
    entries = staged_entries(root, export_candidate=export_candidate)
    blobs = read_git_blobs(root, [oid for _, oid in entries])
    return [(name, blobs[oid]) for name, oid in entries]


def violations(name: str, data: bytes) -> list[tuple[int, str]]:
    hits = []
    if name in LEGACY_FFMPEG_AAR_PATHS or hashlib.sha256(data).hexdigest() == LEGACY_FFMPEG_AAR_SHA256:
        hits.append((0, 'legacy-ffmpeg-binary'))
    if PRIVATE_FILE.search(name) or PRIVATE_DIR.search(name) or name in {
        'docs/PLAYBACK_STABLE_BASELINE.json', 'docs/M3U_BASELINE_GECKO_20261014.json',
        'docs/GITHUB_CLOSEOUT_V53_20261014.json',
    }:
        hits.append((0, 'private-file'))
    if b'\x00' in data:
        return hits
    try:
        text = data.decode('utf-8')
    except UnicodeDecodeError:
        return hits
    is_test = '/src/test/' in name or '/src/androidTest/' in name or name.startswith('server/tests/') or name.startswith('tools/test') or '/test_' in name
    for number, line in enumerate(text.splitlines(), 1):
        if PERSONAL_PATH.search(line):
            hits.append((number, 'personal-path'))
        if SECRET.search(line):
            hits.append((number, 'secret-format'))
        address_line = (RFC1918_CONFIG_LITERAL.sub(' ', line)
                        if name == 'server/app/config.py' else line)
        if not is_test and any(m.group() not in EXAMPLE_IPS for m in PRIVATE_IP.finditer(address_line)):
            hits.append((number, 'private-deployment-address'))
    return hits


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--staged', action='store_true',
                        help='Inspect staged Git index entries and blob contents instead of working-tree files')
    parser.add_argument('--export-candidate', action='store_true',
                        help='Filter private tracked legacy files only while preparing an export; never use in CI')
    args = parser.parse_args(argv)
    root = args.root.resolve()
    try:
        if args.staged:
            entries = staged_entries(root, export_candidate=args.export_candidate)
            blobs = read_git_blobs(root, [oid for _, oid in entries])
            file_count = len(entries)
            failures = [
                (name, line, reason)
                for name, oid in entries
                for line, reason in violations(name, blobs[oid])
            ]
        else:
            names = public_paths(root, export_candidate=args.export_candidate)
            file_count = len(names)
            failures = [
                (name, line, reason)
                for name in names
                for line, reason in violations(name, (root / name).read_bytes())
            ]
    except (OSError, RuntimeError) as error:
        print(f'Public-tree check failed closed: {error}', file=sys.stderr)
        return 2
    for name, line, reason in failures:
        print(f'{name}:{line}: {reason}')
    mode = ' (staged)' if args.staged else ''
    print(f'Public-tree check{mode}: {file_count} files, {len(failures)} violations (values suppressed)')
    return 1 if failures else 0


if __name__ == '__main__':
    sys.exit(main())
