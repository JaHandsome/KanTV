"""Offline unit tests for check_public_tree --staged, check_public_history --rev, and .githooks."""
from __future__ import annotations

import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import check_public_history
import check_public_tree

ROOT = Path(__file__).resolve().parents[1]
ZERO_SHA = "0" * 40
SYNTHETIC_SECRET = "gh" + "p_" + "x" * 30
SYNTHETIC_PERSONAL_PATH = "/" + "Users/owner/private"


def _git(repo: Path, *args: str, env: dict[str, str] | None = None, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        cwd=repo,
        env=env,
        capture_output=True,
        text=True,
        check=check,
    )


def _init_repo_with_hooks(repo: Path) -> dict[str, str]:
    _git(repo, "init", "-q", "-b", "main")
    _git(repo, "config", "user.name", "Hook Test")
    _git(repo, "config", "user.email", "12345+hook-test@users.noreply.github.com")
    _git(repo, "config", "core.hooksPath", str(ROOT / ".githooks"))

    (repo / "tools").mkdir()
    shutil.copyfile(ROOT / "tools/check_public_tree.py", repo / "tools/check_public_tree.py")
    shutil.copyfile(ROOT / "tools/check_public_history.py", repo / "tools/check_public_history.py")

    env = dict(os.environ)
    env["GIT_AUTHOR_NAME"] = "Hook Test"
    env["GIT_AUTHOR_EMAIL"] = "12345+hook-test@users.noreply.github.com"
    env["GIT_COMMITTER_NAME"] = "Hook Test"
    env["GIT_COMMITTER_EMAIL"] = "12345+hook-test@users.noreply.github.com"
    return env


