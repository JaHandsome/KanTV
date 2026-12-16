# -*- coding: utf-8 -*-
"""QA 补充测试 2：调度器异常隔离 + 任务互斥 + 原子写（P0-4/P0-5 关键路径）。

覆盖：
- probe/verify/discovery/builder 任一抛异常，tick() 吞掉异常继续（不杀进程/线程）；
- 同一 tick 内前序任务失败不阻断后续任务；异常后下一 tick 恢复正常；
- running 互斥：上轮未完成的任务本轮跳过（不重复执行）；
- 构建中断（模拟 os.replace 失败/渲染中途崩溃）不留残缺 live.txt；
- 并发读写：重建期间读到的永远是完整文件。
"""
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

from app.builder import OutputBuilder       # noqa: E402
from offline_fixtures import write_test_config, make_config  # noqa: E402
from app.db import Database, utcnow         # noqa: E402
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

    def test_recovery_on_next_tick(self):
        """上一 tick 全崩，下一 tick 恢复正常并完成 rebuild。"""
        self._seed_active()
        calls = []
        boom = RuntimeError('x')
        self._wire(calls, probe=boom, verify=boom, discovery=boom)
        self.sched.tick()
        calls.clear()
        self._wire(calls)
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
        """活跃复验首次失败后，自动安排 2~5 分钟快确认复验（而非等待 2 小时 verify 周期）。"""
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
            self.assertGreaterEqual(delay, 120.0)
            self.assertLessEqual(delay, 300.0)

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
