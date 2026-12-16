"""Offline unit tests for server/deploy/verify_instance.py using a local loopback mock server."""
from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("verify_instance", ROOT / "server/deploy/verify_instance.py")
vi = importlib.util.module_from_spec(SPEC)
import sys
sys.modules["verify_instance"] = vi
SPEC.loader.exec_module(vi)


def _start_mock_server(state: dict):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):  # noqa: A002 - silence test logs
            return

        def _send(self, code: int, body: bytes, content_type: str = "application/json", extra: dict | None = None):
            self.send_response(code)
            if content_type:
                self.send_header("Content-Type", content_type)
            for k, v in (extra or {}).items():
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if body:
                self.wfile.write(body)

        def do_GET(self):
            path = self.path.split("?", 1)[0]
            if path == "/healthz":
                code, payload = state["healthz"]
                self._send(code, json.dumps(payload).encode("utf-8"))
                return
            if path == "/api/status":
                code, payload = state["status"]
                self._send(code, json.dumps(payload).encode("utf-8"))
                return
            if path == "/live.m3u":
                code, body = state["live_m3u"]
                self._send(code, body, "audio/x-mpegurl")
                return
            if path == "/api/hub/v1/subscription":
                hub = state["hub"]
                if not hub["enabled"]:
                    self._send(404, b"not found", "text/plain")
                    return
                etag = hub["etag"]
                if hub.get("honors_304", True) and self.headers.get("If-None-Match") == etag:
                    self._send(304, b"", "", {"ETag": etag, "X-Hub-Seq": str(hub["seq"])})
                    return
                self._send(
                    200,
                    json.dumps(hub["payload"]).encode("utf-8"),
                    "application/json",
                    {"ETag": etag, "X-Hub-Seq": str(hub["seq"])},
                )
                return
            self._send(404, b"not found", "text/plain")

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{server.server_port}"


def _healthy_state() -> dict:
    return {
        "healthz": (200, {"status": "ok", "version": "0.1", "scheduler_alive": True, "active_sources": 4}),
        "status": (
            200,
            {
                "version": "0.1",
                "scheduler": {"alive": True},
                "sources": {"active": 4},
                "coverage": {"total": 2, "ok": 2},
                "data_invariant": {"active_video_profile_null": 0, "active_video_direct_with_drm": 0},
            },
        ),
        "live_m3u": (200, b"#EXTM3U\n"),
        "hub": {
            "enabled": True,
            "etag": '"abc123"',
            "seq": 42,
            "honors_304": True,
            "payload": {"hub_schema": 2, "seq": 42, "channels": [], "aliases": []},
        },
    }


