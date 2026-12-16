"""Public guard checks use synthetic inputs and never read credentials."""
import unittest
import subprocess
import tempfile
from pathlib import Path
from check_public_tree import violations, public_paths


class PublicTreeTests(unittest.TestCase):
    def test_private_material_is_rejected_without_echoing_values(self):
        self.assertIn((0, 'private-file'), violations('server/config/settings.json', b'{}'))
        self.assertIn((1, 'personal-path'), violations('docs/setup.md', b'/' + b'Users/owner/private'))
        self.assertIn((1, 'secret-format'), violations('app/config.txt', b'gh' + b'p_' + b'x' * 30))
        self.assertIn((1, 'private-deployment-address'), violations('app/config.txt', b'192.168.77.4'))

    def test_case_insensitive_files_and_cgnat_boundaries(self):
        for name in ('LOCAL.PROPERTIES', 'dir/Settings.JSON', 'dir/.ENV.Dev', 'app.APK'):
            self.assertIn((0, 'private-file'), violations(name, b''))
        for octet in (63, 64, 99, 100, 119, 120, 127, 128):
            address = f'100.{octet}.12.34'.encode()
            self.assertEqual(bool(violations('readme', address)), 64 <= octet <= 127)
        network = b"ipaddress.ip_network('100.64.0.0/10')"
        self.assertFalse(violations('server/app/net.py', network))
        self.assertTrue(violations('server/app/net.py', network + b' 100.64.0.1'))
        self.assertTrue(violations('other.py', network))

    def test_text_with_bad_bytes_is_still_scanned_and_archives_are_identified(self):
        for data in (b'\x00', b'\xff'):
            bad = data + b'\n' + b'gh' + b'p_' + b'x'*30
            self.assertIn((2, 'secret-format'), violations('notes.txt', bad))
            self.assertIn((2, 'secret-format'), violations('fake.jar', bad))
            self.assertEqual([], violations('real.jar', b'PK\x03\x04' + bad))

    def test_symlink_target_uses_repository_relative_private_paths(self):
        for target in (b'../docs/PLAYBACK_STABLE_BASELINE.json',
                       b'../docs/M3U_BASELINE_GECKO_20261014.json',
                       b'../docs/GITHUB_CLOSEOUT_V53_20261014.json', b'../..', b'../../outside'):
            self.assertIn((0, 'private-link-target'), violations('sub/link', target, symlink=True))
        self.assertFalse(violations('sub/link', b'../docs/README.md', symlink=True))

    def test_broken_symlink_is_checked_as_link_text_in_both_modes(self):
        import contextlib
        import io
        from check_public_tree import main
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
            (root / 'link').symlink_to('/' + 'Users/example/missing')
            (root / 'relative').symlink_to('missing/Local.Properties')
            subprocess.run(['git', 'add', 'link', 'relative'], cwd=root, check=True)
            for options in ([], ['--staged']):
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    self.assertEqual(1, main(['--root', directory, *options]))
                self.assertIn('link:1: personal-path', out.getvalue())
                self.assertIn('relative:0: private-link-target', out.getvalue())
                self.assertNotIn('missing', out.getvalue())

    def test_force_added_ignored_private_file_cannot_bypass_commit_guard(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(['git', 'init', '-q', str(root)], check=True)
            (root/'.gitignore').write_text('.env\n')
            (root/'.env').write_text('synthetic')
            subprocess.run(['git', 'add', '.gitignore'], cwd=root, check=True)
            subprocess.run(['git', 'add', '-f', '.env'], cwd=root, check=True)
            self.assertIn('.env', public_paths(root))
            self.assertNotIn('.env', public_paths(root, export_candidate=True))
            self.assertIn((0, 'private-file'), violations('.env', b'synthetic'))

    def test_generic_examples_and_address_policy_tests_are_preserved(self):
        self.assertEqual([], violations('docs/setup.md', b'http://192.168.1.10:8420'))
        self.assertEqual([], violations('server/tests/test_net.py', b'192.168.77.4'))
        self.assertEqual([], violations('server/config/settings.example.json', b'{}'))
        self.assertEqual([], violations('app/src/main/assets/licenses/FFmpeg-LGPL-2.1.txt', b'license'))

    def test_rfc1918_standards_only_pass_as_quoted_config_literals(self):
        standards = (b'10.0.0.0/8', b'172.16.0.0/12', b'192.168.0.0/16')
        for cidr in standards:
            for quote in (b"'", b'"'):
                literal = quote + cidr + quote
                with self.subTest(cidr=cidr, quote=quote):
                    self.assertEqual([], violations('server/app/config.py', literal))
                    self.assertIn((1, 'private-deployment-address'),
                                  violations('server/app/other.py', literal))
            self.assertIn((1, 'private-deployment-address'),
                          violations('server/app/config.py', cidr))

    def test_rfc1918_exception_does_not_hide_other_addresses_or_url_content(self):
        allowed = b"'10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16', "
        extra_addresses = (
            b"'http://192.168.77.4:8080/live'",
            b"'http://10.0.0.0/8'", b"'192.168.77.4'",
            b"'10.0.0.0/16'", b"'10.0.0.0/8/path'",
            b'''"'10.0.0.0/8'"''', b"prefix'10.0.0.0/8'",
        )
        for value in extra_addresses:
            with self.subTest(value=value):
                self.assertIn((1, 'private-deployment-address'),
                              violations('server/app/config.py', allowed + value))

    def test_rfc1918_exception_keeps_secret_and_personal_path_checks(self):
        line = b"'10.0.0.0/8' " + b'/' + b'Users/owner/private gh' + b'p_' + b'x' * 30
        self.assertIn((1, 'personal-path'), violations('server/app/config.py', line))
        self.assertIn((1, 'secret-format'), violations('server/app/config.py', line))

    def test_ci_workflow_only_references_tracked_repo_paths(self):
        import re
        root = Path(__file__).resolve().parent.parent
        workflow = (root / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        tracked = set(
            subprocess.check_output(['git', 'ls-files'], cwd=root, text=True).splitlines()
        )
        referenced = re.findall(r'\b(?:tools|server)/[A-Za-z0-9_./-]+\.(?:py|gradle|cjs|sh)\b', workflow)
        self.assertTrue(referenced)
        missing = [p for p in referenced if p not in tracked]
        self.assertEqual([], missing, f'CI references untracked/ignored paths: {missing}')


if __name__ == '__main__':
    unittest.main()
