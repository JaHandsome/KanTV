# -*- coding: utf-8 -*-
"""投递隔离 + 第四件套（P0 R5，全部离线）。

覆盖：
- live.txt 只消费 profile='direct'（含 lineups 主路径与冷启动回退路径）；
- 某频道只有非 direct 线路 -> 该频道在 live.txt 整体缺席（无空 URL 行）；
- AC-5.7：active 且 profile='need-key' 的 .mpd URL 不出现在 live.txt；
- live.media3.json 契约（AC-5.5）：schema_version、line 必填 url/container、非 direct 带 profile；
- AC-5.8：GET /live.media3.json 返回 200 + application/json 且可 json.load。
"""
import json
import os
import re
import sys
import threading
import unittest
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app.builder import OutputBuilder
from app.db import delivery_profile, utcnow
from app.delivery import (
    MEDIA3_DELIVERABLE_ROUTES, active_routes, collect_deliverable_lines, deliverable_container,
    media3_deliverable_route, parse_clearkey, route_of,
)
from app.discovery import SourceDiscovery, derive_profile
from app.httpserver import _BoundedHTTPServer, _make_handler
from app.hub import Hub
from app.parser import Entry
from app.schema import SCHEMA_VERSION
from app.verifier import Verifier
from offline_fixtures import ConfigCase, HD_MEDIA, LICENSE, OutputCase, QUALIFIED_FLV, migrated_db


