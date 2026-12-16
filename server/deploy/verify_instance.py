#!/usr/bin/env python3.12
"""Read-only preflight and post-deploy verifier for a KanTV server instance.

Checks (all read-only; zero credentials read, zero NAS mutations, zero URLs printed):
  1. `docker compose config --quiet` (unless `--skip-compose`)
  2. `GET /healthz` (HTTP 200, JSON `status == "ok"`, scheduler alive)
  3. `GET /api/status` (HTTP 200, required keys, zero `data_invariant` violations)
  4. `GET /live.m3u` (HTTP 200, starts with `#EXTM3U`; legacy TVBox `/live.txt` is retired)
  5. `GET /api/hub/v1/subscription` (HUB CONTRACT v1.1 `hub_schema=2`, `ETag` + `304 Not Modified`)
"""
from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import subprocess
import sys
import urllib.error
import urllib.request

if sys.version_info < (3, 12):
    raise SystemExit(
        f"Error: Python 3.12+ is required for verify_instance.py (current: {sys.version.split()[0]}). "
        "Re-run with `python3.12 server/deploy/verify_instance.py`."
    )

EXPECTED_HUB_SCHEMA = 2
DEFAULT_HUB_QUERY = (
    "/api/hub/v1/subscription?client=verify_instance&schema=2"
    "&caps=hls-ts,hls-aes128,flv,dash-clearkey,web-embed"
)
REQUIRED_STATUS_KEYS = ("version", "scheduler", "sources", "coverage", "data_invariant")


@dataclass(frozen=True)
class CheckResult:
    name: str
    status: str  # "PASS" | "FAIL" | "SKIP"
    detail: str


def _http_get(
    opener: urllib.request.OpenerDirector,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    timeout: float = 5.0,
) -> tuple[int, dict[str, str], bytes]:
    request = urllib.request.Request(url, headers=headers or {}, method="GET")
    try:
        with opener.open(request, timeout=timeout) as response:
            resp_headers = {k.lower(): v for k, v in response.headers.items()}
            return response.status, resp_headers, response.read()
    except urllib.error.HTTPError as exc:
        resp_headers = {k.lower(): v for k, v in exc.headers.items()} if exc.headers else {}
        body = exc.read() if exc.fp is not None else b""
        return exc.code, resp_headers, body


