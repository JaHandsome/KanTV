"""KanTV 局域网只读更新服务。"""

from __future__ import annotations

import argparse
import hmac
import io
import json
import logging
import os
import re
import stat
import threading
import time
import zipfile
from dataclasses import dataclass
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_RELEASE_MANIFEST_BYTES = 16 * 1024
MAX_APK_BYTES = 256 * 1024 * 1024
RELEASE_FIELDS = {
    "applicationId",
    "versionCode",
    "versionName",
    "apkPath",
    "size",
    "sha256",
    "signingCertSha256",
    "publishedAt",
}
APK_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,126}\.apk")
APP_ID = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
SHA256 = re.compile(r"[0-9a-f]{64}")
PUBLISHED_AT = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z")
SINGLE_RANGE = re.compile(r"bytes=([0-9]{1,10})-([0-9]{0,10})")
# ABI 通道：没有该头 = legacy arm64；只有白名单值才路由到对应清单。
ABI_HEADER = "X-KanTV-ABI"
LEGACY_ABI = "arm64-v8a"
SUPPORTED_ABIS = ("arm64-v8a", "armeabi-v7a")


@dataclass(frozen=True)
class ReceiverConfig:
    release_dir: Path | None = None
    release_token: str | None = None
    max_apk_bytes: int = MAX_APK_BYTES


def load_release_token(environ: dict[str, str] | None = None) -> str | None:
    environment = os.environ if environ is None else environ
    token = environment.get("UPDATE_RECEIVER_TOKEN")
    token_file = environment.get("UPDATE_RECEIVER_TOKEN_FILE")
    if token is None and token_file:
        token = Path(token_file).read_text(encoding="utf-8").rstrip("\r\n")
    if token is not None and (not token or len(token) > 4096):
        raise ValueError("UPDATE_RECEIVER_TOKEN 或 UPDATE_RECEIVER_TOKEN_FILE 必须提供有效的独立更新令牌")
    return token


def _prepare_release_dir(path: Path) -> None:
    """Validate the administrator-owned read-only release mount without modifying it."""
    info = os.lstat(path)
    if path.is_symlink() or not stat.S_ISDIR(info.st_mode):
        raise ValueError("发布路径必须是非符号链接目录")


class ReleaseError(ValueError):
    pass


def _reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ReleaseError("duplicate release field")
        result[key] = value
    return result


def _manifest_name(abi: str) -> str:
    """把 ABI 通道映射到发布目录内的清单文件名（legacy arm64 沿用 latest.json）。"""

    return "latest.json" if abi == LEGACY_ABI else f"latest-{abi}.json"


def _apk_abis(apk_path: Path) -> frozenset[str] | None:
    """只读 APK 的 ``lib/<abi>/`` 中央目录，返回 ABI 集合。

    ``None`` 表示无法判定（不是 zip / IO 失败）；空集合表示不含原生库。正式更新包
    必须能明确证明只包含通道对应的单一 ABI，因此两者都会由调用方 fail-closed 拒绝。
    """

    try:
        with zipfile.ZipFile(apk_path) as archive:
            abis = set()
            for name in archive.namelist():
                if not name.startswith("lib/"):
                    continue
                segments = name.split("/")
                if len(segments) >= 3 and segments[1]:
                    abis.add(segments[1])
            return frozenset(abis)
    except (zipfile.BadZipFile, OSError):
        return None