class TestDeliveryIsolation(OutputCase):
    def setUp(self):
        super().setUp()
        self.set_channels('CCTV1', 'CCTV2')

    def _m3u(self):
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            return f.read()

    def test_fallback_path_filters_need_key(self):
        """冷启动回退路径（无 lineups）也必须隔离：need-key 源不进 live.m3u。"""
        self._add('http://x/cctv1-direct.m3u8', 'CCTV1', profile='direct')
        self._add('http://x/cctv1-drm.mpd', 'CCTV1', profile='need-key',
                  container='dash', encryption='cenc', drm='widevine', score=99)
        OutputBuilder(self.cfg, self.db).build()
        m3u = self._m3u()
        self.assertIn('http://x/cctv1-direct.m3u8', m3u)
        self.assertNotIn('http://x/cctv1-drm.mpd', m3u)

    def test_lineups_path_filters_need_key(self):
        """lineups 主路径同样按 profile 过滤。"""
        direct = self._add('http://x/d.m3u8', 'CCTV1', profile='direct')
        drm = self._add('http://x/n.mpd', 'CCTV1', profile='need-key',
                        container='dash', encryption='cenc', drm='widevine')
        self._lineup('CCTV1', drm, 0)      # rank 0 -> 若不过滤会排最前
        self._lineup('CCTV1', direct, 1)
        OutputBuilder(self.cfg, self.db).build()
        m3u = self._m3u()
        self.assertIn('http://x/d.m3u8', m3u)
        self.assertNotIn('http://x/n.mpd', m3u)

    def test_channel_with_only_non_direct_is_absent(self):
        """只有 need-key 线路的频道 -> 整体缺席 live.m3u。"""
        self._add('http://x/only.mpd', 'CCTV1', profile='need-key',
                  container='dash', encryption='cenc', drm='widevine')
        self._add('http://x/ok.m3u8', 'CCTV2', profile='direct')
        OutputBuilder(self.cfg, self.db).build()
        m3u = self._m3u()
        self.assertNotIn('CCTV1', m3u)
        self.assertIn('CCTV2', m3u)
        self.assertFalse(os.path.exists(os.path.join(self.cfg.output_dir, 'live.txt')))

    def test_cold_start_after_clearing_lineups(self):
        """清空 lineups 后重建：隔离在回退路径同样生效（AC-5.6）。"""
        direct = self._add('http://x/d2.m3u8', 'CCTV2', profile='direct')
        drm = self._add('http://x/n2.mpd', 'CCTV2', profile='need-key',
                        container='dash', encryption='cenc', drm='widevine')
        self._lineup('CCTV2', direct, 0)
        self._lineup('CCTV2', drm, 1)
        self.db.execute('DELETE FROM lineups')
        OutputBuilder(self.cfg, self.db).build()
        m3u = self._m3u()
        self.assertIn('http://x/d2.m3u8', m3u)
        self.assertNotIn('http://x/n2.mpd', m3u)

    def test_media3_json_contract(self):
        """AC-5.5：schema_version + line 必填 url/container + 非 direct 带 profile。"""
        self._add('http://x/d3.m3u8', 'CCTV1', profile='direct')
        self._add('http://x/ck.mpd', 'CCTV1', profile='media3-json', container='dash',
                  encryption='cenc', drm='clearkey', drm_key=LICENSE)
        OutputBuilder(self.cfg, self.db).build()
        path = os.path.join(self.cfg.output_dir, 'live.media3.json')
        self.assertTrue(os.path.isfile(path))
        with open(path, encoding='utf-8') as f:
            obj = json.load(f)
        self.assertEqual(obj['schema_version'], 2)   # HK MPD 路线：1 -> 2
        self.assertIn('generated_at', obj)
        by_key = {c['key']: c for c in obj['channels']}
        self.assertIn('CCTV1', by_key)
        lines = by_key['CCTV1']['lines']
        self.assertTrue(lines)
        for ln in lines:
            self.assertIn('url', ln)
            self.assertIn('container', ln)
        non_direct = [ln for ln in lines if ln['url'].endswith('.mpd')]
        self.assertEqual(len(non_direct), 1)
        self.assertEqual(non_direct[0]['profile'], 'media3-json')
        self.assertEqual(non_direct[0]['container'], 'dash')
        # 归属性（AC-5.7）：该 .mpd 不得出现在 live.m3u
        self.assertNotIn('http://x/ck.mpd', self._m3u())

    def test_stored_drm_derived_profile_never_in_live_txt_or_m3u(self):
        """缺陷回归：存量 cenc+clearkey+drm_key 源经 record() 派生后不得进前两件套。

        探针结果只报视频存活、不带任何 DRM 事实；修复前 profile 会漂移成 direct，
        使裸 MPD URL 进 live.txt/live.m3u（黑屏）。修复后基于有效事实派生 media3-json。
        """
        url = 'http://x/tvb/index.mpd'
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen, profile, container, encryption, drm, drm_key)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (url, url, 'CCTV1', 'CCTV1', 'test', 'candidate', None, 10, now, now,
             'direct', 'dash', 'cenc', 'clearkey',
             LICENSE))
        sid = self.db.query_one('SELECT id FROM sources WHERE url_hash=?', (url,))['id']
        self.cfg.settings['client_caps'] = {'version': 'test', 'caps': {'dash_clearkey': True}}
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        Verifier(self.cfg, self.db, object()).record(
            row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)'}, 50)
        cur = self.db.query_one('SELECT status, profile FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'media3-json')

        OutputBuilder(self.cfg, self.db).build()
        self.assertNotIn(url, self._m3u())
        with open(os.path.join(self.cfg.output_dir, 'live.media3.json'), encoding='utf-8') as f:
            obj = json.load(f)
        delivered = [ln['url'] for c in obj['channels'] for ln in c['lines']]
        self.assertIn(url, delivered)      # 第四件套仍投递（隔离而非丢弃）

    def test_media3_json_container_inferred_when_null(self):
        """缺陷防御：container 为 NULL 的线路，media3.json 输出必须非空（按 URL 推断）。"""
        self._add('http://x/null.m3u8', 'CCTV1', profile='direct', container=None)
        self._add('http://x/dash.mpd', 'CCTV1', profile='media3-json', container=None,
                  encryption='cenc', drm='clearkey', drm_key=LICENSE)
        OutputBuilder(self.cfg, self.db).build()
        path = os.path.join(self.cfg.output_dir, 'live.media3.json')
        with open(path, encoding='utf-8') as f:
            obj = json.load(f)
        by_key = {c['key']: c for c in obj['channels']}
        by_url = {ln['url']: ln for ln in by_key['CCTV1']['lines']}
        for ln in by_url.values():
            self.assertTrue(ln['container'], 'container 不得为空: %r' % ln)
        self.assertEqual(by_url['http://x/null.m3u8']['container'], 'hls')
        self.assertEqual(by_url['http://x/dash.mpd']['container'], 'dash')

    def test_media3_route_served(self):
        """AC-5.8：GET /live.media3.json 返回 200 + JSON，可 json.load。"""
        self._add('http://x/d4.m3u8', 'CCTV1', profile='direct')
        OutputBuilder(self.cfg, self.db).build()
        handler = _make_handler(self.cfg, None)
        srv = _BoundedHTTPServer(('127.0.0.1', 0), handler)
        port = srv.server_address[1]
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            url = 'http://127.0.0.1:%d/live.media3.json' % port
            with urllib.request.urlopen(url, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertIn('application/json', r.headers.get('Content-Type', ''))
                obj = json.loads(r.read().decode('utf-8'))
            self.assertIn('schema_version', obj)
        finally:
            srv.shutdown()
            srv.server_close()


class TestSharedDeliveryRoute(unittest.TestCase):
    """共享路由叶子：`route_of` 路由映射 + 主力 media3 可投递子集判据。"""

    def test_route_projection(self):
        # FLV shares the route mapping, with codec checks applied to actual rows.
        for args, route in (
            (('hls', '', ''), 'hls-ts'), (('ts', '', ''), 'hls-ts'), (('m3u8', '', ''), 'hls-ts'),
            ((None, '', '', 'http://x/a.m3u8'), 'hls-ts'),
            (('hls', 'aes128', ''), 'hls-aes128'), (('flv', '', ''), 'flv'),
            (('dash', 'cenc', 'clearkey'), 'dash-clearkey'), (('dash', 'clearkey', ''), 'dash-clearkey'),
        ):
            with self.subTest(args=args):
                self.assertEqual(route_of(*args), route)
                self.assertEqual(media3_deliverable_route(*args), route)
        self.assertEqual(set(MEDIA3_DELIVERABLE_ROUTES), {'hls-ts', 'hls-aes128', 'dash-clearkey', 'flv'})

    def test_unsupported_encryption_and_drm_fail_closed(self):
        for args in (
            ('dash', 'cenc', 'widevine'), ('dash', 'cenc', 'playready'), ('dash', 'cenc', 'cenc-unknown'),
            ('dash', 'cbcs', 'clearkey'), ('dash', '', ''), ('unknown', '', ''),
            ('hls', 'cenc', 'clearkey'), ('hls', '', 'clearkey'), ('hls', 'sample-aes', ''),
        ):
            with self.subTest(args=args):
                self.assertIsNone(route_of(*args))
                self.assertIsNone(media3_deliverable_route(*args))


class TestMedia3CandidateSetContract(OutputCase):
    """集合契约：静态 live.media3.json 候选全集 == Hub caps 全开基础候选；caps 为子集。"""

    def setUp(self):
        super().setUp()
        self.set_channels('CCTV1', 'CCTV2', 'CCTV3')

    def _seed(self):
        # CCTV1：lineups 主路径，含高分无效 route（FLV / Widevine / sample-aes）；
        # 另有一条不在 lineups 的有效源 -> 过滤后无合格 lineups 必须回退 sources 抓它
        self._lineup('CCTV1', self._add(
            'http://x/c1-invalid.flv', 'CCTV1', profile='direct',
            container='flv', score=99), 0)
        self._lineup('CCTV1', self._add(
            'http://x/c1-wn.mpd', 'CCTV1', profile='media3-json', container='dash',
            encryption='cenc', drm='widevine', score=98), 1)
        self._lineup('CCTV1', self._add(
            'http://x/c1-sample.m3u8', 'CCTV1', profile='media3-json',
            encryption='sample-aes', score=97), 2)
        self._add('http://x/c1-fallback.m3u8', 'CCTV1', profile='direct', score=10)
        # CCTV2：无 lineups -> fallback，高分无效 route 不得遮挡低分有效源
        for i, score in enumerate((99, 98, 97)):
            self._add('http://x/c2-bad%d.flv' % i, 'CCTV2', profile='direct',
                      container='flv', score=score)
        self._add('http://x/c2-ok.m3u8', 'CCTV2', profile='direct', score=10)
        # CCTV3：仅无效 route -> 整体缺席
        self._add('http://x/c3-only.flv', 'CCTV3', profile='direct',
                  container='flv', score=50)

    def _builder_urls(self):
        OutputBuilder(self.cfg, self.db).build()
        path = os.path.join(self.cfg.output_dir, 'live.media3.json')
        with open(path, encoding='utf-8') as f:
            obj = json.load(f)
        return {ln['url'] for c in obj['channels'] for ln in c['lines']}

    def test_builder与hub基础候选同源且caps为子集(self):
        self._seed()
        builder_urls = self._builder_urls()
        hub = Hub(self.cfg, self.db)

        base_urls = {r['url'] for rows in hub._line_rows().values() for r in rows}
        self.assertEqual(base_urls, builder_urls)
        self.assertEqual(builder_urls, {'http://x/c1-fallback.m3u8',
                                        'http://x/c2-ok.m3u8'})

        full = hub.build_subscription(caps=','.join(MEDIA3_DELIVERABLE_ROUTES))
        full_urls = {r['url'] for c in full['channels'] for r in c['routes']}
        self.assertEqual(full_urls, builder_urls)                   # caps 全开 = 全集

        only_ts = hub.build_subscription(caps='hls-ts')
        ts_urls = {r['url'] for c in only_ts['channels'] for r in c['routes']}
        self.assertTrue(ts_urls <= builder_urls)                    # caps 响应是子集
        self.assertEqual(ts_urls, builder_urls)                     # 本样本全为 hls-ts

        # caps 不全时确实取子集：声明 web-embed（无任何候选 route 命中）
        none_urls = {r['url'] for c in hub.build_subscription(
            caps='web-embed')['channels'] for r in c['routes']}
        self.assertEqual(none_urls, set())

    def test_lineups过滤后无合格线路才回退sources(self):
        self._seed()
        urls = self._builder_urls()
        # CCTV1：lineups 全为无效 route -> 回退并抓到不在 lineups 的有效源
        self.assertIn('http://x/c1-fallback.m3u8', urls)
        # CCTV2：无 lineups -> fallback 跳过 3 条高分无效 FLV，取低分有效源
        self.assertIn('http://x/c2-ok.m3u8', urls)
        # CCTV3：仅无效 route -> 整体缺席
        self.assertNotIn('http://x/c3-only.flv', urls)


class TestCollectDeliverableLinesSharedLeaf(OutputCase):
    """共享叶子 `collect_deliverable_lines` / `parse_clearkey` / `deliverable_container`
    的直接单测（重构 2-1：builder/hub 候选集取数单份实现）——守门集合契约测试之外，
    锁住截断边界、取列并集与 clearkey/container 容错这三处最容易在合并时漂移的行为。"""

    def setUp(self):
        super().setUp()
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        self.cfg.channels['channels'] = ['CCTV1']

    def _add(self, url, key, **fields):
        now = utcnow()
        return super()._add(url, key, first_seen=now, last_verified=now, **fields)

    def _legacy_dash_rows(self):
        dash = dict(profile='media3-json', container='dash', encryption='cenc', drm='clearkey')
        for i, raw in enumerate((None, '{bad', '{"keys":[]}', LICENSE)):
            sid = self._add('http://x/%d.mpd' % i, 'CCTV1', score=10 - i, drm_key=raw, **dash)
            if i == 0:
                self._lineup('CCTV1', sid, 0)

    def test_invalid_dash_cannot_take_lineup_or_fallback_slot(self):
        self._legacy_dash_rows()
        lines = collect_deliverable_lines(self.db, ['CCTV1'], 1)
        self.assertEqual([r['url'] for r in lines['CCTV1']], ['http://x/3.mpd'])

    def test_active_routes_require_valid_dash_key(self):
        self._legacy_dash_rows()
        rows = list(active_routes(self.db))
        self.assertEqual([r['url'] for r in rows], ['http://x/3.mpd'])
        self.assertNotIn('drm_key', rows[0])

    def test_flv_gate_applies_to_snapshot_fallback_and_active_routes(self):
        url = 'https://x/live.flv'
        sid = self._add(url, 'CCTV1', **QUALIFIED_FLV)
        for ranked in (False, True):
            if ranked:
                self._lineup('CCTV1', sid, 0)
            for field, value in (('video_codec', None), ('video_codec', 'H.265'),
                                 ('video_codec', 'unknown'), ('audio_codec', 'AC3'),
                                 ('audio_codec', None), ('audio_codec', 'unknown'),
                                 ('has_audio', 0), ('has_audio', None), ('height', 720),
                                 ('bitrate_kbps', 449), ('media_verified_at', None),
                                 ('media_verified_at', ' '), ('quality_tier', 'unverified'),
                                 ('encryption', 'sample-aes'), ('drm', 'widevine')):
                with self.subTest(ranked=ranked, field=field, value=value):
                    sql = f'UPDATE sources SET {field}=? WHERE id=?'
                    self.db.execute(sql, (value, sid))
                    self.assertEqual(collect_deliverable_lines(self.db, ['CCTV1'], 3), {})
                    self.assertEqual(list(active_routes(self.db)), [])
                    self.db.execute(sql, (QUALIFIED_FLV.get(field, ''), sid))
            for codec in ('AAC', 'MP3'):
                self.db.execute('UPDATE sources SET audio_codec=?,container=NULL', (codec,))
                line, = collect_deliverable_lines(self.db, ['CCTV1'], 3)['CCTV1']
                self.assertEqual((line['url'], line['audio_codec']), (url, codec))
                self.assertEqual(next(active_routes(self.db))['container'], 'flv')

    def test_primary_routes_displace_flv_even_in_stale_snapshot(self):
        primary = ['http://x/a.m3u8', 'http://x/b.mpd', 'http://x/c.m3u8']
        backup = 'http://z/top.flv'
        flv = self._add(backup, 'CCTV1', score=999, **QUALIFIED_FLV)
        self._add('http://y/second.flv', 'CCTV1', score=950, **QUALIFIED_FLV)
        first = self._add(primary[0], 'CCTV1', score=5)
        dash = self._add(primary[1], 'CCTV1', score=4, profile='media3-json', container='dash',
                         drm='clearkey', encryption='cenc', drm_key=LICENSE)

        def urls(n):
            return [r['url'] for r in collect_deliverable_lines(self.db, ['CCTV1'], n).get('CCTV1', [])]

        for n in range(5):
            self.assertEqual(urls(n), (primary[:2] + [backup])[:n])
        self._lineup('CCTV1', flv, 0)
        self._lineup('CCTV1', first, 1)
        self._lineup('CCTV1', dash, 2)
        self.assertEqual(urls(3), primary[:2] + [backup])
        self._add(primary[2], 'CCTV1', score=1)
        self.assertEqual(urls(3), primary)
        self.assertEqual(urls(4), primary + [backup])

    def test_recent_latency_ignores_outage_and_pre_verification_samples(self):
        sid = self._add('http://x/live.m3u8', 'CCTV1')
        now = utcnow()
        insert = 'INSERT INTO health_checks(source_id,ts,alive,latency_ms) VALUES (?,?,?,?)'
        self.db.executemany(insert, [(sid, '2000', 1, 10), (sid, now, 0, 8000)])
        self.assertIsNone(next(active_routes(self.db, recent_checks=True))['latency_ms'])
        self.db.executemany(insert, [(sid, now, 1, 150), (sid, now, 1, 50), (sid, now, 0, 8000)])
        self.assertEqual(next(active_routes(self.db, recent_checks=True))['latency_ms'], 50)

    def test_lineups路径过滤后才截断且保rank次序(self):
        # 3 条有效 + 1 条无效（FLV）混排：无效不占名额，截断取 rank 前 2
        self._lineup('CCTV1', self._add('http://x/a.m3u8', 'CCTV1', score=1), 0)
        self._lineup('CCTV1', self._add('http://x/bad.flv', 'CCTV1',
                                        container='flv', score=99), 1)
        self._lineup('CCTV1', self._add('http://x/b.m3u8', 'CCTV1', score=2), 2)
        self._lineup('CCTV1', self._add('http://x/c.m3u8', 'CCTV1', score=3), 3)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']],
                         ['http://x/a.m3u8', 'http://x/b.m3u8'])

    def test_未排满且路由都有效时保持lineup次序(self):
        # rank 与当前分数相反，max_lines 还有空位。不得按分数重排，
        # 也不得把 lineups 之外的源插到健康度排好的线路前面。
        self._lineup('CCTV1', self._add('http://x/preferred.m3u8', 'CCTV1', score=1), 0)
        self._lineup('CCTV1', self._add('http://x/other.m3u8', 'CCTV1', score=50), 1)
        self._add('http://x/outside.m3u8', 'CCTV1', score=80)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 3)
        self.assertEqual([r['url'] for r in out['CCTV1']],
                         ['http://x/preferred.m3u8', 'http://x/other.m3u8'])

    def test_lineups被无效route占名额时仍补满有效源(self):
        # max_lines 个 lineups 里夹着无效 route，过滤后只剩一条。
        # 名额之外的有效源必须补上，并按分数而不是残缺 rank 排序。
        self._lineup('CCTV1', self._add('http://x/bad.flv', 'CCTV1',
                                        container='flv', score=99), 0)
        self._lineup('CCTV1', self._add('http://x/low.m3u8', 'CCTV1', score=5), 1)
        self._add('http://x/high.m3u8', 'CCTV1', score=50)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']],
                         ['http://x/high.m3u8', 'http://x/low.m3u8'])

    def test_fallback行带齐两端投影字段并集(self):
        # 无 lineups -> 回退 sources；hub 投影需要 url_key/score/verified_at，
        # builder 投影需要 profile，行里一个都不能缺（取列并集契约）
        sid = self._add('http://x/fb.m3u8', 'CCTV1', score=7)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        row = out['CCTV1'][0]
        for col in ('url', 'url_key', 'container', 'encryption', 'drm', 'keyformat',
                    'kid', 'drm_key', 'score', 'verified_at', 'profile'):
            self.assertIn(col, row)
        self.assertEqual(row['url_key'],
                         self.db.query_one('SELECT url_key FROM sources WHERE id=?',
                                           (sid,))['url_key'])
        self.assertEqual(row['profile'], 'direct')
        self.assertIsNotNone(row['verified_at'])

    def test_过滤后无合格lineups才回退sources(self):
        self._lineup('CCTV1', self._add('http://x/dead.flv', 'CCTV1',
                                        container='flv', score=99), 0)
        self._add('http://x/fb.m3u8', 'CCTV1', score=10)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']], ['http://x/fb.m3u8'])

    def test_lineups路径过滤dead与音频源与rebuild_lineups同口径(self):
        """P2-3：lineups JOIN 路径补上 status='active' AND av LIKE 'video%'，
        与 rebuild_lineups 写表口径一致 —— 投递窗口期不再含死线/音频线。"""
        self._lineup('CCTV1', self._add('http://x/dead.m3u8', 'CCTV1',
                                        status='dead', score=99), 0)
        self._lineup('CCTV1', self._add('http://x/flaky.m3u8', 'CCTV1',
                                        status='flaky', score=98), 1)
        self._lineup('CCTV1', self._add('http://x/audio.m3u8', 'CCTV1',
                                        av='audio(AAC音频)', score=97), 2)
        self._lineup('CCTV1', self._add('http://x/ok.m3u8', 'CCTV1', score=10), 3)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']], ['http://x/ok.m3u8'])

    def test_死线占满快照时仍补上其它活线(self):
        # 探活把第一名判死之后、重排之前，名额不能空着。
        # 没排满的全有效快照仍不把线外源插进来，这条快照是满的。
        self._lineup('CCTV1', self._add('http://x/dead.m3u8', 'CCTV1',
                                        status='dead', score=99), 0)
        self._lineup('CCTV1', self._add('http://x/low.m3u8', 'CCTV1', score=5), 1)
        self._add('http://x/live.m3u8', 'CCTV1', score=50)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']],
                         ['http://x/live.m3u8', 'http://x/low.m3u8'])

    def test_lineups全被status_av过滤时回退sources抓活线(self):
        """窗口期退化场景：lineups 里全是 dead/音频源 -> 过滤后无合格 lineups
        必须回退 sources（同口径谓词），把仍 active+video 的源投出去。"""
        self._lineup('CCTV1', self._add('http://x/dead.m3u8', 'CCTV1',
                                        status='dead', score=99), 0)
        self._lineup('CCTV1', self._add('http://x/audio.m3u8', 'CCTV1',
                                        av='audio(AAC音频)', score=98), 1)
        self._add('http://x/live.m3u8', 'CCTV1', score=10)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']], ['http://x/live.m3u8'])

    def test_fallback路径status_av过滤行为不变(self):
        """回归锁：回退直查 sources 的 status/av 谓词不因 JOIN 路径修复而改变。"""
        self._add('http://x/dead.m3u8', 'CCTV1', status='dead', score=99)
        self._add('http://x/audio.m3u8', 'CCTV1', av='audio(AAC音频)', score=98)
        self._add('http://x/ok.m3u8', 'CCTV1', score=10)
        out = collect_deliverable_lines(self.db, ['CCTV1'], 2)
        self.assertEqual([r['url'] for r in out['CCTV1']], ['http://x/ok.m3u8'])


