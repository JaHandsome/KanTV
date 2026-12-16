#!/usr/bin/env python3
"""Fail closed on common private files, personal paths and deployment defaults; never print values."""
from __future__ import annotations
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys

PRIVATE_FILE = re.compile(r'(^|/)(\.env(?:\..*)?|local\.properties|settings\.json|hub_client_token\.txt|[^/]*\.(?:jks|keystore|p12|apk|aab))$', re.IGNORECASE)
PRIVATE_DIR = re.compile(r'(^|/)(?:\.signing|\.private|\.archive|deliveries|runtime|bundled-default)(/|$)|^server/data/')
PERSONAL_PATH = re.compile(r'/Users/[A-Za-z0-9_.-]{2,}(?:/|\b)|/volume\d+/')
PRIVATE_IP = re.compile(r'(?<![\d.])(?:100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}|10\.(?:\d{1,3}\.){2}\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})(?![\d.])')
SECRET = re.compile(r'-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----|\bgh[pousr]_[A-Za-z0-9]{25,}|\bgithub_pat_[A-Za-z0-9_]{35,}|\bAKIA[A-Z0-9]{16}|\bsk-(?:proj-)?[A-Za-z0-9_-]{32,}')
EXAMPLE_IPS = {'10.0.2.2', '192.168.1.10', '192.168.1.100', '192.168.1.2'}
# Only complete quoted standards in the policy module are exempt; the rest of
# the same line still goes through the normal private-address scan.
RFC1918_CONFIG_LITERAL = re.compile(
    r'''(?<![\w'"\\])(['"])(?:10\.0\.0\.0/8|172\.16\.0\.0/12|192\.168\.0\.0/16)\1(?![\w'"\\])''')
CGNAT_NET_LITERAL = re.compile(r"""ipaddress\.ip_network\((['"])100\.64\.0\.0/10\1\)""")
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
        return [name for name in names if (root/name).is_symlink() or (root/name).is_file()]
    ignored = subprocess.run(['git', 'check-ignore', '--no-index', '-z', '--stdin'], cwd=root,
                             input=('\0'.join(names)+'\0').encode(), capture_output=True, check=False)
    if ignored.returncode not in (0, 1):
        raise RuntimeError('cannot determine ignored private files')
    excluded = set(ignored.stdout.decode().split('\0'))
    return [name for name in names if name not in excluded and ((root/name).is_symlink() or (root/name).is_file())]


def _index_entries(root: Path, *, export_candidate: bool) -> list[tuple[str, str, bool]]:
    """Return path, blob and link flag from the same index snapshot."""
    result = subprocess.run(
        ['git', 'ls-files', '-z', '--stage'],
        cwd=root,
        capture_output=True,
        check=False,
    )
    if result.returncode:
        raise RuntimeError('public check requires a Git checkout')
    entries: list[tuple[str, str, bool]] = []
    seen: set[tuple[str, str, bool]] = set()
    for record in result.stdout.decode('utf-8').split('\0'):
        if not record:
            continue
        meta, name = record.split('\t', 1)
        mode, oid, _stage = meta.split(' ', 2)
        if mode == '160000':
            continue
        key = (name, oid, mode == '120000')
        if key not in seen:
            seen.add(key)
            entries.append(key)
    entries.sort()
    if not export_candidate or not entries:
        return entries
    names = sorted({name for name, _, _ in entries})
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
    return [entry for entry in entries if entry[0] not in excluded]


def staged_entries(root: Path, *, export_candidate: bool = False) -> list[tuple[str, str]]:
    return [(name, oid) for name, oid, _ in _index_entries(root, export_candidate=export_candidate)]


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


def _private_path(name: str) -> bool:
    return bool(PRIVATE_FILE.search(name) or PRIVATE_DIR.search(name) or name in {
        'docs/PLAYBACK_STABLE_BASELINE.json', 'docs/M3U_BASELINE_GECKO_20261014.json',
        'docs/GITHUB_CLOSEOUT_V53_20261014.json',
    })


def violations(name: str, data: bytes, *, symlink: bool = False) -> list[tuple[int, str]]:
    hits = []
    if symlink:
        target = os.path.normpath(os.path.join(os.path.dirname(name), os.fsdecode(data)))
        if (os.path.isabs(target) or target == '..' or target.startswith('..' + os.sep)
                or _private_path(target)):
            hits.append((0, 'private-link-target'))
    if name in LEGACY_FFMPEG_AAR_PATHS or hashlib.sha256(data).hexdigest() == LEGACY_FFMPEG_AAR_SHA256:
        hits.append((0, 'legacy-ffmpeg-binary'))
    if _private_path(name):
        hits.append((0, 'private-file'))
    # Only skip known binary formats with the corresponding magic bytes.
    suffix = Path(name).suffix.lower()
    if ((suffix in {'.jar', '.aar', '.zip', '.apk', '.aab'} and data.startswith(b'PK\x03\x04'))
            or (suffix == '.png' and data.startswith(b'\x89PNG\r\n\x1a\n'))
            or (suffix in {'.jpg', '.jpeg'} and data.startswith(b'\xff\xd8\xff'))
            or (suffix == '.so' and data.startswith(b'\x7fELF'))):
        return hits
    text = data.decode('utf-8', errors='replace').replace('\x00', ' ')
    is_test = '/src/test/' in name or '/src/androidTest/' in name or name.startswith('server/tests/') or name.startswith('tools/test') or '/test_' in name
    for number, line in enumerate(text.splitlines(), 1):
        if PERSONAL_PATH.search(line):
            hits.append((number, 'personal-path'))
        if SECRET.search(line):
            hits.append((number, 'secret-format'))
        address_line = (RFC1918_CONFIG_LITERAL.sub(' ', line)
                        if name == 'server/app/config.py' else line)
        if name == 'server/app/net.py':
            address_line = CGNAT_NET_LITERAL.sub(' ', address_line)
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
            entries = _index_entries(root, export_candidate=args.export_candidate)
            blobs = read_git_blobs(root, [oid for _, oid, _ in entries])
            file_count = len(entries)
            failures = [
                (name, line, reason)
                for name, oid, symlink in entries
                for line, reason in violations(name, blobs[oid], symlink=symlink)
            ]
        else:
            names = public_paths(root, export_candidate=args.export_candidate)
            file_count = len(names)
            failures = []
            for name in names:
                path = root / name
                symlink = path.is_symlink()
                # Git publishes the link text. Never follow it into private data.
                data = os.fsencode(os.readlink(path)) if symlink else path.read_bytes()
                failures.extend((name, line, reason)
                                for line, reason in violations(name, data, symlink=symlink))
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