def _load_release(config: ReceiverConfig, abi: str = LEGACY_ABI) -> tuple[dict[str, object], Path]:
    if config.release_dir is None:
        raise FileNotFoundError("release endpoint disabled")
    manifest_path = config.release_dir / _manifest_name(abi)
    info = os.lstat(manifest_path)
    if not stat.S_ISREG(info.st_mode) or stat.S_ISLNK(info.st_mode) or info.st_size > MAX_RELEASE_MANIFEST_BYTES:
        raise ReleaseError("invalid release manifest file")
    try:
        manifest = json.loads(
            manifest_path.read_text(encoding="utf-8"),
            object_pairs_hook=_reject_duplicate_keys,
        )
    except (UnicodeDecodeError, json.JSONDecodeError, OSError, ReleaseError) as error:
        raise ReleaseError("invalid release manifest") from error
    if not isinstance(manifest, dict) or set(manifest) != RELEASE_FIELDS:
        raise ReleaseError("invalid release fields")
    application_id = manifest["applicationId"]
    version_code = manifest["versionCode"]
    version_name = manifest["versionName"]
    apk_name = manifest["apkPath"]
    size = manifest["size"]
    sha256 = manifest["sha256"]
    signing_cert = manifest["signingCertSha256"]
    published_at = manifest["publishedAt"]
    if not isinstance(application_id, str) or APP_ID.fullmatch(application_id) is None:
        raise ReleaseError("invalid application id")
    if isinstance(version_code, bool) or not isinstance(version_code, int) or version_code <= 0:
        raise ReleaseError("invalid version code")
    if not isinstance(version_name, str) or not 1 <= len(version_name) <= 100 or any(ord(c) < 0x20 for c in version_name):
        raise ReleaseError("invalid version name")
    if not isinstance(apk_name, str) or APK_NAME.fullmatch(apk_name) is None or ".." in apk_name:
        raise ReleaseError("invalid apk path")
    if isinstance(size, bool) or not isinstance(size, int) or size <= 0 or size > config.max_apk_bytes:
        raise ReleaseError("invalid apk size")
    if not isinstance(sha256, str) or SHA256.fullmatch(sha256) is None:
        raise ReleaseError("invalid apk sha256")
    if not isinstance(signing_cert, str) or SHA256.fullmatch(signing_cert) is None:
        raise ReleaseError("invalid signing certificate sha256")
    if not isinstance(published_at, str) or PUBLISHED_AT.fullmatch(published_at) is None:
        raise ReleaseError("invalid published time")
    apk_path = config.release_dir / apk_name
    apk_info = os.lstat(apk_path)
    if not stat.S_ISREG(apk_info.st_mode) or stat.S_ISLNK(apk_info.st_mode) or apk_info.st_size != size:
        raise ReleaseError("apk file does not match manifest")
    # 通道一致性：必须能证明 APK 恰好只有该通道 ABI（拒绝坏包、无原生库、双 ABI 巨包和错通道）。
    abis = _apk_abis(apk_path)
    if abis != frozenset({abi}):
        raise ReleaseError("apk abi does not match channel")
    return manifest, apk_path


class _DeadlineReader(io.RawIOBase):
    """每次底层读前根据请求头的总期限收紧超时。"""

    def __init__(self, raw, sock, deadline, timeout):
        self.raw = raw
        self.sock = sock
        self.deadline = deadline
        self.timeout = timeout

    def readable(self):
        return True

    def readinto(self, buffer):
        remaining = self.deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError('request read deadline exceeded')
        self.sock.settimeout(min(self.timeout, remaining))
        return self.raw.readinto(buffer)

    def close(self):
        try:
            self.raw.close()
        finally:
            super().close()


class _BoundedHTTPServer(ThreadingHTTPServer):
    max_requests = 32
    request_timeout = 15.0
    apk_write_timeout = 15.0
    apk_transfer_timeout = 300.0

    def __init__(self, *args, **kwargs):
        self._request_slots = threading.BoundedSemaphore(self.max_requests)
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        if not self._request_slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._request_slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._request_slots.release()