class TestProjectionLeafs(unittest.TestCase):
    """`parse_clearkey` / `deliverable_container`：builder 与 hub 投影共用的容错叶子。"""

    def test_parse_clearkey保留原文且容错(self):
        obj = {'keys': [{'kty': 'oct', 'k': 'base64url_原文==',
                         'kid': 'kid_原文'}]}
        raw = json.dumps(obj)
        self.assertEqual(parse_clearkey(raw), obj)      # 对象原样返回，不改写
        self.assertIsNone(parse_clearkey('not-json'))   # 坏 JSON
        self.assertIsNone(parse_clearkey('[1,2]'))      # JSON 但不是对象
        self.assertIsNone(parse_clearkey('"str"'))      # JSON 字符串
        self.assertIsNone(parse_clearkey(''))           # 空串
        self.assertIsNone(parse_clearkey(None))         # NULL 列

    def test_deliverable_container空值按URL后缀兜底(self):
        self.assertEqual(deliverable_container(None, 'http://x/a.mpd'), 'dash')
        self.assertEqual(deliverable_container('', 'http://x/a.flv?sig=1'), 'flv')
        self.assertEqual(deliverable_container(None, 'http://x/a.m3u8'), 'hls')
        self.assertEqual(deliverable_container('hls', 'http://x/a.mpd'), 'hls')  # 非空不动