class VerifyInstanceTests(unittest.TestCase):
    def test_healthz_requires_literal_true_scheduler(self):
        for fields in ({}, *({"scheduler_alive": x} for x in (None, False, "false", 1, True))):
            payload = json.dumps({"status": "ok", **fields}).encode()
            with mock.patch.object(vi, "_http_get", return_value=(200, {}, payload)):
                result = vi.check_healthz(mock.Mock(), "http://example.invalid")
            self.assertEqual(result.status, "PASS" if fields.get("scheduler_alive") is True else "FAIL")

    def test_healthy_instance_with_hub_and_304_passes(self):
        state = _healthy_state()
        server, base_url = _start_mock_server(state)
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)

        results = vi.verify_instance(compose_dir=None, base_url=base_url, expect_hub="enabled")
        self.assertTrue(all(r.status == "PASS" for r in results), results)
        hub_result = next(r for r in results if r.name == "hub-subscription")
        self.assertIn("304=verified", hub_result.detail)

    def test_hub_disabled_404_passes_under_auto_and_fails_under_enabled(self):
        state = _healthy_state()
        state["hub"]["enabled"] = False
        server, base_url = _start_mock_server(state)
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)

        auto_results = vi.verify_instance(compose_dir=None, base_url=base_url, expect_hub="auto")
        self.assertTrue(all(r.status == "PASS" for r in auto_results), auto_results)

        enabled_results = vi.verify_instance(compose_dir=None, base_url=base_url, expect_hub="enabled")
        hub_result = next(r for r in enabled_results if r.name == "hub-subscription")
        self.assertEqual("FAIL", hub_result.status)

    def test_broken_etag_304_and_wrong_schema_fail(self):
        state = _healthy_state()
        state["hub"]["honors_304"] = False
        server, base_url = _start_mock_server(state)
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)

        results = vi.verify_instance(compose_dir=None, base_url=base_url, expect_hub="enabled")
        hub_result = next(r for r in results if r.name == "hub-subscription")
        self.assertEqual("FAIL", hub_result.status)
        self.assertIn("304", hub_result.detail)

        state["hub"]["honors_304"] = True
        state["hub"]["payload"]["hub_schema"] = 1
        results = vi.verify_instance(compose_dir=None, base_url=base_url, expect_hub="enabled")
        hub_result = next(r for r in results if r.name == "hub-subscription")
        self.assertEqual("FAIL", hub_result.status)
        self.assertIn("hub_schema", hub_result.detail)

    def test_degraded_healthz_and_data_invariant_violation_fail(self):
        state = _healthy_state()
        state["healthz"] = (503, {"status": "degraded", "scheduler_alive": False})
        state["status"][1]["data_invariant"]["active_video_direct_with_drm"] = 1
        server, base_url = _start_mock_server(state)
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)

        results = {r.name: r for r in vi.verify_instance(compose_dir=None, base_url=base_url)}
        self.assertEqual("FAIL", results["healthz"].status)
        self.assertEqual("FAIL", results["api-status"].status)
        self.assertIn("data_invariant", results["api-status"].detail)

    def test_compose_check_and_json_cli_output(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            compose_dir = Path(tmpdir)
            (compose_dir / "docker-compose.yml").write_text("services: {}\n", encoding="utf-8")
            ok_proc = subprocess.CompletedProcess(["docker"], returncode=0, stdout="", stderr="")
            bad_proc = subprocess.CompletedProcess(["docker"], returncode=1, stdout="", stderr="yaml error\n")

            with mock.patch.object(vi.subprocess, "run", return_value=ok_proc):
                buf = io.StringIO()
                with mock.patch.object(sys, "stdout", buf):
                    rc = vi.main(["--compose-dir", str(compose_dir), "--json"])
                self.assertEqual(0, rc)
                report = json.loads(buf.getvalue())
                self.assertEqual("PASS", report["status"])
                self.assertEqual("compose-config", report["checks"][0]["name"])

            with mock.patch.object(vi.subprocess, "run", return_value=bad_proc):
                rc = vi.main(["--compose-dir", str(compose_dir)])
                self.assertEqual(1, rc)

    def test_relative_compose_dir_resolves_without_double_path(self):
        orig_cwd = os.getcwd()
        self.addCleanup(os.chdir, orig_cwd)
        os.chdir(ROOT)

        expected_dir = (ROOT / "server").resolve()
        expected_file = expected_dir / "docker-compose.yml"
        self.assertTrue(expected_file.is_file())

        ok_proc = subprocess.CompletedProcess(["docker"], returncode=0, stdout="", stderr="")
        with mock.patch.object(vi.subprocess, "run", return_value=ok_proc) as mocked_run:
            buf = io.StringIO()
            with mock.patch.object(sys, "stdout", buf):
                rc = vi.main(["--compose-dir", "server", "--json"])
            self.assertEqual(0, rc)
            report = json.loads(buf.getvalue())
            self.assertEqual("PASS", report["status"])

            cmd = mocked_run.call_args.args[0]
            cwd = Path(mocked_run.call_args.kwargs["cwd"])
            compose_arg = cmd[cmd.index("-f") + 1]
            self.assertEqual(expected_dir, cwd)
            self.assertEqual(expected_file, (cwd / compose_arg).resolve())
            self.assertTrue((cwd / compose_arg).is_file())

        with mock.patch.object(vi.subprocess, "run", return_value=ok_proc) as mocked_run:
            result = vi.check_compose_config(Path("server"))
            self.assertEqual("PASS", result.status)
            cmd = mocked_run.call_args.args[0]
            cwd = Path(mocked_run.call_args.kwargs["cwd"])
            compose_arg = cmd[cmd.index("-f") + 1]
            self.assertEqual(expected_dir, cwd)
            self.assertEqual(expected_file, (cwd / compose_arg).resolve())


if __name__ == "__main__":
    unittest.main()