class StagedPreCommitTests(unittest.TestCase):
    def test_staged_secret_caught_even_when_unstaged_worktree_is_clean(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            target = repo / "app_config.txt"
            target.write_text("clean=true\n", encoding="utf-8")
            _git(repo, "add", "tools/check_public_tree.py", "tools/check_public_history.py", "app_config.txt")
            _git(repo, "commit", "-qm", "initial clean commit", env=env)

            # Stage a secret in the index, then restore the working tree back to clean without staging.
            target.write_text(f"token={SYNTHETIC_SECRET}\n", encoding="utf-8")
            _git(repo, "add", "app_config.txt")
            target.write_text("clean=true\n", encoding="utf-8")

            # Working-tree mode sees the clean disk file, while --staged inspects the actual index blob.
            with mock.patch.object(sys, "stdout", io.StringIO()):
                wt_rc = check_public_tree.main(["--root", str(repo)])
            self.assertEqual(0, wt_rc)

            staged_proc = subprocess.run(
                [sys.executable, str(ROOT / "tools/check_public_tree.py"), "--root", str(repo), "--staged"],
                cwd=repo,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, staged_proc.returncode, staged_proc.stdout + staged_proc.stderr)
            self.assertIn("app_config.txt:1: secret-format", staged_proc.stdout)
            self.assertNotIn(SYNTHETIC_SECRET, staged_proc.stdout + staged_proc.stderr)

            # Real `git commit` invoking .githooks/pre-commit must reject the staged secret.
            commit_proc = _git(repo, "commit", "-m", "attempt staged secret commit", env=env, check=False)
            self.assertNotEqual(0, commit_proc.returncode)
            self.assertIn("app_config.txt:1: secret-format", commit_proc.stdout + commit_proc.stderr)
            self.assertNotIn(SYNTHETIC_SECRET, commit_proc.stdout + commit_proc.stderr)

    def test_staged_mode_ignores_unstaged_dirty_edits_and_untracked_files(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            tracked = repo / "tracked.txt"
            tracked.write_text("clean\n", encoding="utf-8")
            _git(repo, "add", "tools/check_public_tree.py", "tools/check_public_history.py", "tracked.txt")
            _git(repo, "commit", "-qm", "initial clean commit", env=env)

            # Leave unstaged dirty edits and an untracked file on disk, but stage only a clean file.
            tracked.write_text(f"token={SYNTHETIC_SECRET}\n", encoding="utf-8")
            (repo / "untracked_note.txt").write_text(f"path={SYNTHETIC_PERSONAL_PATH}\n", encoding="utf-8")
            (repo / "clean_change.txt").write_text("safe change\n", encoding="utf-8")
            _git(repo, "add", "clean_change.txt")

            commit_proc = _git(repo, "commit", "-m", "commit only clean staged file", env=env, check=False)
            self.assertEqual(0, commit_proc.returncode, commit_proc.stdout + commit_proc.stderr)

    def test_staged_mode_catches_newly_staged_private_file_even_if_removed_from_disk(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            (repo / ".gitignore").write_text(".env\n", encoding="utf-8")
            _git(repo, "add", ".gitignore", "tools/check_public_tree.py", "tools/check_public_history.py")
            _git(repo, "commit", "-qm", "initial", env=env)

            env_file = repo / ".env"
            env_file.write_text("synthetic\n", encoding="utf-8")
            _git(repo, "add", "-f", ".env")
            env_file.unlink()

            staged_proc = subprocess.run(
                [sys.executable, str(ROOT / "tools/check_public_tree.py"), "--root", str(repo), "--staged"],
                cwd=repo,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, staged_proc.returncode)
            self.assertIn(".env:0: private-file", staged_proc.stdout)

    def test_staged_mode_allows_committing_cached_removal_of_bad_file(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            bad = repo / "leaked.txt"
            bad.write_text(f"token={SYNTHETIC_SECRET}\n", encoding="utf-8")
            _git(repo, "add", "tools/check_public_tree.py", "tools/check_public_history.py", "leaked.txt")
            _git(repo, "commit", "--no-verify", "-qm", "preexisting leak", env=env)

            # Remove from index while keeping local file on disk.
            _git(repo, "rm", "--cached", "-q", "leaked.txt")
            commit_proc = _git(repo, "commit", "-m", "remove leaked file from index", env=env, check=False)
            self.assertEqual(0, commit_proc.returncode, commit_proc.stdout + commit_proc.stderr)

    def test_partial_commit_pathspec_honors_git_temp_index_file(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            clean_file = repo / "clean.txt"
            secret_file = repo / "secret.txt"
            clean_file.write_text("v1\n", encoding="utf-8")
            secret_file.write_text("v1\n", encoding="utf-8")
            _git(repo, "add", "tools/check_public_tree.py", "tools/check_public_history.py", "clean.txt", "secret.txt")
            _git(repo, "commit", "-qm", "initial", env=env)

            # Modify both files; commit only clean.txt via pathspec (uses temp GIT_INDEX_FILE).
            clean_file.write_text("v2\n", encoding="utf-8")
            secret_file.write_text(f"token={SYNTHETIC_SECRET}\n", encoding="utf-8")
            ok_proc = _git(repo, "commit", "-m", "commit only clean file", "--", "clean.txt", env=env, check=False)
            self.assertEqual(0, ok_proc.returncode, ok_proc.stdout + ok_proc.stderr)

            # Committing secret.txt via pathspec must still be blocked.
            bad_proc = _git(repo, "commit", "-m", "commit secret file", "--", "secret.txt", env=env, check=False)
            self.assertNotEqual(0, bad_proc.returncode)
            self.assertIn("secret.txt:1: secret-format", bad_proc.stdout + bad_proc.stderr)


class PrePushAndRevHistoryTests(unittest.TestCase):
    def test_check_public_history_rev_checks_specified_ancestry_without_switching_head(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            repo = Path(tmpdir)
            env = _init_repo_with_hooks(repo)
            (repo / "README.md").write_text("base\n", encoding="utf-8")
            _git(repo, "add", "README.md", "tools/check_public_tree.py", "tools/check_public_history.py")
            _git(repo, "commit", "-qm", "clean base", env=env)
            main_sha = _git(repo, "rev-parse", "HEAD").stdout.strip()

            # Create a side branch with a private-email ancestor commit followed by a clean commit.
            _git(repo, "checkout", "-qb", "dirty-branch")
            bad_env = dict(
                env,
                GIT_AUTHOR_EMAIL="private-fixture@example.invalid",
                GIT_COMMITTER_EMAIL="private-fixture@example.invalid",
            )
            (repo / "README.md").write_text("bad ancestor\n", encoding="utf-8")
            _git(repo, "add", "README.md")
            _git(repo, "commit", "--no-verify", "-qm", "bad ancestor", env=bad_env)
            bad_ancestor_sha = _git(repo, "rev-parse", "HEAD").stdout.strip()

            (repo / "README.md").write_text("clean tip\n", encoding="utf-8")
            _git(repo, "add", "README.md")
            _git(repo, "commit", "-qm", "clean tip on dirty branch", env=env)
            dirty_tip_sha = _git(repo, "rev-parse", "HEAD").stdout.strip()

            # Switch HEAD back to clean main.
            _git(repo, "checkout", "-q", "main")

            # Default HEAD check passes (backward compatible).
            self.assertEqual([], check_public_history.check_history(repo))
            with mock.patch.object(sys, "stdout", io.StringIO()):
                self.assertEqual(0, check_public_history.main(["--root", str(repo)]))

            # --rev inspects full ancestry of dirty-branch and catches its bad ancestor.
            findings = check_public_history.check_history(repo, revs=[dirty_tip_sha])
            self.assertIn(("unreviewed-author-email", bad_ancestor_sha), findings)
            self.assertIn(("unreviewed-committer-email", bad_ancestor_sha), findings)
            self.assertNotIn("private-fixture@example.invalid", repr(findings))

            # Repeatable --rev supports checking multiple commits at once.
            out_multi = io.StringIO()
            with mock.patch.object(sys, "stdout", out_multi):
                rc_multi = check_public_history.main(["--root", str(repo), "--rev", main_sha, "--rev", dirty_tip_sha])
            self.assertEqual(1, rc_multi)
            self.assertIn(bad_ancestor_sha, out_multi.getvalue())
            self.assertNotIn("private-fixture@example.invalid", out_multi.getvalue())

            # Conflicting --all + --rev, flag-like --rev, and range-like --rev fail closed.
            for bad_argv in (
                ["--root", str(repo), "--all", "--rev", main_sha],
                ["--root", str(repo), "--rev=--all"],
                ["--root", str(repo), "--rev", f"{main_sha}..{dirty_tip_sha}"],
                ["--root", str(repo), "--rev", f"^{main_sha}"],
            ):
                with self.subTest(bad_argv=bad_argv):
                    out_bad = io.StringIO()
                    with mock.patch.object(sys, "stdout", out_bad):
                        self.assertEqual(2, check_public_history.main(bad_argv))
                    self.assertIn("failed closed", out_bad.getvalue())

    def test_pre_push_checks_pushed_branch_local_sha_and_skips_delete_pushes(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            base = Path(tmpdir)
            remote = base / "remote.git"
            repo = base / "repo"
            remote.mkdir()
            repo.mkdir()
            _git(remote, "init", "--bare", "-q")

            env = _init_repo_with_hooks(repo)
            _git(repo, "remote", "add", "origin", str(remote))
            (repo / "README.md").write_text("base\n", encoding="utf-8")
            _git(repo, "add", "README.md", "tools/check_public_tree.py", "tools/check_public_history.py")
            _git(repo, "commit", "-qm", "clean base", env=env)
            _git(repo, "push", "-q", "origin", "main", env=env)

            # Build a clean branch and push it so we can test deleting it later.
            _git(repo, "checkout", "-qb", "clean-branch")
            (repo / "clean.txt").write_text("ok\n", encoding="utf-8")
            _git(repo, "add", "clean.txt")
            _git(repo, "commit", "-qm", "clean branch commit", env=env)
            clean_sha = _git(repo, "rev-parse", "HEAD").stdout.strip()

            # Build a dirty branch from main, then check out clean main as HEAD.
            _git(repo, "checkout", "-q", "main")
            _git(repo, "checkout", "-qb", "dirty-branch")
            bad_env = dict(
                env,
                GIT_AUTHOR_EMAIL="private-fixture@example.invalid",
                GIT_COMMITTER_EMAIL="private-fixture@example.invalid",
            )
            (repo / "dirty.txt").write_text("dirty history\n", encoding="utf-8")
            _git(repo, "add", "dirty.txt")
            _git(repo, "commit", "--no-verify", "-qm", "dirty commit", env=bad_env)
            dirty_sha = _git(repo, "rev-parse", "HEAD").stdout.strip()

            _git(repo, "checkout", "-q", "main")

            # Pushing dirty-branch while HEAD is clean main must be blocked!
            push_dirty = _git(repo, "push", "origin", "dirty-branch", env=env, check=False)
            self.assertNotEqual(0, push_dirty.returncode)
            self.assertIn("unreviewed-author-email", push_dirty.stdout + push_dirty.stderr)
            self.assertNotIn("private-fixture@example.invalid", push_dirty.stdout + push_dirty.stderr)
            remote_refs = _git(remote, "show-ref").stdout
            self.assertNotIn("refs/heads/dirty-branch", remote_refs)

            # Switch HEAD to dirty-branch; pushing clean-branch must succeed because pre-push checks local_sha.
            _git(repo, "checkout", "-q", "dirty-branch")
            push_clean = _git(repo, "push", "origin", "clean-branch", env=env, check=False)
            self.assertEqual(0, push_clean.returncode, push_clean.stdout + push_clean.stderr)
            self.assertIn(clean_sha, _git(remote, "show-ref").stdout)

            # Deleting clean-branch while HEAD is dirty-branch must succeed (all-zero delete push skipped).
            delete_push = _git(repo, "push", "origin", "--delete", "clean-branch", env=env, check=False)
            self.assertEqual(0, delete_push.returncode, delete_push.stdout + delete_push.stderr)
            self.assertNotIn("refs/heads/clean-branch", _git(remote, "show-ref").stdout)

            # Pushing an annotated tag pointing at dirty-branch (while HEAD is clean main) must be blocked.
            _git(repo, "checkout", "-q", "main")
            _git(repo, "tag", "-a", "v-dirty", dirty_sha, "-m", "annotated tag to dirty commit", env=env)
            push_tag = _git(repo, "push", "origin", "v-dirty", env=env, check=False)
            self.assertNotEqual(0, push_tag.returncode)
            self.assertNotIn("refs/tags/v-dirty", _git(remote, "show-ref").stdout)
            _git(repo, "checkout", "-q", "dirty-branch")

            # Direct hook invocation: mixed delete + dirty ref update must still block.
            hook = ROOT / ".githooks/pre-push"
            mixed_stdin = (
                f"(delete) {ZERO_SHA} refs/heads/old {clean_sha}\n"
                f"refs/heads/dirty-branch {dirty_sha} refs/heads/dirty-branch {ZERO_SHA}\n"
            )
            mixed_proc = subprocess.run(
                [str(hook), "origin", str(remote)],
                cwd=repo,
                input=mixed_stdin,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, mixed_proc.returncode, mixed_proc.stdout + mixed_proc.stderr)

            # Direct hook invocation: empty stdin falls back to checking HEAD (dirty-branch -> fail, main -> pass).
            empty_dirty = subprocess.run(
                [str(hook)],
                cwd=repo,
                input="",
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, empty_dirty.returncode)

            _git(repo, "checkout", "-q", "main")
            empty_clean = subprocess.run(
                [str(hook)],
                cwd=repo,
                input="",
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, empty_clean.returncode, empty_clean.stdout + empty_clean.stderr)


if __name__ == "__main__":
    unittest.main()
