# -*- coding: utf-8 -*-
"""health 单测：状态机跃迁 + 线路重排（FakeNet，全部离线）。"""
import contextlib
import datetime
import json
import os
import shutil
import ssl
import sys
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest import mock
from unittest.mock import patch
from urllib.error import HTTPError, URLError

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import urlkey
from app.db import infer_container_from_url, iso_plus_seconds, utcnow
from app.health import HealthMonitor
from app.hub import Hub
from app.net import NetPolicyError, NetResolveError
from app.scheduler import Scheduler, TASK_ORDER
from app.status import StatusProvider
from app.throughput import (
    FLV_REALTIME_RATIO, effective_window_ratio, is_slow_window, is_transport_reason, throughput_window_factor,
)
from app.verifier import Verifier
from offline_fixtures import (
    ConfigCase, FakeNet as FetchNet, HD_MEDIA, ProbeNet, ServerCase, insert_source, make_root,
    migrated_db, response,
)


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


class TestHealth(ConfigCase):
    def setUp(self):
        super().setUp()
        self.cfg.settings['paths']['db'] = os.path.join(self.tmp, 'test.db')
        self.cfg.settings['limits']['net_concurrency'] = 4
        self.cfg.settings['health']['dead_probe_every_rounds'] = 1
        self.db = migrated_db(self.cfg.db_path)
        self.addCleanup(self.db.close)

    def _add(self, url, key='CCTV1', status='active', av='video', score=10):
        return insert_source(self.db, url, key, status=status, av=av, score=score)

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

    def test_flv_realtime_limit_is_inclusive_and_does_not_change_segment_limits(self):
        self.assertEqual(FLV_REALTIME_RATIO, 1.35)
        for ratios, slow in (([1.], False), ([1.35], False), ([1.351], True),
                             ([1., 1.35, 2.], False), ([1., 2., 2.], True)):
            with self.subTest(ratios=ratios):
                self.assertEqual(is_slow_window(ratios, .95, 'flv'), slow)
                self.assertEqual(throughput_window_factor(ratios, .95, 'flv'), .05 if slow else 1.)
        for container in ('hls', 'dash'):
            self.assertTrue(is_slow_window([.95], 1.35, container))
            self.assertEqual(throughput_window_factor([1.], 1.35, container), .05)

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
        check(None, 'qualified', 10)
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
        check(160)
        self.db.execute('INSERT INTO throughput_checks(source_id,ts,ok) VALUES (?,?,0)', (sid, now))
        check(16)
        handshake(2499)
        check(16)  # 单次探活恢复不抹去上次排队
        handshake(50)
        check(80)
        self.db.execute('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,.02,1)', (sid, now))
        check(80)  # 一次快速吞吐也不足以恢复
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


class TestProbeChannelFilter(ServerCase):
    """P0-5：探活目标排除非目标频道与 candidate。"""

    def setUp(self):
        super().setUp()
        now = utcnow()
        rows = [
            ('http://x/1.m3u8', 'h1', 'CCTV1', 'CCTV1', 'active'),
            ('http://x/2.m3u8', 'h2', '', '', 'active'),        # 非目标频道 active
            ('http://x/3.m3u8', 'h3', 'CCTV2', 'CCTV2', 'flaky'),
            ('http://x/4.m3u8', 'h4', '', '', 'flaky'),         # 非目标频道 flaky
            ('http://x/5.m3u8', 'h5', 'CCTV3', 'CCTV3', 'dead'),
            ('http://x/6.m3u8', 'h6', 'CCTV4', 'CCTV4', 'candidate'),  # 候选不探活
        ]
        self.db.executemany(
            'INSERT INTO sources(url, url_hash, channel_name, channel_key, status,'
            ' first_seen, last_seen) VALUES (?,?,?,?,?,?,?)',
            [(u, h, n, k, s, now, now) for u, h, n, k, s in rows])

    def test_normal_round_excludes_non_target(self):
        urls = [r['url'] for r in self.db.query(
            "SELECT url FROM sources WHERE status IN ('active','flaky') AND channel_key != ''")]
        self.assertEqual(sorted(urls), ['http://x/1.m3u8', 'http://x/3.m3u8'])

    def test_dead_round_includes_dead_but_excludes_non_target(self):
        urls = [r['url'] for r in self.db.query(
            "SELECT url FROM sources WHERE status IN ('active','flaky','dead') "
            "AND channel_key != ''")]
        self.assertEqual(sorted(urls),
                         ['http://x/1.m3u8', 'http://x/3.m3u8', 'http://x/5.m3u8'])


class LiveNet(FetchNet):
    ua = 'test-ua'

    def fetch(self, url, ua=None, limit=512, timeout=None):
        if url not in self.responses:
            raise OSError('dead')
        return super().fetch(url, ua, limit, timeout)


