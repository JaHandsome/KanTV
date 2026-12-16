"""公开空配置回归；只读取代码默认值和公开样例。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER))

from app.config import Config, DEFAULT_SETTINGS
from tools.init_config import initialize


class PublicConfigTests(unittest.TestCase):
    def test_documented_playlist_formats_match_client_and_tvbox(self):
        for path in ('README.md', 'docs/CONFIGURATION.md', 'server/deploy/README.md'):
            with self.subTest(path=path):
                doc = (SERVER.parent / path).read_text(encoding='utf-8')
                self.assertTrue(any('KanTV' in line and ':8420/live.m3u' in line
                                    for line in doc.splitlines()))
                self.assertTrue(any('TVBox' in line and '/live.txt' in line
                                    for line in doc.splitlines()))
                self.assertTrue('#EXTM3U' in doc and 'M3U/TXT' not in doc)
        official = (SERVER.parent / 'docs/OFFICIAL_WEBSITES.md').read_text(encoding='utf-8')
        self.assertIn('M3U', official)
        self.assertNotIn('M3U/TXT', official)

    def test_ci_and_docker_align_on_python_312_and_diagnostic_suites(self):
        workflow = (SERVER.parent / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        job = workflow.split('  server-offline:', 1)[1].split('  server-docker:', 1)[0]
        self.assertIn('python3.12 server/tests/run_offline.py', job)
        self.assertIn("python3.12 -m unittest discover -s tools/diagnostics_receiver -p 'test_*.py'", job)
        self.assertNotIn('tools/native_trace_test.py', job)
        self.assertNotIn("python-version: '3.11'", job)
        dockerfile = (SERVER / 'Dockerfile').read_text(encoding='utf-8')
        self.assertIn('ARG BASE_IMAGE=python:3.12-slim', dockerfile)
        docker_runner = (SERVER / 'tests/run_docker_private_sources.py').read_text(encoding='utf-8')
        self.assertIn("default='python:3.12-slim'", docker_runner)

    def test_example_is_generated_from_safe_defaults(self):
        example = json.loads((SERVER / 'config/settings.example.json').read_text())
        self.assertEqual(DEFAULT_SETTINGS, example)
        self.assertEqual('localhost', example['http']['snippet_host'])
        self.assertEqual({'enabled': False, 'feedback_token': ''}, example['hub'])
        self.assertEqual({}, example['signed_url_params_by_host'])
        self.assertEqual([], example['network']['private_source_origins'])

    def test_initialization_uses_empty_sources_and_disabled_hub(self):
        with tempfile.TemporaryDirectory() as root:
            initialize(Path(root) / 'config')
            cfg = Config(root)
            self.assertFalse(cfg.settings['hub']['enabled'])
            self.assertEqual('', cfg.settings['hub']['feedback_token'])
            self.assertEqual([], cfg.repos['repos'])
            self.assertEqual([], cfg.url_lists['lists'])
            self.assertEqual([], cfg.channels['channels'])
            self.assertEqual([], cfg.settings['network']['private_source_origins'])
            self.assertEqual('http://localhost:8420/live.txt', cfg.snippet_url())

    def test_invalid_private_origins_reject_initial_configuration_without_echo(self):
        invalid_values = [None, '', {}, True, ['http://10.0.0.1:8080', 'sensitive-invalid']]
        for value in invalid_values:
            with self.subTest(value_type=type(value).__name__):
                with tempfile.TemporaryDirectory() as root:
                    destination = Path(root) / 'config'
                    destination.mkdir()
                    (destination / 'settings.json').write_text(json.dumps({
                        'network': {'private_source_origins': value},
                    }))
                    with self.assertRaises(ValueError) as caught:
                        Config(root)
                    self.assertIn('network.private_source_origins', str(caught.exception))
                    self.assertNotIn('sensitive-invalid', str(caught.exception))
                    self.assertNotIn('10.0.0.1', str(caught.exception))
        with tempfile.TemporaryDirectory() as root:
            destination = Path(root) / 'config'
            destination.mkdir()
            (destination / 'settings.json').write_text('{"network": null}')
            with self.assertRaisesRegex(ValueError, 'network.private_source_origins'):
                Config(root)

    def test_invalid_private_origin_reload_preserves_settings(self):
        with tempfile.TemporaryDirectory() as root:
            initialize(Path(root) / 'config')
            cfg = Config(root)
            previous = cfg.settings
            (Path(root) / 'config/settings.json').write_text(json.dumps({
                'network': {'private_source_origins': ['sensitive-invalid']},
            }))
            with self.assertLogs('config', level='ERROR') as logged:
                cfg.reload()
            self.assertIs(previous, cfg.settings)
            self.assertNotIn('sensitive-invalid', '\n'.join(logged.output))

    def test_existing_configuration_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as root:
            destination = Path(root) / 'config'
            destination.mkdir()
            existing = destination / 'settings.json'
            existing.write_text('preserve-existing-bytes')
            with self.assertRaises(FileExistsError):
                initialize(destination)
            self.assertEqual('preserve-existing-bytes', existing.read_text())
            self.assertEqual([existing], list(destination.iterdir()))

    def test_dangling_symlink_is_never_followed(self):
        with tempfile.TemporaryDirectory() as root:
            destination = Path(root) / 'config'
            destination.mkdir()
            (destination / 'repos.json').symlink_to(Path(root) / 'absent')
            with self.assertRaises(FileExistsError):
                initialize(destination)
            self.assertFalse((Path(root) / 'absent').exists())


if __name__ == '__main__':
    unittest.main()