DRM_RE = re.compile(r'(?i)\.mpd|drm|clearkey|widevine|playready|#KODIPROP|\.mp4\?')


EXTINF_RE = re.compile(
    r'^#EXTINF:-1 tvg-id=".*" tvg-name=".*" tvg-logo=".*" group-title=".*",.*$')


class TestDeliveryContract(OutputCase):
    def setUp(self):
        super().setUp()
        self.set_channels('CCTV1', 'CCTV2', 'TVB翡翠台',
                          groups={'CCTV1': '央视', 'CCTV2': '央视', 'TVB翡翠台': '港澳台'})
        self._seed_mixed()

    def _seed_mixed(self):
        """混合数据集：明文 / AES-128 / DRM 各态，验证隔离与契约。"""
        self._add('http://h1/cctv1.m3u8', 'CCTV1', profile='direct')
        self._add('http://h2/cctv1-aes.m3u8', 'CCTV1', profile='direct',
                  encryption='aes128')
        self._add('http://h3/cctv1-drm.mpd', 'CCTV1', profile='need-key', container='dash',
                  encryption='cenc', drm='widevine', score=99)
        self._add('http://h4/cctv2.m3u8', 'CCTV2', profile='direct')
        self._add('http://h5/cctv2-ck.mpd', 'CCTV2', profile='media3-json', container='dash',
                  encryption='cenc', drm='clearkey', drm_key=LICENSE)
        # TVB翡翠台：只有非 direct 线路 -> live.txt 整体缺席（AC-5.2）
        self._add('http://h6/fct.mpd', 'TVB翡翠台', profile='need-key', container='dash',
                  encryption='cenc', drm='widevine')

    def _build(self):
        OutputBuilder(self.cfg, self.db).build()

    def test_ac_5_1_live_m3u_zero_drm(self):
        self._build()
        m3u = self._read('live.m3u')
        for line in m3u.splitlines():
            self.assertIsNone(DRM_RE.search(line),
                              'live.m3u 命中 DRM 字样: %r' % line)

    def test_ac_5_2_retired_tvbox_outputs_not_generated(self):
        self._build()
        self.assertFalse(os.path.exists(os.path.join(self.cfg.output_dir, 'live.txt')))
        self.assertFalse(os.path.exists(
            os.path.join(self.cfg.output_dir, 'tvbox_lives_snippet.json')))
        # TVB翡翠台只有非 direct 线路 -> live.m3u 整体缺席
        m3u = self._read('live.m3u')
        self.assertNotIn('TVB翡翠台', m3u)
        self.assertIn('CCTV1', m3u)
        self.assertIn('CCTV2', m3u)

    def test_ac_5_3_m3u_format_frozen(self):
        self._build()
        lines = self._read('live.m3u').splitlines()
        self.assertEqual(lines[0], '#EXTM3U')
        self.assertTrue(lines[1].startswith('#EXTM3U x-tvg-url="'))
        for line in lines:
            if line.startswith('#EXTINF'):
                self.assertRegex(line, EXTINF_RE)

    def test_ac_5_5_media3_contract(self):
        self._build()
        obj = json.loads(self._read('live.media3.json'))
        self.assertEqual(obj['schema_version'], 2)   # HK MPD 路线：1 -> 2
        self.assertIsInstance(obj['channels'], list)
        for ch in obj['channels']:
            for ln in ch['lines']:
                self.assertIn('url', ln)
                self.assertIn('container', ln)
                if ln['profile'] != 'direct':
                    self.assertIn('profile', ln)

    def test_ac_3_1_schema_v3_columns(self):
        cols = [r['name'] for r in self.db.query('PRAGMA table_info(sources)')]
        for c in ('container', 'encryption', 'drm', 'keyformat', 'kid', 'profile',
                  'caps_required', 'verdict_reason', 'drm_key'):
            self.assertIn(c, cols)
        self.assertEqual(self.db.get_meta('schema_version'), str(SCHEMA_VERSION))  # v9（含 v7 playback_reports）
        self.assertEqual(
            self.db.query_one('SELECT COUNT(*) c FROM sources WHERE profile IS NULL')['c'], 0)
        self.assertEqual(
            self.db.query_one("SELECT COUNT(*) c FROM sources "
                              "WHERE container IS NULL OR container=''")['c'], 0)


