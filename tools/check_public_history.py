#!/usr/bin/env python3
"""Reject private commit emails and the legacy FFmpeg AAR in publication history."""
from __future__ import annotations

import argparse
from collections.abc import Sequence
import os
from pathlib import Path
import re
import subprocess
import sys

from check_public_tree import LEGACY_FFMPEG_AAR_PATHS

LEGACY_FFMPEG_AAR_BLOBS = {'a64d0d6ffa2e7788fbee002486927ae08381f30f'}


def git(root: Path, *args: str, input_bytes: bytes | None = None) -> bytes:
    env = os.environ.copy()
    env['GIT_NO_REPLACE_OBJECTS'] = '1'
    result = subprocess.run(['git', *args], cwd=root, input=input_bytes, env=env,
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
    if result.returncode:
        raise RuntimeError('Git history inspection failed')
    return result.stdout


def _resolve_revs(root: Path, revs: Sequence[str]) -> list[str]:
    resolved: list[str] = []
    seen: set[str] = set()
    for raw_rev in revs:
        rev = raw_rev.strip()
        if not rev or rev.startswith('-') or rev.startswith('^') or '..' in rev:
            raise RuntimeError(f'invalid revision specifier: {raw_rev!r}')
        oid = git(root, 'rev-parse', '--verify', f'{rev}^{{commit}}').decode('ascii').strip()
        if oid not in seen:
            seen.add(oid)
            resolved.append(oid)
    if not resolved:
        raise RuntimeError('at least one revision is required')
    return resolved


def _reviewed_email(email: str) -> bool:
    return email.lower() == 'noreply@github.com' or re.fullmatch(
        r'[^@\s]+@users\.noreply\.github\.com', email, re.IGNORECASE) is not None


def check_history(root: Path, *, all_refs: bool = False,
                  revs: Sequence[str] | None = None,
                  legacy_blobs: set[str] | None = None) -> list[tuple[str, str]]:
    """Return safe (category, object id/path label) violations without reading blob data."""
    if all_refs and revs is not None:
        raise RuntimeError('--all cannot be combined with --rev')
    root = root.resolve()
    grafts_value = git(root, 'rev-parse', '--git-path', 'info/grafts').decode().strip()
    grafts_path = Path(grafts_value)
    if not grafts_path.is_absolute():
        grafts_path = root / grafts_path
    if grafts_path.exists() and grafts_path.read_bytes().strip():
        raise RuntimeError('non-empty Git grafts file; history cannot be verified safely')

    shallow = git(root, 'rev-parse', '--is-shallow-repository').strip()
    if shallow != b'false':
        raise RuntimeError('shallow Git checkout; fetch complete history before checking')

    if all_refs:
        ref_args = ['--all']
    elif revs is not None:
        ref_args = _resolve_revs(root, revs)
    else:
        ref_args = ['HEAD']

    commits = git(root, 'rev-list', *ref_args).splitlines()
    if not commits:
        raise RuntimeError('Git history has no commits')

    path_args = ['log', '--full-history', '--format=', '--name-only', *ref_args, '--']
    path_args.extend(f':(literal){name}' for name in sorted(LEGACY_FFMPEG_AAR_PATHS))
    path_output = git(root, *path_args)
    paths = set(path_output.decode('utf-8', errors='replace').splitlines())
    findings = [('legacy-ffmpeg-path', name) for name in sorted(paths & LEGACY_FFMPEG_AAR_PATHS)]

    known_blobs = LEGACY_FFMPEG_AAR_BLOBS if legacy_blobs is None else legacy_blobs
    object_ids = git(root, 'rev-list', '--objects', '--no-object-names', *ref_args).splitlines()
    matched = sorted({oid.decode('ascii') for oid in object_ids if oid.decode('ascii') in known_blobs})
    findings.extend(('legacy-ffmpeg-blob', oid) for oid in matched)
    # Publication history uses GitHub privacy addresses; never print rejected addresses.
    metadata = git(root, 'log', '--format=%H%x00%ae%x00%ce', *ref_args)
    for line in metadata.decode('utf-8', errors='replace').splitlines():
        commit, author, committer = line.split('\0')
        for role, email in (('author', author), ('committer', committer)):
            if not _reviewed_email(email):
                findings.append((f'unreviewed-{role}-email', commit))
    if all_refs:
        tags = git(root, 'for-each-ref', '--format=%(objecttype)%00%(objectname)%00%(taggeremail)')
        for line in sorted(set(tags.splitlines())):
            kind, oid, email = line.split(b'\0')
            if kind == b'tag' and not _reviewed_email(
                    email.decode('utf-8', errors='replace').removeprefix('<').removesuffix('>')):
                findings.append(('unreviewed-tagger-email', oid.decode('ascii')))
    return findings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--all', action='store_true',
                        help='audit every ref; use for an isolated public mirror')
    parser.add_argument('--rev', action='append', dest='revs',
                        help='audit full ancestry of a specific revision (repeatable; defaults to HEAD)')
    args = parser.parse_args(argv)
    try:
        findings = check_history(args.root, all_refs=args.all, revs=args.revs)
    except (OSError, RuntimeError) as error:
        print(f'Public-history check failed closed: {error}')
        return 2
    for category, label in findings:
        print(f'{category}: {label}')
    print(f'Public-history check: {"failed" if findings else "passed"} ({len(findings)} findings)')
    return 1 if findings else 0


if __name__ == '__main__':
    sys.exit(main())
