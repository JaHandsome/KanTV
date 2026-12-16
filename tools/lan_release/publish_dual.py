#!/usr/bin/env python3
"""通过 SSH 标准输入准备候选；只有 --activate 才切家庭稳定入口，--rollback 按快照原子回滚。"""
from __future__ import annotations

import argparse
import fcntl
import io
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import stat
import subprocess
import sys
import tarfile
import tempfile

import lan_release as release


MANIFEST_NAMES = tuple(release.manifest_name_for_abi(abi) for abi in release.SUPPORTED_ABIS)
BOOTSTRAP_LAN_RELEASE = '_bootstrap/lan_release.py'
BOOTSTRAP_PUBLISH_DUAL = '_bootstrap/publish_dual.py'
MAX_BOOTSTRAP_BYTES = 256 * 1024
_CANDIDATE_DIR_RE = re.compile(r'^[A-Za-z0-9._-]+$')

# 远端 1 行引导（<600 字节）：从 SSH stdin tar 流前两个成员加载 lan_release 与 publish_dual，
# 彻底消除将完整源码塞入 SSH 命令行 argv 触碰 Linux 128 KiB MAX_ARG_STRLEN / E2BIG 上限的风险。
REMOTE_BOOTSTRAP = (
    "import sys,tarfile,types;"
    "t=tarfile.open(fileobj=sys.stdin.buffer,mode='r|');"
    "b={};"
    "exec("
    "'for k in (\"_bootstrap/lan_release.py\",\"_bootstrap/publish_dual.py\"):\\n"
    " m=t.next()\\n"
    " assert m and m.isfile() and m.name==k and 0<m.size<=262144, \"bad bootstrap\"\\n"
    " b[k]=t.extractfile(m).read().decode(\"utf-8\")'"
    ");"
    "lr=types.ModuleType('lan_release');sys.modules['lan_release']=lr;"
    "exec(b['_bootstrap/lan_release.py'],lr.__dict__);"
    "pd=types.ModuleType('publish_dual');sys.modules['publish_dual']=pd;"
    "exec(b['_bootstrap/publish_dual.py'],pd.__dict__);"
    "raise SystemExit(pd._remote_main(sys.argv[1:],t))"
)


def _atomic_write_manifest(path, text, mode):
    """原子替换稳定清单，并在替换前保留原有读取权限。"""
    directory = os.path.dirname(path) or "."
    descriptor, temporary = tempfile.mkstemp(prefix=".release-", suffix=".tmp", dir=directory)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
            handle.write(text)
            handle.flush()
            os.fchmod(handle.fileno(), mode)
            os.fsync(handle.fileno())
        os.replace(temporary, path)
        release._fsync_directory(directory)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _validate_candidate_dir_name(candidate_dir):
    if (
        not isinstance(candidate_dir, str)
        or not candidate_dir
        or candidate_dir in ('.', '..')
        or not _CANDIDATE_DIR_RE.fullmatch(candidate_dir)
    ):
        raise release.ManifestError('MANIFEST_INVALID', '候选目录名不合法')


def checked_directory(directory, application_id, cert):
    """远端无需 Android SDK：用固定身份和清单 hash 绑定既有回滚 APK。"""
    cert = cert.lower()
    manifests = {}
    for abi, name in zip(release.SUPPORTED_ABIS, MANIFEST_NAMES):
        path = Path(directory) / name
        if path.is_symlink():
            raise release.ManifestError('MANIFEST_INVALID', '清单不能是符号链接')
        manifest = release.load_manifest_file(str(path))
        if manifest['applicationId'] != application_id:
            raise release.ManifestError(release.REASON_IDENTITY_MISMATCH, '远端包名不符')
        if manifest['signingCertSha256'] != cert:
            raise release.ManifestError(release.REASON_CERT, '远端证书不符')
        apk = Path(directory) / manifest['apkPath']
        if apk.is_symlink() or not apk.is_file():
            raise release.ManifestError(release.REASON_APK_MISSING, '回滚/候选 APK 缺失或为链接')
        if apk.stat().st_size != manifest['size']:
            raise release.ManifestError(release.REASON_SIZE, '回滚/候选 APK 大小不符')
        if release.sha256_file(str(apk)) != manifest['sha256']:
            raise release.ManifestError(release.REASON_HASH, '回滚/候选 APK 哈希不符')
        release._check_apk_abi(str(apk), abi, strict=True)
        manifests[abi] = manifest
    # 既有两个通道可以来自不同历史版本；候选则由本地 verify-dual 强制同版。
    return manifests