class TestDeliveryProfileLeaf(unittest.TestCase):
    """db.delivery_profile：唯一叶子派生（表驱动，含空白/大小写归一）。"""

    CASES = [
        (None, None, 'direct'),
        ('', '', 'direct'),
        ('aes128', '', 'direct'),
        (' AES128 ', '   ', 'direct'),
        ('aes128', None, 'direct'),
        ('cenc', 'clearkey', 'media3-json'),
        ('cbcs', 'widevine', 'media3-json'),
        ('sample-aes', '', 'media3-json'),
        ('  SAMPLE-AES  ', None, 'media3-json'),
        ('', 'clearkey', 'media3-json'),
        (None, ' WideVine ', 'media3-json'),
        ('cenc', '', 'media3-json'),
        ('', None, 'direct'),
        ('  ', '  ', 'direct'),
        ('  AES128 ', '   ', 'direct'),
        ('cbcs', 'clearkey', 'media3-json'),
        ('cenc', 'widevine', 'media3-json'),
        ('cenc', 'playready', 'media3-json'),
        ('sample-aes', None, 'media3-json'),
        (None, 'widevine', 'media3-json'),
        ('  CENC  ', ' ClearKey ', 'media3-json'),
    ]

    def test_implicit_profile_uses_delivery_rules(self):
        for enc, drm, want in self.CASES:
            with self.subTest(encryption=enc, drm=drm):
                self.assertEqual(delivery_profile(enc, drm), want)
                self.assertEqual(derive_profile(enc, drm), want)
                self.assertEqual(derive_profile(enc, drm), delivery_profile(enc, drm))

    def test_explicit_overrides(self):
        self.assertEqual(derive_profile('cenc', 'clearkey', explicit='m3u-kodiprop'),
                         'm3u-kodiprop')
        self.assertEqual(derive_profile('', '', explicit='media3-json'), 'media3-json')