def create_server(host: str, port: int, config: ReceiverConfig) -> ThreadingHTTPServer:
    """创建未启动的服务，便于测试用临时目录和临时端口运行。"""
    if config.release_dir is not None:
        _prepare_release_dir(config.release_dir)
        if not config.release_token:
            raise ValueError("启用发布目录时必须配置独立更新令牌")

    class ReleaseHandler(BaseHTTPRequestHandler):
        server_version = "KanTVRelease"
        sys_version = ""

        def setup(self):
            super().setup()
            deadline = time.monotonic() + self.server.request_timeout
            self.rfile.close()
            self.rfile = io.BufferedReader(_DeadlineReader(
                self.connection.makefile('rb', 0), self.connection,
                deadline, self.server.request_timeout))

        def log_message(self, _format: str, *_args: object) -> None:
            # 请求内容和 Authorization 均可能含敏感信息，因此不记录访问日志。
            return

        def _send_json(self, status: HTTPStatus, body: dict[str, object]) -> None:
            encoded = json.dumps(body, separators=(",", ":")).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(encoded)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(encoded)

        def _send_ok(self) -> None:
            encoded = b"ok\n"
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(encoded)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(encoded)

        def _authorized(self, token: str | None) -> bool:
            if not token:
                return False
            authorization = self.headers.get("Authorization")
            expected = f"Bearer {token}"
            return authorization is not None and hmac.compare_digest(authorization.encode("utf-8"), expected.encode("utf-8"))

        def _send_release_manifest(self, abi: str) -> None:
            try:
                manifest, _ = _load_release(config, abi)
            except FileNotFoundError:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "release_not_configured"})
                return
            except (OSError, ReleaseError):
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "release_unavailable"})
                return
            self._send_json(HTTPStatus.OK, manifest)

        def _send_apk(self, requested_name: str, abi: str) -> None:
            deadline = time.monotonic() + self.server.apk_transfer_timeout

            def set_write_timeout():
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("APK transfer deadline exceeded")
                self.connection.settimeout(min(self.server.apk_write_timeout, remaining))

            try:
                set_write_timeout()
                self._stream_apk(requested_name, abi, set_write_timeout)
            except (BrokenPipeError, ConnectionResetError, TimeoutError):
                self.close_connection = True

        def _stream_apk(self, requested_name, abi, set_write_timeout):
            try:
                manifest, apk_path = _load_release(config, abi)
            except FileNotFoundError:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "release_not_configured"})
                return
            except (OSError, ReleaseError):
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"error": "release_unavailable"})
                return
            if requested_name != manifest["apkPath"]:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})
                return
            size = int(manifest["size"])
            start, end = 0, size - 1
            range_header = self.headers.get("Range")
            status = HTTPStatus.OK
            if range_header is not None:
                match = SINGLE_RANGE.fullmatch(range_header)
                if match is None:
                    self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    return
                start = int(match.group(1))
                end = int(match.group(2)) if match.group(2) else size - 1
                if start >= size or end < start or end >= size:
                    self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    return
                status = HTTPStatus.PARTIAL_CONTENT
            length = end - start + 1
            self.send_response(status)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(length))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "no-store")
            if status == HTTPStatus.PARTIAL_CONTENT:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            set_write_timeout()
            self.end_headers()
            with apk_path.open("rb") as apk:
                apk.seek(start)
                remaining = length
                while remaining:
                    chunk = apk.read(min(64 * 1024, remaining))
                    if not chunk:
                        break
                    set_write_timeout()
                    self.wfile.write(chunk)
                    remaining -= len(chunk)

        def _requested_abi(self) -> str | None:
            """解析 X-KanTV-ABI：缺失=legacy arm64；未知值返回 None（调用方回 400）。"""

            header = self.headers.get(ABI_HEADER)
            if header is None:
                return LEGACY_ABI
            header = header.strip()
            return header if header in SUPPORTED_ABIS else None

        def do_GET(self) -> None:
            if self.path == "/health":
                self._send_ok()
                return
            prefix = "/v1/releases/apk/"
            if self.path == "/v1/releases/latest" or self.path.startswith(prefix):
                if not self._authorized(config.release_token):
                    self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
                    return
                abi = self._requested_abi()
                if abi is None:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"error": "unsupported_abi"})
                    return
                if self.path == "/v1/releases/latest":
                    self._send_release_manifest(abi)
                else:
                    self._send_apk(self.path[len(prefix):], abi)
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})

        def _method_not_allowed(self) -> None:
            self._send_json(HTTPStatus.METHOD_NOT_ALLOWED, {"error": "method_not_allowed"})

        do_POST = do_PUT = do_DELETE = do_HEAD = _method_not_allowed

    return _BoundedHTTPServer((host, port), ReleaseHandler)


def main() -> None:
    parser = argparse.ArgumentParser(description="KanTV 局域网只读更新服务")
    parser.add_argument("--host", default=os.environ.get("DIAGNOSTICS_RECEIVER_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("DIAGNOSTICS_RECEIVER_PORT", "8091")))
    parser.add_argument("--release-dir", type=Path, default=Path(os.environ["DIAGNOSTICS_RECEIVER_RELEASE_DIR"]) if os.environ.get("DIAGNOSTICS_RECEIVER_RELEASE_DIR") else None)
    options = parser.parse_args()
    config = ReceiverConfig(
        release_dir=options.release_dir,
        release_token=load_release_token(),
    )
    server = create_server(options.host, options.port, config)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    logging.info("更新服务已启动于 %s:%d", options.host, options.port)
    try:
        server.serve_forever()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
