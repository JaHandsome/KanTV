#!/usr/bin/env python3.12
"""Unified local and CI verification entrypoint for KanTV (Python 3.12 stdlib only).

Profiles (composable; defaults to --fast if no profile flag is given):
  --fast           Privacy tree/history, tools unit tests, release_local.sh syntax,
                   Gecko Node.js checks, server offline suite, diagnostics receiver tests
  --android        Gradle debug unit tests, debug APK assembly, and debug lint
  --release-check  ABI/diagnostics build contract tests, release runtime inventory,
                   release APK build/lint, and exact runtime notice verification
  --docker         Isolated Docker private-source acceptance suite
  --all            All profiles (--fast + --android + --release-check + --docker;
                   add --skip-docker to omit Docker)
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess
import sys
import tempfile
import time

if sys.version_info < (3, 12):
    raise SystemExit(
        f"Error: Python 3.12+ is required (current: {sys.version.split()[0]}). "
        "Re-run with `python3.12`."
    )

ROOT = Path(__file__).resolve().parents[1]


@dataclass(frozen=True)
class CheckStep:
    name: str
    command: tuple[str, ...]
    cwd: Path = ROOT


def build_steps(
    args: argparse.Namespace,
    *,
    python_executable: str | None = None,
    inventory_path: Path | None = None,
) -> list[CheckStep]:
    if args.docker and args.skip_docker:
        raise ValueError("Conflicting flags: --docker cannot be combined with --skip-docker.")

    py = python_executable or sys.executable
    run_fast = args.fast or args.all
    run_android = args.android or args.all
    run_release = args.release_check or args.all
    run_docker = (args.docker or args.all) and not args.skip_docker

    if not any((args.fast, args.android, args.release_check, args.docker, args.all)):
        run_fast = True

    steps: list[CheckStep] = []

    if run_fast:
        steps.extend([
            CheckStep("public-tree", (py, "tools/check_public_tree.py")),
            CheckStep("public-history", (py, "tools/check_public_history.py")),
            CheckStep(
                "tools-tests",
                (py, "-m", "unittest", "discover", "-s", "tools", "-p", "test_*.py"),
            ),
            CheckStep(
                "apk-release-tests",
                (py, "-m", "unittest", "discover", "-s", "tools/apk_release", "-p", "test_*.py"),
            ),
            CheckStep(
                "apk-distribution-tests",
                (py, "-m", "unittest", "discover", "-s", "tools/apk_distribution", "-p", "test_*.py"),
            ),
            CheckStep(
                "lan-release-tests",
                (py, "-m", "unittest", "discover", "-s", "tools/lan_release", "-p", "test_*.py"),
            ),
            CheckStep("release-local-syntax", ("bash", "-n", "tools/lan_release/release_local.sh")),
            CheckStep("gecko-audio-observer", ("node", "tools/test_gecko_audio_observer.cjs")),
            CheckStep("gecko-frame-observer", ("node", "tools/test_gecko_frame_observer.cjs")),
            CheckStep("gecko-startup-resource", ("node", "tools/test_gecko_startup_resource.cjs")),
        ])
        if not args.skip_server_offline:
            steps.append(CheckStep("server-offline", (py, "server/tests/run_offline.py")))
        if not args.skip_diagnostics:
            steps.append(
                CheckStep(
                    "diagnostics-receiver-tests",
                    (py, "-m", "unittest", "discover", "-s", "tools/diagnostics_receiver", "-p", "test_*.py"),
                )
            )

    if run_android:
        steps.append(
            CheckStep(
                "android-debug",
                ("./gradlew", ":app:testDebugUnitTest", ":app:assembleDebug", ":app:lintDebug", "--console=plain"),
            )
        )

    if run_release:
        if inventory_path is None:
            raise ValueError("inventory_path is required for --release-check")
        steps.extend([
            CheckStep(
                "release-build-contracts",
                (
                    "./gradlew",
                    ":app:testDebugUnitTest",
                    "--tests",
                    "*AbiBuildContractTest*",
                    "--tests",
                    "*ReleaseDiagnosticsContractTest*",
                    "--console=plain",
                ),
            ),
            CheckStep(
                "release-runtime-inventory",
                (
                    "./gradlew",
                    "-I",
                    "tools/apk_distribution/runtime_inventory.gradle",
                    ":app:apkRuntimeInventory",
                    ":app:assembleRelease",
                    ":app:lintRelease",
                    f"-Dkantv.inventory.output={inventory_path}",
                    "--console=plain",
                ),
            ),
            CheckStep(
                "release-runtime-notices",
                (
                    py,
                    "tools/apk_distribution/prepare_notices.py",
                    "--inventory",
                    str(inventory_path),
                    "--verify-inventory",
                ),
            ),
        ])

    if run_docker:
        cmd = [py, "server/tests/run_docker_private_sources.py"]
        if args.docker_output_dir is not None:
            cmd.extend(["--output-dir", str(args.docker_output_dir)])
        if args.docker_base_image:
            cmd.extend(["--base-image", args.docker_base_image])
        steps.append(CheckStep("server-docker", tuple(cmd)))

    if not steps:
        raise ValueError("No verification steps selected.")

    return steps


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--fast", action="store_true", help="Run fast offline checks (default if no profile given)")
    parser.add_argument("--android", action="store_true", help="Run Gradle debug unitTest, assembleDebug, lintDebug")
    parser.add_argument(
        "--release-check",
        action="store_true",
        help="Run ABI/diagnostics contracts, release runtime inventory, release build/lint, and notice verification",
    )
    parser.add_argument("--docker", action="store_true", help="Run Docker private-source acceptance suite")
    parser.add_argument(
        "--all",
        action="store_true",
        help="Run --fast, --android, --release-check, and --docker (combine with --skip-docker to omit Docker)",
    )
    parser.add_argument("--skip-docker", action="store_true", help="Omit Docker checks when combined with --all")
    parser.add_argument("--skip-server-offline", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--skip-diagnostics", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--inventory-output", type=Path, help="Output path for --release-check runtime inventory JSON")
    parser.add_argument("--docker-output-dir", type=Path, help="Evidence output directory for --docker")
    parser.add_argument("--docker-base-image", help="Explicit base image for --docker")
    parser.add_argument("--list", action="store_true", help="Print selected steps without running them")
    parser.add_argument("--keep-going", action="store_true", help="Continue running remaining steps after a failure")
    return parser.parse_args(argv)


def run_steps(steps: list[CheckStep], *, keep_going: bool = False) -> int:
    if not steps:
        print("Verification FAILED: no verification steps selected.", file=sys.stderr)
        return 2
    total_started = time.monotonic()
    failures: list[tuple[str, int]] = []
    for index, step in enumerate(steps, 1):
        print(f"==> [{index}/{len(steps)}] {step.name}: {' '.join(step.command)}", flush=True)
        started = time.monotonic()
        completed = subprocess.run(step.command, cwd=step.cwd, check=False)
        elapsed = time.monotonic() - started
        if completed.returncode != 0:
            print(f"FAIL {step.name} (exit {completed.returncode}, {elapsed:.2f}s)", file=sys.stderr, flush=True)
            failures.append((step.name, completed.returncode))
            if not keep_going:
                break
        else:
            print(f"PASS {step.name} ({elapsed:.2f}s)", flush=True)

    total_elapsed = time.monotonic() - total_started
    if failures:
        summary = ", ".join(f"{name}(exit {code})" for name, code in failures)
        print(f"\nVerification FAILED ({len(failures)} failed in {total_elapsed:.2f}s): {summary}", file=sys.stderr)
        return 1
    print(f"\nVerification PASSED ({len(steps)} steps in {total_elapsed:.2f}s)")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    needs_release = args.release_check or args.all
    try:
        if needs_release and args.inventory_output is None:
            with tempfile.TemporaryDirectory(prefix="kantv-verify-") as tmpdir:
                steps = build_steps(args, inventory_path=Path(tmpdir) / "kantv-release-runtime.json")
                if args.list:
                    for step in steps:
                        print(f"{step.name}: {' '.join(step.command)}")
                    return 0
                return run_steps(steps, keep_going=args.keep_going)

        steps = build_steps(args, inventory_path=args.inventory_output)
    except ValueError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 2
    if args.list:
        for step in steps:
            print(f"{step.name}: {' '.join(step.command)}")
        return 0
    return run_steps(steps, keep_going=args.keep_going)


if __name__ == "__main__":
    raise SystemExit(main())