def apply_candidate(staging, target, application_id, cert, activate=False):
    """同一目录锁保护门禁与切换；所有本工具写入者必须遵守该锁。"""
    target = Path(target)
    lock_fd = os.open(target / '.release.lock', os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(lock_fd, 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        current = checked_directory(target, application_id, cert)
        candidate = checked_directory(staging, application_id, cert)
        identities = {tuple(m[field] for field in ('applicationId', 'versionCode', 'versionName',
                                                  'signingCertSha256')) for m in candidate.values()}
        if len(identities) != 1 or len({m['apkPath'] for m in candidate.values()}) != 2:
            raise release.ManifestError(release.REASON_IDENTITY_MISMATCH, '候选双通道身份不一致')
        version = candidate[release.LEGACY_ABI]['versionCode']
        if version <= max(m['versionCode'] for m in current.values()):
            raise release.ManifestError(release.REASON_NOT_NEWER, '候选必须高于远端两个通道')
        # 在写任何版本文件前检查全部冲突；link() 同时封住检查后的竞争窗口。
        for manifest in candidate.values():
            path = target / manifest['apkPath']
            if path.exists() or path.is_symlink():
                if path.is_symlink() or not path.is_file() or release.sha256_file(str(path)) != manifest['sha256']:
                    raise release.ManifestError(release.REASON_HASH, '同名 APK 内容不同；拒绝覆盖')
        originals = {name: (target / name).read_text(encoding='utf-8') for name in MANIFEST_NAMES}
        original_modes = {name: stat.S_IMODE((target / name).stat().st_mode) for name in MANIFEST_NAMES}
        candidates = target / 'candidates'
        if candidates.is_symlink():
            raise release.ManifestError('MANIFEST_INVALID', '候选目录不能是符号链接')
        candidates.mkdir(exist_ok=True)
        saved = Path(tempfile.mkdtemp(prefix=f'v{version}-', dir=candidates))
        for name in MANIFEST_NAMES:
            release.atomic_write_text(str(saved / name), (Path(staging) / name).read_text(encoding='utf-8'))
            release.atomic_write_text(str(saved / ('rollback-' + name)), originals[name])
        release._fsync_directory(str(candidates))
        for manifest in candidate.values():
            destination = target / manifest['apkPath']
            try:
                # 已核 hash 的上传临时文件与目标同一文件系统，无需再次复制大 APK。
                source = Path(staging) / manifest['apkPath']
                release.make_apk_readable(source)
                os.link(source, destination)
            except FileExistsError:
                if destination.is_symlink() or release.sha256_file(str(destination)) != manifest['sha256']:
                    raise release.ManifestError(release.REASON_HASH, '并发同名 APK 冲突；拒绝覆盖')
                release.make_apk_readable(destination)
        release._fsync_directory(str(target))
        if activate:
            try:
                for name in reversed(MANIFEST_NAMES):
                    _atomic_write_manifest(str(target / name), (saved / name).read_text(encoding='utf-8'),
                                           0o644)
            except BaseException:
                # 保留候选和回滚快照；恢复失败必须上报，不能声称发布成功。
                failures = []
                for name in MANIFEST_NAMES:
                    try:
                        _atomic_write_manifest(str(target / name), originals[name], original_modes[name])
                    except OSError:
                        failures.append(name)
                if failures:
                    raise release.ManifestError('ROLLBACK_FAILED', '清单恢复失败；保留的 rollback 快照需人工恢复')
                raise
        return saved.name


def rollback_candidate(target, candidate_dir, application_id, cert):
    """在 .release.lock 保护下按 candidates/<candidate_dir>/rollback-*.json 原子回滚稳定清单。"""
    _validate_candidate_dir_name(candidate_dir)
    cert = cert.lower()
    target = Path(target)
    if not target.is_dir() or target.is_symlink():
        raise release.ManifestError('MANIFEST_INVALID', '远端发布目录不存在或为链接')
    lock_fd = os.open(target / '.release.lock', os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(lock_fd, 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        candidates = target / 'candidates'
        if candidates.is_symlink() or not candidates.is_dir():
            raise release.ManifestError('MANIFEST_INVALID', '候选目录不存在或为符号链接')
        saved = candidates / candidate_dir
        if saved.is_symlink() or not saved.is_dir():
            raise release.ManifestError('MANIFEST_INVALID', '指定回滚候选目录不存在或为符号链接')
        originals = {}
        original_modes = {}
        for name in MANIFEST_NAMES:
            current_path = target / name
            if current_path.is_symlink() or not current_path.is_file():
                raise release.ManifestError('MANIFEST_INVALID', '当前稳定清单缺失或为符号链接')
            originals[name] = current_path.read_text(encoding='utf-8')
            original_modes[name] = stat.S_IMODE(current_path.stat().st_mode)

        rollback_texts = {}
        for abi, name in zip(release.SUPPORTED_ABIS, MANIFEST_NAMES):
            snap_path = saved / ('rollback-' + name)
            if snap_path.is_symlink() or not snap_path.is_file():
                raise release.ManifestError('MANIFEST_INVALID', f'回滚快照缺失或为符号链接: {snap_path.name}')
            manifest = release.load_manifest_file(str(snap_path))
            if manifest['applicationId'] != application_id:
                raise release.ManifestError(release.REASON_IDENTITY_MISMATCH, '回滚清单包名不符')
            if manifest['signingCertSha256'] != cert:
                raise release.ManifestError(release.REASON_CERT, '回滚清单证书不符')
            apk = target / manifest['apkPath']
            if apk.is_symlink() or not apk.is_file():
                raise release.ManifestError(release.REASON_APK_MISSING, '回滚目标 APK 缺失或为链接')
            if apk.stat().st_size != manifest['size']:
                raise release.ManifestError(release.REASON_SIZE, '回滚目标 APK 大小不符')
            if release.sha256_file(str(apk)) != manifest['sha256']:
                raise release.ManifestError(release.REASON_HASH, '回滚目标 APK 哈希不符')
            release._check_apk_abi(str(apk), abi, strict=True)
            rollback_texts[name] = snap_path.read_text(encoding='utf-8')

        try:
            for name in reversed(MANIFEST_NAMES):
                _atomic_write_manifest(str(target / name), rollback_texts[name], 0o644)
        except BaseException:
            failures = []
            for name in MANIFEST_NAMES:
                try:
                    _atomic_write_manifest(str(target / name), originals[name], original_modes[name])
                except OSError:
                    failures.append(name)
            if failures:
                raise release.ManifestError('ROLLBACK_FAILED', '回滚中途失败且恢复原清单失败；请人工核查')
            raise
        return candidate_dir


def _receive_archive(archive, target, application_id, cert, expect_hostname, activate=False):
    if socket.gethostname() != expect_hostname:
        raise release.ManifestError(release.REASON_IDENTITY_MISMATCH, 'NAS hostname 不符')
    target = Path(target)
    if not target.is_dir() or target.is_symlink():
        raise release.ManifestError('MANIFEST_INVALID', '远端发布目录不存在或为链接')
    # 上传只进入同文件系统唯一临时目录；断流、缺文件或坏 hash 均不触碰旧 APK/清单。
    with tempfile.TemporaryDirectory(prefix='.upload-', dir=target) as staging:
        seen = set()
        total = 0
        while True:
            member = archive.next()
            if member is None:
                break
            name = member.name
            if name in seen or not member.isfile() or '/' in name or '\\' in name:
                raise release.ManifestError('MANIFEST_INVALID', '上传文件不合法')
            limit = 16384 if name in MANIFEST_NAMES else release.MAX_APK_BYTES
            if name not in MANIFEST_NAMES and not release._APK_NAME_RE.fullmatch(name):
                raise release.ManifestError(release.REASON_APK_PATH, '上传 APK 文件名不合法')
            total += member.size
            if member.size <= 0 or member.size > limit or total > 2 * release.MAX_APK_BYTES + 32768:
                raise release.ManifestError(release.REASON_SIZE, '上传大小越界')
            seen.add(name)
            with archive.extractfile(member) as source, open(Path(staging) / name, 'xb') as output:
                shutil.copyfileobj(source, output, 1024 * 1024)
                output.flush()
                os.fchmod(output.fileno(), 0o644)
                os.fsync(output.fileno())
        manifests = [release.load_manifest_file(str(Path(staging) / name)) for name in MANIFEST_NAMES]
        if seen != set(MANIFEST_NAMES) | {m['apkPath'] for m in manifests}:
            raise release.ManifestError('MANIFEST_INVALID', '上传文件集合不符')
        result = apply_candidate(staging, target, application_id, cert, activate)
    print(('ACTIVATED ' if activate else 'PREPARED ') + result)


def receive(stream, target, application_id, cert, expect_hostname, activate=False):
    with tarfile.open(fileobj=stream, mode='r|') as archive:
        return _receive_archive(archive, target, application_id, cert, expect_hostname, activate)


def receive_rollback(target, candidate_dir, application_id, cert, expect_hostname):
    if socket.gethostname() != expect_hostname:
        raise release.ManifestError(release.REASON_IDENTITY_MISMATCH, 'NAS hostname 不符')
    result = rollback_candidate(target, candidate_dir, application_id, cert)
    print('ROLLED_BACK ' + result)


def _add_bootstrap_modules(archive):
    folder = Path(__file__).resolve().parent
    for arcname, path in (
        (BOOTSTRAP_LAN_RELEASE, folder / 'lan_release.py'),
        (BOOTSTRAP_PUBLISH_DUAL, Path(__file__).resolve()),
    ):
        data = path.read_bytes()
        if not data or len(data) > MAX_BOOTSTRAP_BYTES:
            raise release.ToolchainError(f'bootstrap 模块大小越界: {arcname}')
        info = tarfile.TarInfo(arcname)
        info.size = len(data)
        info.mode = 0o644
        archive.addfile(info, io.BytesIO(data))


def publish(staging, ssh_host, target, application_id, cert, expect_hostname, activate=False):
    manifests = release.run_verify_dual(staging, expect_application_id=application_id,
                                        expect_signing_cert_sha256=cert)
    # 正式远端发布必须有包内身份读取能力，不能使用 verify 的历史兼容跳过路径。
    for manifest in manifests.values():
        if release.read_apk_metadata(str(Path(staging) / manifest['apkPath'])) is None:
            raise release.ToolchainError('远端发布需要 aapt2 核实包内身份')
    # 将两份标准库模块放进 stdin tar 头部，SSH argv 保持 <1 KB，不复制工具到 NAS。
    args = ['python3', '-c', REMOTE_BOOTSTRAP, '--receive', '--release-dir', target,
            '--expect-application-id', application_id, '--expect-signing-cert-sha256', cert,
            '--expect-nas-hostname', expect_hostname]
    if activate:
        args.append('--activate')
    with subprocess.Popen(['ssh', '-o', 'BatchMode=yes', '--', ssh_host, shlex.join(args)],
                          stdin=subprocess.PIPE) as process:
        with tarfile.open(fileobj=process.stdin, mode='w|') as archive:
            _add_bootstrap_modules(archive)
            for name in (*MANIFEST_NAMES, *(str(m['apkPath']) for m in manifests.values())):
                archive.add(str(Path(staging) / name), arcname=name, recursive=False)
    if process.returncode != 0:
        raise release.ManifestError('REMOTE_FAILED', '远端候选准备/切换失败')


def rollback(candidate_dir, ssh_host, target, application_id, cert, expect_hostname):
    _validate_candidate_dir_name(candidate_dir)
    args = ['python3', '-c', REMOTE_BOOTSTRAP, '--receive-rollback', '--rollback', candidate_dir,
            '--release-dir', target, '--expect-application-id', application_id,
            '--expect-signing-cert-sha256', cert, '--expect-nas-hostname', expect_hostname]
    with subprocess.Popen(['ssh', '-o', 'BatchMode=yes', '--', ssh_host, shlex.join(args)],
                          stdin=subprocess.PIPE) as process:
        with tarfile.open(fileobj=process.stdin, mode='w|') as archive:
            _add_bootstrap_modules(archive)
    if process.returncode != 0:
        raise release.ManifestError('REMOTE_FAILED', '远端回滚失败')


def _build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging')
    parser.add_argument('--ssh-host')
    parser.add_argument('--release-dir', required=True)
    parser.add_argument('--expect-application-id', required=True)
    parser.add_argument('--expect-signing-cert-sha256', required=True)
    parser.add_argument('--expect-nas-hostname', required=True)
    parser.add_argument('--activate', action='store_true', help='仅在用户完成真机验收且明确要求切换后使用')
    parser.add_argument('--rollback', metavar='CANDIDATE_DIR',
                        help='按 candidates/<CANDIDATE_DIR>/rollback-*.json 原子回滚远端稳定清单')
    parser.add_argument('--receive', action='store_true', help=argparse.SUPPRESS)
    parser.add_argument('--receive-rollback', action='store_true', help=argparse.SUPPRESS)
    return parser


def _remote_main(argv, archive):
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        if args.receive_rollback:
            if not args.rollback:
                parser.error('--rollback is required with --receive-rollback')
            receive_rollback(args.release_dir, args.rollback, args.expect_application_id,
                             args.expect_signing_cert_sha256, args.expect_nas_hostname)
        elif args.receive:
            _receive_archive(archive, args.release_dir, args.expect_application_id,
                             args.expect_signing_cert_sha256, args.expect_nas_hostname, args.activate)
        else:
            parser.error('remote mode requires --receive or --receive-rollback')
    except (release.ManifestError, release.ToolchainError, OSError, tarfile.TarError) as error:
        print(f'发布失败: {error}', file=sys.stderr)
        return 1
    finally:
        archive.close()
    return 0


def main(argv=None):
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        if args.receive:
            receive(sys.stdin.buffer, args.release_dir, args.expect_application_id,
                    args.expect_signing_cert_sha256, args.expect_nas_hostname, args.activate)
        elif args.receive_rollback:
            if not args.rollback:
                parser.error('--rollback is required with --receive-rollback')
            receive_rollback(args.release_dir, args.rollback, args.expect_application_id,
                             args.expect_signing_cert_sha256, args.expect_nas_hostname)
        elif args.rollback:
            if args.staging or args.activate:
                parser.error('--rollback cannot be combined with --staging or --activate')
            if not args.ssh_host:
                parser.error('--ssh-host is required with --rollback')
            rollback(args.rollback, args.ssh_host, args.release_dir, args.expect_application_id,
                     args.expect_signing_cert_sha256, args.expect_nas_hostname)
        else:
            if not args.staging or not args.ssh_host:
                parser.error('--staging and --ssh-host are required')
            publish(args.staging, args.ssh_host, args.release_dir, args.expect_application_id,
                    args.expect_signing_cert_sha256, args.expect_nas_hostname, args.activate)
    except (release.ManifestError, release.ToolchainError, OSError, tarfile.TarError) as error:
        print(f'发布失败: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
