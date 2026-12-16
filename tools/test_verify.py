"""Offline unit tests for tools/verify.py, Python 3.12 fast-fail guards, and .githooks."""
from __future__ import annotations

import io
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import verify

ROOT = Path(__file__).resolve().parents[1]


class VerifyEntrypointTests(unittest.TestCase):
    def test_default_profile_runs_fast_checks(self):
        args = verify.parse_args([])
        steps = verify.build_steps(args, python_executable="/usr/bin/python3.12")
        names = [step.name for step in steps]
        self.assertIn("public-tree", names)
        self.assertIn("public-history", names)
        self.assertIn("tools-tests", names)
        self.assertIn("apk-release-tests", names)
        self.assertIn("apk-distribution-tests", names)
        self.assertIn("lan-release-tests", names)
        self.assertIn("release-local-syntax", names)
        self.assertIn("gecko-audio-observer", names)
        self.assertIn("gecko-frame-observer", names)
        self.assertIn("gecko-startup-resource", names)
        self.assertIn("server-offline", names)
        self.assertIn("diagnostics-receiver-tests", names)
        self.assertNotIn("android-debug", names)
        self.assertNotIn("server-docker", names)

    def test_release_check_includes_contracts_and_runtime_notices(self):
        args = verify.parse_args(["--release-check"])
        inventory = Path("/tmp/synthetic-inventory.json")
        steps = verify.build_steps(args, python_executable="/usr/bin/python3.12", inventory_path=inventory)
        names = [step.name for step in steps]
        self.assertEqual(
            ["release-build-contracts", "release-runtime-inventory", "release-runtime-notices"],
            names,
        )
        self.assertIn("*ReleaseDiagnosticsContractTest*", steps[0].command)
        self.assertIn("*AbiBuildContractTest*", steps[0].command)
        self.assertIn(f"-Dkantv.inventory.output={inventory}", steps[1].command)
        self.assertEqual("/usr/bin/python3.12", steps[2].command[0])

    def test_all_and_skip_docker_and_docker_args(self):
        all_steps = verify.build_steps(
            verify.parse_args(["--all", "--docker-output-dir", "/tmp/out", "--docker-base-image", "python:3.12-slim"]),
            python_executable="/usr/bin/python3.12",
            inventory_path=Path("/tmp/inv.json"),
        )
        all_names = [step.name for step in all_steps]
        self.assertIn("public-tree", all_names)
        self.assertIn("android-debug", all_names)
        self.assertIn("release-runtime-notices", all_names)
        self.assertIn("server-docker", all_names)
        docker_step = next(step for step in all_steps if step.name == "server-docker")
        self.assertIn("--output-dir", docker_step.command)
        self.assertIn("--base-image", docker_step.command)

        no_docker_steps = verify.build_steps(
            verify.parse_args(["--all", "--skip-docker"]),
            python_executable="/usr/bin/python3.12",
            inventory_path=Path("/tmp/inv.json"),
        )
        self.assertNotIn("server-docker", [step.name for step in no_docker_steps])

    def test_run_steps_stops_on_first_failure_unless_keep_going(self):
        steps = [
            verify.CheckStep("first", ("cmd1",)),
            verify.CheckStep("second", ("cmd2",)),
        ]
        failed = subprocess.CompletedProcess(("cmd1",), returncode=1)
        passed = subprocess.CompletedProcess(("cmd2",), returncode=0)
        with mock.patch.object(verify.subprocess, "run", side_effect=[failed, passed]) as mocked:
            self.assertEqual(1, verify.run_steps(steps, keep_going=False))
            self.assertEqual(1, mocked.call_count)
        with mock.patch.object(verify.subprocess, "run", side_effect=[failed, passed]) as mocked:
            self.assertEqual(1, verify.run_steps(steps, keep_going=True))
            self.assertEqual(2, mocked.call_count)

    def test_conflicting_docker_and_skip_docker_flags_are_rejected(self):
        for argv in (
            ["--docker", "--skip-docker"],
            ["--docker", "--skip-docker", "--list"],
            ["--fast", "--docker", "--skip-docker"],
            ["--all", "--docker", "--skip-docker"],
        ):
            with self.subTest(argv=argv):
                args = verify.parse_args(argv)
                with self.assertRaisesRegex(ValueError, "--docker.*--skip-docker"):
                    verify.build_steps(args, python_executable="/usr/bin/python3.12", inventory_path=Path("/tmp/inv.json"))

                stdout_buf = io.StringIO()
                stderr_buf = io.StringIO()
                with mock.patch.object(sys, "stdout", stdout_buf), mock.patch.object(sys, "stderr", stderr_buf):
                    rc = verify.main(argv)
                self.assertNotEqual(0, rc)
                self.assertIn("--docker", stderr_buf.getvalue())
                self.assertIn("--skip-docker", stderr_buf.getvalue())
                self.assertNotIn("PASSED", stdout_buf.getvalue())

        cli = subprocess.run(
            [sys.executable, str(ROOT / "tools/verify.py"), "--docker", "--skip-docker"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(0, cli.returncode)
        self.assertNotIn("PASSED", cli.stdout)
        self.assertIn("--skip-docker", cli.stderr)

    def test_run_steps_refuses_empty_step_list(self):
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with mock.patch.object(sys, "stdout", stdout_buf), mock.patch.object(sys, "stderr", stderr_buf):
            rc = verify.run_steps([])
        self.assertNotEqual(0, rc)
        self.assertNotIn("PASSED", stdout_buf.getvalue())
        self.assertIn("no verification steps", stderr_buf.getvalue().lower())

    def test_python312_fast_fail_guard_present_in_all_entrypoints(self):
        targets = (
            ROOT / "tools/verify.py",
            ROOT / "server/tests/run_offline.py",
            ROOT / "server/tests/run_docker_private_sources.py",
            ROOT / "tools/apk_release/prepare_release.py",
            ROOT / "server/deploy/verify_instance.py",
        )
        for path in targets:
            with self.subTest(path=str(path.relative_to(ROOT))):
                text = path.read_text(encoding="utf-8")
                self.assertIn("sys.version_info < (3, 12)", text)
                self.assertIn("python3.12", text)

        # If a Python < 3.12 interpreter exists on the host (e.g. macOS /usr/bin/python3),
        # verify the scripts actually execute the fast-fail guard cleanly instead of crashing.
        system_py = Path("/usr/bin/python3")
        if system_py.is_file():
            ver = subprocess.run(
                [str(system_py), "-c", "import sys; print(sys.version_info[:2] < (3, 12))"],
                capture_output=True,
                text=True,
                check=False,
            )
            if ver.returncode == 0 and ver.stdout.strip() == "True":
                for path in targets:
                    with self.subTest(runtime_guard=str(path.relative_to(ROOT))):
                        proc = subprocess.run(
                            [str(system_py), str(path)],
                            capture_output=True,
                            text=True,
                            check=False,
                        )
                        self.assertNotEqual(0, proc.returncode)
                        self.assertIn("python3.12", proc.stderr)


class GitHooksTests(unittest.TestCase):
    def test_hooks_are_executable_and_valid_bash(self):
        for name in ("pre-commit", "pre-push"):
            hook = ROOT / ".githooks" / name
            self.assertTrue(hook.is_file(), f"Missing {hook}")
            mode = stat.S_IMODE(hook.stat().st_mode)
            self.assertTrue(mode & stat.S_IXUSR, f"{hook} must be executable")
            syntax = subprocess.run(["bash", "-n", str(hook)], capture_output=True, text=True, check=False)
            self.assertEqual(0, syntax.returncode, syntax.stderr)

    def test_pre_commit_blocks_private_email_without_echoing_and_allows_noreply(self):
        hook = ROOT / ".githooks/pre-commit"
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            subprocess.run(["git", "init", "-q", str(repo)], check=True)
            (repo / "tools").mkdir()
            shutil.copyfile(ROOT / "tools/check_public_tree.py", repo / "tools/check_public_tree.py")
            (repo / "README.md").write_text("clean\n", encoding="utf-8")
            subprocess.run(["git", "add", "README.md", "tools/check_public_tree.py"], cwd=repo, check=True)

            # Non-noreply email must fail closed without printing the rejected address.
            env = dict(
                os.environ,
                GIT_AUTHOR_NAME="Dev",
                GIT_AUTHOR_EMAIL="private-fixture@example.invalid",
                GIT_COMMITTER_NAME="Dev",
                GIT_COMMITTER_EMAIL="private-fixture@example.invalid",
            )
            blocked = subprocess.run([str(hook)], cwd=repo, env=env, capture_output=True, text=True, check=False)
            self.assertNotEqual(0, blocked.returncode)
            self.assertIn("noreply", blocked.stderr)
            self.assertNotIn("private-fixture@example.invalid", blocked.stdout + blocked.stderr)

            # GitHub noreply email + clean tree passes.
            env_ok = dict(
                os.environ,
                GIT_AUTHOR_NAME="Dev",
                GIT_AUTHOR_EMAIL="12345+dev@users.noreply.github.com",
                GIT_COMMITTER_NAME="Dev",
                GIT_COMMITTER_EMAIL="12345+dev@users.noreply.github.com",
            )
            allowed = subprocess.run([str(hook)], cwd=repo, env=env_ok, capture_output=True, text=True, check=False)
            self.assertEqual(0, allowed.returncode, allowed.stderr + allowed.stdout)


if __name__ == "__main__":
    unittest.main()
