# -*- coding: utf-8 -*-
"""配置热加载的正式装配、分域容错与并发读取回归；只用临时虚构配置。"""
import copy
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import app.logutil as logutil
from app import __version__, main, urlkey
from app.config import Config, DEFAULT_RULES, DEFAULT_SETTINGS, _DOMAINS, _deep_merge, _load_json
from app.db import utcnow
from app.hub import Hub
from app.parser import ChannelParser
from app.scheduler import Scheduler, TASK_ORDER
from app.status import StatusProvider
from offline_fixtures import make_root, migrated_db


class TestConfigSync(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='iptv-config-sync-')
        self.root = self.tmp.name
        os.makedirs(os.path.join(self.root, 'config'))
        for _, filename, default in _DOMAINS:
            self.write(filename, copy.deepcopy(default))
        self.write('settings.json', {
            'http': {'host': '127.0.0.1', 'port': 0},
            'hub': {'enabled': True},
        })
        self.old_channels = {'channels': ['测试一台'], 'aliases': {'旧名': '测试一台'},
                             'channel_groups': {'测试一台': '测试组'}}
        self.new_channels = {'channels': ['测试一台', '测试二台'],
                             'aliases': {'新臺': '测试二台'}, 't2s_map': {'臺': '台'},
                             'channel_groups': {'测试一台': '测试组', '测试二台': '新增组'}}
        self.write('channels.json', self.old_channels)
        self.addCleanup(self.tmp.cleanup)

    def write(self, filename, value):
        with open(os.path.join(self.root, 'config', filename), 'w', encoding='utf-8') as f:
            json.dump(value, f, ensure_ascii=False)

    def test_startup_key_rebuild_failure_stops_before_serving(self):
        with (patch.object(main, 'ROOT', self.root), patch.object(main, 'setup_logging'),
              patch.object(threading, 'excepthook'), patch.object(main, 'HttpServer') as http,
              patch.object(main, 'Scheduler') as scheduler, patch.object(main, 'NetClient') as net,
              patch.object(main.schema, 'ensure_url_keys_fresh', side_effect=RuntimeError('failed'))):
            self.assertEqual(main.main([]), 1)
            net.assert_not_called()
            scheduler.assert_not_called()
            http.assert_not_called()

    def assemble(self):
        cfg = Config(self.root)
        db = migrated_db(cfg.db_path, cfg.settings)
        self.addCleanup(db.close)
        return cfg, Hub(cfg, db), StatusProvider(cfg, db)

    def test_public_readers_wait_for_settings_rollback(self):
        cfg, hub, status = self.assemble()
        old = cfg.settings
        entered = threading.Event()
        finished = threading.Event()
        result = []

        def read():
            entered.set()
            result.append(hub.enabled())
            finished.set()

        with cfg.lock:
            cfg.settings = dict(old, hub={'enabled': False})
            thread = threading.Thread(target=read)
            thread.start()
            self.assertTrue(entered.wait(1))
            self.assertFalse(finished.wait(0.05))
            cfg.settings = old
        thread.join(1)
        self.assertEqual(result, [True])

        class CheckingConfig:
            lock = cfg.lock

            def __getattr__(self, name):
                if name in ('settings', 'channels') and not self.lock._is_owned():
                    raise AssertionError('unlocked config read')
                return getattr(cfg, name)

        hub.cfg = status.cfg = CheckingConfig()
        hub.feedback_authorized(None)
        hub.signed_params()
        hub.feedback_summary()
        hub.channel_ids()
        hub._line_rows()
        status._coverage()
        status._max_tick_age()

    def quiet_tick(self, scheduler):
        scheduler.last_run.update({task: time.time() for task in TASK_ORDER})
        scheduler.db.set_meta('last_cleanup', str(time.time()))
        with patch.object(scheduler, '_tick_fns', return_value={task: lambda: None
                                                              for task in TASK_ORDER}):
            scheduler.tick()

    def test_main_tick_updates_hub_and_status_without_restart(self):
        """执行真正 main 装配，只替换阻塞/外部动作，防手工共享 Config 掩盖入口错误。"""
        owner = self
        captured = {}

        class LocalHttp:
            def __init__(self, cfg, status, hub):
                captured.update(cfg=cfg, status=status, hub=hub)

            def serve_forever(self):
                cfg, status, hub = (captured[k] for k in ('cfg', 'status', 'hub'))
                scheduler = status.scheduler
                owner.addCleanup(scheduler.db.close)
                owner.write('channels.json', owner.new_channels)
                owner.quiet_tick(scheduler)
                owner.assertEqual(hub.channel_ids(), ['测试一台', '测试二台'])
                owner.assertEqual(hub.resolve_channel_id('新台'), '测试二台')
                owner.assertIs(scheduler.cfg, cfg)
                owner.assertEqual(status.api_status()['coverage']['total'], 2)
                owner.assertIn('测试二台', status.render_html())
                payload = hub.build_subscription()
                owner.assertEqual([c['channel_id'] for c in payload['channels']],
                                  ['测试一台', '测试二台'])

            def shutdown(self):
                pass

        with patch.object(main, 'ROOT', self.root), \
                patch.object(main, 'setup_logging'), patch.object(main, 'seed_if_empty'), \
                patch.object(main, 'HttpServer', LocalHttp), \
                patch.object(Scheduler, 'start'), patch.object(Scheduler, 'join'), \
                patch.object(main.signal, 'signal'), \
                patch.object(main.threading, 'excepthook'):
            self.assertEqual(main.main([]), 0)

    def test_reload_preserves_previous_domain_references(self):
        """并发读者已拿到的完整字典不应被 clear/update 改成空或下一版本。"""
        cfg, _, _ = self.assemble()
        previous = cfg.channels
        expected = copy.deepcopy(previous)
        self.write('channels.json', self.new_channels)
        cfg.reload()
        self.assertEqual(previous, expected)
        self.assertEqual(cfg.channels['channels'], self.new_channels['channels'])

    def test_corrupt_missing_and_wrong_root_keep_last_valid_channels(self):
        cfg, hub, status = self.assemble()
        self.write('channels.json', self.new_channels)
        cfg.reload()
        for bad in ('{broken', '[]', None):
            with self.subTest(bad=bad):
                path = os.path.join(self.root, 'config', 'channels.json')
                if bad is None:
                    os.unlink(path)
                else:
                    with open(path, 'w', encoding='utf-8') as f:
                        f.write(bad)
                self.write('settings.json', {'http': {'host': '127.0.0.1', 'port': 0},
                                             'hub': {'enabled': True}})
                cfg.reload()
                self.assertEqual(hub.channel_ids(), self.new_channels['channels'])
                self.assertEqual(hub.resolve_channel_id('新台'), '测试二台')
                self.assertEqual(status.api_status()['coverage']['total'], 2)

    def test_bad_settings_does_not_block_channel_and_alias_update(self):
        cfg, hub, status = self.assemble()
        old_settings = copy.deepcopy(cfg.settings)
        with open(os.path.join(self.root, 'config', 'settings.json'), 'w') as f:
            f.write('{broken')
        self.write('channels.json', self.new_channels)
        cfg.reload()
        self.assertEqual(cfg.settings, old_settings)
        self.assertEqual(hub.resolve_channel_id('新臺'), '测试二台')
        self.assertEqual(status.api_status()['coverage']['total'], 2)
        parser = ChannelParser(cfg)
        self.assertEqual(parser.normalize_channel('新臺'), '测试二台')
        self.assertEqual(parser._to_simplified('新臺'), '新台')
        self.new_channels['t2s_map'] = {'臺': '版'}
        self.write('channels.json', self.new_channels)
        cfg.reload()
        self.assertEqual(hub.resolve_channel_id('新版'), '测试二台')
        self.assertEqual(parser._to_simplified('新臺'), '新版')

    def test_inflight_subscription_cannot_mix_channel_generations(self):
        cfg, hub, _ = self.assemble()
        entered, release, started, reloaded = (threading.Event() for _ in range(4))
        results, errors = [], []
        original = hub._line_rows

        def paused_rows():
            entered.set()
            if not release.wait(5):
                raise RuntimeError('test subscription release timed out')
            return original()

        def read():
            try:
                results.append(hub.build_subscription())
            except Exception as error:
                errors.append(error)

        def reload():
            started.set()
            try:
                cfg.reload()
            except Exception as error:
                errors.append(error)
            finally:
                reloaded.set()

        with patch.object(hub, '_line_rows', paused_rows):
            reader = threading.Thread(target=read)
            writer = threading.Thread(target=reload)
            reader.start()
            try:
                self.assertTrue(entered.wait(5))
                self.write('channels.json', self.new_channels)
                writer.start()
                self.assertTrue(started.wait(5))
                self.assertFalse(reloaded.wait(0.1), 'reload published during subscription assembly')
            finally:
                release.set()
                reader.join(5)
                if writer.ident is not None:
                    writer.join(5)
        self.assertFalse(reader.is_alive())
        self.assertFalse(writer.is_alive())
        self.assertEqual(errors, [])
        payload = results[0]
        self.assertEqual([c['channel_id'] for c in payload['channels']], ['测试一台'])
        self.assertEqual({a['channel_id'] for a in payload['aliases']}, {'测试一台'})
        self.assertEqual([g['id'] for g in payload['groups']], ['测试组'])
        self.assertEqual(hub.channel_ids(), self.new_channels['channels'])

    def test_subscription_waits_for_signed_key_refresh_in_tick(self):
        cfg, hub, _ = self.assemble()
        scheduler = Scheduler(self.root, cfg=cfg)
        self.addCleanup(scheduler.db.close)
        url = 'https://example.invalid/live.m3u8?test_signature=first'
        old_key = urlkey.url_key(url, set())
        hub.db.execute(
            'INSERT INTO sources(url, url_hash, url_key, channel_name, channel_key, status, '
            'av, profile, container, first_seen, last_seen) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)',
            (url, urlkey.url_hash(url), old_key, '测试一台', '测试一台', 'active', 'video',
             'direct', 'hls', utcnow(), utcnow()))
        main.schema.ensure_url_keys_fresh(scheduler.db, cfg.settings)
        self.write('settings.json', {'signed_url_params': ['test_signature']})
        entered, release, started, done = (threading.Event() for _ in range(4))
        results, errors = [], []
        original = main.schema.ensure_url_keys_fresh

        def paused_refresh(db, settings):
            entered.set()
            if not release.wait(5):
                raise RuntimeError('test key refresh release timed out')
            return original(db, settings)

        def tick():
            try:
                self.quiet_tick(scheduler)
            except Exception as error:
                errors.append(error)

        def read():
            started.set()
            try:
                results.append(hub.build_subscription(caps='hls-ts'))
            except Exception as error:
                errors.append(error)
            finally:
                done.set()

        with patch.object(main.schema, 'ensure_url_keys_fresh', paused_refresh):
            writer = threading.Thread(target=tick)
            reader = threading.Thread(target=read)
            writer.start()
            try:
                self.assertTrue(entered.wait(5))
                reader.start()
                self.assertTrue(started.wait(5))
                self.assertFalse(done.wait(0.1), 'subscription bypassed unfinished key refresh')
            finally:
                release.set()
                writer.join(5)
                if reader.ident is not None:
                    reader.join(5)
        self.assertFalse(writer.is_alive())
        self.assertFalse(reader.is_alive())
        self.assertEqual(errors, [])
        payload = results[0]
        self.assertEqual(payload['signed_params']['global'], ['test_signature'])
        expected_key = urlkey.url_key(url, {'test_signature'})
        self.assertNotEqual(old_key, expected_key)
        self.assertEqual(payload['channels'][0]['routes'][0]['url_key'], expected_key)

    def test_failed_key_refresh_keeps_settings_and_retries_without_losing_channels(self):
        cfg, hub, _ = self.assemble()
        scheduler = Scheduler(self.root, cfg=cfg)
        self.addCleanup(scheduler.db.close)
        previous_settings = cfg.settings
        previous_signed_params = hub.signed_params()
        self.write('settings.json', {'signed_url_params': ['test_signature']})
        self.write('channels.json', self.new_channels)
        with patch.object(main.schema, 'ensure_url_keys_fresh', side_effect=RuntimeError('test failure')):
            self.quiet_tick(scheduler)
        self.assertIs(cfg.settings, previous_settings)
        self.assertEqual(hub.signed_params(), previous_signed_params)
        self.assertEqual(hub.channel_ids(), self.new_channels['channels'])
        self.assertEqual(hub.resolve_channel_id('新台'), '测试二台')
        self.quiet_tick(scheduler)
        self.assertEqual(hub.signed_params()['global'], ['test_signature'])

    def test_feedback_batch_keeps_one_alias_generation(self):
        cfg, hub, _ = self.assemble()
        original = hub._freeze_contract
        calls = []

        def reload_between_results(item):
            if not calls:
                channels = copy.deepcopy(self.new_channels)
                channels['aliases']['旧名'] = '测试二台'
                self.write('channels.json', channels)
                cfg.reload()
            calls.append(item)
            return original(item)

        with patch.object(hub, '_freeze_contract', reload_between_results):
            counts = hub.record_feedback({'results': [{'channel_id': '旧名'}, {'channel_id': '旧名'}]})
        self.assertEqual(counts['unknown_channel'], 0)
        self.assertEqual([row['channel_id'] for row in hub.db.query(
            'SELECT channel_id FROM playback_reports ORDER BY id')], ['测试一台', '测试一台'])


