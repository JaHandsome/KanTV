from __future__ import annotations

import hashlib
import http.client
import io
import json
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from receiver import ReceiverConfig, create_server


class ReceiverTest(unittest.TestCase):
    def setUp(self) -> None:
        # HTTPServer 仅用它填 server_name；避免 macOS 反向 DNS 阻塞本机边界测试。
        resolver = patch("http.server.socket.getfqdn", return_value="localhost")
        resolver.start()
        self.addCleanup(resolver.stop)
        self.temporary = tempfile.TemporaryDirectory()
        self.release_directory = Path(self.temporary.name) / "releases"
        self.release_directory.mkdir()
        self.apk = self._apk_bytes("arm64-v8a")
        (self.release_directory / "kantv-release.apk").write_bytes(self.apk)
        self.release_manifest = {
            "applicationId": "com.kantv.app.diagnostic",
            "versionCode": 8,
            "versionName": "0.1.7",
            "apkPath": "kantv-release.apk",
            "size": len(self.apk),
            "sha256": hashlib.sha256(self.apk).hexdigest(),
            "signingCertSha256": "ab" * 32,
            "publishedAt": "2026-09-10T12:00:00Z",
        }
        (self.release_directory / "latest.json").write_text(json.dumps(self.release_manifest), encoding="utf-8")
        self.v7a_apk = self._apk_bytes("armeabi-v7a")
        (self.release_directory / "kantv-release-v7a.apk").write_bytes(self.v7a_apk)
        self.v7a_release_manifest = {
            **self.release_manifest,
            "apkPath": "kantv-release-v7a.apk",
            "size": len(self.v7a_apk),
            "sha256": hashlib.sha256(self.v7a_apk).hexdigest(),
        }
        (self.release_directory / "latest-armeabi-v7a.json").write_text(
            json.dumps(self.v7a_release_manifest),
            encoding="utf-8",
        )
        self.server = create_server(
            "127.0.0.1",
            0,
            ReceiverConfig(
                release_dir=self.release_directory,
                release_token="update-token",
            ),
        )
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @staticmethod
    def _apk_bytes(abi: str) -> bytes:
        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr(f"lib/{abi}/libkantv.so", b"\x7fELF")
            archive.writestr("classes.dex", b"dex")
        return output.getvalue()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.thread.join()
        self.server.server_close()
        self.temporary.cleanup()

    def request(self, method: str, path: str, body: bytes | None = None, headers: dict[str, str] | None = None):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=3)
        connection.request(method, path, body=body, headers=headers or {})
        response = connection.getresponse()
        content = response.read()
        connection.close()
        try:
            parsed = json.loads(content)
        except (json.JSONDecodeError, UnicodeDecodeError):
            try:
                parsed = content.decode("utf-8")
            except UnicodeDecodeError:
                parsed = content
        return response.status, parsed

    def test_health_is_public_and_reports_are_unavailable(self) -> None:
        self.assertEqual((200, "ok\n"), self.request("GET", "/health"))
        self.assertEqual(404, self.request("GET", "/v1/reports")[0])
        self.assertEqual(405, self.request("POST", "/v1/reports", body=b"{}")[0])

    def test_release_manifest_and_apk_require_bearer_auth(self) -> None:
        self.assertEqual(401, self.request("GET", "/v1/releases/latest")[0])
        self.assertEqual(401, self.request("GET", "/v1/releases/apk/kantv-release.apk")[0])
        self.assertEqual(401, self.request("GET", "/v1/releases/latest", headers={"Authorization": "Bearer diagnostic-token"})[0])
        headers = {"Authorization": "Bearer update-token"}
        status, manifest = self.request("GET", "/v1/releases/latest", headers=headers)
        self.assertEqual(200, status)
        self.assertEqual(self.release_manifest, manifest)
        status, apk = self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=headers)
        self.assertEqual(200, status)
        self.assertEqual(self.apk, apk)

    def test_release_routes_by_abi_and_keeps_missing_header_on_legacy_arm64(self) -> None:
        headers = {"Authorization": "Bearer update-token"}
        self.assertEqual(
            (200, self.release_manifest),
            self.request("GET", "/v1/releases/latest", headers=headers),
        )
        v7a_headers = {**headers, "X-KanTV-ABI": "armeabi-v7a"}
        self.assertEqual(
            (200, self.v7a_release_manifest),
            self.request("GET", "/v1/releases/latest", headers=v7a_headers),
        )
        self.assertEqual(
            (200, self.v7a_apk),
            self.request("GET", "/v1/releases/apk/kantv-release-v7a.apk", headers=v7a_headers),
        )
        self.assertEqual(
            404,
            self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=v7a_headers)[0],
        )
        self.assertEqual(
            400,
            self.request(
                "GET",
                "/v1/releases/latest",
                headers={**headers, "X-KanTV-ABI": "x86_64"},
            )[0],
        )

    def test_release_rejects_unreadable_empty_dual_or_wrong_abi_apk(self) -> None:
        headers = {"Authorization": "Bearer update-token"}
        apk_path = self.release_directory / "kantv-release.apk"
        for payload in (
            b"not-a-zip",
            self._apk_bytes("armeabi-v7a"),
        ):
            apk_path.write_bytes(payload)
            manifest = {**self.release_manifest, "size": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}
            (self.release_directory / "latest.json").write_text(json.dumps(manifest), encoding="utf-8")
            self.assertEqual(503, self.request("GET", "/v1/releases/latest", headers=headers)[0])

        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("lib/arm64-v8a/libkantv.so", b"x")
            archive.writestr("lib/armeabi-v7a/libkantv.so", b"x")
        payload = output.getvalue()
        apk_path.write_bytes(payload)
        manifest = {**self.release_manifest, "size": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}
        (self.release_directory / "latest.json").write_text(json.dumps(manifest), encoding="utf-8")
        self.assertEqual(503, self.request("GET", "/v1/releases/latest", headers=headers)[0])

    def test_apk_stream_supports_bounded_single_range(self) -> None:
        headers = {"Authorization": "Bearer update-token", "Range": "bytes=7-31"}
        status, content = self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=headers)
        self.assertEqual(206, status)
        actual = content if isinstance(content, bytes) else content.encode("utf-8")
        self.assertEqual(self.apk[7:32], actual)
        headers["Range"] = f"bytes={len(self.apk)}-"
        self.assertEqual(416, self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=headers)[0])
        headers["Range"] = "bytes=0-1,4-5"
        self.assertEqual(416, self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=headers)[0])

    def test_release_path_is_not_a_directory_or_traversal_surface(self) -> None:
        headers = {"Authorization": "Bearer update-token"}
        for path in (
            "/v1/releases/",
            "/v1/releases/apk/",
            "/v1/releases/apk/../latest.json",
            "/v1/releases/apk/%2e%2e%2flatest.json",
            "/v1/releases/apk/other.apk",
            "/v1/releases/latest?list=1",
        ):
            with self.subTest(path=path):
                self.assertEqual(404, self.request("GET", path, headers=headers)[0])

    def test_invalid_release_manifest_is_not_served(self) -> None:
        invalid = dict(self.release_manifest)
        invalid["apkPath"] = "../kantv-release.apk"
        (self.release_directory / "latest.json").write_text(json.dumps(invalid), encoding="utf-8")
        headers = {"Authorization": "Bearer update-token"}
        self.assertEqual(503, self.request("GET", "/v1/releases/latest", headers=headers)[0])
        self.assertEqual(503, self.request("GET", "/v1/releases/apk/kantv-release.apk", headers=headers)[0])


if __name__ == "__main__":
    unittest.main()
