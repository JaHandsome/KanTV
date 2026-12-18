"""公开空配置回归；只读取代码默认值和公开样例。"""
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest

SERVER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER))

from app.config import Config, DEFAULT_CHANNELS, DEFAULT_SETTINGS, _merge_domain, effective_quality_for_channel
from app.parser import ChannelParser
from tools.init_config import initialize


class PublicConfigTests(unittest.TestCase):
    def test_channel_directory_matches_approved_lineup(self):
        cfg = json.loads((SERVER / 'config/channels.json').read_text(encoding='utf-8'))
        groups = {
            '央视': ['CCTV1', 'CCTV2', 'CCTV3', 'CCTV4', 'CCTV5', 'CCTV5+', 'CCTV6',
                   'CCTV7', 'CCTV8', 'CCTV9', 'CCTV10', 'CCTV11', 'CCTV12', 'CCTV13',
                   'CCTV14', 'CCTV15', 'CCTV16', 'CCTV17', 'CCTV4K', 'CCTV8K'],
            '卫视': ['湖南卫视', '东方卫视', '浙江卫视', '江苏卫视', '广东卫视', '深圳卫视',
                   '大湾区卫视', '第一财经', '北京卫视', '天津卫视', '山东卫视', '安徽卫视',
                   '东南卫视', '湖北卫视', '河南卫视', '四川卫视'],
            '广东': ['广东珠江', '岭南戏曲', '广东体育', '广东民生', '广东新闻', '广东影视',
                   '广东经济科教', '广东少儿', '广州综合', '广州新闻'],
            '港澳台': ['TVB翡翠台', 'TVB明珠台', 'TVB Plus', 'HOY TV', 'HOY资讯台', '港台电视31',
                    '港台电视32', '星河频道', '凤凰中文台', '凤凰资讯台', '凤凰香港台', 'TVBS',
                    '东森超视', '纬来体育', '香港卫视', '纬来育乐', 'Viutv', '三立台湾', '无线新闻',
                    'Now新闻台', '有线新闻台', '三立新闻', '东森综合', '东森电影', '靖天资讯',
                    '中天新闻', '天映频道', '公视', '民视', '台视'],
        }
        expected = {name: group for group, names in groups.items() for name in names}
        self.assertEqual(len(expected), 76)
        self.assertEqual(cfg['channels'], list(expected))
        self.assertEqual(cfg['order'], list(expected))
        self.assertEqual(cfg['channel_groups'], expected)
        self.assertEqual(cfg['group_index'], {group: i for i, group in enumerate(groups)})
        self.assertEqual(cfg['groups'], {'央视': '📺央视CCTV', '卫视': '📶省级卫视',
                                         '广东': '☘️广东频道', '港澳台': '🌊港澳台'})
        self.assertEqual(cfg['weishi'], [name for name in groups['卫视'] if name != '第一财经'])
        self.assertFalse(set(cfg['aliases'].values()) - expected.keys())
        self.assertFalse(cfg['epg_names'].keys() - expected.keys())
        floors = cfg['channel_min_height']
        self.assertEqual(floors, {'岭南戏曲': 540, '广州综合': 720, '广州新闻': 720})
        self.assertLessEqual(floors.keys(), expected.keys())
        self.assertTrue(all(type(h) is int and h >= 240 for h in floors.values()))

    def test_aliases_cannot_claim_other_targets_or_unrelated_local_services(self):
        cfg = json.loads((SERVER / 'config/channels.json').read_text(encoding='utf-8'))
        unrelated = ('经济科教', '北海经济科教', '温州经济科教', '河北经济科教频道',
                     '石家庄经济科教', '绍兴经济科教频道', '广州台', '广州台竞赛',
                     '广州台影视', '广州台法治', '广州台南国都市')
        # Isolate each alias so an exact canonical match or a longer alias cannot mask a collision.
        for alias, target in cfg['aliases'].items():
            isolated = dict(cfg, channels=[target], aliases={alias: target}, weishi=[])
            parser = ChannelParser(SimpleNamespace(channels=isolated))
            forbidden = set(cfg['channels']).difference([target])
            forbidden.update(unrelated)
            if target == '广州综合':
                forbidden.add('广州台新闻')
            if cfg['channel_groups'][target] == '广东':
                forbidden.update(name for name, key in cfg['aliases'].items() if key != target)
            for name in sorted(forbidden):
                self.assertEqual(parser.normalize_channel(name), '',
                                 f'别名 {alias!r} 会把 {name!r} 误归到 {target!r}。'
                                 '别名在所有分组做子串匹配，禁止缺少地域或频道限定的宽泛别名。')

    def test_channel_height_only_lowers_the_global_minimum(self):
        cfg = _merge_domain(DEFAULT_CHANNELS, {'channel_min_height': {'A': 240, 'B': 720}})
        settings = {'quality': {'min_deliverable_height': 576, 'min_video_bitrate_kbps': 800}}
        for key, height in [('A', 240), ('B', 576), ('C', 576)]:
            quality = effective_quality_for_channel(settings, cfg, key)
            self.assertEqual(quality, dict(DEFAULT_SETTINGS['quality'], min_deliverable_height=height,
                                           min_video_bitrate_kbps=800))
        self.assertEqual(settings['quality']['min_deliverable_height'], 576)

    def test_invalid_channel_height_is_rejected_without_echo(self):
        invalid = [None, [], 'sensitive', False, {1: 540}, {'': 540}, {' ': 540}]
        invalid.extend({'sensitive': value} for value in (True, False, 239, -1, 540.0, '540', None))
        for value in invalid:
            with self.subTest(value=value):
                with self.assertRaisesRegex(ValueError, 'channel_min_height') as caught:
                    _merge_domain(DEFAULT_CHANNELS, {'channel_min_height': value})
                self.assertNotIn('sensitive', str(caught.exception))

    def test_documented_playlist_formats_match_client(self):
        for path in ('README.md', 'docs/CONFIGURATION.md', 'server/deploy/README.md'):
            with self.subTest(path=path):
                doc = (SERVER.parent / path).read_text(encoding='utf-8')
                self.assertTrue(any('KanTV' in line and ':8420/live.m3u' in line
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
        self.assertEqual(example['schedule']['verify_hours'], 0.5)
        self.assertEqual(example['slow_reverify_hours'], 1)
        self.assertEqual(example['verify_cache_hours'], 24)
        self.assertNotIn('snippet_host', example['http'])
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
            self.assertEqual({}, cfg.channels['channel_min_height'])
            self.assertEqual({}, json.loads((Path(root) / 'config/channels.json').read_text())['channel_min_height'])
            self.assertEqual([], cfg.settings['network']['private_source_origins'])
            self.assertEqual('http://0.0.0.0:8420', cfg.http_base())
            self.assertFalse(hasattr(cfg, 'snippet_url'))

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
