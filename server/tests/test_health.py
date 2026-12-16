# -*- coding: utf-8 -*-
"""health 单测：状态机跃迁 + 线路重排（FakeNet，全部离线）。"""
import contextlib
import os
import shutil
import ssl
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch
from urllib.error import HTTPError, URLError

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from offline_fixtures import make_config  # noqa: E402
from app.db import Database, infer_container_from_url, utcnow  # noqa: E402
from app.health import HealthMonitor  # noqa: E402
from app.throughput import (effective_window_ratio, is_slow_window, is_transport_reason,
                            throughput_window_factor)  # noqa: E402
from app.net import NetPolicyError, NetResolveError         # noqa: E402


class FakeNet(object):
    """离线假网络。

    routes: dict url -> 行为，行为可为：
      - (status, data, content_type)：像正常 fetch 一样返回；
      - BaseException 实例 / 类：抛出（模拟传输层或未知异常）；
      - 无参 callable：调用后返回其结果（或抛出）。
    alive_urls: 命中即返回合法 #EXTM3U（简写）；未命中且无 route -> 抛 OSError。
    """

    ua = 'test-ua'

    def __init__(self, alive_urls=(), routes=None):
        self.alive_urls = set(alive_urls)
        self.routes = dict(routes or {})

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=512, timeout=None):
        if url in self.routes:
            action = self.routes[url]
            if isinstance(action, BaseException):
                raise action
            if isinstance(action, type) and issubclass(action, BaseException):
                raise action('route error')
            if callable(action):
                return action()
            return action
        if url == 'http://x/s.ts':
            return 200, b'synthetic segment', 'video/mp2t'
        if url in self.alive_urls:
            return 200, b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\ns.ts\n', 'application/vnd.apple.mpegurl'
        raise OSError('dead')


class ExplodingMonitor(HealthMonitor):
    """probe_alive 对指定 URL 直接抛异常，模拟 future 级未知异常（run 收集阶段跳过）。"""

    def __init__(self, cfg, db, net, boom_url):
        super().__init__(cfg, db, net)
        self.boom_url = boom_url

    def probe_alive(self, url, ua=None):
        if url == self.boom_url:
            raise RuntimeError('boom')
        return super().probe_alive(url, ua)