class TestProbeAliveHtmlSniff(ServerCase):
    def test_media_and_error_responses(self):
        playlist = b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\ns.ts\n'
        for suffix, body, mime, expected in (
            ('a', b'<html><body>404</body></html>', 'text/html', False),
            ('b', b'<!DOCTYPE html><html>cf</html>', 'text/html', False),
            ('c', b'error page body', 'text/html; charset=utf-8', False),
            ('d', b'\x00\x01\x02binarytsdata' * 20, 'video/mp2t', True),
            ('e', playlist, 'application/vnd.apple.mpegurl', True),
        ):
            url = 'http://x/' + suffix
            with self.subTest(url=url, mime=mime):
                monitor = HealthMonitor(self.cfg, self.db, LiveNet({url: response(body, mime)}))
                alive, _, reason = monitor.probe_alive(url)
                if expected:
                    self.assertTrue(alive)
                else:
                    self.assertFalse(alive)
                if suffix == 'a':
                    self.assertEqual(reason, 'HTML错误页')


class TestProbeFetchLimitWiring(ServerCase):
    """P1-H：verifier 探测 fetch limit 从 settings.network.probe_fetch_limit 读取。"""

    def setUp(self):
        super().setUp()
        self.cfg.settings['network']['probe_fetch_limit'] = 12345

    def test_playlist_and_segment_use_configured_limit(self):
        m3u = b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg.ts\n'
        net = ProbeNet({'http://x/live.m3u8': (200, m3u, 'application/vnd.apple.mpegurl'),
                        'http://x/seg.ts': (200, b'\x00' * 4000, 'video/mp2t')})
        insert_source(self.db, 'http://x/live.m3u8')
        Verifier(self.cfg, self.db, net).run()
        fetched = dict(net.fetched)
        self.assertEqual(fetched.get('http://x/live.m3u8'), 12345)
        self.assertEqual(fetched.get('http://x/seg.ts'), self.cfg.settings['health']['throughput_max_bytes'])

    def test_sniff_segment_respects_limit_param(self):
        from app.verifier import sniff_segment
        net = ProbeNet({'http://x/s.ts': (200, b'\x00' * 4000, 'video/mp2t')})
        sniff_segment(net, 'http://x/s.ts', None, limit=777)
        self.assertEqual(net.fetched[0][1], 777)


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


class SchedulerCase(unittest.TestCase):
    def scheduler(self, **settings):
        self.tmp = make_root(**settings)
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        scheduler = Scheduler(self.tmp)
        self.addCleanup(scheduler.db.close)
        return scheduler


class TestZombieModeDefense(SchedulerCase):
    def test_schedule_wrong_type_falls_back(self):
        scheduler = self.scheduler(schedule=['oops'])
        self.assertEqual(scheduler._period('probe'), 30 * 60.0)
        self.assertEqual(scheduler._period('verify'), 0.5 * 3600.0)
        self.assertEqual(scheduler._period('discovery'), 6 * 3600.0)
        self.assertTrue(0 < scheduler._sleep_seconds() <= 30.0)

    def test_schedule_bad_value_falls_back(self):
        scheduler = self.scheduler(schedule={'probe_minutes': 'abc', 'verify_hours': None})
        self.assertEqual(scheduler._period('probe'), 30 * 60.0)

    def test_scheduler_thread_survives_bad_config(self):
        scheduler = self.scheduler(schedule=['oops'])
        for name in ('health', 'verifier', 'discovery', 'builder'):
            setattr(scheduler, name, FakeComponent(name, [], []))
        scheduler.start()
        try:
            time.sleep(3.0)  # The original failure killed the thread within two seconds.
            self.assertTrue(scheduler.is_alive(), '调度线程应存活（僵尸模式已修复）')
        finally:
            scheduler.stop()
            scheduler.join(timeout=5)


class TestSchedulerIsolation(SchedulerCase):
    def setUp(self):
        self.sched = self.scheduler()

    def _wire(self, calls, probe='ok', verify='ok', discovery='ok', builder='ok'):
        def comp(name, act):
            return FakeComponent(name, calls, [act] if isinstance(act, Exception) else [])
        self.sched.health = comp('probe', probe)
        self.sched.verifier = comp('verify', verify)
        self.sched.discovery = comp('discovery', discovery)
        b = comp('rebuild', builder)
        self.sched.builder = b
        return b

    def _tick_with_lineup_log(self, verify):
        calls = []
        self._wire(calls, verify=verify)
        self.sched.health.rebuild_lineups = lambda: calls.append('rebuild_lineups')
        self.sched.last_run = {task: 0.0 for task in self.sched.running}
        self.sched.tick()
        return calls

    def test_rebuild_lineups_after_verify_ok(self):
        calls = self._tick_with_lineup_log('ok')
        self.assertIn('rebuild_lineups', calls)
        self.assertIn('rebuild', calls[calls.index('rebuild_lineups') + 1:])

    def test_no_rebuild_lineups_when_verify_fails(self):
        calls = self._tick_with_lineup_log(RuntimeError('verify failed'))
        self.assertNotIn('rebuild_lineups', calls)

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


if __name__ == '__main__':
    unittest.main()
