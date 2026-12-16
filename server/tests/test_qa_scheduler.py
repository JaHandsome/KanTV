# -*- coding: utf-8 -*-
"""QA 补充测试 2：调度器异常隔离 + 任务互斥 + 原子写（P0-4/P0-5 关键路径）。

覆盖：
- probe/verify/discovery/builder 任一抛异常，tick() 吞掉异常继续（不杀进程/线程）；
- 同一 tick 内前序任务失败不阻断后续任务；异常后退避到期恢复正常；
- running 互斥：上轮未完成的任务本轮跳过（不重复执行）；
- 构建中断（模拟 os.replace 失败/渲染中途崩溃）不留残缺 live.txt；
- 并发读写：重建期间读到的永远是完整文件。
"""
import datetime
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import urlkey                      # noqa: E402
from app.builder import OutputBuilder       # noqa: E402
from offline_fixtures import HD_MEDIA, write_test_config, make_config  # noqa: E402
from app.db import Database, iso_plus_seconds, utcnow         # noqa: E402
from app.hub import Hub                     # noqa: E402
from app.scheduler import TASK_ORDER, Scheduler  # noqa: E402
from app.status import StatusProvider       # noqa: E402


def make_root():
    tmp = tempfile.mkdtemp(prefix='iptv-qa-sched-')
    write_test_config(tmp)
    return tmp


class FakeComponent(object):
    """可编程假业务组件：按脚本执行（记录调用 / 抛异常）。"""

    def __init__(self, name, calls, script):
        self.name = name
        self.calls = calls
        self.script = script   # list: 'ok' 或 Exception 实例

    def run(self):
        self.calls.append(self.name)
        act = self.script.pop(0) if self.script else 'ok'
        if isinstance(act, Exception):
            raise act
        return {'fake': True}

    def build(self):
        return self.run()

    def rebuild_lineups(self):
        return None