class TestHealth(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='iptv-nas-health-')
        cfg = make_config()
        cfg.settings['paths']['db'] = os.path.join(self.tmp, 'test.db')
        cfg.settings['limits']['net_concurrency'] = 4
        # 测试中每轮都复探 dead（生产默认 4 轮一次）
        cfg.settings['health']['dead_probe_every_rounds'] = 1
        self.cfg = cfg
        self.db = Database(cfg.db_path)
        self.db.migrate()

    def tearDown(self):
        self.db.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _add(self, url, key='CCTV1', status='active', av='video', score=10):
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?,?)",
            (url, url, key, key, 'test', status, av, score, now, now))
        return self.db.query_one('SELECT id FROM sources WHERE url_hash=?', (url,))['id']

    def test_probe_latency_uses_monotonic_clock_for_success_and_failure(self):
        monitor = self._monitor(['ok'])
        with patch('app.health.time') as clock:
            clock.monotonic.side_effect = [1, 1.25, 2, 2.5]
            self.assertEqual(monitor.probe_alive('ok')[:2], (True, 250))
            self.assertEqual(monitor.probe_alive('failed')[:2], (False, 500))
            clock.time.assert_not_called()

    def test_guarded_release_rolls_back_with_round(self):
        monitor = self._monitor([])
        sid = self._add('synthetic')
        with self.assertRaisesRegex(RuntimeError, 'abort'):
            with self.db.transaction() as conn:
                monitor._guarded(conn, monitor._insert_check, conn, sid, True, 1, '')
                self.assertTrue(conn.in_transaction)
                self.assertEqual(conn.execute('SELECT COUNT(*) FROM health_checks').fetchone()[0], 1)
                raise RuntimeError('abort')
        self.assertFalse(self.db.query('SELECT 1 FROM health_checks'))

    def _monitor(self, alive_urls, routes=None):
        return HealthMonitor(self.cfg, self.db, FakeNet(alive_urls, routes))

    def _boom_monitor(self, alive_urls, routes, boom_url):
        return ExplodingMonitor(self.cfg, self.db, FakeNet(alive_urls, routes), boom_url)

    def _status(self, sid):
        return self.db.query_one('SELECT status, ok_streak, fail_streak FROM sources WHERE id=?',
                                 (sid,))

    def _events(self, sid):
        return [r['event'] for r in self.db.query(
            'SELECT event FROM health_events WHERE source_id=? ORDER BY id', (sid,))]

    def _in_lineups(self, sid):
        return bool(self.db.query_one('SELECT 1 AS x FROM lineups WHERE source_id=?', (sid,)))

    def test_full_state_machine(self):
        """active -3连败-> flaky->dead(下线)；dead -2连活-> active(回归 lineups)。"""
        sid = self._add('http://x/a')
        m_dead = self._monitor([])          # 全部探活失败
        m_alive = self._monitor(['http://x/a'])

        # 第 1 轮失败：仍 active
        m_dead.run()
        self.assertEqual(self._status(sid)['status'], 'active')
        # 第 2 轮失败：active -> flaky
        m_dead.run()
        self.assertEqual(self._status(sid)['status'], 'flaky')
        # 第 3 轮失败：flaky -> dead，移出 lineups
        m_dead.run()
        self.assertEqual(self._status(sid)['status'], 'dead')
        self.assertFalse(self._in_lineups(sid))
        self.assertEqual(self._events(sid), ['flaky', 'offline'])
        # 探活历史 3 条
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?', (sid,))['c'], 3)

        self.assertEqual(m_alive.run()['probed'], 0)   # 未到退避截止时间
        self.db.execute("UPDATE sources SET dead_backoff_until='2000' WHERE id=?", (sid,))
        # 到期后两轮成功：dead -> active（连续 2 次恢复），回归 lineups
        m_alive.run()
        self.assertEqual(self._status(sid)['status'], 'dead')   # 1 次不够
        m_alive.run()
        self.assertEqual(self._status(sid)['status'], 'active')
        self.assertTrue(self._in_lineups(sid))
        self.assertEqual(self._events(sid), ['flaky', 'offline', 'online'])
        self.assertEqual(self._status(sid)['ok_streak'], 2)

    def test_flaky_recovery(self):
        """flaky 源 2 次成功后回 active，期间不下线。"""
        sid = self._add('http://x/b')
        self._monitor([]).run()
        self._monitor([]).run()
        self.assertEqual(self._status(sid)['status'], 'flaky')
        self._monitor(['http://x/b']).run()
        self._monitor(['http://x/b']).run()
        self.assertEqual(self._status(sid)['status'], 'active')

    def test_lineups_rank_by_score(self):
        """多线路按 score DESC 排 rank；audio-only 不入线路。"""
        s1 = self._add('http://x/hi', score=80)
        s2 = self._add('http://x/lo', score=10)
        s3 = self._add('http://x/aud', av='audio-only(CODECS)', score=99)
        self._monitor(['http://x/hi', 'http://x/lo']).run()
        rows = self.db.query(
            'SELECT source_id, rank FROM lineups WHERE channel_key=? ORDER BY rank', ('CCTV1',))
        ids = [r['source_id'] for r in rows]
        self.assertIn(s1, ids)
        self.assertIn(s2, ids)
        self.assertNotIn(s3, ids)                       # 纯音频不占线路位
        self.assertEqual(rows[0]['source_id'], s1)      # score 高的排 rank 0
        self.assertEqual(rows[0]['rank'], 0)

    def test_probe_query_skips_unused_columns(self):
        """探活轮只取状态机用到的列，不把 drm_key 放进并发任务。"""
        sid = self._add('http://x/narrow')
        calls = []
        real = self.db.query

        def wrapped(sql, params=()):
            calls.append((sql, params))
            return real(sql, params)

        self.db.query = wrapped
        self._monitor(['http://x/narrow']).run()
        probe = [c for c in calls if 'status IN' in c[0]]
        self.assertEqual(len(probe), 1)
        sql, params = probe[0]
        self.assertNotIn('*', sql)
        self.assertNotIn('drm_key', sql)
        self.assertIn('fail_streak', sql)
        self.assertIn('channel_key IN', sql)
        self.assertEqual(params, ('active', 'flaky', 'dead', *self.cfg.channels['channels']))
        self.assertEqual(self._status(sid)['ok_streak'], 1)

    def test_probe_round_meta_increments(self):
        self._monitor([]).run()
        r1 = int(self.db.get_meta('probe_round'))
        self._monitor([]).run()
        r2 = int(self.db.get_meta('probe_round'))
        self.assertEqual(r2, r1 + 1)

    def test_single_failure_does_not_offline(self):
        """单次失败不改变 active（容灾缓冲）。"""
        sid = self._add('http://x/c')
        self._monitor([]).run()
        self.assertEqual(self._status(sid)['status'], 'active')
        self.assertTrue(self._in_lineups(sid))

    # ---------- 整轮熔断（circuit breaker） ----------
    def test_transport_reason_predicate(self):
        """传输层谓词：仅白名单命中；HTTP/HTML/空响应/未知异常名一律拒绝。"""
        for reason in ('OSError', 'URLError', 'TimeoutError', 'gaierror',
                       'ConnectionResetError', 'timeout',
                       'NetResolveError', 'SSLError', 'SSLEOFError'):
            self.assertTrue(is_transport_reason(reason), reason)
        for reason in ('', 'HTML错误页', 'HTTP 404', 'HTTP 500/空响应',
                       'HTTP 200/空响应', 'ValueError', 'KeyError', None,
                       'NetPolicyError'):
            self.assertFalse(is_transport_reason(reason), reason)

    def test_circuit_open_on_resolve_and_ssl_failures(self):
        """NetResolveError / SSLError / SSLEOFError 全属传输层 -> 熔断冻结状态。"""
        urls = ['http://x/rs%d' % i for i in range(4)]
        sids = [self._add(u) for u in urls]
        routes = {
            urls[0]: NetResolveError('blocked non-public address'),
            urls[1]: NetResolveError('no address resolved'),
            urls[2]: ssl.SSLError('tls handshake'),
            urls[3]: ssl.SSLEOFError('tls eof'),
        }
        res = self._monitor([], routes).run()
        self.assertIs(res['circuit_open'], True)
        self.assertEqual(res['probed'], 4)
        self.assertEqual(res['dead'], 4)
        for s in sids:
            st = self._status(s)
            self.assertEqual(st['status'], 'active')
            self.assertEqual(st['fail_streak'], 0)
            self.assertEqual(self._events(s), [])

    def test_net_policy_error_not_transport_circuit(self):
        """通用 NetPolicyError（URL 语法/重定向/handler）非传输 -> 不熔断，走 on_check。"""
        urls = ['http://x/pe%d' % i for i in range(3)]
        sids = [self._add(u) for u in urls]
        routes = {u: NetPolicyError('unsupported URL scheme') for u in urls}
        res = self._monitor([], routes).run()
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(res['dead'], 3)
        for s in sids:
            self.assertEqual(self._status(s)['fail_streak'], 1)

    def test_circuit_open_on_transport_failures(self):
        """3 源全传输层失败 -> 熔断：只写 health_checks，冻结状态/事件/线路。"""
        urls = ['http://x/t%d' % i for i in range(3)]
        sids = [self._add(u) for u in urls]
        # 先正常一轮（全活）：建立 lineups，ok_streak=1
        self._monitor(urls).run()
        self.assertTrue(all(self._in_lineups(s) for s in sids))
        self.assertTrue(all(self._status(s)['ok_streak'] == 1 for s in sids))

        routes = {
            urls[0]: OSError('down'),
            urls[1]: URLError('dns'),
            urls[2]: TimeoutError('timeout'),
        }
        res = self._monitor([], routes).run()
        self.assertIs(res['circuit_open'], True)
        self.assertEqual(res['probed'], 3)
        self.assertEqual(res['alive'], 0)
        self.assertEqual(res['dead'], 3)

        for s in sids:
            st = self._status(s)
            self.assertEqual(st['status'], 'active')       # 状态冻结
            self.assertEqual(st['fail_streak'], 0)         # streak 冻结
            self.assertEqual(st['ok_streak'], 1)           # ok_streak 不动
            self.assertTrue(self._in_lineups(s))           # 线路未重排
            self.assertEqual(self._events(s), [])          # 无 health_events
            self.assertEqual(
                self.db.query_one(
                    'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?',
                    (s,))['c'], 2)                         # 1 正常 + 1 熔断

    def test_circuit_not_open_on_content_or_protocol_failures(self):
        """HTTP 状态 / HTML 错误页 / HTTPError：源端失败不得熔断，走 on_check。"""
        s0 = self._add('http://x/h1')      # 500 空响应
        s1 = self._add('http://x/h2')      # HTML 错误页
        s2 = self._add('http://x/h3')      # 带 .code 的 HTTPError
        routes = {
            'http://x/h1': (500, b'', None),
            'http://x/h2': (200, b'<html>blocked</html>', 'text/html'),
            'http://x/h3': HTTPError('http://x/h3', 404, 'Not Found', {}, None),
        }
        res = self._monitor([], routes).run()
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(res['dead'], 3)
        for s in (s0, s1, s2):
            st = self._status(s)
            self.assertEqual(st['status'], 'active')
            self.assertEqual(st['fail_streak'], 1)         # on_check 生效（未被冻结）
            self.assertEqual(self._events(s), [])
            self.assertEqual(
                self.db.query_one(
                    'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?',
                    (s,))['c'], 1)

    def test_mixed_transport_and_content_failure_does_not_open_circuit(self):
        """一条非传输层原因即拒绝熔断：2 传输 + 1 HTML -> 全部走 on_check。"""
        s0 = self._add('http://x/mix0')
        s1 = self._add('http://x/mix1')
        s2 = self._add('http://x/mix2')
        routes = {
            'http://x/mix0': OSError('down'),
            'http://x/mix1': URLError('dns'),
            'http://x/mix2': (200, b'<html>err</html>', 'text/html'),
        }
        res = self._monitor([], routes).run()
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(res['dead'], 3)
        for s in (s0, s1, s2):
            self.assertEqual(self._status(s)['fail_streak'], 1)

    def test_circuit_not_open_below_three_sources(self):
        """少于 3 个可处理源不得熔断（2 源全传输层失败）。"""
        s0 = self._add('http://x/two0')
        s1 = self._add('http://x/two1')
        res = self._monitor([]).run()
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(res['dead'], 2)
        for s in (s0, s1):
            self.assertEqual(self._status(s)['fail_streak'], 1)
            self.assertEqual(self._events(s), [])

    def test_future_exception_not_counted_in_circuit_denominator(self):
        """future 未知异常记日志跳过，不进分母：2 传输 + 1 异常 -> 不熔断。"""
        s0 = self._add('http://x/fx0')
        s1 = self._add('http://x/fx1')
        boom = 'http://x/boom'
        s2 = self._add(boom)
        routes = {
            'http://x/fx0': OSError('down'),
            'http://x/fx1': URLError('dns'),
        }
        res = self._boom_monitor([], routes, boom).run()
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(res['probed'], 3)
        self.assertEqual(res['dead'], 2)                   # 异常源不参与分母
        self.assertEqual(self._status(s0)['fail_streak'], 1)
        self.assertEqual(self._status(s1)['fail_streak'], 1)
        st = self._status(s2)                             # 异常源保持原状
        self.assertEqual(st['status'], 'active')
        self.assertEqual(st['fail_streak'], 0)
        self.assertEqual(
            self.db.query_one(
                'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?',
                (s2,))['c'], 0)

    def test_circuit_opens_despite_unrelated_future_exception(self):
        """3 条传输层失败 + 1 条 future 异常：异常不阻塞熔断（不在分母也不否决）。"""
        sids = [self._add('http://x/co%d' % i) for i in range(3)]
        boom = 'http://x/co-boom'
        self._add(boom)
        routes = {
            'http://x/co0': OSError('down'),
            'http://x/co1': TimeoutError('t'),
            'http://x/co2': URLError('dns'),
        }
        res = self._boom_monitor([], routes, boom).run()
        self.assertIs(res['circuit_open'], True)
        self.assertEqual(res['probed'], 4)
        self.assertEqual(res['dead'], 3)
        for s in sids:
            self.assertEqual(self._status(s)['status'], 'active')
            self.assertEqual(self._status(s)['fail_streak'], 0)

    def test_normal_rounds_keep_state_machine_and_rebuild(self):
        """未熔断轮保持 on_check 语义与 rebuild_lineups（含 flaky->dead 迁移）。"""
        s0 = self._add('http://x/n0', score=30)
        s1 = self._add('http://x/n1', score=20)
        s2 = self._add('http://x/n2', score=10)
        routes = {'http://x/n2': OSError('down')}
        m = self._monitor(['http://x/n0', 'http://x/n1'], routes)
        for _ in range(3):                                 # 每轮都有源存活 -> 永不熔断
            res = m.run()
            self.assertIs(res['circuit_open'], False)
        self.assertEqual(self._status(s2)['status'], 'dead')
        self.assertFalse(self._in_lineups(s2))
        self.assertEqual(self._events(s2), ['flaky', 'offline'])
        rows = self.db.query(
            'SELECT source_id, rank FROM lineups WHERE channel_key=? ORDER BY rank',
            ('CCTV1',))
        self.assertEqual([r['source_id'] for r in rows], [s0, s1])   # 按 score 重排

    def test_throughput_pool_is_independent_and_bounded_by_network_limit(self):
        self.cfg.channels['channels'] = ['CCTV1']
        health = self.cfg.settings['health']
        self.assertEqual(health['throughput_concurrency'], 3)
        urls = ['http://x/%s.m3u8' % i for i in range(5)]
        for url in urls:
            self._add(url)
        monitor = self._monitor(urls)
        for requested, expected in ((3, 3), (0, 1), (2, 2), (16, 4)):
            with self.subTest(requested=requested):
                health['throughput_concurrency'] = requested
                with patch('app.health.ThreadPoolExecutor', wraps=ThreadPoolExecutor) as pool:
                    summary = monitor._run_throughput_round(2)
                pool.assert_called_once_with(max_workers=expected)
                self.assertEqual(summary, dict(probed=5, ok=5, fail=0))

    def test_median_window_thresholds_and_stricter_limits(self):
        for ratios, median, slow, factor in (
                ([], None, False, 1), ([.86], .86, False, .32), ([1.11], 1.11, True, .05),
                ([.5, 1], .75, False, .50), ([2, .52, .69], .69, False, .68),
                ([1.8, 2, .52], 1.8, True, .05), ([.34, .37, 2], .37, False, .84)):
            with self.subTest(ratios=ratios):
                self.assertEqual(effective_window_ratio(ratios), median)
                self.assertEqual(is_slow_window(ratios), slow)
                self.assertEqual(throughput_window_factor(ratios), factor)
        for ratio, limit in ((.8, .8), (.95, 1.5)):
            self.assertTrue(is_slow_window([ratio], limit))
            self.assertEqual(throughput_window_factor([ratio], limit), .05)

    def test_single_timeout_survives_two_slow_checks_evict_two_fast_recover(self):
        self.cfg.channels['channels'] = ['CCTV1']
        monitor = self._monitor([])
        sid = self._add('http://x/live.m3u8', score=100)
        self.db.execute("UPDATE sources SET quality_tier='qualified' WHERE id=?", (sid,))

        def check(ratio, tier, score):
            self.db.execute('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,?,?)',
                            (sid, utcnow(), ratio, ratio is not None))
            monitor.apply_throughput_scores()
            monitor.rebuild_lineups()
            saved = self.db.query_one('SELECT quality_tier,score,base_score FROM sources WHERE id=?', (sid,))
            self.assertEqual(saved, dict(quality_tier=tier, score=score, base_score=100))
            self.assertEqual(bool(self.db.query('SELECT 1 FROM lineups')), tier == 'qualified')

        check(.52, 'qualified', 84)
        check(.69, 'qualified', 68)
        check(None, 'qualified', 51)
        check(1.8, 'slow', 5)
        check(.34, 'slow', 5)
        check(.37, 'qualified', 84)

    def test_latest_handshake_and_failed_segment_stack_without_score_drift(self):
        sid = self._add('http://x/live.m3u8', score=800)
        monitor = self._monitor([])
        now = utcnow()
        self.db.executemany('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,.03,1)',
                            [(sid, now)] * 2)

        def handshake(ms):
            self.db.execute('INSERT INTO health_checks(source_id,ts,alive,latency_ms) VALUES (?,?,1,?)',
                            (sid, now, ms))

        def check(score):
            monitor.apply_throughput_scores()
            self.assertEqual(monitor.apply_throughput_scores(), 0)
            self.assertEqual(self.db.query_one('SELECT score,base_score FROM sources WHERE id=?', (sid,)),
                             dict(score=score, base_score=800))

        check(800)
        handshake(2500)
        check(640)
        self.db.execute('INSERT INTO throughput_checks(source_id,ts,ok) VALUES (?,?,0)', (sid, now))
        check(480)
        handshake(2499)
        check(600)
        self.db.execute('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,.02,1)', (sid, now))
        check(800)

    def test_throughput_targets_one_query_preserves_channel_order_and_cap(self):
        """吞吐目标一次取回：按清单顺序拼接，频道内 score DESC / id ASC，名额=max_lines+候补。"""
        self.cfg.channels['channels'] = ['湖南卫视', 'CCTV1', '湖南卫视']
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        self.cfg.settings['health']['throughput_extra_candidates'] = 1  # limit 3

        def hls(url, key, score, container='hls', status='active', av='video'):
            sid = self._add(url, key=key, status=status, av=av, score=score)
            self.db.execute('UPDATE sources SET container=? WHERE id=?', (container, sid))
            return sid

        hls('http://x/hn-s10', '湖南卫视', 10)
        hls('http://x/hn-s30a', '湖南卫视', 30)
        hls('http://x/hn-s50', '湖南卫视', 50)
        hls('http://x/hn-s30b', '湖南卫视', 30)
        hls('http://x/hn-flv', '湖南卫视', 99, container='flv')
        hls('http://x/hn-dead', '湖南卫视', 98, status='dead')
        hls('http://x/hn-aud', '湖南卫视', 97, av='audio-only(TS)')
        hls('http://x/hn-flaky', '湖南卫视', 96, status='flaky')
        hls('http://x/c-lo', 'CCTV1', 5)
        hls('http://x/c-hi', 'CCTV1', 80)
        hls('http://x/c-flv', 'CCTV1', 100, container='flv')
        hls('http://x/other', '东方卫视', 100)

        calls = []
        real = self.db.query

        def wrapped(sql, params=()):
            calls.append((sql, params))
            return real(sql, params)

        self.db.query = wrapped
        m = self._monitor([])
        urls = [r['url'] for r in m._throughput_targets()]
        self.assertEqual(urls, [
            'http://x/hn-s50', 'http://x/hn-s30a', 'http://x/hn-s30b',
            'http://x/c-hi', 'http://x/c-lo',
        ])
        picked = [c for c in calls if 'SELECT id, channel_key, url, container' in c[0]]
        self.assertEqual(len(picked), 1)
        sql, params = picked[0]
        self.assertIn('channel_key IN', sql)
        self.assertIn('SELECT id, channel_key, url, container', sql)
        self.assertNotIn('drm_key', sql)
        self.assertNotIn('LIMIT', sql)
        self.assertNotIn('video%%', sql)
        self.assertEqual(params, ('湖南卫视', 'CCTV1'))
        self.assertNotIn('drm_key', m._throughput_targets()[0])

        self.cfg.settings['limits']['max_lines_per_channel'] = 0
        self.cfg.settings['health']['throughput_extra_candidates'] = 0
        n = len(calls)
        self.assertEqual(m._throughput_targets(), [])
        self.assertEqual(len(calls), n)

        self.cfg.channels['channels'] = []
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        self.cfg.settings['health']['throughput_extra_candidates'] = 1
        n = len(calls)
        self.assertEqual(m._throughput_targets(), [])
        self.assertEqual(len(calls), n)

    def _count_transactions(self, db):
        calls = []
        real = db.transaction

        @contextlib.contextmanager
        def wrapped():
            calls.append(1)
            with real() as conn:
                yield conn

        db.transaction = wrapped
        return calls

    def test_probe_round_writes_checks_and_lineups_in_two_transactions(self):
        """正常轮：全部探活写入一次提交，线路重排另一次；单源失败不回滚其他源。"""
        ok_id = self._add('http://x/batch-ok', score=20)
        bad_id = self._add('http://x/batch-bad', score=10)
        m = self._monitor(['http://x/batch-ok', 'http://x/batch-bad'])
        calls = self._count_transactions(self.db)

        def apply(conn, source, alive, latency, reason):
            HealthMonitor._apply_check(m, conn, source, alive, latency, reason)
            if source['id'] == bad_id:
                raise RuntimeError('check write failed')

        m._apply_check = apply
        res = m.run()
        self.assertEqual(len(calls), 2)
        self.assertEqual(res['alive'], 1)
        self.assertEqual(res['dead'], 0)
        self.assertEqual(self._status(ok_id)['ok_streak'], 1)
        self.assertEqual(self._status(bad_id)['ok_streak'], 0)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?', (ok_id,))['c'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?', (bad_id,))['c'], 0)
        self.assertTrue(self._in_lineups(ok_id))
        self.assertTrue(self._in_lineups(bad_id))

    def test_circuit_round_writes_checks_in_one_transaction(self):
        """熔断轮只开一次事务记 health_checks，不重排线路；单条失败不丢掉其余记录。"""
        sids = [self._add('http://x/cirq%d' % i) for i in range(3)]
        routes = {'http://x/cirq%d' % i: OSError('down') for i in range(3)}
        m = self._monitor([], routes)
        calls = self._count_transactions(self.db)
        original_insert = m._insert_check

        def insert(conn, sid, alive, latency, reason):
            if sid == sids[1]:
                conn.execute(
                    'INSERT INTO health_checks(source_id, ts, alive, latency_ms, reason) '
                    'VALUES (?,?,?,?,?)', (sid, '2020-01-01T00:00:00Z', 0, 1, 'x'))
                raise RuntimeError('circuit write failed')
            original_insert(conn, sid, alive, latency, reason)

        m._insert_check = insert
        res = m.run()
        self.assertIs(res['circuit_open'], True)
        self.assertEqual(len(calls), 1)
        self.assertEqual(res['dead'], 2)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS c FROM health_checks')['c'], 2)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?', (sids[1],))['c'], 0)
        for sid in sids:
            self.assertEqual(self._status(sid)['fail_streak'], 0)
            self.assertFalse(self._in_lineups(sid))

    def test_lineup_transaction_failure_keeps_committed_checks(self):
        """线路重排提交失败时，已经提交的探活结果保留。"""
        sid = self._add('http://x/keep-check')
        m = self._monitor(['http://x/keep-check'])
        real = self.db.transaction
        seen = {'n': 0}

        @contextlib.contextmanager
        def wrapped():
            seen['n'] += 1
            if seen['n'] == 2:
                raise RuntimeError('lineup txn failed')
            with real() as conn:
                yield conn

        self.db.transaction = wrapped
        with self.assertRaises(RuntimeError):
            m.run()
        self.assertEqual(self._status(sid)['ok_streak'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM health_checks WHERE source_id=?', (sid,))['c'], 1)
        self.assertFalse(self._in_lineups(sid))

    def test_container_ignores_fragment(self):
        for path, expected in (('live.mpd#frag', 'dash'), ('live.flv#frag', 'flv'),
                               ('live#fake.mpd', 'hls'), ('live.mpd#x?y', 'dash')):
            self.assertEqual(infer_container_from_url('http://x/' + path), expected)

    def test_probe_removes_only_fragment(self):
        url = 'http://x/live.mpd?q=a%23b'
        monitor = self._monitor([], routes={url: (200, b'<MPD type="dynamic"/>', '')})
        self.assertTrue(monitor.probe_alive(url + '#frag')[0])

    def test_probe_alive_hls_single_fetch_up_to_64k(self):
        """HLS 探活单次拉取（最多 64 KiB），>512B 播放列表不得触发第二次 TCP/TLS 请求。"""
        body = (b'#EXTM3U\n#EXT-X-VERSION:3\n'
                + b'# ' + b'x' * 700 + b'\n'
                + b'#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg1.ts\n')
        calls = []

        class CountingNet(object):
            ua = 'test-ua'

            @staticmethod
            def enc(u):
                return u

            def fetch(self, url, ua=None, limit=512, timeout=None):
                calls.append((url, limit))
                return 200, body[:limit], 'application/vnd.apple.mpegurl'

        m = HealthMonitor(self.cfg, self.db, CountingNet())
        alive, _lat, reason = m.probe_alive('http://x/live.m3u8')
        self.assertTrue(alive, reason)
        self.assertEqual(len(calls), 1)
        self.assertGreaterEqual(calls[0][1], 65536)

    def test_probe_alive_mpd_validation_and_http_200_error_bodies(self):
        """校验 .mpd 动态直播标记，并拒绝 HTTP 200 的 JSON/纯文本/非 MPD XML 错误体。"""
        routes = {
            'http://x/live.mpd': (
                200, b'<?xml version="1.0"?><MPD type="dynamic"><Period/></MPD>',
                'application/dash+xml'),
            'http://x/vod.mpd': (
                200, b'<?xml version="1.0"?><MPD type="static"><Period/></MPD>',
                'application/dash+xml'),
            'http://x/bad.mpd': (
                200, b'<Error><Code>AccessDenied</Code></Error>', 'application/xml'),
            'http://x/err.json': (
                200, b'{"code":403,"msg":"token expired"}', 'application/json'),
            'http://x/err_plain.m3u8': (
                200, b'access denied by cdn', 'text/plain; charset=utf-8'),
            'http://x/err_xml.ts': (
                200, b'<?xml version="1.0"?><Error>403</Error>', 'application/xml'),
        }
        m = self._monitor([], routes=routes)
        self.assertTrue(m.probe_alive('http://x/live.mpd')[0])
        for bad in ('http://x/vod.mpd', 'http://x/bad.mpd', 'http://x/err.json',
                    'http://x/err_plain.m3u8', 'http://x/err_xml.ts'):
            alive, _lat, reason = m.probe_alive(bad)
            self.assertFalse(alive, (bad, reason))

    def test_throughput_round_batches_writes_in_single_transaction(self):
        """吞吐探测轮把多条 throughput_checks 合并进单次 DB 事务写入。"""
        sids = [self._add('http://x/tp%d.m3u8' % i, score=50 - i) for i in range(3)]
        m = self._monitor(['http://x/tp%d.m3u8' % i for i in range(3)])
        txns = self._count_transactions(self.db)
        with patch.object(m, 'probe_throughput', return_value=(1, 0.25, 4000, 1000, '')), \
                patch.object(m, 'apply_throughput_scores', return_value=0):
            stats = m._run_throughput_round(1)
        self.assertEqual(stats['probed'], 3)
        self.assertEqual(stats['ok'], 3)
        self.assertEqual(len(txns), 1)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS c FROM throughput_checks')['c'], 3)
        for sid in sids:
            self.assertEqual(self.db.query_one(
                'SELECT COUNT(*) AS c FROM throughput_checks WHERE source_id=?', (sid,))['c'], 1)

    def test_throughput_round_mid_batch_fk_error_has_no_duplicates(self):
        """批量写入中途触发外键错误时，先回滚批量 SAVEPOINT 再逐条隔离写入，绝不产生重复行。"""
        sids = [self._add('http://x/fk%d.m3u8' % i, score=50 - i) for i in range(3)]
        m = self._monitor(['http://x/fk%d.m3u8' % i for i in range(3)])
        self.cfg.settings['health']['throughput_concurrency'] = 1
        txns = self._count_transactions(self.db)

        def probe_and_delete_middle(row):
            # 模拟探测期间中间那条源被并发删除，从而在批量 INSERT 第 2 条时触发 FK 错误
            if row['id'] == sids[1]:
                self.db.execute('DELETE FROM sources WHERE id=?', (sids[1],))
            return (1, 0.25, 4000, 1000, '')

        with patch.object(m, 'probe_throughput', side_effect=probe_and_delete_middle), \
                patch.object(m, 'apply_throughput_scores', return_value=0):
            stats = m._run_throughput_round(1)
        self.assertEqual(len(txns), 1)
        self.assertEqual(stats['ok'], 2)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS c FROM throughput_checks')['c'], 2)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM throughput_checks WHERE source_id=?', (sids[0],))['c'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM throughput_checks WHERE source_id=?', (sids[1],))['c'], 0)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM throughput_checks WHERE source_id=?', (sids[2],))['c'], 1)


if __name__ == '__main__':
    unittest.main()