class TestIngestProfile(ConfigCase):
    DRM_URL = 'http://example.com/live/hk/index.mpd'
    PLAIN_URL = 'http://example.com/live/plain/index.m3u8'
    EXPLICIT_URL = 'http://example.com/live/exp/index.m3u8'

    def setUp(self):
        super().setUp()
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.addCleanup(self.db.close)
        # ingest() 不触网；net 仅占位。
        self.disc = SourceDiscovery(self.cfg, self.db, object())

    def _profile_of(self, url):
        row = self.db.query_one('SELECT profile FROM sources WHERE url=?', (url,))
        return None if row is None else row['profile']

    def test_drm_entry_directly_active_yields_media3_json(self):
        """★ 核心断言：DRM entry（未带 profile）即使直接 status='active'，也须落 media3-json。"""
        entries = [{
            'url': self.DRM_URL, 'name': '翡翠台', 'status': 'active',
            'container': 'dash', 'encryption': 'cenc', 'drm': 'clearkey',
            'keyformat': 'urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e',
            'kid': '56603b65fa1d7383b6ef0e73b9ae69fa', 'drm_key': '{"kty":"oct"}',
        }]
        self.disc.ingest(entries, 'urllist:x')
        self.assertEqual(self._profile_of(self.DRM_URL), 'media3-json')

    def test_plain_entry_yields_direct(self):
        entries = [{'url': self.PLAIN_URL, 'name': 'CCTV1', 'status': 'active'}]
        self.disc.ingest(entries, 'seed')
        self.assertEqual(self._profile_of(self.PLAIN_URL), 'direct')

    def test_entry_namedtuple_yields_direct(self):
        """Entry namedtuple 分支（仓库解析）：无 DRM 字段 -> 'direct'。"""
        self.disc.ingest([Entry(name='CCTV1', group='', url=self.PLAIN_URL, ua=None)], 'repo:x')
        self.assertEqual(self._profile_of(self.PLAIN_URL), 'direct')

    def test_explicit_profile_respected(self):
        entries = [{'url': self.EXPLICIT_URL, 'name': '某某台', 'status': 'candidate',
                    'profile': 'm3u-kodiprop'}]
        self.disc.ingest(entries, 'urllist:x')
        self.assertEqual(self._profile_of(self.EXPLICIT_URL), 'm3u-kodiprop')

    def test_regression_no_direct_row_with_drm(self):
        """回归护栏：不存在 profile='direct' 且 drm 非空的行（防未来 fail-open 回归）。"""
        self.disc.ingest([
            {'url': self.DRM_URL, 'name': '翡翠台', 'status': 'active',
             'container': 'dash', 'encryption': 'cenc', 'drm': 'clearkey'},
            {'url': self.PLAIN_URL, 'name': 'CCTV1', 'status': 'active'},
        ], 'urllist:x')
        bad = self.db.query_one(
            "SELECT COUNT(*) AS c FROM sources WHERE profile='direct' AND drm IS NOT NULL"
            " AND drm<>''")
        self.assertEqual(bad['c'], 0)
        # 同样不得存在 direct 且 encryption 非明文/AES-128（含 sample-aes 无 drm 的 fail-open）
        bad_enc = self.db.query_one(
            "SELECT COUNT(*) AS c FROM sources WHERE trim(lower(profile))='direct' "
            "AND encryption IS NOT NULL AND trim(lower(encryption)) NOT IN ('', 'aes128')")
        self.assertEqual(bad_enc['c'], 0)

    def test_signature_rotation_refreshes_profile(self):
        """签名轮换分支：DRM 源 url 轮换时 profile 同源刷新（不残留 direct）。

        构造：先用**显式** profile='direct' 入库一条 DRM 源（模拟历史 fail-open 产物）；
        再以同 url_key（仅 token 轮换）且不带显式 profile 的新一轮清单入库 -> 走 to_refresh，
        应把 profile 修正为 'media3-json'。
        """
        self.disc.ingest([{'url': self.DRM_URL + '?token=old', 'name': '翡翠台',
                           'status': 'active', 'container': 'dash',
                           'encryption': 'cenc', 'drm': 'clearkey',
                           'profile': 'direct'}], 'urllist:x')
        self.assertEqual(self._profile_of(self.DRM_URL + '?token=old'), 'direct')
        # 同 url_key（token 属全局签名参数，被剥离）但字面 URL 不同 -> to_refresh
        self.disc.ingest([{'url': self.DRM_URL + '?token=new', 'name': '翡翠台',
                           'status': 'active', 'container': 'dash',
                           'encryption': 'cenc', 'drm': 'clearkey'}], 'urllist:x')
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        self.assertEqual(self._profile_of(self.DRM_URL + '?token=new'), 'media3-json')


if __name__ == '__main__':
    unittest.main()