class TestSchedulerIsolation(unittest.TestCase):
    def setUp(self):
        self.tmp = make_root()
        self.sched = Scheduler(self.tmp)

    def tearDown(self):
        try:
            self.sched.db.close()
        except Exception:
            pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _wire(self, calls, probe='ok', verify='ok', discovery='ok', builder='ok'):
        def comp(name, act):
            return FakeComponent(name, calls, [act] if isinstance(act, Exception) else [])
        self.sched.health = comp('probe', probe)
        self.sched.verifier = comp('verify', verify)
        self.sched.discovery = comp('discovery', discovery)
        b = comp('rebuild', builder)
        self.sched.builder = b
        return b

    def test_period_and_healthz_share_positive_finite_defaults(self):
        from app.config import DEFAULT_SETTINGS
        cfg = self.sched.cfg
        status = StatusProvider(cfg, self.sched.db, self.sched)
        for raw in (False, True, 0, -1, float('nan'), float('inf'), '-Infinity', 10**500):
            for task, key, scale in (('probe', 'probe_minutes', 60), ('verify', 'verify_hours', 3600),
                                     ('discovery', 'discovery_hours', 3600)):
                cfg.settings['schedule'][key] = raw
                self.assertEqual(self.sched._period(task), DEFAULT_SETTINGS['schedule'][key] * scale)
            self.assertEqual(status._max_tick_age(), DEFAULT_SETTINGS['schedule']['probe_minutes'] * 300)
        cfg.settings['schedule'] = {'probe_minutes': '2.5'}
        self.assertEqual(self.sched._period('probe'), 150)
        self.assertEqual(status._max_tick_age(), 750)

    def test_cleanup_rebases_only_beyond_clock_skew_tolerance(self):
        self._wire([])
        db = self.sched.db
        with mock.patch('app.scheduler.time.time', return_value=100000), \
                mock.patch.object(db, 'cleanup', return_value=True) as cleanup:
            db.set_meta('last_cleanup', '100300')
            self.sched.tick()
            cleanup.assert_not_called()
            db.set_meta('last_cleanup', '100301')
            self.sched.tick()
            cleanup.assert_called_once()
            self.assertEqual(db.get_meta('last_cleanup'), '100000')

    def test_faulty_url_list_has_independent_backoff_and_success_resets_it(self):
        self._wire([])
        self.sched.discovery.has_due_url_lists = lambda: True
        self.sched.discovery.next_url_list_wait = lambda: 0
        run = self.sched.discovery.run_url_lists = mock.Mock(side_effect=[ValueError(), {}, {}])
        self.sched.last_run.update(dict.fromkeys(TASK_ORDER, 100))
        with mock.patch('app.scheduler.time.monotonic', return_value=100) as now:
            self.sched.tick()
            self.sched.tick()
            self.assertEqual(run.call_count, 1)
            self.assertGreater(self.sched._sleep_seconds(), 1)
            now.return_value = 131
            self.sched.tick()
            self.sched.tick()
            self.assertEqual(run.call_count, 3)

    def test_stop_after_probe_prevents_rebuild_other_tasks_and_cleanup(self):
        self._seed_active()
        calls = []
        self._wire(calls)

        def probe():
            calls.append('probe')
            self.sched.stop()
            return {'changed': True}

        self.sched.health.run = probe
        with mock.patch.object(self.sched.db, 'cleanup') as cleanup:
            self.sched.tick()
            self.sched.tick()
            self.assertEqual(calls, ['probe'])
            cleanup.assert_not_called()

    def test_stop_during_lineup_rebuild_prevents_publication(self):
        self._seed_active()
        calls = []
        self._wire(calls)
        self.sched.last_run['probe'] = time.monotonic()
        self.sched.health.rebuild_lineups = self.sched.stop
        self.sched.tick()
        self.assertEqual(calls, ['verify'])

    def test_stop_interrupts_pending_probe_batch_without_recording_partial_failures(self):
        self._seed_active()
        started = threading.Event()
        release = threading.Event()

        def probe(*args):
            started.set()
            release.wait(4)
            return False, 0, 'TimeoutError'

        self.sched.health.probe_alive = probe
        worker = threading.Thread(target=self.sched.tick)
        worker.start()
        try:
            self.assertTrue(started.wait(2))
            self.sched.stop()
            worker.join(1)
            self.assertFalse(worker.is_alive())
            self.assertFalse(self.sched.db.query('SELECT * FROM health_checks'))
        finally:
            release.set()
            worker.join(2)

    def test_failed_cleanup_keeps_watermark_and_retries(self):
        self._wire([])
        db = self.sched.db
        db.set_meta('last_cleanup', '1')
        db.execute("INSERT INTO sources(url,url_hash,channel_name,channel_key,origin,status,"
                   "first_seen,last_seen) VALUES ('s','s','s','s','','active','','')")
        db.execute("INSERT INTO health_checks(source_id,ts,alive) SELECT id,'',1 FROM sources")
        db.execute("ALTER TABLE health_events RENAME TO unavailable")
        self.sched.tick()
        self.assertEqual(db.get_meta('last_cleanup'), '1')
        self.assertTrue(db.query('SELECT 1 FROM health_checks'))
        db.execute("ALTER TABLE unavailable RENAME TO health_events")
        self.sched.tick()
        self.assertGreater(int(db.get_meta('last_cleanup')), 1)
        self.assertFalse(db.query('SELECT 1 FROM health_checks'))

    def test_tick_swallows_all_task_exceptions(self):
        """四个任务全部抛异常，tick() 不向上传播（无人值守硬要求）。"""
        calls = []
        boom = RuntimeError('network down')
        self._wire(calls, probe=boom, verify=boom, discovery=boom, builder=boom)
        try:
            self.sched.tick()   # 不得抛出
        except Exception as e:  # noqa: BLE001
            self.fail('tick() 泄漏异常: %r' % e)
        # 三个周期任务都被尝试过
        self.assertEqual(set(calls) & {'probe', 'verify', 'discovery'},
                         {'probe', 'verify', 'discovery'})
        # 全部失败后 running 标志复位（下一 tick 还能跑）
        self.assertFalse(any(self.sched.running.values()))

    def test_failed_task_does_not_block_later_tasks_in_same_tick(self):
        """probe 崩了，verify/discovery 照常执行。"""
        calls = []
        self._wire(calls, probe=RuntimeError('probe boom'))
        self.sched.tick()
        self.assertIn('probe', calls)
        self.assertIn('verify', calls)
        self.assertIn('discovery', calls)

    def _seed_active(self):
        now = utcnow()
        self.sched.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES ('http://x/a.m3u8','ha','CCTV1',"
            "'CCTV1','qa','active','video',50,?,?)", (now, now))

    def test_recovery_after_failure_backoff(self):
        """失败后退避期间不重试，冷却到期恢复正常并完成 rebuild。"""
        self._seed_active()
        calls = []
        boom = RuntimeError('x')
        self._wire(calls, probe=boom, verify=boom, discovery=boom)
        self.sched.tick()
        calls.clear()
        self._wire(calls)
        self.sched.tick()
        self.assertEqual(calls, [])
        self.assertGreater(self.sched._sleep_seconds(), 1)
        with mock.patch('app.scheduler.time.monotonic', return_value=time.monotonic() + 31):
            self.sched.tick()
        self.assertEqual(calls, ['probe', 'rebuild', 'verify', 'rebuild', 'discovery'])
        self.assertGreater(self.sched.last_run['probe'], 0)

    def test_priority_order_probe_first(self):
        """稳态有活跃源时：probe -> rebuild -> verify -> rebuild -> discovery。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        self.sched.tick()
        self.assertEqual(calls, ['probe', 'rebuild', 'verify', 'rebuild', 'discovery'])

    def test_mutex_skips_running_task(self):
        """上轮 verify 未完成（running=True），本轮直接跳过不重复执行。"""
        calls = []
        self._wire(calls)
        self.sched.running['verify'] = True
        self.sched.tick()
        self.assertNotIn('verify', calls)

    def test_task_order_constant(self):
        self.assertEqual(TASK_ORDER, ['probe', 'verify', 'discovery', 'rebuild'])

    def test_wall_clock_step_back_does_not_postpone_due_tasks(self):
        """墙上时钟回拨不得推迟已到期的周期任务，心跳年龄也不得被夹成 0。"""
        calls = []
        self._wire(calls)
        wall = [1_000_000.0]
        mono = [10_000.0]
        period = self.sched._period('probe')

        def wall_now():
            return wall[0]

        def mono_now():
            return mono[0]

        with mock.patch('app.scheduler.time.time', side_effect=wall_now), \
                mock.patch('app.scheduler.time.monotonic', side_effect=mono_now):
            self.sched.tick()
            self.assertIn('probe', calls)
            calls.clear()
            mono[0] += period
            wall[0] -= 3600.0
            code, data = StatusProvider(self.sched.cfg, self.sched.db, self.sched).healthz()
            self.assertEqual(code, 200)
            self.assertGreaterEqual(data['last_tick_age_s'], period - 1.0)
            self.sched.tick()
        self.assertIn('probe', calls)

    def test_fresh_process_is_due_before_monotonic_reaches_period(self):
        """刚启动时单调钟可以小于周期；从未跑过的任务仍要立刻到期。

        清理水位写在 meta，继续用墙上时钟，不能改成开机单调钟。
        """
        calls = []
        self._wire(calls)
        wall = 200_000.0
        with mock.patch('app.scheduler.time.time', return_value=wall), \
                mock.patch('app.scheduler.time.monotonic', return_value=100.0):
            self.sched.tick()
        self.assertIn('probe', calls)
        self.assertEqual(self.sched.db.get_meta('last_cleanup'), str(int(wall)))

    def test_cold_start_runs_discovery_before_verify(self):
        """冷启动活跃池为空时，discovery 优先于 verify，且各阶段变更立即触发 rebuild。"""
        calls = []
        self._wire(calls)
        self.sched.tick()
        self.assertEqual(calls, ['probe', 'rebuild', 'discovery', 'verify', 'rebuild'])

    def test_request_reverify_debounces_and_runs_targeted_reverify(self):
        """回流防抖唤醒：短时间多次 request_reverify 合并为一次定点 reverify，变更立即发布。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        now_m = time.monotonic()
        for t in self.sched.last_run:
            self.sched.last_run[t] = now_m
        self.sched.db.set_meta('last_cleanup', str(int(time.time())))

        def active_reverify():
            calls.append('reverify')
            return {'checked': 1, 'ok': 1, 'fail': 0, 'changed': True, 'reverify_retry_pending': 0}

        self.sched.verifier.run_active_reverify = active_reverify
        self.sched.health.rebuild_lineups = lambda: calls.append('rebuild_lineups') or True
        self.sched.discovery.has_due_url_lists = lambda: False

        mono = [1000.0]
        with mock.patch('app.scheduler.time.monotonic', side_effect=lambda: mono[0]):
            for t in self.sched.last_run:
                self.sched.last_run[t] = mono[0]
            for _ in range(5):
                self.sched.request_reverify(delay_s=8.0)
            self.assertEqual(self.sched._reverify_due_at, 1008.0)
            # 未到防抖点不跑
            mono[0] = 1005.0
            self.sched.tick()
            self.assertEqual(calls, [])
            # 到防抖点：合并跑一次定点 reverify -> rebuild_lineups -> rebuild
            mono[0] = 1009.0
            self.sched.tick()
            self.assertEqual(calls, ['reverify', 'rebuild_lineups', 'rebuild'])
            self.assertIsNone(self.sched._reverify_due_at)

    def test_reverify_first_strike_schedules_fast_confirm_retry(self):
        """活跃复验首次失败后，默认 10 分钟后再次确认。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        self.sched.discovery.has_due_url_lists = lambda: False
        self.sched.verifier.run_active_reverify = lambda: {
            'checked': 1, 'ok': 0, 'fail': 1, 'changed': False, 'reverify_retry_pending': 1}
        mono = [2000.0]
        with mock.patch('app.scheduler.time.monotonic', side_effect=lambda: mono[0]):
            for t in self.sched.last_run:
                self.sched.last_run[t] = mono[0]
            self.sched.db.set_meta('last_cleanup', str(int(time.time())))
            self.sched.request_reverify(delay_s=5.0)
            mono[0] = 2006.0
            self.sched.tick()
            self.assertIsNotNone(self.sched._reverify_due_at)
            delay = self.sched._reverify_due_at - mono[0]
            self.assertEqual(delay, 600.0)

    def test_confirmation_override_applies_to_scheduler_and_verifier(self):
        self.sched.cfg.settings['reverify_confirm_seconds'] = 5
        self.assertEqual(self.sched._reverify_confirm_seconds(), 5)
        self.assertEqual(self.sched.verifier._reverify_confirm_seconds(), 5)

    def test_recovery_between_hourly_rounds_publishes_only_due_old_sources(self):
        sched = self.sched
        sched.cfg.settings['schedule']['verify_hours'] = 1
        sched.discovery.has_due_url_lists = lambda: False
        sched.discovery.next_url_list_wait = lambda: None
        sched.last_run.update(dict.fromkeys(TASK_ORDER, 1000.0))
        self._seed_active()  # Missing media metrics must not enter a candidate recovery.
        for name, tier, age in (('old', 'qualified', 900), ('young', 'qualified', 60),
                                ('wild', 'unverified', 90000)):
            url = f'https://example.invalid/{name}.m3u8'
            sched.db.execute("""INSERT INTO sources(url,url_hash,channel_name,channel_key,origin,status,
                                quality_tier,first_seen,last_seen,last_verified)
                                VALUES (?,?,'CCTV2','CCTV2','qa','candidate',?,?,?,?)""",
                             (url, urlkey.url_hash(url), tier, utcnow(), utcnow(), iso_plus_seconds(-age)))
        good = dict(HD_MEDIA, alive=True, av='video', container='hls', startup_ms=100)
        with (mock.patch.object(sched.cfg, 'reload'), mock.patch('app.scheduler.time.monotonic') as clock,
              mock.patch('app.verifier.probe', return_value=good) as probe,
              mock.patch.object(sched.verifier, 'run') as full,
              mock.patch.object(sched.verifier, '_select_blacklist_recheck') as blacklist,
              mock.patch.object(sched.builder, 'build', return_value={'changed': True}) as build):
            clock.return_value = 1899.0
            sched.tick()
            probe.assert_not_called()
            self.assertEqual(sched._sleep_seconds(), 1)
            clock.return_value = 1900.0
            sched.tick()
            sched.tick()
            probe.assert_called_once()
            self.assertTrue(probe.call_args.args[1].endswith('/old.m3u8'))
            self.assertTrue(sched.db.query("SELECT 1 FROM lineups WHERE channel_key='CCTV2'"))
            build.assert_called_once()
            self.assertEqual(sched.last_run['verify'], 1000)
            self.assertEqual([r['task'] for r in sched.history], ['recovery', 'rebuild'])
            self.assertEqual(sched.history[0]['stats']['ok'], 1)
            sched.last_run['probe'] = 1900
            clock.return_value = 2800.0
            sched.tick()
            self.assertEqual(sched.history[-1]['stats']['batch'], 0)
            probe.assert_called_once()
            build.assert_called_once()
            full.assert_not_called()
            blacklist.assert_not_called()

    def test_recovery_shares_a_due_regular_round_without_extra_probes(self):
        sched = self.sched
        sched.last_run.update(dict.fromkeys(TASK_ORDER, 1000.0))
        sched.cfg.settings['schedule']['verify_hours'] = 2
        sched.last_run['probe'] = 8100.0
        sched.discovery.has_due_url_lists = lambda: False
        with (mock.patch.object(sched.cfg, 'reload'),
              mock.patch('app.scheduler.time.monotonic') as clock,
              mock.patch.object(sched.verifier, 'run', return_value={'changed': False}) as full,
              mock.patch.object(sched.verifier, 'run_recovery', return_value={'changed': False}) as quick):
            clock.return_value = 8200.0
            sched.tick()
            full.assert_called_once()
            quick.assert_not_called()
            clock.return_value += 900
            sched.tick()
            quick.assert_called_once()
            full.assert_called_once()

    def test_url_list_refresh_minutes_runs_between_discovery_cycles(self):
        """UrlListProvider.refresh_minutes 到期时独立于 discovery_hours 触发增量拉取。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        now_m = time.monotonic()
        for t in self.sched.last_run:
            self.sched.last_run[t] = now_m
        self.sched.db.set_meta('last_cleanup', str(int(time.time())))
        self.sched.discovery.has_due_url_lists = lambda: True

        def run_lists():
            calls.append('url_lists')
            return {'new': 2, 'dup': 0, 'blocked': 0, 'changed': True}

        self.sched.discovery.run_url_lists = run_lists
        self.sched.tick()
        self.assertEqual(calls, ['url_lists', 'rebuild'])
        self.assertEqual(self.sched.history[-2]['task'], 'url_lists')
        self.assertIn('new=2', self.sched.history[-2]['detail'])

    def test_client_caps_change_triggers_reevaluate_drm_pool(self):
        """配置热加载变更 client_caps 时自动触发 verifier.reevaluate_drm_pool() 并立即重排发布。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        now_m = time.monotonic()
        for t in self.sched.last_run:
            self.sched.last_run[t] = now_m
        self.sched.db.set_meta('last_cleanup', str(int(time.time())))
        self.sched.discovery.has_due_url_lists = lambda: False

        def reload_with_caps():
            self.sched.cfg.settings = dict(
                self.sched.cfg.settings,
                client_caps={'version': 'v2', 'caps': {'dash_clearkey': False}})

        def reeval():
            calls.append('reevaluate_drm_pool')
            return {'scanned': 2, 'promoted': 1}

        self.sched.verifier.reevaluate_drm_pool = reeval
        self.sched.health.rebuild_lineups = lambda: calls.append('rebuild_lineups') or True
        with mock.patch.object(self.sched.cfg, 'reload', side_effect=reload_with_caps):
            self.sched.tick()
        self.assertEqual(calls, ['reevaluate_drm_pool', 'rebuild_lineups', 'rebuild'])

    def test_scheduler_history_records_concise_stats(self):
        """scheduler.history 记录简洁 stats 与摘要文本（熔断/存活/验证/发现）。"""
        self._seed_active()
        self.sched.health = mock.MagicMock()
        self.sched.health.run.return_value = {'probed': 10, 'alive': 0, 'dead': 10,
                                              'circuit_open': True, 'changed': False}
        self.sched.verifier = mock.MagicMock()
        self.sched.verifier.run.return_value = {'batch': 5, 'ok': 3, 'fail': 2,
                                                'abnormal': 0, 'changed': False}
        self.sched.discovery = mock.MagicMock()
        self.sched.discovery.run.return_value = {'new': 4, 'dup': 1, 'blocked': 1, 'changed': False}
        self.sched.discovery.has_due_url_lists.return_value = False
        self.sched.builder = mock.MagicMock()
        self.sched.tick()
        by_task = {h['task']: h for h in self.sched.history}
        self.assertIn('熔断', by_task['probe']['detail'])
        self.assertIs(by_task['probe']['stats']['circuit_open'], True)
        self.assertIn('ok=3', by_task['verify']['detail'])
        self.assertIn('new=4', by_task['discovery']['detail'])

    def test_alias_only_reload_publishes_before_due_probe(self):
        self._seed_active()
        self.sched.builder.build()
        db = self.sched.db
        old_seq = int(db.get_meta('hub_seq'))
        path = os.path.join(self.tmp, 'config', 'channels.json')
        with open(path, encoding='utf-8') as handle:
            channels = json.load(handle)
        channels['aliases']['新增别名'] = 'CCTV1'
        with open(path, 'w', encoding='utf-8') as handle:
            json.dump(channels, handle)
        self.sched.last_run.update(verify=time.monotonic(), discovery=time.monotonic())
        observed = []

        def probe():
            observed.append(int(db.get_meta('hub_seq')))
            return {'changed': False}

        with mock.patch.object(self.sched.health, 'run', probe):
            self.sched.tick()
        self.assertEqual(observed, [int(db.get_meta('hub_seq'))])
        self.assertGreater(observed[0], old_seq)

    def test_output_config_hot_reload_triggers_independent_rebuild(self):
        """P2-2 回归：热重载输出相关配置（删台/分组/排序/台标/EPG/限额）无需等周期任务即自动 rebuild。"""
        now = utcnow()
        for idx, ch in enumerate(('CCTV1', 'CCTV2'), 1):
            self.sched.db.execute(
                "INSERT INTO sources(url, url_hash, url_key, channel_name, channel_key, origin, "
                "status, av, profile, container, score, first_seen, last_seen, media_verified_at, "
                "quality_tier) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                ('http://example.invalid/%d.m3u8' % idx, 'h%d' % idx, 'k%d' % idx, ch, ch,
                 'qa', 'active', 'video', 'direct', 'hls', 50, now, now, now, 'qualified'))
        self.sched.builder.build()
        m3u_path = os.path.join(self.sched.cfg.output_dir, 'live.m3u')
        media3_path = os.path.join(self.sched.cfg.output_dir, 'live.media3.json')
        with open(m3u_path, encoding='utf-8') as f:
            self.assertIn('CCTV2', f.read())

        now_m = time.monotonic()
        for t in self.sched.last_run:
            self.sched.last_run[t] = now_m
        self.sched.db.set_meta('last_cleanup', str(int(time.time())))
        self.sched.discovery.has_due_url_lists = lambda: False

        # 热修改 channels.json：删除 CCTV2、调整分组与台标/EPG 模板
        ch_path = os.path.join(self.tmp, 'config', 'channels.json')
        with open(ch_path, encoding='utf-8') as f:
            ch_cfg = json.load(f)
        ch_cfg['channels'] = ['CCTV1']
        ch_cfg['channel_groups']['CCTV1'] = '新分组'
        ch_cfg['logo_template'] = 'https://logo.example.invalid/{name}.png'
        ch_cfg['epg_xmltv'] = 'https://epg.example.invalid/e.xml'
        ch_cfg['epg_template'] = 'https://epg.example.invalid/?ch={name}'
        with open(ch_path, 'w', encoding='utf-8') as f:
            json.dump(ch_cfg, f, ensure_ascii=False)

        with mock.patch.object(self.sched.builder, 'build', wraps=self.sched.builder.build) as spy:
            self.sched.tick()
            self.assertEqual(spy.call_count, 1)
            self.assertFalse(self.sched.pending_rebuild)
            with open(m3u_path, encoding='utf-8') as f:
                m3u_text = f.read()
            self.assertNotIn('CCTV2', m3u_text)
            self.assertIn('logo.example.invalid', m3u_text)
            self.assertIn('epg.example.invalid', m3u_text)
            with open(media3_path, encoding='utf-8') as f:
                media3 = json.load(f)
            self.assertEqual([c['key'] for c in media3['channels']], ['CCTV1'])
            self.assertEqual(media3['channels'][0]['group'], '新分组')

            # 无进一步变更的下一轮 tick 不重复构建
            self.sched.tick()
            self.assertEqual(spy.call_count, 1)

            # 热修改 settings.json 的输出限额同样触发独立 rebuild
            st_path = os.path.join(self.tmp, 'config', 'settings.json')
            with open(st_path, encoding='utf-8') as f:
                st_cfg = json.load(f)
            st_cfg.setdefault('limits', {})['max_lines_per_channel'] = 1
            with open(st_path, 'w', encoding='utf-8') as f:
                json.dump(st_cfg, f, ensure_ascii=False)
            self.sched.tick()
            self.assertEqual(spy.call_count, 2)
            self.assertFalse(self.sched.pending_rebuild)

    def test_failed_rebuild_stays_pending_until_retry_deadline(self):
        """P2-2 回归：builder.build() 首次抛异常时保留 pending_rebuild，退避到期自动重试直到成功。"""
        self._seed_active()
        calls = []
        self._wire(calls)
        now_m = time.monotonic()
        self.sched.last_run['verify'] = now_m
        self.sched.last_run['discovery'] = now_m
        self.sched.last_run['probe'] = 0.0  # 仅 probe 到期
        self.sched.db.set_meta('last_cleanup', str(int(time.time())))
        self.sched.discovery.has_due_url_lists = lambda: False

        self.sched.builder = FakeComponent('rebuild', calls, [OSError('disk full'), 'ok'])
        # Tick 1：probe 成功触发 rebuild，但 build 失败 -> pending_rebuild 必须保持 True
        self.sched.tick()
        self.assertEqual(calls, ['probe', 'rebuild'])
        self.assertTrue(self.sched.pending_rebuild)

        # 冷却内保留待办；冷却到期即使无周期任务仍自动重试并清零。
        calls.clear()
        self.sched.tick()
        self.assertEqual(calls, [])
        self.assertTrue(self.sched.pending_rebuild)
        with mock.patch('app.scheduler.time.monotonic', return_value=time.monotonic() + 31):
            self.sched.tick()
        self.assertEqual(calls, ['rebuild'])
        self.assertFalse(self.sched.pending_rebuild)

        # Tick 3：成功后不再重复构建
        calls.clear()
        self.sched.tick()
        self.assertEqual(calls, [])

    def test_feedback_wakeup_for_source_b_cannot_prematurely_retest_source_a_and_preserves_wakeup(self):
        """P2-5 回归：源 A 首击进入 600s 按源冷却后，源 B 的 8s 回流唤醒与常规 verify 均不得提前重测源 A，
        且源 B 处理完毕后仍保留源 A 的剩余 600s 确认唤醒。"""
        t0_utc = datetime.datetime(2026, 12, 16, 4, 0, 0, tzinfo=datetime.timezone.utc)
        offset = [0.0]

        def fake_utc():
            return t0_utc + datetime.timedelta(seconds=offset[0])

        def fake_mono():
            return 10000.0 + offset[0]

        url_a = 'http://example.invalid/a.m3u8'
        url_b = 'http://example.invalid/b.m3u8'
        uk_a = urlkey.url_key(url_a, set())
        uk_b = urlkey.url_key(url_b, set())
        now_iso = t0_utc.strftime('%Y-%m-%dT%H:%M:%SZ')
        for url, uk, ch in ((url_a, uk_a, 'CCTV1'), (url_b, uk_b, 'CCTV2')):
            self.sched.db.execute(
                "INSERT INTO sources(url, url_hash, url_key, channel_name, channel_key, origin, "
                "status, av, profile, container, score, base_score, first_seen, last_seen, "
                "last_verified, media_verified_at, quality_tier, width, height, has_audio, startup_ms) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (url, urlkey.url_hash(url), uk, ch, ch, 'qa', 'active', 'video', 'direct',
                 'hls', 80, 80, now_iso, now_iso, now_iso, now_iso, 'qualified', 1920, 1080, 1, 100))
        self.sched.health.rebuild_lineups()
        sid_a = self.sched.db.query_one('SELECT id FROM sources WHERE url=?', (url_a,))['id']
        sid_b = self.sched.db.query_one('SELECT id FROM sources WHERE url=?', (url_b,))['id']

        hub = Hub(self.sched.cfg, self.sched.db, on_reverify=self.sched.request_reverify)
        probed = []
        slow = dict(HD_MEDIA, alive=True, av='video', container='hls', ratio=0.96)
        good = dict(HD_MEDIA, alive=True, av='video', container='hls', ratio=0.2, startup_ms=100)

        def fake_probe(_net, url, *_args, **_kwargs):
            probed.append((offset[0], url))
            return slow if url == url_a else good

        self.sched.discovery.has_due_url_lists = lambda: False
        self.sched.builder.build = lambda: {'channels': 2, 'changed': False}
        self.sched.db.set_meta('last_cleanup', str(int(t0_utc.timestamp())))

        with mock.patch('app.scheduler.time.monotonic', side_effect=fake_mono), \
                mock.patch('app.scheduler.time.time', side_effect=lambda: fake_utc().timestamp()), \
                mock.patch('app.verifier._now_utc', side_effect=fake_utc), \
                mock.patch('app.verifier.iso_plus_hours', side_effect=lambda h: (
                    fake_utc() + datetime.timedelta(hours=h)).strftime('%Y-%m-%dT%H:%M:%SZ')), \
                mock.patch('app.verifier.utcnow', side_effect=lambda: fake_utc().strftime('%Y-%m-%dT%H:%M:%SZ')), \
                mock.patch('app.verifier.probe', side_effect=fake_probe):
            for t in self.sched.last_run:
                self.sched.last_run[t] = fake_mono()

            # T=0s：源 A 收到失败回流 -> 安排 8s 后复验
            hub.record_feedback({'results': [{'channel_id': 'CCTV1', 'url_key': uk_a, 'outcome': 'fail'}]})
            self.assertEqual(self.sched._reverify_due_at, 10008.0)

            # T=8s：源 A 首击失败 -> 保持 active，记录 reverify_after:<A>=T+608s，排期至 10188s
            offset[0] = 8.0
            self.sched.tick()
            self.assertEqual([u for _, u in probed], [url_a])
            self.assertEqual(self.sched.db.query_one('SELECT status FROM sources WHERE id=?', (sid_a,))['status'], 'active')
            self.assertEqual(self.sched.db.get_meta(f'verify_fail_streak:{sid_a}'), '1')
            self.assertIsNotNone(self.sched.db.get_meta(f'reverify_after:{sid_a}'))
            self.assertEqual(self.sched._reverify_due_at, 10608.0)

            # T=12s：源 B 收到失败回流 -> 8s 唤醒把全局 deadline 提前到 T=20s
            offset[0] = 12.0
            hub.record_feedback({'results': [{'channel_id': 'CCTV2', 'url_key': uk_b, 'outcome': 'fail'}]})
            self.assertEqual(self.sched._reverify_due_at, 10020.0)

            # T=20s：唤醒仅测源 B，绝不提前重测处于 600s 窗内的源 A；测完 B 后仍保留源 A 在 T=608s 的唤醒
            probed.clear()
            offset[0] = 20.0
            self.sched.tick()
            self.assertEqual([u for _, u in probed], [url_b])
            self.assertEqual(self.sched.db.query_one('SELECT status FROM sources WHERE id=?', (sid_a,))['status'], 'active')
            self.assertEqual(self.sched.db.get_meta(f'verify_fail_streak:{sid_a}'), '1')
            self.assertEqual(self.sched._reverify_due_at, 10608.0)

            # T=100s：即使常规 verify 轮触发，也同样遵守源 A 的 reverify_after 窗口，不提前降级
            probed.clear()
            offset[0] = 100.0
            self.sched.verifier.run()
            self.assertEqual(probed, [])
            self.assertEqual(self.sched.db.query_one('SELECT status FROM sources WHERE id=?', (sid_a,))['status'], 'active')

            # 第二次仍在役，下次确认单独排到 T=1208s。
            offset[0] = 608.0
            self.sched.tick()
            self.assertEqual(probed, [(608.0, url_a)])
            self.assertEqual(self.sched.db.get_meta(f'verify_fail_streak:{sid_a}'), '2')
            self.assertEqual(self.sched._reverify_due_at, 11208.0)
            self.assertEqual(self.sched.db.query_one('SELECT status FROM sources WHERE id=?', (sid_a,))['status'], 'active')
            probed.clear()
            offset[0] = 1207.0
            self.sched.tick()
            self.assertEqual(probed, [])
            offset[0] = 1208.0
            self.sched.tick()
            self.assertEqual([u for _, u in probed], [url_a])
            self.assertEqual(self.sched.db.query_one('SELECT status FROM sources WHERE id=?', (sid_a,))['status'], 'candidate')
            self.assertIsNone(self.sched.db.get_meta(f'verify_fail_streak:{sid_a}'))
            self.assertIsNone(self.sched.db.get_meta(f'reverify_after:{sid_a}'))
            self.assertIsNone(self.sched._reverify_due_at)


class TestAtomicBuildIntegrity(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='iptv-qa-atomic-')
        cfg = make_config()
        cfg.settings['paths']['output_dir'] = os.path.join(self.tmp, 'output')
        cfg.settings['paths']['db'] = os.path.join(self.tmp, 'test.db')
        self.cfg = cfg
        self.db = Database(cfg.db_path)
        self.db.migrate()
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES ('http://x/c1','h1','CCTV1','CCTV1',"
            "'qa','active','video',10,?,?)", (now, now))

    def tearDown(self):
        self.db.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _live_m3u(self):
        p = os.path.join(self.cfg.output_dir, 'live.m3u')
        if not os.path.isfile(p):
            return None
        with open(p, encoding='utf-8') as f:
            return f.read()

    def test_interrupted_render_keeps_old_file_intact(self):
        """渲染中途崩溃（live.media3.json 渲染抛异常）-> live.m3u 保持上一版完整内容。"""
        b = OutputBuilder(self.cfg, self.db)
        b.build()
        old_m3u = self._live_m3u()
        self.assertIn('CCTV1', old_m3u)

        with mock.patch.object(b, 'render_media3_json', side_effect=RuntimeError('render boom')):
            with self.assertRaises(RuntimeError):
                b.build()
        # live.m3u 未被破坏（上一版完好，而不是空/半截）
        self.assertEqual(self._live_m3u(), old_m3u)
        # 没有残留 .tmp
        self.assertEqual([f for f in os.listdir(self.cfg.output_dir) if f.endswith('.tmp')], [])

    def test_crash_before_replace_keeps_old_file(self):
        """os.replace 前一刻崩溃 -> 目标文件仍是旧内容（读者永远看不到半截）。"""
        b = OutputBuilder(self.cfg, self.db)
        b.build()
        old_m3u = self._live_m3u()
        # 变更内容确保触发原子写，验证 os.replace 崩溃不损坏旧产物
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES ('http://x/c2','h2','CCTV2','CCTV2',"
            "'qa','active','video',20,?,?)", (now, now))
        with mock.patch('app.builder.os.replace', side_effect=OSError('disk full')):
            with self.assertRaises(OSError):
                b.build()
        self.assertEqual(self._live_m3u(), old_m3u)

    def test_concurrent_read_never_partial(self):
        """重建期间并发读取：读到的永远是完整合法内容（原子性验收 P0-5②）。"""
        b = OutputBuilder(self.cfg, self.db)
        b.build()
        valid = set()
        stop = threading.Event()
        read_errors = []
        replace_errors = []

        def reader():
            while not stop.is_set():
                try:
                    with open(os.path.join(self.cfg.output_dir, 'live.m3u'),
                              encoding='utf-8') as f:
                        content = f.read()
                    if content:
                        valid.add(content)
                except (OSError, UnicodeDecodeError) as e:
                    read_errors.append(e)
                time.sleep(0.001)

        t = threading.Thread(target=reader)
        t.start()
        try:
            for i in range(30):
                self.db.execute(
                    "UPDATE sources SET url=? WHERE url_hash='h1'",
                    ('http://x/c1?r=%d' % i,))
                try:
                    b.build()
                except PermissionError as e:   # Windows 并发读占用
                    replace_errors.append(e)
        finally:
            stop.set()
            t.join(timeout=5)
        # 无论哪个平台：读到的永远是完整版本（有头有尾、以换行结束），绝不残缺
        self.assertTrue(valid)
        for c in valid:
            self.assertTrue(c.startswith('#EXTM3U\n'))
            self.assertTrue(c.endswith('\n'))
        if os.name == 'posix':
            self.assertEqual(read_errors, [])
            self.assertEqual(replace_errors, [])
        else:
            self.assertTrue(valid, '应至少成功读到一次完整内容')


if __name__ == '__main__':
    unittest.main()