class TestLogRotationExpansion(unittest.TestCase):
    """P1-A：轮转扩容到 20MB x 5 = 100MB（P0-6 上限内翻倍）。"""

    def test_rotation_capacity(self):
        self.assertEqual(logutil._MAX_BYTES, 16 * 1024 * 1024)
        self.assertEqual(logutil._BACKUP_COUNT, 5)
        # 当前文件 + 5 个轮转副本 = 96MB 物理上限，守住 P0-6 的 100MB 红线
        self.assertLessEqual(logutil._MAX_BYTES * (logutil._BACKUP_COUNT + 1),
                             100 * 1024 * 1024)
        self.assertGreater(logutil._MAX_BYTES, 10 * 1024 * 1024)   # 确认相对 P0 已扩容

    def test_version_bumped(self):
        # P2 供给扩容升 1.2.0; P3 挖矿形态扩展(主页/镜像/限额)升 1.3.0
        self.assertGreaterEqual([int(x) for x in __version__.split('.')],
                                [1, 2, 0])


class TestConfigFaultTolerance(unittest.TestCase):
    def setUp(self):
        self.tmp = make_root()
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def _write(self, name, content):
        with open(os.path.join(self.tmp, 'config', name), 'w', encoding='utf-8') as f:
            f.write(content)

    def test_reload_keeps_old_on_corrupt(self):
        cfg = Config(self.tmp)
        self._write('settings.json', json.dumps({'http': {'port': 9999}}, ensure_ascii=False))
        cfg.reload()
        self.assertEqual(cfg.settings['http']['port'], 9999)   # 合法变更生效
        self._write('settings.json', '{ broken json !!')
        cfg.reload()                                            # 损坏 -> 保留旧值
        self.assertEqual(cfg.settings['http']['port'], 9999)
        self.assertNotEqual(cfg.settings['http']['port'], 8420)  # 未漂移到默认值

    def test_reload_wrong_schedule_keeps_live_settings(self):
        """合法 JSON 的错误对象类型也不得替换正在使用的配置。"""
        cfg = Config(self.tmp)
        previous = cfg.settings
        self._write('settings.json', json.dumps({'schedule': ['oops']}))   # 合法 JSON、非法类型
        cfg.reload()
        self.assertIs(cfg.settings, previous)
        # 调度器对坏类型仍安全（P0 僵尸模式防御未被 B 项削弱）
        from app.scheduler import Scheduler
        s = Scheduler(self.tmp)
        try:
            self.assertEqual(s._period('probe'), 30 * 60.0)
        finally:
            s.db.close()

    def test_reload_updates_when_valid(self):
        cfg = Config(self.tmp)
        self._write('settings.json', json.dumps({'http': {'port': 9001}}))
        cfg.reload()
        self.assertEqual(cfg.settings['http']['port'], 9001)

    def test_partial_reload_keeps_broken_domain_only(self):
        cfg = Config(self.tmp)
        channels_path = os.path.join(self.tmp, 'config', 'channels.json')
        with open(channels_path, 'r', encoding='utf-8') as f:
            ch = json.load(f)
        ch['channels'] = ['CCTV1', 'CCTV2']
        with open(channels_path, 'w', encoding='utf-8') as f:
            json.dump(ch, f, ensure_ascii=False)
        self._write('settings.json', '{ broken !!')
        cfg.reload()
        # settings 损坏保留旧值，channels 正常更新（各域独立容错）
        self.assertEqual(cfg.settings['http']['port'], 8420)    # 端口未漂移
        self.assertEqual(cfg.channels['channels'], ['CCTV1', 'CCTV2'])

    def test_first_load_corrupt_uses_defaults(self):
        self._write('settings.json', '{ broken !!')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.settings['http']['port'], 8420)   # 默认值兜底
        self.assertEqual(cfg.settings['http']['host'], '0.0.0.0')

    def test_corrupted_settings_json_falls_back_to_defaults(self):
        """settings.json 写坏（截断 JSON）-> 全部默认值，进程不崩。"""
        self._write('settings.json', '{"http": {"port": 9999, "host"')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.settings['http']['port'], DEFAULT_SETTINGS['http']['port'])
        self.assertEqual(cfg.settings['limits']['net_concurrency'], 16)
        self.assertEqual(cfg.settings['schedule']['probe_minutes'], 30)

    def test_required_maps_are_validated_before_publication(self):
        for domain, text in (('settings', '{"limits":null}'), ('settings', '{"health":true}'),
                             ('settings', '{"paths":[]}'), ('settings', '{"hub":"bad"}'),
                             ('channels', '{"aliases":[]}'), ('channels', '{"epg_names":false}'),
                             ('channels', '{"t2s_map":{"臺灣":"台"}}'),
                             ('channels', '{"t2s_map":{"臺":"台湾"}}'),
                             ('channels', '{"t2s_map":{"臺":null}}')):
            with self.subTest(text=text):
                cfg = Config(self.tmp)
                previous = getattr(cfg, domain)
                self._write(domain+'.json', text)
                cfg.reload()
                self.assertIs(getattr(cfg, domain), previous)
                with self.assertRaises(ValueError):
                    Config(self.tmp)
                self._write(domain+'.json', '{}')

    def test_root_not_object_falls_back(self):
        """根节点是数组 -> 默认值（含 P0 新增 unsupported_schemes 默认段）。"""
        self._write('rules.json', '["a", "b"]')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.rules, DEFAULT_RULES)

    def test_missing_file_falls_back(self):
        """文件被误删 -> 默认值。"""
        os.remove(os.path.join(self.tmp, 'config', 'channels.json'))
        cfg = Config(self.tmp)
        self.assertEqual(cfg.channels['channels'], [])
        self.assertIn('epg_template', cfg.channels)   # 默认模板仍在

    def test_partial_fields_deep_merged(self):
        """只写 2 个字段 -> 其余补默认；已写的值保留。"""
        self._write('settings.json', '{"http": {"port": 9999}, "limits": {"timeout_s": 3}}')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.settings['http']['port'], 9999)          # 覆盖生效
        self.assertEqual(cfg.settings['http']['host'], '0.0.0.0')     # 同级补齐
        self.assertEqual(cfg.settings['limits']['timeout_s'], 3)
        self.assertEqual(cfg.settings['limits']['net_concurrency'], 16)  # 同组其余补齐
        self.assertEqual(cfg.settings['schedule']['probe_minutes'], 30)  # 其他组不受影响

    def test_legacy_ratio_inherits_on_load_and_reload_unless_quality_is_explicit(self):
        self._write('settings.json', '{"health":{"throughput_realtime_ratio":0.75}}')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.settings['quality']['max_deliverable_ratio'], .75)
        self._write('settings.json', '{"health":{"throughput_realtime_ratio":0.8},'
                    '"quality":{"max_deliverable_ratio":0.9}}')
        cfg.reload()
        self.assertEqual(cfg.settings['quality']['max_deliverable_ratio'], .9)
        self.assertEqual(cfg.settings['health']['throughput_realtime_ratio'], .8)
        self._write('settings.json', '{"health":{"throughput_realtime_ratio":0.85},"quality":{}}')
        cfg.reload()
        self.assertEqual(cfg.settings['quality']['max_deliverable_ratio'], .85)
        self.assertEqual(cfg.settings['quality']['min_deliverable_height'], 1080)
        self.assertEqual(DEFAULT_SETTINGS['quality']['max_deliverable_ratio'], .95)

    def test_unicode_bom_or_garbage_falls_back(self):
        """编码异常（二进制垃圾）-> 默认值不崩。"""
        with open(os.path.join(self.tmp, 'config', 'repos.json'), 'wb') as f:
            f.write(b'\xff\xfe\x00binary garbage')
        cfg = Config(self.tmp)
        self.assertEqual(cfg.repos['repos'], [])

    def test_reload_replaces_domain_and_keeps_previous_reference(self):
        """热加载完整替换域；并发读者手中的上一版本不会被清空或改变。"""
        cfg = Config(self.tmp)
        ref = cfg.settings
        previous_port = ref['http']['port']
        self._write('settings.json', '{"http": {"port": 7777}}')
        cfg.reload()
        self.assertIsNot(cfg.settings, ref)
        self.assertEqual(ref['http']['port'], previous_port)
        self.assertEqual(cfg.settings['http']['port'], 7777)

    def test_path_resolution(self):
        cfg = Config(self.tmp)
        self.assertTrue(os.path.isabs(cfg.db_path))
        self.assertEqual(cfg.db_path, os.path.join(self.tmp, 'data', 'iptv.db'))

    def test_deep_merge_nested_dict(self):
        base = {'a': {'x': 1, 'y': 2}, 'b': 1}
        out = _deep_merge(base, {'a': {'y': 9}, 'c': 3})
        self.assertEqual(out, {'a': {'x': 1, 'y': 9}, 'b': 1, 'c': 3})
        self.assertEqual(base['a']['y'], 2)   # 不污染入参

    def test_load_json_missing_returns_default(self):
        d = _load_json(os.path.join(self.tmp, 'nope.json'), {'k': 1})
        self.assertEqual(d, {'k': 1})


if __name__ == '__main__':
    unittest.main()