def check_compose_config(compose_dir: Path, *, timeout: float = 15.0) -> CheckResult:
    resolved_dir = Path(compose_dir).resolve()
    compose_file = resolved_dir / "docker-compose.yml"
    if not compose_file.is_file():
        return CheckResult("compose-config", "FAIL", f"missing compose file: {compose_file}")
    try:
        completed = subprocess.run(
            ["docker", "compose", "-f", str(compose_file), "config", "--quiet"],
            cwd=resolved_dir,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError:
        return CheckResult("compose-config", "FAIL", "docker executable not found on PATH")
    except subprocess.TimeoutExpired:
        return CheckResult("compose-config", "FAIL", f"docker compose config timed out after {timeout}s")
    if completed.returncode != 0:
        err = (completed.stderr or completed.stdout or "").strip().splitlines()
        summary = err[0] if err else f"exit {completed.returncode}"
        return CheckResult("compose-config", "FAIL", f"invalid compose config: {summary}")
    return CheckResult("compose-config", "PASS", f"valid ({compose_file.name})")


def check_healthz(opener: urllib.request.OpenerDirector, base_url: str, *, timeout: float = 5.0) -> CheckResult:
    try:
        code, _headers, body = _http_get(opener, f"{base_url}/healthz", timeout=timeout)
    except OSError as exc:
        return CheckResult("healthz", "FAIL", f"request failed: {type(exc).__name__}")
    if code != 200:
        return CheckResult("healthz", "FAIL", f"expected HTTP 200, got {code}")
    try:
        data = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return CheckResult("healthz", "FAIL", "response is not valid UTF-8 JSON")
    if not isinstance(data, dict):
        return CheckResult("healthz", "FAIL", "JSON root must be an object")
    if data.get("status") != "ok":
        return CheckResult("healthz", "FAIL", f"status is {data.get('status')!r}, expected 'ok'")
    if data.get("scheduler_alive") is not True:
        return CheckResult("healthz", "FAIL", "scheduler_alive must be true")
    return CheckResult(
        "healthz",
        "PASS",
        f"ok (version={data.get('version')}, active_sources={data.get('active_sources')}, "
        f"scheduler_alive={data.get('scheduler_alive')})",
    )


def check_api_status(opener: urllib.request.OpenerDirector, base_url: str, *, timeout: float = 5.0) -> CheckResult:
    try:
        code, _headers, body = _http_get(opener, f"{base_url}/api/status", timeout=timeout)
    except OSError as exc:
        return CheckResult("api-status", "FAIL", f"request failed: {type(exc).__name__}")
    if code != 200:
        return CheckResult("api-status", "FAIL", f"expected HTTP 200, got {code}")
    try:
        data = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return CheckResult("api-status", "FAIL", "response is not valid UTF-8 JSON")
    if not isinstance(data, dict):
        return CheckResult("api-status", "FAIL", "JSON root must be an object")
    missing = [key for key in REQUIRED_STATUS_KEYS if key not in data]
    if missing:
        return CheckResult("api-status", "FAIL", f"missing keys: {', '.join(missing)}")
    invariant = data.get("data_invariant") or {}
    if not isinstance(invariant, dict):
        return CheckResult("api-status", "FAIL", "data_invariant must be an object")
    null_profile = int(invariant.get("active_video_profile_null") or 0)
    direct_drm = int(invariant.get("active_video_direct_with_drm") or 0)
    if null_profile > 0 or direct_drm > 0:
        return CheckResult(
            "api-status",
            "FAIL",
            f"data_invariant violation (profile_null={null_profile}, direct_with_drm={direct_drm})",
        )
    cov = data.get("coverage") if isinstance(data.get("coverage"), dict) else {}
    return CheckResult(
        "api-status",
        "PASS",
        f"ok (version={data.get('version')}, channels_total={cov.get('total')}, "
        f"ok={cov.get('ok')}, invariant_clean=true)",
    )


def check_playlists(opener: urllib.request.OpenerDirector, base_url: str, *, timeout: float = 5.0) -> CheckResult:
    try:
        m3u_code, _h, m3u_body = _http_get(opener, f"{base_url}/live.m3u", timeout=timeout)
    except OSError as exc:
        return CheckResult("playlists", "FAIL", f"request failed: {type(exc).__name__}")
    if m3u_code != 200:
        return CheckResult("playlists", "FAIL", f"/live.m3u returned HTTP {m3u_code}")
    if not m3u_body.lstrip().startswith(b"#EXTM3U"):
        return CheckResult("playlists", "FAIL", "/live.m3u does not start with #EXTM3U")
    return CheckResult(
        "playlists",
        "PASS",
        f"ok (live.m3u={len(m3u_body)}B #EXTM3U)",
    )


def check_hub_subscription(
    opener: urllib.request.OpenerDirector,
    base_url: str,
    *,
    expect_hub: str = "auto",
    timeout: float = 5.0,
) -> CheckResult:
    url = f"{base_url}{DEFAULT_HUB_QUERY}"
    try:
        code, headers, body = _http_get(opener, url, timeout=timeout)
    except OSError as exc:
        return CheckResult("hub-subscription", "FAIL", f"request failed: {type(exc).__name__}")

    if code == 404:
        if expect_hub == "enabled":
            return CheckResult("hub-subscription", "FAIL", "returned HTTP 404 while --expect-hub enabled")
        return CheckResult("hub-subscription", "PASS", "Hub disabled (HTTP 404)")

    if code == 503:
        detail = "HTTP 503"
        try:
            payload = json.loads(body.decode("utf-8"))
            if isinstance(payload, dict) and payload.get("error"):
                detail = f"HTTP 503 ({payload['error']})"
        except (UnicodeDecodeError, ValueError):
            pass
        return CheckResult("hub-subscription", "FAIL", detail)

    if code != 200:
        return CheckResult("hub-subscription", "FAIL", f"expected HTTP 200/404, got {code}")

    if expect_hub == "disabled":
        return CheckResult("hub-subscription", "FAIL", "returned HTTP 200 while --expect-hub disabled")

    etag = (headers.get("etag") or "").strip()
    seq_raw = (headers.get("x-hub-seq") or "").strip()
    if not etag:
        return CheckResult("hub-subscription", "FAIL", "missing ETag header")
    try:
        seq = int(seq_raw)
    except ValueError:
        return CheckResult("hub-subscription", "FAIL", f"invalid X-Hub-Seq header: {seq_raw!r}")

    try:
        payload = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return CheckResult("hub-subscription", "FAIL", "subscription payload is not valid UTF-8 JSON")
    if not isinstance(payload, dict):
        return CheckResult("hub-subscription", "FAIL", "subscription JSON root must be an object")
    schema = payload.get("hub_schema")
    if schema != EXPECTED_HUB_SCHEMA:
        return CheckResult(
            "hub-subscription",
            "FAIL",
            f"unexpected hub_schema={schema!r}, expected {EXPECTED_HUB_SCHEMA}",
        )
    channels = payload.get("channels")
    aliases = payload.get("aliases")
    if not isinstance(channels, list) or not isinstance(aliases, list):
        return CheckResult("hub-subscription", "FAIL", "channels and aliases must be JSON lists")

    # Verify Hub Contract §6 ETag / If-None-Match -> 304 Not Modified
    try:
        code_304, _headers_304, body_304 = _http_get(
            opener, url, headers={"If-None-Match": etag}, timeout=timeout
        )
    except OSError as exc:
        return CheckResult("hub-subscription", "FAIL", f"If-None-Match check failed: {type(exc).__name__}")
    if code_304 != 304:
        return CheckResult(
            "hub-subscription",
            "FAIL",
            f"If-None-Match with ETag {etag} returned HTTP {code_304}, expected 304",
        )
    if body_304:
        return CheckResult("hub-subscription", "FAIL", f"HTTP 304 returned non-empty body ({len(body_304)}B)")

    return CheckResult(
        "hub-subscription",
        "PASS",
        f"ok (hub_schema={schema}, seq={seq}, channels={len(channels)}, etag={etag}, 304=verified)",
    )


def verify_instance(
    *,
    compose_dir: Path | None = None,
    base_url: str | None = None,
    expect_hub: str = "auto",
    check_playlist_files: bool = True,
    timeout: float = 5.0,
) -> list[CheckResult]:
    results: list[CheckResult] = []
    if compose_dir is not None:
        results.append(check_compose_config(compose_dir))

    if base_url:
        normalized = base_url.rstrip("/")
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        results.append(check_healthz(opener, normalized, timeout=timeout))
        results.append(check_api_status(opener, normalized, timeout=timeout))
        if check_playlist_files:
            results.append(check_playlists(opener, normalized, timeout=timeout))
        results.append(check_hub_subscription(opener, normalized, expect_hub=expect_hub, timeout=timeout))

    return results


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    default_server_dir = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument(
        "--compose-dir",
        type=Path,
        default=default_server_dir,
        help="Directory containing docker-compose.yml (default: server/)",
    )
    parser.add_argument("--skip-compose", action="store_true", help="Skip `docker compose config --quiet` check")
    parser.add_argument(
        "--base-url",
        help="Running instance base URL, e.g. http://127.0.0.1:8420 (omit for compose-only preflight)",
    )
    parser.add_argument(
        "--expect-hub",
        choices=("auto", "enabled", "disabled"),
        default="auto",
        help="Expected Hub API state (default: auto accepts 200+valid or 404)",
    )
    parser.add_argument("--skip-playlists", action="store_true", help="Skip /live.m3u check")
    parser.add_argument("--timeout", type=float, default=5.0, help="HTTP request timeout in seconds (default: 5.0)")
    parser.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON report")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    compose_dir = None if args.skip_compose else args.compose_dir
    if compose_dir is None and not args.base_url:
        print("Error: specify --base-url or omit --skip-compose so at least one check runs.", file=sys.stderr)
        return 2

    results = verify_instance(
        compose_dir=compose_dir,
        base_url=args.base_url,
        expect_hub=args.expect_hub,
        check_playlist_files=not args.skip_playlists,
        timeout=args.timeout,
    )
    passed = all(item.status != "FAIL" for item in results)
    if args.as_json:
        report = {
            "status": "PASS" if passed else "FAIL",
            "checks": [asdict(item) for item in results],
        }
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        for item in results:
            print(f"[{item.status}] {item.name}: {item.detail}")
        print(f"Summary: {'PASS' if passed else 'FAIL'} ({len(results)} checks)")
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
