# -*- coding: utf-8 -*-
"""枢纽（Hub）单测：HUB CONTRACT v1 的服务端一半（全部离线）。

覆盖：
- `route_of` 每个分支 + fail-closed 分支（含"cenc 不等于 ClearKey"的加固）；
- `parse_caps`：子集 / 未知 caps 忽略 / 缺省 fail-closed；
- `build_subscription`：hub_schema=1、groups、aliases（含 t2s 展开）、
  caps 过滤（子集时不投递未声明 route）、全被过滤 -> unsupported_for_client、
  missing / partial / ok 三态、routes 按 score 降序、dash-clearkey 带
  clearkey + kid + url_key；
- ETag 稳定 + If-None-Match -> 304；
- feedback 落库：正常 / 未知 channel_id / 未知 url_key / 缺字段 / 超长 body；
- feedback 端点鉴权：无 token 401 / 错误 token 401 / 正确 202；
- feedback_summary：冲突两类（疑似假阳性 / 疑似假阴性）+ 只读；
- DDL_V7：playback_reports 建表 + 索引 + 幂等 + cleanup 保留期；
- HTTP 路由端到端：三路由 + 老端点行为不变。

数据库/项目根均为临时副本，绝不触碰真实 data/iptv.db 与 NAS。
"""
import hashlib
import json
import os
import shutil
import sys
import threading
import unittest
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import schema, urlkey
from app.config import Config
from app.db import (
    Database, FREEZE_FIELDS, FREEZE_REPORT_THRESHOLD_SECONDS, FREEZE_THRESHOLD_SECONDS, utcnow,
)
from app.delivery import CAPS_ENUM, route_of
from app.httpserver import HttpServer
from app.hub import (
    HUB_SCHEMA, Hub, MAX_FEEDBACK_BYTES, MAX_FEEDBACK_NOTICES, MAX_FEEDBACK_RESULTS, NOTICE_CODES,
    parse_caps,
)
from app.schema import (
    DDL_V1, DDL_V2, DDL_V3, DDL_V4, DDL_V6, DDL_V7, DDL_V9, SCHEMA_VERSION, _apply_ddl_v9,
    _column_exists,
)
from offline_fixtures import (
    DatabasePathCase, KID_HEX as TVB_KID, LICENSE as TVB_KEY_JSON, QUALIFIED_FLV, insert_source,
    make_root as make_server_root, migrated_db,
)


TOKEN = 'unit-test-token-0123456789abcdef'
# 合成 ClearKey 样本；kid 与测试 MPD/许可证向量保持一致
TVB_MPD = 'http://fixture-40.example.invalid/__cl/slocalr43/__c/ott_C_hevc/__op/cenc_m/__f/index.mpd?sig=fixture-auth-99bc00de9d88&ext_start_limit=1789181296&int_start_limit=1789181296&ts=1789181296&c=850464580'
HLS_URL = 'http://198.51.100.41:9901/tsfile/live/1006_1.m3u8?key=fixture-auth-eec577e289ee'
FLV_URL = 'http://198.51.100.42/qctv.fengshows.cn/live/0701pcc72.flv'


def make_root(hub_enabled=True):
    root = make_server_root(hub={'enabled': bool(hub_enabled), 'feedback_token': TOKEN})
    os.makedirs(os.path.join(root, 'data', 'output'), exist_ok=True)
    return root


def add_source(db, url, channel_key, **kw):
    """插一条源（默认 active + video + 可投递），返回 id。url_key 按权威实现计算。"""
    settings = kw.pop('settings', {'signed_url_params': [], 'signed_url_params_by_host': {}})
    uk = urlkey.url_key(url, urlkey.resolve_signed_params(url, settings))
    now = utcnow()
    fields = dict(url_hash=urlkey.url_hash(url), status='active', av='video', score=10.0,
                  first_seen=now, last_seen=now, last_verified=now, profile='direct', url_key=uk,
                  container='hls', encryption='', drm='', keyformat='', kid='', drm_key=None)
    fields.update(kw)
    return insert_source(db, url, channel_key, **fields)


# ============================ 纯函数 ============================
class TestRouteOf(unittest.TestCase):
    def test_route_inference_and_case(self):
        # The common route/Media3 projection matrix lives in TestSharedDeliveryRoute.
        self.assertEqual(route_of(None, '', '', HLS_URL), 'hls-ts')
        self.assertEqual(route_of('dash', 'CENC', 'CLEARKEY'), 'dash-clearkey')
        self.assertIsNone(route_of('flv', 'aes128', ''))
        self.assertIsNone(route_of('flv', '', 'clearkey'))

    def test_route枚举封闭(self):
        self.assertEqual(set(CAPS_ENUM), {'hls-ts', 'hls-aes128', 'flv',
                                          'dash-clearkey', 'web-embed'})


class TestParseCaps(unittest.TestCase):
    def test_unknown_caps_deduplicated_without_logging_raw_values(self):
        with self.assertLogs('hub', level='INFO') as logs:
            self.assertEqual(parse_caps('new,NEW,new,token=hidden,HLS-TS'), {'hls-ts'})
        self.assertEqual(len(logs.output), 1)
        self.assertIn('unknown_caps=2', logs.output[0])
        self.assertNotIn('hidden', logs.output[0])

    def test_子集与空白(self):
        self.assertEqual(parse_caps('hls-ts, flv'), {'hls-ts', 'flv'})
        self.assertEqual(parse_caps('HLS-TS'), {'hls-ts'})
        self.assertEqual(parse_caps('hls-ts,hls-ts'), {'hls-ts'})

    def test_未知caps被忽略(self):
        self.assertEqual(parse_caps('hls-ts,hls-sample-aes,dash-mpegts,foo'),
                         {'hls-ts'})
        self.assertEqual(parse_caps('完全未知'), set())

    def test_缺省为空集合(self):
        for v in (None, '', '   ', []):
            self.assertEqual(parse_caps(v), set())


# ============================ 投递 ============================
class HubCase(unittest.TestCase):
    def setUp(self):
        self.root = make_root()
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.cfg = Config(self.root)
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.addCleanup(self.db.close)
        self.hub = Hub(self.cfg, self.db)

    def _row(self, **kw):
        row = {'url': HLS_URL, 'url_key': None, 'container': 'hls', 'encryption': '',
               'drm': '', 'kid': '', 'drm_key': None, 'score': 10.0, 'verified_at': None}
        row.update(kw)
        return row


class TestSubscription(HubCase):
    def _seed(self):
        add_source(self.db, HLS_URL, '无线新闻', container='hls', encryption='',
                   profile='direct', settings=self.cfg.settings)
        add_source(self.db, 'http://a/2.m3u8', '无线新闻', container='hls',
                   encryption='aes128', profile='direct', score=5.0,
                   settings=self.cfg.settings)
        add_source(self.db, TVB_MPD, '无线新闻', container='dash', encryption='cenc',
                   drm='clearkey', kid=TVB_KID, drm_key=TVB_KEY_JSON,
                   profile='media3-json', score=92.0, settings=self.cfg.settings)
        add_source(self.db, FLV_URL, 'Viutv', container='flv', encryption='',
                   profile='direct', settings=self.cfg.settings)
        # 不可投递态：不得出现
        add_source(self.db, 'http://a/needkey.m3u8', 'Viutv', container='hls',
                   encryption='sample-aes', profile='need-key', settings=self.cfg.settings)

    def _chan(self, payload, cid):
        got = [c for c in payload['channels'] if c['channel_id'] == cid]
        return got[0] if got else None

    def test_hub_schema与骨架(self):
        p = self.hub.build_subscription(caps='hls-ts')
        self.assertEqual(p['hub_schema'], HUB_SCHEMA)
        self.assertEqual(p['hub_schema'], 2)
        self.assertIn('seq', p)
        self.assertIsInstance(p['seq'], int)
        self.assertTrue(p['generated_at'])
        self.assertEqual(p['server']['caps_supported'], list(CAPS_ENUM))
        self.assertTrue(p['groups'])
        gids = {g['id'] for g in p['groups']}
        self.assertIn('港澳台', gids)
        self.assertIn('央视', gids)
        for g in p['groups']:
            self.assertIn('title', g)
            self.assertIn('order', g)

    def test_频道字段完整(self):
        self._seed()
        p = self.hub.build_subscription(caps='dash-clearkey,hls-ts')
        c = self._chan(p, '无线新闻')
        self.assertIsNotNone(c)
        for k in ('channel_id', 'display', 'group_id', 'logo', 'epg_id',
                  'coverage', 'routes'):
            self.assertIn(k, c)
        self.assertEqual(c['group_id'], '港澳台')
        self.assertNotIn('fallback', c)      # 未配置 web_routes -> 省略该键

    def test_missing与unsupported与ok三态(self):
        p = self.hub.build_subscription(caps='hls-ts')
        self.assertEqual(self._chan(p, '第一财经')['coverage'], 'missing')
        self.assertEqual(self._chan(p, '第一财经')['routes'], [])
        self.assertIsNotNone(self._chan(p, '无线新闻'))       # 无源 -> missing 也返回频道

    def test_caps子集过滤(self):
        self._seed()
        only_ts = self.hub.build_subscription(caps='hls-ts')
        routes = {r['route'] for c in only_ts['channels'] for r in c['routes']}
        self.assertEqual(routes, {'hls-ts'})                  # 只出现声明的 route
        c = self._chan(only_ts, '无线新闻')
        self.assertEqual({r['route'] for r in c['routes']}, {'hls-ts'})

    def test_全部被过滤为unsupported(self):
        self._seed()
        p = self.hub.build_subscription(caps='dash-clearkey')
        c = self._chan(p, '无线新闻')
        self.assertNotEqual(c['coverage'], 'missing')          # 库里有线路
        self.assertEqual(c['coverage'], 'partial')             # 只有 1 条 dash 线路
        p2 = self.hub.build_subscription(caps='web-embed')
        c2 = self._chan(p2, '无线新闻')
        self.assertEqual(c2['coverage'], 'unsupported_for_client')
        self.assertEqual(c2['routes'], [])

    def test_缺省caps_fail_closed(self):
        self._seed()
        p = self.hub.build_subscription()                      # 未声明 caps
        c = self._chan(p, '无线新闻')
        self.assertEqual(c['coverage'], 'unsupported_for_client')
        self.assertTrue(all(not x['routes'] for x in p['channels']))

    def test_未知caps被忽略不报错(self):
        self._seed()
        p = self.hub.build_subscription(caps='hls-ts,bogus-cap')
        routes = {r['route'] for c in p['channels'] for r in c['routes']}
        self.assertEqual(routes, {'hls-ts'})

    def test_routes按score降序且含dash字段(self):
        self._seed()
        p = self.hub.build_subscription(caps='dash-clearkey,hls-ts,hls-aes128')
        c = self._chan(p, '无线新闻')
        scores = [r['score'] for r in c['routes']]
        self.assertEqual(scores, sorted(scores, reverse=True))
        dash = [r for r in c['routes'] if r['route'] == 'dash-clearkey']
        self.assertEqual(len(dash), 1)
        d = dash[0]
        self.assertEqual(d['url_key'], urlkey.url_key(
            TVB_MPD, urlkey.resolve_signed_params(TVB_MPD, self.cfg.settings)))
        self.assertEqual(len(d['url_key']), 40)
        self.assertEqual(d['kid'], TVB_KID)
        self.assertEqual(d['clearkey']['keys'][0]['k'], '_-7dzLuqmYh3ZlVEMyIRAA')
        self.assertEqual(d['container'], 'dash')
        self.assertEqual(d['encryption'], 'cenc')

    def test_不可投递态不入投递(self):
        self._seed()
        p = self.hub.build_subscription(caps=','.join(CAPS_ENUM))
        urls = {r['url'] for c in p['channels'] for r in c['routes']}
        self.assertNotIn('http://a/needkey.m3u8', urls)

    def test_coverage_ok需要两条以上(self):
        self._seed()
        p = self.hub.build_subscription(caps='hls-ts,hls-aes128')
        self.assertEqual(self._chan(p, '无线新闻')['coverage'], 'ok')
        p2 = self.hub.build_subscription(caps='hls-aes128')
        self.assertEqual(self._chan(p2, '无线新闻')['coverage'], 'partial')

    def test_aliases含t2s展开(self):
        p = self.hub.build_subscription(caps='hls-ts')
        table = {a['name']: a['channel_id'] for a in p['aliases']}
        self.assertEqual(table['無線新聞台'], '无线新闻')      # 直接别名
        self.assertEqual(table['無綫新聞台'], '无线新闻')      # 直接别名（异体字）
        self.assertEqual(table['无线新闻'], '无线新闻')        # channel_id 自身
        self.assertEqual(table['翡翠台'], 'TVB翡翠台')          # 直接别名
        self.assertEqual(table['三立台湾台'], '三立台湾')      # t2s 展开生成的条目
        self.assertIn('公视', table)                           # 简体目标键
        self.assertIn('公視', table)                           # 繁体别名
        names = [a['name'] for a in p['aliases']]
        self.assertEqual(names, sorted(names))                 # 排序 -> 响应字节稳定

    def test_unknown_channel_id_记为none(self):
        self.assertIsNone(self.hub.resolve_channel_id('不存在的台'))
        self.assertEqual(self.hub.resolve_channel_id('無線新聞台'), '无线新闻')

    def test_seq单调并可用meta置底(self):
        seq1, gen1 = self.hub._seq_and_generated_at()
        self.assertIsInstance(seq1, int)
        self.db.set_meta('hub_seq', seq1 + 1000)
        seq2, _ = self.hub._seq_and_generated_at()
        self.assertEqual(seq2, seq1 + 1000)                    # meta 作为下限
        # 同一进程同一时刻两次调用必须一致（ETag 稳定的前提）
        self.assertEqual(self.hub._seq_and_generated_at()[1],
                         self.hub._seq_and_generated_at()[1])

    def test_cache_invalidated_without_artifact_mtime_change(self):
        response = self.hub.subscription_response
        with patch.object(self.hub, '_line_rows', wraps=self.hub._line_rows) as read:
            _, headers, original = response('hls-ts')
            etag = headers['ETag']
            headers.clear()
            self.assertEqual(response('HLS-TS,hls-ts', if_none_match=etag)[0], 304)
            self.assertEqual(read.call_count, 1)
            sid = add_source(self.db, HLS_URL, '无线新闻')
            code, headers, body = response('hls-ts', if_none_match=etag)
            self.assertEqual(code, 200)
            self.assertTrue(body != original)
            other = Database(self.db.path)
            try:
                other.execute("UPDATE sources SET status='dead' WHERE id=?", (sid,))
            finally:
                other.close()
            code, _, body = response('hls-ts', if_none_match=headers['ETag'])
            self.assertEqual(code, 200)
            self.assertTrue(body == original)
            self.assertEqual(read.call_count, 3)
            self.cfg.channels = dict(self.cfg.channels, channels=['测试'])
            code, headers, _ = response('hls-ts', if_none_match=etag)
            self.assertEqual(code, 200)
            self.cfg.settings = dict(self.cfg.settings, signed_url_params=['sample'])
            self.assertEqual(response('hls-ts', if_none_match=headers['ETag'])[0], 200)
            self.db.set_meta('hub_seq', 42)
            self.assertEqual(response('hls-ts')[1]['X-Hub-Seq'], '42')
            before_schema = read.call_count
            for schema in range(20):
                response('hls-ts', schema=schema)
            # req_schema 不得引发缓存抖动（全部命中同一条缓存）
            self.assertEqual(read.call_count, before_schema)
            # 不同 caps/seq 组合超过 16 条时按 LRU 截断至 <=16
            for seq in range(50, 70):
                self.db.set_meta('hub_seq', seq)
                response('hls-ts')
            self.assertLessEqual(len(self.hub._subscriptions), 16)

    def test_commit_during_subscription_build_cannot_produce_stale_304(self):
        response = self.hub.subscription_response
        _, old, _ = response('hls-ts')
        sid = add_source(self.db, HLS_URL, '无线新闻', status='dead')
        # dead 源入库不影响可投递指纹（缓存刻意保持命中），此处清空缓存模拟冷路径构建期间并发提交
        self.hub._subscriptions.clear()
        read = self.hub._line_rows

        def concurrent_change():
            lines = read()
            self.db.execute("UPDATE sources SET status='active' WHERE id=?", (sid,))
            return lines

        with patch.object(self.hub, '_line_rows', side_effect=concurrent_change):
            code, headers, body = response('hls-ts', if_none_match=old['ETag'])
        self.assertEqual(code, 200)
        self.assertTrue(body == response('hls-ts')[2])
        self.assertEqual(response('hls-ts', if_none_match=headers['ETag'])[0], 304)

    def test_uncommitted_cache_entry_cannot_survive_rollback(self):
        sid = add_source(self.db, HLS_URL, '无线新闻')
        response = self.hub.subscription_response
        original = response('hls-ts')[2]
        self.db.conn.execute("UPDATE sources SET status='dead' WHERE id=?", (sid,))
        try:
            _, headers, body = response('hls-ts')
            self.assertTrue(body != original)
        finally:
            self.db.conn.rollback()
        code, _, body = response('hls-ts', if_none_match=headers['ETag'])
        self.assertEqual(code, 200)
        self.assertTrue(body == original)

    def test_etag稳定与304(self):
        self._seed()
        c1, h1, b1 = self.hub.subscription_response(caps='hls-ts')
        c2, h2, b2 = self.hub.subscription_response(caps='hls-ts')
        self.assertEqual((c1, c2), (200, 200))
        self.assertEqual(h1['ETag'], h2['ETag'])
        self.assertEqual(b1, b2)
        self.assertIn('X-Hub-Seq', h1)
        c3, _h3, b3 = self.hub.subscription_response(caps='hls-ts',
                                                    if_none_match=h1['ETag'])
        self.assertEqual(c3, 304)
        self.assertEqual(b3, b'')
        # 弱校验符 / 逗号列表 / 引号容忍
        self.assertTrue(self.hub.etag_matches('W/' + h1['ETag'], h1['ETag']))
        self.assertTrue(self.hub.etag_matches('"x", ' + h1['ETag'], h1['ETag']))
        self.assertTrue(self.hub.etag_matches('*', h1['ETag']))
        self.assertFalse(self.hub.etag_matches('"other"', h1['ETag']))
        # caps 变化 -> ETag 变化（内容确实不同）
        _c, h4, _b = self.hub.subscription_response(caps='flv')
        self.assertNotEqual(h1['ETag'], h4['ETag'])

    def test_响应是合法json且为紧凑编码(self):
        body = self.hub.encode(self.hub.build_subscription(caps='hls-ts'))
        obj = json.loads(body.decode('utf-8'))
        self.assertEqual(obj['hub_schema'], 2)
        self.assertNotIn(b': ', body)                          # 紧凑分隔符

    def test_hub禁用时_enabled为假(self):
        root = make_root(hub_enabled=False)
        try:
            cfg = Config(root)
            db = migrated_db(cfg.db_path, cfg.settings)
            self.assertFalse(Hub(cfg, db).enabled())
            db.close()
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_缺hub段默认关闭(self):
        root = make_root()
        try:
            p = os.path.join(root, 'config', 'settings.json')
            with open(p, encoding='utf-8') as fh:
                d = json.load(fh)
            del d['hub']
            with open(p, 'w', encoding='utf-8') as fh:
                json.dump(d, fh, ensure_ascii=False)
            cfg = Config(root)
            db = migrated_db(cfg.db_path, cfg.settings)
            h = Hub(cfg, db)
            self.assertFalse(h.enabled())                      # fail-closed
            self.assertEqual(h.token(), '')
            db.close()
        finally:
            shutil.rmtree(root, ignore_errors=True)

    def test_subscription_log_keeps_query_text_on_one_line(self):
        """未鉴权的 client/app 查询参数带换行时，不得在审计日志里另起一条。"""
        with self.assertLogs('hub', level='INFO') as captured:
            self.hub.build_subscription(
                caps='hls-ts', schema='99',
                client='tv\nERROR [hub] forged-subscription',
                app='app\r\nforged-app',
            )
        self.assertTrue(captured.output)
        for message in captured.output:
            self.assertNotIn('\n', message)
            self.assertNotIn('\r', message)


# ============================ 投递路由过滤（与 Builder 同源）============================
class TestHubDeliveryRouteFilter(HubCase):
    """Hub 基础候选与 Builder 一样拒掉未验证 FLV / 异族 DRM / HLS DRM / sample-aes。"""

    def test_route_entry_requires_verified_flv(self):
        self.assertEqual(self.hub._route_entry(self._row())['route'], 'hls-ts')
        flv = self._row(url=FLV_URL, container='flv')
        self.assertIsNone(self.hub._route_entry(flv))
        flv.update(QUALIFIED_FLV)
        self.assertEqual(self.hub._route_entry(flv)['route'], 'flv')
        flv['audio_codec'] = 'Opus'
        self.assertIsNone(self.hub._route_entry(flv))
        wn = self._row(url=TVB_MPD + '&x=wn', container='dash',
                       encryption='cenc', drm='widevine')
        self.assertIsNone(self.hub._route_entry(wn))

    def test_full_hls_caps_keep_every_slot_and_flv_codec_change_invalidates_cache(self):
        self.cfg.channels['channels'] = ['Viutv']
        urls = ['http://x/%d.m3u8' % i for i in range(3)]
        for i, url in enumerate(urls):
            add_source(self.db, url, 'Viutv', score=20-i)
        sid = add_source(self.db, FLV_URL, 'Viutv', score=999, **QUALIFIED_FLV)

        def routes(caps):
            code, _, body = self.hub.subscription_response(caps=caps)
            self.assertEqual(code, 200)
            channel, = json.loads(body)['channels']
            return [r['url'] for r in channel['routes']]

        for caps in ('hls-ts', 'hls-ts,flv'):
            self.assertEqual(routes(caps), urls)
        self.assertEqual(routes('flv'), [])
        self.db.execute("UPDATE sources SET quality_tier='slow' WHERE url=?", (urls[-1],))
        self.assertEqual(routes('hls-ts'), urls[:2])
        self.assertEqual(routes('hls-ts,flv'), urls[:2] + [FLV_URL])
        self.assertEqual(routes('flv'), [FLV_URL])
        self.db.execute("UPDATE sources SET audio_codec='AC3' WHERE id=?", (sid,))
        self.assertEqual(routes('hls-ts,flv'), urls[:2])

    def test_fallback高分无效route不遮挡低分有效源(self):
        """3 条高分无效 FLV + 1 条低分有效 HLS：过滤必须先于 max_lines 截断。"""
        for i in range(3):
            add_source(self.db, 'http://a/viutv-bad%d.flv' % i, '无线新闻',
                       container='flv', encryption='', profile='direct',
                       score=99.0 - i, settings=self.cfg.settings)
        add_source(self.db, HLS_URL, '无线新闻', container='hls', encryption='',
                   profile='direct', score=5.0, settings=self.cfg.settings)
        rows = self.hub._line_rows().get('无线新闻') or []
        self.assertEqual([r['url'] for r in rows], [HLS_URL])
        p = self.hub.build_subscription(caps='hls-ts')
        urls = {r['url'] for c in p['channels'] for r in c['routes']}
        self.assertIn(HLS_URL, urls)
        self.assertFalse(any(u.endswith('.flv') for u in urls))


# ============================ 回流 ============================
class TestFeedback(HubCase):
    def setUp(self):
        super().setUp()
        self.sid = add_source(self.db, HLS_URL, 'TVB翡翠台', settings=self.cfg.settings)
        self.url_key = self.db.query_one('SELECT url_key FROM sources WHERE id=?',
                                         (self.sid,))['url_key']

    def test_feedback_schema_buckets_are_bounded_ascii_integers(self):
        from app.hub import HUB_SCHEMA_COUNTS_META
        bad = ['+1', '１２', '1\n', '1' * 5000, 1000000, -1000000, True, None, {}, 1.0]
        for raw in [1, '000002', '-999999', *bad]:
            self.hub.record_feedback({'hub_schema': raw})
        self.assertEqual(json.loads(self.db.get_meta(HUB_SCHEMA_COUNTS_META)),
                         {'1': 1, '000002': 1, '-999999': 1, 'invalid': len(bad)})

    def test_feedback_counts_serialized_including_empty_and_notices(self):
        from app.hub import HUB_SCHEMA_COUNTS_META
        requests = [{'hub_schema': True}, {'hub_schema': False, 'results': []},
                    {'hub_schema': 1, 'notices': [{'code': 'other'}]},
                    {'hub_schema': 1, 'results': [{'url_key': self.url_key}]}] * 10
        with ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(self.hub.record_feedback, requests))
        self.assertEqual(json.loads(self.db.get_meta(HUB_SCHEMA_COUNTS_META)), {'invalid': 20, '1': 20})
        self.assertEqual(len(self.db.query('SELECT 1 FROM hub_notices')), 10)
        self.assertEqual(len(self.db.query('SELECT 1 FROM playback_reports')), 10)

    def test_concurrent_empty_requests_across_connections(self):
        from app.hub import HUB_SCHEMA_COUNTS_META
        second = Database(self.db.path)
        self.addCleanup(second.close)
        other = Hub(self.cfg, second)
        barrier = threading.Barrier(2)

        def record(hub):
            barrier.wait(timeout=2)
            for _ in range(30):
                hub.record_feedback({})

        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(record, [self.hub, other]))
        self.assertEqual(json.loads(self.db.get_meta(HUB_SCHEMA_COUNTS_META)), {'invalid': 60})

    def test_count_and_reports_rollback_together(self):
        from app.hub import HUB_SCHEMA_COUNTS_META
        count = self.hub._count_feedback_hub_schema

        def fail_after_count(conn, payload):
            count(conn, payload)
            raise RuntimeError('abort')

        with patch.object(self.hub, '_count_feedback_hub_schema', fail_after_count):
            with self.assertRaisesRegex(RuntimeError, 'abort'):
                self.hub.record_feedback(self._payload())
        self.assertIsNone(self.db.get_meta(HUB_SCHEMA_COUNTS_META))
        self.assertFalse(self.db.query('SELECT 1 FROM playback_reports'))

    def test_known_keys_use_deduplicated_index_batches_including_history(self):
        self.db.execute("UPDATE sources SET status='dead'")
        incoming = [self.url_key, self.url_key.upper(), None] + [str(i) for i in range(501)]
        with patch.object(self.db, 'query', wraps=self.db.query) as query:
            out = self.hub.record_feedback({'results': [{'url_key': k} for k in incoming]})
        self.assertEqual(out['unknown_url_key'], 502)
        calls = [call for call in query.call_args_list if 'FROM sources' in call.args[0]]
        self.assertEqual(len(calls), 2)
        self.assertEqual(sum(len(call.args[1]) for call in calls), 502)
        for call in calls:
            self.assertIn('WHERE url_key IN (', call.args[0])
            plan = self.db.query('EXPLAIN QUERY PLAN ' + call.args[0], call.args[1])
            self.assertTrue(any('SEARCH sources' in row['detail'] for row in plan))

    def _payload(self, **over):
        r = {'channel_id': 'TVB翡翠台', 'url_key': self.url_key, 'route': 'hls-ts',
             'outcome': 'ok', 'engine': 'media3', 'first_frame_ms': 1820,
             'stalls': 0, 'play_seconds': 300, 'fail_reason': None,
             'observed_at': '2026-09-11T19:00:00+08:00'}
        r.update(over)
        p = {'hub_schema': 1, 'client': 'kantv', 'app': '0.1.8',
             'device': {'model': 'TCL Q10M Pro', 'android_api': 30, 'abi': 'arm64-v8a'},
             'session': 'sess-1', 'reported_at': '2026-09-11T19:05:00+08:00',
             'results': [r]}
        return p

    def test_optional_attempt_metrics_round_trip_only_in_raw_json(self):
        payload = self._payload(outcome='fail', fail_reason='network', stalls=1, stall_seconds=12)
        payload['hub_schema'] = 2
        item = dict(payload['results'][0], rebuffers=3, rebuffer_ms=2400, range_mode='dual',
                    range_rate_limited=True, weak_live_offset_ms=15000, dropped_frames=9,
                    switch_reason='stall_backup_timeout')
        payload['results'].append(item)
        counts = self.hub.record_feedback(payload)
        self.assertEqual((counts['accepted'], counts['rejected']), (2, 0))
        old, new = map(dict, self.db.query('SELECT * FROM playback_reports ORDER BY id'))
        self.assertEqual(json.loads(new.pop('raw_json')), item)
        self.assertEqual(json.loads(old.pop('raw_json')), payload['results'][0])
        old.pop('id')
        new.pop('id')
        self.assertEqual(new, old)

    def test_feedback_log_keeps_client_and_url_key_on_one_line(self):
        """回流里的 client / url_key 带换行时，警告和汇总仍是一条日志。"""
        payload = self._payload(
            client='tv\nERROR [hub] forged-feedback',
            url_key='ab\nERROR forged-key',
            active_seconds=1,
        )
        payload['client'] = 'tv\nERROR [hub] forged-feedback'
        with self.assertLogs('hub', level='INFO') as captured:
            self.hub.record_feedback(payload)
        self.assertTrue(captured.output)
        for message in captured.output:
            self.assertNotIn('\n', message)
            self.assertNotIn('\r', message)

    def test_正常落库(self):
        out = self.hub.record_feedback(self._payload())
        self.assertEqual(out['accepted'], 1)
        self.assertEqual(out['unknown_channel'], 0)
        self.assertEqual(out['unknown_url_key'], 0)
        row = self.db.query_one('SELECT * FROM playback_reports')
        self.assertEqual(row['channel_id'], 'TVB翡翠台')
        self.assertEqual(row['url_key'], self.url_key)
        self.assertEqual(row['outcome'], 'ok')
        self.assertEqual(row['engine'], 'media3')
        self.assertEqual(row['first_frame_ms'], 1820)
        self.assertEqual(row['device_model'], 'TCL Q10M Pro')
        self.assertEqual(row['android_api'], 30)
        self.assertTrue(row['reported_at'])
        self.assertIn('media3', row['raw_json'])

    def test_未知channel_id仍落库不报错(self):
        out = self.hub.record_feedback(self._payload(channel_id='不存在的台'))
        self.assertEqual(out['accepted'], 1)
        self.assertEqual(out['unknown_channel'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)

    def test_未知url_key仍落库不报错(self):
        out = self.hub.record_feedback(self._payload(url_key='0' * 40))
        self.assertEqual(out['accepted'], 1)
        self.assertEqual(out['unknown_url_key'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)

    def test_显示名与繁体名可归因(self):
        out = self.hub.record_feedback(self._payload(channel_id='無線新聞台'))
        # 無線新聞台 -> 无线新闻（合法 channel_id，只是本例库里没源）
        self.assertEqual(out['accepted'], 1)
        self.assertEqual(out['unknown_channel'], 0)

    def test_缺字段被容忍(self):
        p = self._payload()
        p['results'] = [{'url_key': self.url_key}, {'outcome': 'fail'}, 'not-a-dict']
        out = self.hub.record_feedback(p)
        self.assertEqual(out['accepted'], 2)       # 两条 dict 条目落库
        self.assertEqual(out['rejected'], 1)       # 非 dict 条目只计数
        self.assertEqual(out['unknown_channel'], 2)
        rows = self.db.query('SELECT channel_id, outcome FROM playback_reports')
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[1]['outcome'], 'fail')
        self.assertEqual(rows[0]['outcome'], 'unknown')   # outcome 缺省

    def test_缺results键视为空数组(self):
        out = self.hub.record_feedback({'client': 'kantv'})
        self.assertEqual(out['accepted'], 0)

    def test_结构非法抛valueerror(self):
        for bad in ({'results': 'x'}, {'results': {'a': 1}}):
            with self.assertRaises(ValueError):
                self.hub.record_feedback(bad)

    def test_results超限被截断(self):
        p = self._payload()
        p['results'] = [{'outcome': 'ok'}] * 6000
        out = self.hub.record_feedback(p)
        self.assertEqual(out['accepted'], 5000)
        self.assertEqual(out['truncated'], 1000)
        self.assertEqual(out['results_truncated'], 1000)   # QA P2-2 拆分计数
        self.assertEqual(out['notices_truncated'], 0)

    def test_超长body_413(self):
        big = b'x' * (MAX_FEEDBACK_BYTES + 1)
        code, _h, body = self.hub.feedback_response('Bearer ' + TOKEN, big)
        self.assertEqual(code, 413)
        self.assertIn(b'payload too large', body)

    def test_坏json_400(self):
        code, _h, _b = self.hub.feedback_response('Bearer ' + TOKEN, b'{not json')
        self.assertEqual(code, 400)

    def test_鉴权(self):
        good = json.dumps(self._payload()).encode('utf-8')
        for hdr in (None, '', 'Bearer', 'Bearer ', 'Bearer wrong-token',
                    'Basic ' + TOKEN, 'Bearer ' + TOKEN + 'x'):
            code, _h, _b = self.hub.feedback_response(hdr, good)
            self.assertEqual(code, 401, hdr)
        code, _h, body = self.hub.feedback_response('Bearer ' + TOKEN, good)
        self.assertEqual(code, 202)
        self.assertEqual(json.loads(body.decode('utf-8'))['accepted'], 1)
        # 大小写不敏感的 scheme
        code, _h, _b = self.hub.feedback_response('bearer ' + TOKEN, good)
        self.assertEqual(code, 202)

    def test_未配置token时一律401(self):
        self.cfg.settings['hub']['feedback_token'] = ''
        code, _h, _b = self.hub.feedback_response('Bearer ' + TOKEN,
                                                 b'{"results":[]}')
        self.assertEqual(code, 401)


# ============================ 聚合 ============================
class TestFeedbackSummary(HubCase):
    def setUp(self):
        super().setUp()
        self.ok_id = add_source(self.db, HLS_URL, 'TVB翡翠台',
                                settings=self.cfg.settings)
        self.ok_key = self.db.query_one('SELECT url_key FROM sources WHERE id=?',
                                        (self.ok_id,))['url_key']
        # 探测 fail 的源（dead）
        self.fail_id = add_source(self.db, 'http://a/dead.m3u8', 'TVB翡翠台',
                                  status='dead', av=None, settings=self.cfg.settings)
        self.fail_key = self.db.query_one('SELECT url_key FROM sources WHERE id=?',
                                          (self.fail_id,))['url_key']

    def _report(self, url_key, outcome, channel='TVB翡翠台'):
        self.hub.record_feedback({'client': 'kantv', 'results': [
            {'channel_id': channel, 'url_key': url_key, 'outcome': outcome,
             'route': 'hls-ts'}]})

    def test_undeliverable_or_wrong_channel_is_not_probe_ok(self):
        self._report(self.ok_key, 'fail')
        for tier, container, channel in [('pending', 'hls', 'TVB翡翠台'),
                                         ('slow', 'hls', 'TVB翡翠台'),
                                         ('rejected', 'hls', 'TVB翡翠台'),
                                         ('qualified', 'flv', 'TVB翡翠台'),
                                         ('qualified', 'hls', 'CCTV1')]:
            with self.subTest(tier=tier, container=container, channel=channel):
                self.db.execute('UPDATE sources SET quality_tier=?,container=?,channel_key=? WHERE id=?',
                                (tier, container, channel, self.ok_id))
                self.assertEqual(self.hub.feedback_summary()['conflicts'], [])

    def test_假阳性冲突(self):
        self._report(self.ok_key, 'fail')          # 探测 ok 但真机 fail
        s = self.hub.feedback_summary()
        reasons = [c['reason'] for c in s['conflicts']]
        self.assertIn('probe_ok_device_fail', reasons)
        self.assertEqual(s['totals']['conflicts'], 1)
        self.assertEqual(s['hub_schema'], 2)
        self.assertIn('不作为删除', s['note'])

    def test_假阴性冲突(self):
        self._report(self.fail_key, 'ok')          # 探测 fail 但真机 ok
        s = self.hub.feedback_summary()
        self.assertIn('probe_fail_device_ok',
                      [c['reason'] for c in s['conflicts']])

    def test_无冲突时清单为空(self):
        self._report(self.ok_key, 'ok')
        s = self.hub.feedback_summary()
        self.assertEqual(s['conflicts'], [])
        ch = s['channels'][0]
        self.assertEqual(ch['channel_id'], 'TVB翡翠台')
        self.assertEqual(ch['routes'][0]['device']['ok_rate'], 1.0)
        self.assertIsNone(ch['routes'][0]['conflict'])

    def test_未知url_key计入unknown而非conflict(self):
        self._report('f' * 40, 'fail')
        s = self.hub.feedback_summary()
        self.assertEqual(s['conflicts'], [])
        self.assertEqual(s['totals']['url_keys'], 1)

    def test_未知channel_id单独列出(self):
        self._report(self.ok_key, 'ok', channel='野台')
        s = self.hub.feedback_summary()
        self.assertIn('野台', s['unknown_channel_ids'])
        self.assertEqual(s['channels'], [])

    def test_只读_不产生任何写入(self):
        self._report(self.ok_key, 'ok')
        before = self.db.query_one('SELECT COUNT(*) AS c FROM playback_reports')['c']
        self.hub.feedback_summary()
        self.hub.build_subscription(caps='hls-ts')
        after = self.db.query_one('SELECT COUNT(*) AS c FROM playback_reports')['c']
        self.assertEqual(before, after)


# ============================ DDL_V7 ============================
class TestMigrationV7(DatabasePathCase):
    def test_建表与索引与版本(self):
        db = migrated_db(self.path, {})
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertGreaterEqual(SCHEMA_VERSION, 8)      # v7 建表这一事实继续成立
        cols = [r['name'] for r in db.query('PRAGMA table_info(playback_reports)')]
        # v7 的 19 列 + v9 追加的 7 列（ADD COLUMN 一律追加在末尾，故顺序固定）
        self.assertEqual(cols, [
            'id', 'reported_at', 'client', 'app', 'device_model', 'android_api',
            'session', 'channel_id', 'url_key', 'route', 'outcome', 'engine',
            'first_frame_ms', 'stalls', 'stall_seconds', 'play_seconds',
            'fail_reason', 'observed_at', 'raw_json',
            'active_seconds', 'freeze_seconds', 'freeze_segments',
            'freeze_longest_seconds', 'picture_progress_events',
            'freeze_long_segments', 'freeze_contract_ok'])
        idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('idx_pr_channel_url_key', idx)
        self.assertIn('idx_pr_reported_at', idx)
        # sources 结构不受 v7 影响；v10 追加 base_score（吞吐评分基线），v11 加 13 列、v13 加 5 列后共 46 列
        self.assertEqual(len(db.query('PRAGMA table_info(sources)')), 46)
        idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('uq_sources_url_key', idx)
        self.assertNotIn('idx_sources_url_key', idx)
        db.close()

    def test_幂等可重入(self):
        db = migrated_db(self.path, {})
        db.set_meta('hub_seq', 1)          # 触发一次写入
        db.migrate({})
        db.migrate({})
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM playback_reports')['c'], 0)
        db.close()

    def test_v6到v7升级只加表不动数据(self):
        db = Database(self.path)
        # 手工造一个 v6 库（V1..V4 + V5 列 + V6）
        for stmt in DDL_V1 + DDL_V2 + DDL_V3 + DDL_V4 + DDL_V6:
            db.conn.execute(stmt)
        from app.schema import _apply_ddl_v5
        _apply_ddl_v5(db.conn)
        db.conn.execute("INSERT OR REPLACE INTO meta(key,value) "
                        "VALUES ('schema_version','6')")
        db.conn.commit()
        db.execute("INSERT INTO sources(url, url_hash, channel_name, channel_key,"
                   " origin, status, score, first_seen, last_seen)"
                   " VALUES ('http://a/1','h1','n','CCTV1','','active',10,?,?)",
                   (utcnow(), utcnow()))
        before = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        db.migrate({})
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))   # 7 -> 8
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], before)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM playback_reports')['c'], 0)
        db.close()

    def test_cleanup按保留期裁剪回流表(self):
        import datetime
        db = migrated_db(self.path, {})
        old = (datetime.datetime.now(datetime.timezone.utc)
               - datetime.timedelta(days=200)).strftime('%Y-%m-%dT%H:%M:%SZ')
        db.execute('INSERT INTO playback_reports(reported_at, outcome) VALUES (?,?)',
                   (old, 'ok'))
        db.execute('INSERT INTO playback_reports(reported_at, outcome) VALUES (?,?)',
                   (utcnow(), 'ok'))
        db.cleanup(retention_days=90)
        rows = db.query('SELECT reported_at FROM playback_reports')
        self.assertEqual(len(rows), 1)     # 200 天前被裁掉，当天的保留
        db.close()

    def test_cleanup在无回流和notices表时也不报错(self):
        db = Database(self.path)
        # 只建 meta + sources，不迁移到 v7
        for stmt in DDL_V1:
            db.conn.execute(stmt)
        db.conn.commit()
        db.cleanup(retention_days=90)      # 不得抛异常
        db.close()


# ============================ HTTP 端到端 ============================
class TestHttpEndToEnd(unittest.TestCase):
    def setUp(self):
        self.root = make_root()
        self.cfg = Config(self.root)
        self.cfg.settings['http']['host'] = '127.0.0.1'
        self.cfg.settings['http']['port'] = 0            # 由内核分配空闲端口
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.hub = Hub(self.cfg, self.db)
        self.sid = add_source(self.db, HLS_URL, 'TVB翡翠台', settings=self.cfg.settings)
        self.server = HttpServer(self.cfg, None, self.hub)
        self.port = self.server.httpd.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        # 保留产物：live.m3u 必须仍可 200
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), 'w',
                  encoding='utf-8') as f:
            f.write('#EXTM3U\n#EXTINF:-1,TVB翡翠台\n' + HLS_URL + '\n')

    def tearDown(self):
        self.server.shutdown()
        self.db.close()
        shutil.rmtree(self.root, ignore_errors=True)

    def _url(self, path):
        return 'http://127.0.0.1:%d%s' % (self.port, path)

    def _get(self, path, headers=None):
        req = urllib.request.Request(self._url(path), headers=headers or {})
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, dict(r.headers), r.read()
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e.read()

    def _post(self, path, body, headers=None):
        req = urllib.request.Request(self._url(path), data=body, method='POST',
                                     headers=headers or {})
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def test_订阅端点(self):
        code, hdr, body = self._get(
            '/api/hub/v1/subscription?client=kantv&schema=1&caps=hls-ts')
        self.assertEqual(code, 200)
        self.assertIn('ETag', hdr)
        self.assertIn('X-Hub-Seq', hdr)
        obj = json.loads(body.decode('utf-8'))
        self.assertEqual(obj['hub_schema'], 2)
        c = [x for x in obj['channels'] if x['channel_id'] == 'TVB翡翠台'][0]
        self.assertEqual(c['routes'][0]['route'], 'hls-ts')

    def test_不声明caps也返回合法json(self):
        code, _hdr, body = self._get('/api/hub/v1/subscription?client=kantv&schema=1')
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body.decode('utf-8'))['hub_schema'], 2)

    def test_304分支(self):
        _c, hdr, _b = self._get('/api/hub/v1/subscription?client=kantv&schema=1&caps=hls-ts')
        code, hdr2, body = self._get('/api/hub/v1/subscription?client=kantv&schema=1&caps=hls-ts',
                                     {'If-None-Match': hdr['ETag']})
        self.assertEqual(code, 304)
        self.assertEqual(body, b'')
        self.assertEqual(hdr2['ETag'], hdr['ETag'])

    def test_回流鉴权与落库(self):
        url_key = self.db.query_one('SELECT url_key FROM sources WHERE id=?',
                                    (self.sid,))['url_key']
        payload = json.dumps({'hub_schema': 1, 'client': 'kantv', 'results': [
            {'channel_id': 'TVB翡翠台', 'url_key': url_key, 'route': 'hls-ts',
             'outcome': 'ok', 'engine': 'media3'}]}).encode('utf-8')
        code, _body = self._post('/api/hub/v1/feedback', payload,
                                 {'Content-Type': 'application/json'})
        self.assertEqual(code, 401)
        code, body = self._post('/api/hub/v1/feedback', payload,
                                {'Content-Type': 'application/json',
                                 'Authorization': 'Bearer ' + TOKEN})
        self.assertEqual(code, 202)
        self.assertEqual(json.loads(body.decode('utf-8'))['accepted'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)

    def test_聚合端点(self):
        code, _hdr, body = self._get('/api/hub/v1/feedback/summary')
        self.assertEqual(code, 200)
        obj = json.loads(body.decode('utf-8'))
        self.assertIn('conflicts', obj)
        self.assertIn('totals', obj)

    def test_HEAD可取到ETag且无body(self):
        """验收 #5 用 `curl -I` 读 ETag：HEAD 必须返回响应头且不带 body。"""
        req = urllib.request.Request(
            self._url('/api/hub/v1/subscription?client=kantv&schema=1&caps=hls-ts'),
            method='HEAD')
        with urllib.request.urlopen(req, timeout=10) as r:
            self.assertEqual(r.status, 200)
            etag = r.headers.get('ETag')
            self.assertEqual(r.read(), b'')
        self.assertTrue(etag and etag.startswith('"'))
        # HEAD + If-None-Match -> 304
        req2 = urllib.request.Request(
            self._url('/api/hub/v1/subscription?client=kantv&schema=1&caps=hls-ts'),
            headers={'If-None-Match': etag})
        try:
            with urllib.request.urlopen(req2, timeout=10) as r:
                self.assertEqual(r.status, 304)
        except urllib.error.HTTPError as e:      # urllib 会把 304 当错误抛出
            self.assertEqual(e.code, 304)
        # 静态产物 HEAD 也可用（带 ETag 且无 body）
        req3 = urllib.request.Request(self._url('/live.m3u'), method='HEAD')
        with urllib.request.urlopen(req3, timeout=10) as r:
            self.assertEqual(r.status, 200)
            self.assertTrue(int(r.headers.get('Content-Length')) > 0)
            self.assertTrue(r.headers.get('ETag'))
            self.assertEqual(r.read(), b'')

    def test_老端点行为不变(self):
        code, hdr, body = self._get('/live.m3u')
        self.assertEqual(code, 200)
        self.assertIn('#EXTM3U', body.decode('utf-8'))
        # 已退役的 TVBox 端点必须返回 404
        self.assertEqual(self._get('/live.txt')[0], 404)
        self.assertEqual(self._get('/tvbox_lives_snippet.json')[0], 404)
        code, _h, _b = self._get('/api/status')
        self.assertEqual(code, 404)          # status_provider=None 时的既有行为
        code, _h, _b = self._get('/nope')
        self.assertEqual(code, 404)
        code, _b = self._post('/nope', b'{}')
        self.assertEqual(code, 404)          # 非回流的 POST 不引入新写面

    def test_hub禁用时三端点404(self):
        self.cfg.settings['hub']['enabled'] = False
        self.assertEqual(self._get('/api/hub/v1/subscription')[0], 404)
        self.assertEqual(self._get('/api/hub/v1/feedback/summary')[0], 404)
        self.assertEqual(self._post('/api/hub/v1/feedback', b'{}')[0], 404)

    def test_超长body被拒(self):
        self.cfg.settings['hub']['enabled'] = True
        code, _body = self._post(
            '/api/hub/v1/feedback', b'x' * (MAX_FEEDBACK_BYTES + 10),
            {'Authorization': 'Bearer ' + TOKEN})
        self.assertEqual(code, 413)


# ============================ v1.1 修复轮：F2 / F3 / F4 / F6 ============================
class TestF2UrlKeyNonEmpty(HubCase):
    """F2：`routes[].url_key` 必填非空（v1.1 §3 / §2.5）。

    安全网：只要本项成立，客户端就**永远不进入本地兜底计算**分支 ——
    那条分支正是 v1 两端 url_key 分歧的来源。
    """

    def test_缺url_key现场补算(self):
        row = self._row()
        entry = self.hub._route_entry(row)
        expect = urlkey.url_key(
            HLS_URL, urlkey.resolve_signed_params(HLS_URL, self.cfg.settings))
        self.assertEqual(entry['url_key'], expect)
        self.assertEqual(len(entry['url_key']), 40)

    def test_长度非法的url_key也补算(self):
        for bad in ('', 'abc', 'x' * 39, 'y' * 41):
            entry = self.hub._route_entry(self._row(url_key=bad))
            self.assertEqual(entry['url_key'], urlkey.url_key(
                HLS_URL, urlkey.resolve_signed_params(HLS_URL, self.cfg.settings)),
                bad)

    def test_已有合法url_key不改写(self):
        uk = 'a' * 40
        self.assertEqual(self.hub._route_entry(self._row(url_key=uk))['url_key'], uk)

    def test_大写url_key被归一为小写(self):
        self.assertEqual(self.hub._route_entry(self._row(url_key='A' * 40))['url_key'],
                         'a' * 40)

    def test_url为空则不投递(self):
        for bad in ('', '   ', None):
            self.assertIsNone(self.hub._route_entry(self._row(url=bad)))

    def test_投递体里url_key恒非空(self):
        """端到端：把 url_key 列置 NULL 的行落到库里，投递体必须仍给非空 url_key。"""
        sid = add_source(self.db, HLS_URL, 'TVB翡翠台', settings=self.cfg.settings)
        add_source(self.db, 'http://a/2.m3u8', 'TVB翡翠台', settings=self.cfg.settings)
        self.db.execute('UPDATE sources SET url_key=NULL')      # 模拟碰撞落败行的 NULL
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM sources WHERE url_key IS NULL')['c'], 2)
        p = self.hub.build_subscription(caps='hls-ts'),
        p = p[0]
        ch = [c for c in p['channels'] if c['channel_id'] == 'TVB翡翠台'][0]
        self.assertEqual(ch['coverage'], 'ok')
        for r in ch['routes']:
            self.assertTrue(r['url_key'], r)
            self.assertEqual(len(r['url_key']), 40)
        # 且补算值 = 权威实现直算（与 sources.id 无关）
        keys = {r['url_key'] for r in ch['routes']}
        expect = {urlkey.url_key(u, urlkey.resolve_signed_params(
            u, self.cfg.settings)) for u in (HLS_URL, 'http://a/2.m3u8')}
        self.assertEqual(keys, expect)
        self.assertIsNotNone(sid)

    def test_url为空的行不出现在投递体(self):
        add_source(self.db, HLS_URL, 'Viutv', settings=self.cfg.settings)
        self.db.execute("UPDATE sources SET url='' WHERE channel_key='Viutv'")
        p = self.hub.build_subscription(caps='hls-ts')
        ch = [c for c in p['channels'] if c['channel_id'] == 'Viutv'][0]
        urls = {r['url'] for c in p['channels'] for r in c['routes']}
        self.assertNotIn('', urls)
        self.assertEqual(ch['coverage'], 'unsupported_for_client')


class TestF3SignedParams(HubCase):
    """F3：投递 `signed_params`（v1.1 §3 加法字段，供客户端算非枢纽来源的 url_key）。"""

    def test_与settings同源(self):
        sp = self.hub.build_subscription(caps='hls-ts')['signed_params']
        self.assertEqual(set(sp), {'global', 'by_host', 'fingerprint'})
        self.assertEqual(sp['global'],
                         self.cfg.settings['signed_url_params'])
        self.assertEqual(sp['by_host'],
                         {'edgeware.tvb.com': ['sig', 'ts', 'c', 'ext_start_limit',
                                               'int_start_limit']})
        self.assertEqual(len(sp['global']), 8)

    def test_fingerprint与守卫锚点同算法同源(self):
        """P0-2 方案 C：投递指纹必须与 schema 指纹守卫的 meta 锚点同值（同源可执行证据）。"""
        fp = urlkey.signed_params_fingerprint(self.cfg.settings)
        self.assertEqual(self.hub.signed_params()['fingerprint'], fp)
        self.assertEqual(self.hub.build_subscription(caps='hls-ts')['signed_params']['fingerprint'], fp)
        # 12 位小写 hex
        self.assertTrue(all(c in '0123456789abcdef' for c in fp))
        self.assertEqual(len(fp), 12)
        # 名单变更即指纹变更
        changed = dict(self.cfg.settings)
        changed['signed_url_params'] = list(self.cfg.settings['signed_url_params']) + ['newparam']
        self.assertNotEqual(urlkey.signed_params_fingerprint(changed), fp)

    def test_全部小写且去重(self):
        self.cfg.settings['signed_url_params'] = ['Token', 'token', ' SIG ', '']
        self.cfg.settings['signed_url_params_by_host'] = {'EDGEWARE.TVB.COM': ['Sig', 'sig'],
                                                          '': ['x'], 'k2': []}
        sp = self.hub.signed_params()
        self.assertEqual(sp['global'], ['token', 'sig'])
        self.assertEqual(sp['by_host'], {'edgeware.tvb.com': ['sig']})

    def test_缺配置时为空骨架(self):
        self.cfg.settings['signed_url_params'] = None
        self.cfg.settings['signed_url_params_by_host'] = 'not-a-dict'
        sp = self.hub.signed_params()
        self.assertEqual(sp['global'], [])
        self.assertEqual(sp['by_host'], {})
        # 关键：不得因缺配置而省略这些键（形状固定；fingerprint 对空名单仍有稳定值）
        bsp = self.hub.build_subscription(caps='hls-ts')['signed_params']
        self.assertEqual(set(bsp), {'global', 'by_host', 'fingerprint'})
        self.assertEqual(len(sp['fingerprint']), 12)

    def test_与resolve_signed_params一致(self):
        """同一 URL：投递名单算出的 url_key 必须等于权威实现（同源的可执行证据）。"""
        add_source(self.db, TVB_MPD, '无线新闻', container='dash', encryption='cenc',
                   drm='clearkey', kid=TVB_KID, drm_key=TVB_KEY_JSON,
                   profile='media3-json', settings=self.cfg.settings)
        p = self.hub.build_subscription(caps='dash-clearkey')
        route = [c for c in p['channels'] if c['channel_id'] == '无线新闻'][0]['routes'][0]
        self.assertEqual(route['url_key'], urlkey.url_key(
            TVB_MPD, urlkey.resolve_signed_params(TVB_MPD, self.cfg.settings)))


class TestF4VectorsEndpoint(HubCase):
    """F4：`GET /api/hub/v1/urlkey-vectors`（v1.1 §2.5）。"""

    def setUp(self):
        super().setUp()
        os.makedirs(os.path.join(self.root, 'docs'), exist_ok=True)
        self.path = os.path.join(self.root, 'docs', 'urlkey_vectors.json')
        # 端点只负责交付向量；契约算法另由 test_url_key 覆盖。绝不读取现场向量。
        urls = ['https://vectors.example.invalid/%d.m3u8' % i for i in range(40)]
        vectors = [{'url': url, 'url_key': hashlib.sha1(url.encode()).hexdigest()}
                   for url in urls]
        with open(self.path, 'w', encoding='utf-8') as handle:
            json.dump(vectors, handle)

    def test_返回向量数组(self):
        code, headers, body = self.hub.vectors_response()
        self.assertEqual(code, 200)
        self.assertIn('ETag', headers)
        self.assertEqual(headers['X-Hub-Vectors'], str(len(json.loads(body.decode('utf-8')))))
        data = json.loads(body.decode('utf-8'))
        self.assertIsInstance(data, list)
        self.assertGreaterEqual(len(data), 40)                 # v1.1 §2.5 要求 >=40
        for item in data:
            self.assertEqual(set(item), {'url', 'url_key'})
            self.assertRegex(item['url_key'], r'^[0-9a-f]{40}$')
            self.assertIsInstance(item['url'], str)

    def test_etag与304(self):
        _c, h1, b1 = self.hub.vectors_response()
        code, h2, b2 = self.hub.vectors_response(if_none_match=h1['ETag'])
        self.assertEqual(code, 304)
        self.assertEqual(b2, b'')
        self.assertEqual(h1['ETag'], h2['ETag'])
        _c, h3, _b = self.hub.vectors_response()
        self.assertEqual(h3['ETag'], h1['ETag'])

    def test_文件缺失404(self):
        os.remove(self.path)
        code, _h, _b = self.hub.vectors_response()
        self.assertEqual(code, 404)

    def test_文件损坏500(self):
        for bad in (b'not-json', b'{}', b'[]', b'"x"'):
            with open(self.path, 'wb') as f:
                f.write(bad)
            code, _h, _b = self.hub.vectors_response()
            self.assertEqual(code, 500, bad)

    def test_元素非对象500(self):
        """QA P2-1：合法 JSON 数组但元素非 dict（如 [1,2]）不得 200 原样发出。"""
        for bad in (b'[1,2]', b'["x"]', b'[{"url":"u","url_key":"k"}, 1]'):
            with open(self.path, 'wb') as f:
                f.write(bad)
            code, _h, body = self.hub.vectors_response()
            self.assertEqual(code, 500, bad)
            self.assertEqual(body, b'{"error":"vectors file malformed"}')

    def test_不参与seq(self):
        """向量端点不参与 seq/订阅载荷（v1.1 §2.5：只读、独立）。"""
        seq_before, _ = self.hub._seq_and_generated_at()
        self.hub.vectors_response()
        self.assertEqual(self.hub._seq_and_generated_at()[0], seq_before)
        self.assertNotIn('url_key_vectors', self.hub.build_subscription(caps='hls-ts'))


class TestF6Notices(HubCase):
    """F6：回流 `notices[]`（v1.1 §4/§5.2）。"""

    def _payload(self, notices):
        p = {'hub_schema': 1, 'client': 'kantv', 'app': '0.1.8',
             'session': 'sess-n', 'results': []}
        if notices is not None:
            p['notices'] = notices
        return p

    def test_已知code落库(self):
        out = self.hub.record_feedback(self._payload([
            {'code': 'schema_unsupported', 'detail': 'client supports 1, server sent 2'}]))
        self.assertEqual(out['notices'], 1)
        self.assertEqual(out['unknown_notice_code'], 0)
        row = self.db.query_one('SELECT * FROM hub_notices')
        self.assertEqual(row['code'], 'schema_unsupported')
        self.assertEqual(row['client'], 'kantv')
        self.assertEqual(row['session'], 'sess-n')
        self.assertIn('server sent 2', row['detail'])
        self.assertIn('schema_unsupported', row['raw_json'])

    def test_未知code接受并计数不报错(self):
        out = self.hub.record_feedback(self._payload([
            {'code': 'brand_new_code', 'detail': 'x'},
            {'code': 'caps_unknown'},
            {'code': ''}]))
        self.assertEqual(out['notices'], 3)
        self.assertEqual(out['unknown_notice_code'], 1)      # brand_new_code
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM hub_notices')['c'], 3)
        # 空 code 归 'other'（_s('') -> None -> 'other'）
        self.assertEqual(self.db.query_one(
            "SELECT COUNT(*) AS c FROM hub_notices WHERE code='other'")['c'], 1)

    def test_非dict条目只计数(self):
        out = self.hub.record_feedback(self._payload(['x', {'code': 'other'}]))
        self.assertEqual(out['notices'], 1)
        self.assertEqual(out['notice_rejected'], 1)

    def test_notices非数组抛valueerror(self):
        with self.assertRaises(ValueError):
            self.hub.record_feedback(self._payload('not-a-list'))

    def test_缺notices视为空(self):
        out = self.hub.record_feedback(self._payload(None))
        self.assertEqual(out['notices'], 0)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM hub_notices')['c'], 0)

    def test_超限截断(self):
        out = self.hub.record_feedback(self._payload(
            [{'code': 'other'}] * (MAX_FEEDBACK_NOTICES + 5)))
        self.assertEqual(out['notices'], MAX_FEEDBACK_NOTICES)
        self.assertEqual(out['truncated'], 5)
        self.assertEqual(out['results_truncated'], 0)      # QA P2-2 拆分计数
        self.assertEqual(out['notices_truncated'], 5)

    def test_截断计数拆分(self):
        """QA P2-2：results 与 notices 同时超限 -> truncated 为和，两个拆分字段各自正确。"""
        p = self._payload([{'code': 'other'}] * (MAX_FEEDBACK_NOTICES + 50))
        p['results'] = [{'outcome': 'ok'}] * (MAX_FEEDBACK_RESULTS + 100)
        out = self.hub.record_feedback(p)
        self.assertEqual(out['truncated'], 150)            # 旧字段语义不变（之和）
        self.assertEqual(out['results_truncated'], 100)
        self.assertEqual(out['notices_truncated'], 50)

    def test_状态码202(self):
        body = json.dumps(self._payload([{'code': 'schema_unsupported', 'detail': 't'}])
                          ).encode('utf-8')
        code, _h, out = self.hub.feedback_response('Bearer ' + TOKEN, body)
        self.assertEqual(code, 202)
        obj = json.loads(out.decode('utf-8'))
        self.assertEqual(obj['notices'], 1)
        self.assertIn('accepted', obj)                        # 既有字段照常

    def test_hub_schema只计数不校验(self):
        """ARCH P2-7：hub_schema 只累加 meta 计数；不校验、不拒绝（§4 红线）。"""
        from app.hub import HUB_SCHEMA_COUNTS_META
        self.assertEqual(self.hub.record_feedback(self._payload(None))['accepted'], 0)
        p = self._payload(None)
        p['hub_schema'] = 1
        self.hub.record_feedback(p)
        p2 = self._payload(None)
        p2['hub_schema'] = 1
        p2['results'] = [{'outcome': 'ok'}]
        self.hub.record_feedback(p2)
        p3 = self._payload(None)
        p3['hub_schema'] = 999          # 未知/更高 schema 也照收，只计数
        self.hub.record_feedback(p3)
        p4 = self._payload(None)
        p4['hub_schema'] = {'x': 1}     # 非标量 -> 'invalid'
        self.hub.record_feedback(p4)
        counts = json.loads(self.db.get_meta(HUB_SCHEMA_COUNTS_META))
        # _payload 默认自带 hub_schema=1（3 次），999 一次，dict 非标量 -> invalid 一次
        self.assertEqual(counts, {'1': 3, '999': 1, 'invalid': 1})

    def test_结果与notices可同行(self):
        sid = add_source(self.db, HLS_URL, 'TVB翡翠台', settings=self.cfg.settings)
        uk = self.db.query_one('SELECT url_key FROM sources WHERE id=?', (sid,))['url_key']
        p = self._payload([{'code': 'caps_unknown'}])
        p['results'] = [{'channel_id': 'TVB翡翠台', 'url_key': uk, 'outcome': 'ok'}]
        out = self.hub.record_feedback(p)
        self.assertEqual((out['accepted'], out['notices']), (1, 1))
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM hub_notices')['c'], 1)

    def test_汇总里可见notices(self):
        self.hub.record_feedback(self._payload(
            [{'code': 'schema_unsupported', 'detail': 'd1'}, {'code': 'weird'}]))
        s = self.hub.feedback_summary()
        self.assertIn('notices', s)
        codes = {x['code']: x['count'] for x in s['notices']['by_code']}
        self.assertEqual(codes, {'schema_unsupported': 1})
        self.assertEqual([x['code'] for x in s['notices']['unknown_code']], ['weird'])
        self.assertEqual(s['notices']['total'], 2)
        self.assertEqual(NOTICE_CODES, ('schema_unsupported', 'caps_unknown', 'other'))


class TestMigrationV8(DatabasePathCase):
    """DDL_V8：`hub_notices` 表 + 索引 + 幂等 + 保留期。"""

    def test_建表与索引(self):
        db = migrated_db(self.path, {})
        self.assertGreaterEqual(SCHEMA_VERSION, 8)      # v8 建表这一事实继续成立
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        cols = [r['name'] for r in db.query('PRAGMA table_info(hub_notices)')]
        self.assertEqual(cols, ['id', 'reported_at', 'client', 'app', 'session',
                                'code', 'detail', 'raw_json'])
        idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('idx_notices_reported_at', idx)
        self.assertIn('idx_notices_code', idx)
        # sources 结构不受 v8/v9 影响；v10 追加 base_score，v11 加 13 列、v13 加 5 列后共 46 列
        self.assertEqual(len(db.query('PRAGMA table_info(sources)')), 46)
        # v7 的表仍在（19 列 + v9 的 7 列 = 26）
        self.assertEqual(len(db.query('PRAGMA table_info(playback_reports)')), 26)
        db.close()

    def test_v7到v8只加表不动数据(self):
        db = Database(self.path)
        for stmt in DDL_V1 + DDL_V2 + DDL_V3 + DDL_V4 + DDL_V6:
            db.conn.execute(stmt)
        from app.schema import _apply_ddl_v5
        _apply_ddl_v5(db.conn)
        for stmt in DDL_V7:
            db.conn.execute(stmt)
        db.conn.execute("INSERT OR REPLACE INTO meta(key,value) "
                        "VALUES ('schema_version','7')")
        db.conn.commit()
        db.execute("INSERT INTO sources(url, url_hash, channel_name, channel_key,"
                   " origin, status, score, first_seen, last_seen)"
                   " VALUES ('http://a/1','h1','n','CCTV1','','active',10,?,?)",
                   (utcnow(), utcnow()))
        db.execute("INSERT INTO playback_reports(reported_at, outcome) VALUES (?,?)",
                   (utcnow(), 'ok'))
        db.migrate({})
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], 1)
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM hub_notices')['c'], 0)
        db.close()

    def test_幂等可重入(self):
        db = migrated_db(self.path, {})
        db.migrate({})
        db.migrate({})
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        db.close()

    def test_cleanup裁剪notices与reports(self):
        import datetime
        db = migrated_db(self.path, {})
        old = (datetime.datetime.now(datetime.timezone.utc)
               - datetime.timedelta(days=200)).strftime('%Y-%m-%dT%H:%M:%SZ')
        for ts in (old, utcnow()):
            db.execute('INSERT INTO hub_notices(reported_at, code) VALUES (?,?)',
                       (ts, 'other'))
            db.execute('INSERT INTO playback_reports(reported_at, outcome) VALUES (?,?)',
                       (ts, 'ok'))
        db.cleanup(retention_days=90)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM hub_notices')['c'], 1)
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)
        db.close()


class TestHubCacheLockVectorAndTransport(unittest.TestCase):
    """覆盖 Deliverable 5（缓存隔离/锁释放/回流定向查询/向量双路径）与 Deliverable 7（静态 ETag/gzip/healthz 日志）。"""

    def setUp(self):
        self.root = make_root()
        self.cfg = Config(self.root)
        self.cfg.settings['http']['host'] = '127.0.0.1'
        self.cfg.settings['http']['port'] = 0
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.reverify_calls = []
        self.hub = Hub(self.cfg, self.db, on_reverify=lambda: self.reverify_calls.append(1))
        self.sid = add_source(self.db, HLS_URL, 'TVB翡翠台', settings=self.cfg.settings)
        self.uk = self.db.query_one('SELECT url_key FROM sources WHERE id=?', (self.sid,))['url_key']

    def tearDown(self):
        self.db.close()
        shutil.rmtree(self.root, ignore_errors=True)

    def test_numeric_boundary_and_legacy_summary_are_strict_json(self):
        for value in (True, False, 1 << 63, -(1 << 63) - 1, 10**400,
                      float('inf'), float('-inf'), float('nan'), 'NaN', 'Infinity'):
            self.assertIsNone(Hub._as_float(value))
            self.assertIsNone(Hub._as_int(value))
        self.assertIsNone(Hub._as_float(str(1 << 63)))
        for value in ((1 << 63) - 1, -(1 << 63)):
            self.assertEqual(Hub._as_int(value), value)
        for bad in (b'NaN', b'Infinity', b'-Infinity'):
            status, _, _ = self.hub.feedback_response('Bearer ' + TOKEN,
                                                       b'{"results":[{"stalls":' + bad + b'}]}')
            self.assertEqual(status, 400)
        self.assertFalse(self.db.query('SELECT id FROM playback_reports'))
        with self.assertRaises(ValueError):
            Hub.encode({'invalid': float('inf')})
        self.hub.record_feedback({'results': [dict(channel_id='TVB翡翠台', url_key=self.uk,
                                                   stalls=1 << 63, play_seconds=True)]})
        row = self.db.query_one('SELECT stalls,play_seconds FROM playback_reports')
        self.assertEqual(row, dict(stalls=None, play_seconds=None))
        self.db.execute('UPDATE playback_reports SET active_seconds=?,freeze_seconds=?,'
                        'freeze_longest_seconds=?,freeze_segments=?,freeze_long_segments=?',
                        (float('inf'),) * 5)
        summary = self.hub.feedback_summary()
        self.assertIsNone(summary['channels'][0]['routes'][0]['freeze']['longest_seconds'])
        self.assertEqual(json.loads(Hub.encode(summary)), summary)
        self.db.execute("INSERT INTO playback_reports(reported_at,outcome,channel_id,url_key,"
                        "active_seconds,freeze_seconds,freeze_longest_seconds) VALUES (?,?,?,?,20,7,7)",
                        (utcnow(), 'ok', 'TVB翡翠台', self.uk))
        valid = self.hub.feedback_summary()['channels'][0]['routes'][0]['freeze']
        self.assertEqual((valid['active_seconds'], valid['freeze_seconds'], valid['longest_seconds']),
                         (20, 7, 7))

    def test_non_string_token_never_authorizes(self):
        for value in (True, 42):
            self.cfg.settings['hub']['feedback_token'] = value
            self.assertEqual(self.hub.token(), '')
            self.assertFalse(self.hub.feedback_authorized('Bearer ' + str(value)))

    def test_shared_display_requires_explicit_alias(self):
        self.cfg.channels.update(channels=['A', 'B', 'C'], aliases={},
                                 epg_names={'A': '共享', 'B': '共享', 'C': '唯一', 'gone': '唯一'})
        self.assertIsNone(self.hub.resolve_channel_id('共享'))
        self.assertEqual(self.hub.alias_table()['唯一'], 'C')
        self.cfg.channels['aliases']['共享'] = 'B'
        self.assertEqual(self.hub.resolve_channel_id('共享'), 'B')

    def test_display_then_converted_lookup_and_explicit_alias_priority(self):
        self.cfg.channels.update(channels=['新闻台', '其他'], t2s_map={'聞': '闻', '臺': '台'},
                                 epg_names={'新闻台': '新闻频道', '其他': '冲突'},
                                 aliases={'冲突': '新闻台'})
        self.assertEqual(self.hub.alias_table()['新闻频道'], '新闻台')
        for name in ('新闻频道', '新聞臺', '新聞频道', '冲突'):
            self.assertEqual(self.hub.resolve_channel_id(name), '新闻台')
        result = self.hub.record_feedback({'results': [{'channel_id': n} for n in
                                                      ('新闻频道', '新聞臺', '新聞频道', '冲突')]})
        self.assertEqual(result['unknown_channel'], 0)
        self.assertEqual(self.hub.feedback_summary()['unknown_channel_ids'], {})
        self.assertEqual(self.db.query('SELECT DISTINCT channel_id FROM playback_reports'),
                         [{'channel_id': '新闻台'}])

    def test_inactive_or_older_feedback_cannot_invalidate_recovery(self):
        verified = '2026-12-16T04:00:00Z'
        event = dict(channel_id='TVB翡翠台', url_key=self.uk, outcome='fail')
        for status in ('blacklisted', 'dead', 'candidate', 'flaky', 'active'):
            self.db.execute('UPDATE sources SET status=?,media_verified_at=?', (status, verified))
            observed = ('2026-12-16T11:59:59.999+08:00' if status == 'active'
                        else '2026-12-16T04:00:01Z')
            result = self.hub.record_feedback({'results': [dict(event, observed_at=observed)]})
            self.assertEqual(result['unknown_url_key'], 0)
            self.assertEqual(self.reverify_calls, [])
            self.assertEqual(self.db.query_one('SELECT media_verified_at FROM sources')
                             ['media_verified_at'], verified)
        from app.builder import OutputBuilder
        builder = OutputBuilder(self.cfg, self.db)
        builder.build()
        before = self.hub.subscription_response('hls-ts')[1]
        self.hub.record_feedback({'results': [
            dict(event, observed_at='2026-12-16T12:00:00+08:00'),
            dict(event, observed_at='2026-12-16T03:59:59Z')]})
        self.assertEqual(self.reverify_calls, [1])
        self.assertIsNone(self.db.query_one('SELECT media_verified_at FROM sources')['media_verified_at'])
        code, headers, _ = self.hub.subscription_response('hls-ts', if_none_match=before['ETag'])
        self.assertEqual(code, 200)
        self.assertGreater(int(headers['X-Hub-Seq']), int(before['X-Hub-Seq']))
        self.assertFalse(builder.build()['changed'])
        self.assertEqual(self.hub.subscription_response('hls-ts', if_none_match=headers['ETag'])[0], 304)

    def test_caps_flood_parsed_and_logged_once_outside_lock_even_on_reload(self):
        caps = ('https://media.example.invalid/?token=hidden,\r\nhidden\x00,'
                + 'x' * 4096 + ',' + 'z,' * 29000 + ',a,b,c,d,e,f,g,h,i,HLS-TS')
        for build in (self.hub.subscription_response, self.hub.build_subscription):
            messages = []

            def log(fmt, *args):
                self.assertFalse(self.cfg.lock._is_owned())
                messages.append(fmt % args)

            def parse(*args, **kwargs):
                self.assertFalse(self.cfg.lock._is_owned())
                return parse_caps(*args, **kwargs)

            with (self.subTest(build=build.__name__), patch('app.hub.log.info', log),
                  patch('app.hub.parse_caps', side_effect=parse) as parsed,
                  patch.object(self.hub, '_cfg_generation', side_effect=range(10))):
                response = build(caps=caps, schema='9' * 1000, client='token=hidden', app='hidden')
                body = response if isinstance(response, dict) else json.loads(response[2])
                self.assertTrue(any(c['routes'] for c in body['channels']))
                parsed.assert_called_once()
                self.assertEqual(len(messages), 1)
                self.assertLess(len(messages[0].encode()), 256)
                self.assertNotRegex(messages[0], r'hidden|https:|token|[\r\n\x00]')

    def test_feedback_and_health_checks_do_not_invalidate_subscription_cache(self):
        with patch.object(self.hub, '_line_rows', wraps=self.hub._line_rows) as read:
            code, hdr, _ = self.hub.subscription_response('hls-ts')
            self.assertEqual(code, 200)
            self.assertEqual(read.call_count, 1)
            etag = hdr['ETag']

            # 同连接回流（ok 与 fail）不得冲掉投递缓存
            self.hub.record_feedback({'results': [
                {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'ok'}]})
            self.hub.record_feedback({'results': [
                {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'fail'}]})
            self.assertEqual(
                self.hub.subscription_response('hls-ts', if_none_match=etag)[0], 304)
            self.assertEqual(read.call_count, 1)

            # 同连接非投递写入 + 跨连接 health_checks / playback_reports 写入也不得失效缓存
            self.db.execute(
                'INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                (self.sid, utcnow()), affects_deliverables=False)
            other = Database(self.db.path)
            try:
                other.execute(
                    'INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                    (self.sid, utcnow()))
                other.execute(
                    "INSERT INTO playback_reports(reported_at, outcome) VALUES (?,'ok')",
                    (utcnow(),))
            finally:
                other.close()
            self.assertEqual(
                self.hub.subscription_response('hls-ts', if_none_match=etag)[0], 304)
            self.assertEqual(read.call_count, 1)

    def test_feedback_clearing_media_verified_at_invalidates_cache_coherently(self):
        """P2-4 回归：失败回流把公开列 media_verified_at 由非空清为 NULL 时必须推进 deliverable_token，
        确保缓存 304 永不与新构建 200 分叉；而 ok 回流或已为 NULL 的重复回流保持零失效。"""
        verified_ts = '2026-10-01T00:00:00Z'
        self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?',
                        (verified_ts, self.sid))
        with patch.object(self.hub, '_line_rows', wraps=self.hub._line_rows) as read:
            code1, hdr1, body1 = self.hub.subscription_response('hls-ts')
            self.assertEqual(code1, 200)
            self.assertEqual(read.call_count, 1)
            payload1 = json.loads(body1.decode('utf-8'))
            route1 = [c for c in payload1['channels'] if c['channel_id'] == 'TVB翡翠台'][0]['routes'][0]
            self.assertEqual(route1['media']['verified_at'], verified_ts)

            # ok 回流不改 media_verified_at -> 零失效、命中 304
            self.hub.record_feedback({'results': [
                {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'ok'}]})
            self.assertEqual(
                self.hub.subscription_response('hls-ts', if_none_match=hdr1['ETag'])[0], 304)
            self.assertEqual(read.call_count, 1)

            # fail 回流把 media_verified_at 由非空清为 NULL -> 缓存失效，不得返回过期 304
            self.hub.record_feedback({'results': [
                {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'fail'}]})
            code2, hdr2, body2 = self.hub.subscription_response(
                'hls-ts', if_none_match=hdr1['ETag'])
            self.assertEqual(code2, 200)
            self.assertNotEqual(hdr2['ETag'], hdr1['ETag'])
            self.assertEqual(read.call_count, 2)
            payload2 = json.loads(body2.decode('utf-8'))
            route2 = [c for c in payload2['channels'] if c['channel_id'] == 'TVB翡翠台'][0]['routes'][0]
            self.assertIsNone(route2.get('media'))

            # 与全新无缓存 Hub 的实时响应逐字节一致
            fresh_code, fresh_hdr, fresh_body = Hub(self.cfg, self.db).subscription_response('hls-ts')
            self.assertEqual(fresh_code, 200)
            self.assertEqual(hdr2['ETag'], fresh_hdr['ETag'])
            self.assertEqual(body2, fresh_body)

            # 再次 fail 回流时 media_verified_at 已为 NULL -> 更新 0 行 -> 零失效、稳态 304
            self.hub.record_feedback({'results': [
                {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'fail'}]})
            self.assertEqual(
                self.hub.subscription_response('hls-ts', if_none_match=hdr2['ETag'])[0], 304)
            self.assertEqual(read.call_count, 2)

    def test_subscription_never_pairs_stale_signed_params_with_rebuilt_url_keys(self):
        """P2-3 回归：subscription_response 释放 cfg.lock 后并发发生 reload + rebuild_url_keys 时，
        必须检测到 config generation 变化并重拍重试，绝不将旧 signed_params 指纹与新 url_key 混配。"""
        signed_url = 'http://198.51.100.41:9901/live/ch.m3u8?custom_sig=abc123'
        self.db.execute('DELETE FROM sources')
        add_source(self.db, signed_url, 'TVB翡翠台', settings=self.cfg.settings)
        schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        old_fp = urlkey.signed_params_fingerprint(self.cfg.settings)
        old_key = urlkey.url_key(signed_url, urlkey.resolve_signed_params(signed_url, self.cfg.settings))

        # 准备新配置：把 custom_sig 加入 signed_url_params
        settings_path = os.path.join(self.root, 'config', 'settings.json')
        with open(settings_path, encoding='utf-8') as f:
            new_st = json.load(f)
        new_st['signed_url_params'] = list(self.cfg.settings['signed_url_params']) + ['custom_sig']
        with open(settings_path, 'w', encoding='utf-8') as f:
            json.dump(new_st, f, ensure_ascii=False, indent=2)

        orig_rows = self.hub._line_rows
        interleaved = [False]
        gen_before = self.cfg.generation

        def interleaved_rows():
            if not interleaved[0]:
                interleaved[0] = True
                # 模拟 Scheduler.tick 在读者释放 cfg.lock 后、读 SQLite 前完成热重载与 url_key 全表重建
                with self.cfg.lock:
                    self.cfg.reload()
                    schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
                    self.cfg.bump_generation()
            return orig_rows()

        with patch.object(self.hub, '_line_rows', interleaved_rows):
            code, hdr, body = self.hub.subscription_response('hls-ts')

        self.assertEqual(code, 200)
        self.assertGreater(self.cfg.generation, gen_before)
        payload = json.loads(body.decode('utf-8'))
        new_fp = urlkey.signed_params_fingerprint(self.cfg.settings)
        new_key = urlkey.url_key(signed_url, urlkey.resolve_signed_params(signed_url, self.cfg.settings))
        self.assertNotEqual(old_fp, new_fp)
        self.assertNotEqual(old_key, new_key)
        # 响应中的 signed_params 与 routes[].url_key 必须同属新代际
        self.assertEqual(payload['signed_params']['fingerprint'], new_fp)
        self.assertIn('custom_sig', payload['signed_params']['global'])
        route = [c for c in payload['channels'] if c['channel_id'] == 'TVB翡翠台'][0]['routes'][0]
        self.assertEqual(route['url_key'], new_key)
        # 缓存未被混代际结果污染：304 与全新 Hub 200 一致
        self.assertEqual(
            self.hub.subscription_response('hls-ts', if_none_match=hdr['ETag'])[0], 304)
        _, fresh_hdr, fresh_body = Hub(self.cfg, self.db).subscription_response('hls-ts')
        self.assertEqual(hdr['ETag'], fresh_hdr['ETag'])
        self.assertEqual(body, fresh_body)

        # 有限重试上限兜底：持续并发代际变化时仍收敛返回一致响应（不死循环）
        calls = [0]

        def always_bump():
            calls[0] += 1
            if calls[0] <= 4:
                self.cfg.bump_generation()
            return orig_rows()

        with patch.object(self.hub, '_line_rows', always_bump):
            c_fb, _h_fb, b_fb = self.hub.subscription_response('hls-ts')
        self.assertEqual(c_fb, 200)
        p_fb = json.loads(b_fb.decode('utf-8'))
        self.assertEqual(p_fb['signed_params']['fingerprint'], new_fp)
        self.assertEqual(
            [c for c in p_fb['channels'] if c['channel_id'] == 'TVB翡翠台'][0]['routes'][0]['url_key'],
            new_key)

    def test_record_feedback_invokes_on_reverify_only_for_known_faulty_events(self):
        self.hub.record_feedback({'results': [
            {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'ok'}]})
        self.assertEqual(self.reverify_calls, [])
        # 未知 url_key 不唤醒
        self.hub.record_feedback({'results': [
            {'channel_id': 'TVB翡翠台', 'url_key': '0' * 40, 'outcome': 'fail'}]})
        self.assertEqual(self.reverify_calls, [])
        # fail / partial / freeze_seconds > 0 均唤醒，且不改 status/score（§4.1）
        before = self.db.query_one('SELECT status, score FROM sources WHERE id=?', (self.sid,))
        for event in ({'outcome': 'fail'}, {'outcome': 'partial'},
                      {'outcome': 'ok', 'freeze_seconds': 8}):
            self.reverify_calls.clear()
            self.hub.record_feedback({'results': [dict(event, url_key=self.uk)]})
            self.assertEqual(len(self.reverify_calls), 1)
        after = self.db.query_one('SELECT status, score FROM sources WHERE id=?', (self.sid,))
        self.assertEqual(dict(before), dict(after))

    def test_subscription_response_releases_cfg_lock_before_db_build(self):
        entered = threading.Event()
        release = threading.Event()
        orig = self.hub._line_rows

        def paused():
            entered.set()
            release.wait(5)
            return orig()

        done = threading.Event()
        errors = []

        def concurrent_reader():
            try:
                self.hub.enabled()
                self.cfg.reload()
            except Exception as e:  # noqa: BLE001
                errors.append(e)
            finally:
                done.set()

        with patch.object(self.hub, '_line_rows', paused):
            t_sub = threading.Thread(target=self.hub.subscription_response, args=('hls-ts',))
            t_sub.start()
            try:
                self.assertTrue(entered.wait(5))
                t_other = threading.Thread(target=concurrent_reader)
                t_other.start()
                self.assertTrue(done.wait(1.0), 'subscription_response 在 DB 查询期间未释放 cfg.lock')
                t_other.join(2)
            finally:
                release.set()
                t_sub.join(5)
        self.assertEqual(errors, [])

    def test_feedback_summary_queries_only_reported_url_keys(self):
        for i in range(5):
            add_source(self.db, 'https://example.invalid/extra-%d.m3u8' % i,
                       'TVB翡翠台', settings=self.cfg.settings)
        sqls = []
        orig = self.db.query

        def spy(sql, params=()):
            sqls.append((sql, params))
            return orig(sql, params)

        self.db.query = spy
        # 空回流表：零次扫描 sources
        self.hub.feedback_summary()
        self.assertFalse(any('FROM sources' in s for s, _ in sqls))

        # 写入 1 条回流后：仅按 WHERE url_key IN (?) 精准查询
        self.hub.record_feedback({'results': [
            {'channel_id': 'TVB翡翠台', 'url_key': self.uk, 'outcome': 'fail'}]})
        sqls.clear()
        self.hub.feedback_summary()
        src_queries = [(s, p) for s, p in sqls if 'FROM sources' in s]
        self.assertEqual(len(src_queries), 1)
        self.assertIn('WHERE url_key IN', src_queries[0][0])
        self.assertEqual(list(src_queries[0][1]), [self.uk])

    def test_vectors_path_data_fallback_and_fail_closed_404(self):
        # 既无 docs/urlkey_vectors.json 也无 data/urlkey_vectors.json -> HTTP 404（fail-closed，绝不动态生成）
        self.assertFalse(os.path.isfile(self.hub.vectors_path()))
        srv = HttpServer(self.cfg, None, self.hub)
        port = srv.httpd.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            url = 'http://127.0.0.1:%d/api/hub/v1/urlkey-vectors' % port
            with self.assertRaises(urllib.error.HTTPError) as caught:
                urllib.request.urlopen(url, timeout=5)
            self.assertEqual(caught.exception.code, 404)

            # data/urlkey_vectors.json 兜底存在 -> 命中并 200 返回
            data_dir = os.path.dirname(self.cfg.db_path)
            data_vec = os.path.join(data_dir, 'urlkey_vectors.json')
            os.makedirs(data_dir, exist_ok=True)
            sample = [{'url': HLS_URL, 'url_key': self.uk}]
            with open(data_vec, 'w', encoding='utf-8') as f:
                json.dump(sample, f)
            self.assertEqual(self.hub.vectors_path(), data_vec)
            with urllib.request.urlopen(url, timeout=5) as r:
                self.assertEqual(r.status, 200)
                self.assertEqual(json.loads(r.read().decode('utf-8')), sample)
        finally:
            srv.shutdown()

    def test_static_etag_304_gzip_and_healthz_debug_log(self):
        import gzip
        from app.status import StatusProvider
        m3u_body = ('#EXTM3U\n#EXTINF:-1,TVB翡翠台\n' + HLS_URL + '\n') * 20
        m3_body = json.dumps({'schema_version': 2, 'channels': [{'key': 'TVB翡翠台'}]})
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), 'w', encoding='utf-8') as f:
            f.write(m3u_body)
        with open(os.path.join(self.cfg.output_dir, 'live.media3.json'), 'w', encoding='utf-8') as f:
            f.write(m3_body)

        class FakeSched:
            last_tick_time = None
            running = {}
            history = []

        sched = FakeSched()
        status = StatusProvider(self.cfg, self.db, sched)
        srv = HttpServer(self.cfg, status, self.hub)
        port = srv.httpd.server_address[1]
        th = threading.Thread(target=srv.serve_forever, daemon=True)
        th.start()
        try:
            base = 'http://127.0.0.1:%d' % port
            # 1) 静态 /live.m3u 与 /live.media3.json ETag + 304
            for path in ('/live.m3u', '/live.media3.json'):
                with urllib.request.urlopen(base + path, timeout=5) as r:
                    self.assertEqual(r.status, 200)
                    etag = r.headers.get('ETag')
                    self.assertTrue(etag and etag.startswith('"'))
                    raw = r.read()
                req304 = urllib.request.Request(base + path, headers={'If-None-Match': etag})
                with self.assertRaises(urllib.error.HTTPError) as caught:
                    urllib.request.urlopen(req304, timeout=5)
                self.assertEqual(caught.exception.code, 304)
                self.assertEqual(caught.exception.read(), b'')
                # gzip 可选压缩
                req_gz = urllib.request.Request(base + path, headers={'Accept-Encoding': 'gzip'})
                with urllib.request.urlopen(req_gz, timeout=5) as rgz:
                    self.assertEqual(rgz.headers.get('Content-Encoding'), 'gzip')
                    self.assertIn('Accept-Encoding', rgz.headers.get('Vary', ''))
                    self.assertEqual(gzip.decompress(rgz.read()), raw)

            # 2) Hub subscription gzip 可选压缩
            sub_url = base + '/api/hub/v1/subscription?caps=hls-ts'
            with urllib.request.urlopen(sub_url, timeout=5) as r_plain:
                self.assertIsNone(r_plain.headers.get('Content-Encoding'))
                plain_bytes = r_plain.read()
            req_sub_gz = urllib.request.Request(sub_url, headers={'Accept-Encoding': 'br, gzip'})
            with urllib.request.urlopen(req_sub_gz, timeout=5) as r_gz:
                self.assertEqual(r_gz.headers.get('Content-Encoding'), 'gzip')
                self.assertEqual(gzip.decompress(r_gz.read()), plain_bytes)

            # 3) /healthz 200 记 DEBUG（不刷 INFO）；503 仍记 INFO
            with self.assertLogs('http', level='DEBUG') as logs_ok:
                with urllib.request.urlopen(base + '/healthz', timeout=5) as r_ok:
                    self.assertEqual(r_ok.status, 200)
            hz_records = [rec for rec in logs_ok.records if '/healthz' in rec.getMessage()]
            self.assertTrue(hz_records)
            self.assertTrue(all(rec.levelname == 'DEBUG' for rec in hz_records))

            import time as _time
            sched.last_tick_time = _time.monotonic() - 999999
            with self.assertLogs('http', level='INFO') as logs_bad:
                with self.assertRaises(urllib.error.HTTPError) as caught:
                    urllib.request.urlopen(base + '/healthz', timeout=5)
                self.assertEqual(caught.exception.code, 503)
            self.assertTrue(any('/healthz' in rec.getMessage() and rec.levelname == 'INFO'
                                for rec in logs_bad.records))
        finally:
            srv.shutdown()


FREEZE_URL = 'http://120.196.235.42:9901/tsfile/live/1006_1.m3u8?key=fixture-auth-eec577e289ee'


CH = 'TVB翡翠台'


GOOD = {'active_seconds': 300.0, 'freeze_seconds': 10.0, 'freeze_segments': 1,
        'freeze_longest_seconds': 10.0, 'picture_progress_events': 120,
        'freeze_long_segments': 0}


class FreezeCase(HubCase):
    def setUp(self):
        super().setUp()
        sid = add_source(self.db, FREEZE_URL, CH)
        self.url_key = self.db.query_one('SELECT url_key FROM sources WHERE id=?', (sid,))['url_key']

    def payload(self, item_extra=None, drop=None):
        r = {'channel_id': CH, 'url_key': self.url_key, 'route': 'hls-ts',
             'outcome': 'ok', 'engine': 'media3', 'first_frame_ms': 1820,
             'stalls': 0, 'stall_seconds': 0.0, 'play_seconds': 600.0,
             'fail_reason': None, 'observed_at': '2026-09-18T20:56:24+08:00'}
        if item_extra:
            r.update(item_extra)
        for k in (drop or ()):
            r.pop(k, None)
        return {'hub_schema': 1, 'client': 'kantv', 'app': '0.2.21', 'session': 's-1',
                'reported_at': '2026-09-18T21:05:14+08:00', 'results': [r]}

    def row(self):
        return self.db.query_one('SELECT * FROM playback_reports')


class TestDdlV9(FreezeCase):
    def test_七列都加到位(self):
        want = {'active_seconds', 'freeze_seconds', 'freeze_segments',
                'freeze_longest_seconds', 'picture_progress_events',
                'freeze_long_segments', 'freeze_contract_ok'}
        have = {r[1] for r in self.db.conn.execute(
            'PRAGMA table_info(playback_reports)')}
        self.assertTrue(want.issubset(have), '缺列: %s' % (want - have))
        self.assertEqual(len(DDL_V9), 7)

    def test_版本号已推进到9(self):
        # v9 建表这一事实继续成立；版本随后续迭代（v10 吞吐表）继续递增
        self.assertGreaterEqual(SCHEMA_VERSION, 9)
        self.assertEqual(self.db.query_one(
            "SELECT value FROM meta WHERE key='schema_version'")['value'], str(SCHEMA_VERSION))

    def test_迁移幂等_重复调用不报错(self):
        # 第一次 migrate 已完成；再跑一次应直接返回（current >= SCHEMA_VERSION）
        self.db.migrate(self.cfg.settings)
        # 再直接跑逐列守卫：列已存在 -> 一条 ALTER 都不执行，不抛异常
        with self.db.transaction() as conn:
            _apply_ddl_v9(conn)
            _apply_ddl_v9(conn)
        self.assertTrue(_column_exists(self.db.conn, 'playback_reports', 'freeze_contract_ok'))

    def test_旧行不受影响_新列为NULL(self):
        # 模拟迁移前写入的历史行（不带任何冻结字段）
        self.hub.record_feedback(self.payload())
        row = self.row()
        for c in FREEZE_FIELDS + ('freeze_long_segments', 'freeze_contract_ok'):
            self.assertIsNone(row[c], '%s 应为 NULL' % c)


class TestFreezeIngest(FreezeCase):
    def test_合规整组落库(self):
        out = self.hub.record_feedback(self.payload(dict(GOOD)))
        self.assertEqual(out['accepted'], 1)
        self.assertEqual(out['freeze_ok'], 1)
        self.assertEqual(out['freeze_violation'], 0)
        self.assertEqual(out['freeze_partial'], 0)
        row = self.row()
        self.assertEqual(row['active_seconds'], 300.0)
        self.assertEqual(row['freeze_seconds'], 10.0)
        self.assertEqual(row['freeze_segments'], 1)
        self.assertEqual(row['freeze_longest_seconds'], 10.0)
        self.assertEqual(row['picture_progress_events'], 120)
        self.assertEqual(row['freeze_long_segments'], 0)
        self.assertEqual(row['freeze_contract_ok'], 1)

    def test_零冻结与未上报必须区分(self):
        # 上报了、且确实 0 冻结 -> contract_ok=1
        self.hub.record_feedback(self.payload(
            {'active_seconds': 600.0, 'freeze_seconds': 0.0, 'freeze_segments': 0,
             'freeze_longest_seconds': 0.0, 'picture_progress_events': 240}))
        self.assertEqual(self.row()['freeze_contract_ok'], 1)
        self.assertEqual(self.row()['freeze_seconds'], 0.0)
        # 完全未上报 -> 全 NULL、contract_ok 为 NULL（**不是 0**）
        self.hub.record_feedback(self.payload())
        rows = self.db.query('SELECT freeze_seconds, freeze_contract_ok '
                             'FROM playback_reports ORDER BY id')
        self.assertIsNone(rows[1]['freeze_seconds'])
        self.assertIsNone(rows[1]['freeze_contract_ok'])

    def test_缺项整组按未上报处理且只计数(self):
        out = self.hub.record_feedback(self.payload({'freeze_seconds': 10.0}))
        self.assertEqual(out['accepted'], 1)          # 绝不 4xx / 绝不丢弃
        self.assertEqual(out['freeze_partial'], 1)
        self.assertEqual(out['freeze_ok'], 0)
        row = self.row()
        self.assertIsNone(row['freeze_seconds'])      # 不做部分采信
        self.assertIsNone(row['freeze_contract_ok'])

    def test_未上报不计数(self):
        out = self.hub.record_feedback(self.payload())
        self.assertEqual((out['freeze_ok'], out['freeze_violation'],
                          out['freeze_partial']), (0, 0, 0))

    def test_五种不变式违反只计数不报错(self):
        bad_cases = {
            '超分母': dict(GOOD, freeze_seconds=400.0, freeze_longest_seconds=10.0),
            '最长超累计': dict(GOOD, freeze_seconds=5.0, freeze_longest_seconds=9.0),
            '段数与最长不同步': dict(GOOD, freeze_segments=0),
            '段数>0但最长<阈值': dict(GOOD, freeze_longest_seconds=3.0),
            '存在负值': dict(GOOD, freeze_seconds=-1.0, freeze_longest_seconds=0.0,
                         freeze_segments=0),
        }
        for name, item in bad_cases.items():
            out = self.hub.record_feedback(self.payload(item))
            self.assertEqual(out['accepted'], 1, name)
            self.assertEqual(out['freeze_violation'], 1, name)
            self.assertEqual(out['freeze_ok'], 0, name)

    def test_非数值字段算违反而非缺项(self):
        out = self.hub.record_feedback(self.payload(dict(GOOD, active_seconds='abc')))
        self.assertEqual(out['freeze_violation'], 1)
        self.assertEqual(out['freeze_partial'], 0)
        self.assertEqual(self.row()['freeze_contract_ok'], 0)

    def test_报表字段可单独出现且不触发缺项(self):
        out = self.hub.record_feedback(self.payload({'freeze_long_segments': 13}))
        self.assertEqual(out['freeze_partial'], 0)
        self.assertEqual(self.row()['freeze_long_segments'], 13)
        self.assertIsNone(self.row()['freeze_contract_ok'])

    def test_报表字段负值被丢弃(self):
        self.hub.record_feedback(self.payload(dict(GOOD, freeze_long_segments=-3)))
        self.assertIsNone(self.row()['freeze_long_segments'])
        self.assertEqual(self.row()['freeze_contract_ok'], 1)   # 不影响主字段判定

    def test_报表字段的_1哨兵等价于键缺席(self):
        """对端 2026-09-18 实现：`freeze_long_segments` 取不到时发 -1。

        契约允许"键缺席"与"-1 哨兵"两种表示，**二者等价、都落 NULL**，
        且**都必须能与"确实没有 ≥45 s 段"（=0）区分开**。
        """
        # ① 键缺席（GOOD 里本身带该键，此处显式去掉）
        absent = {k: v for k, v in GOOD.items() if k != 'freeze_long_segments'}
        self.hub.record_feedback(self.payload(absent))
        # ② -1 哨兵
        self.hub.record_feedback(self.payload(dict(GOOD, freeze_long_segments=-1)))
        # ③ 真的没有长冻结
        self.hub.record_feedback(self.payload(dict(GOOD, freeze_long_segments=0)))
        rows = self.db.query('SELECT freeze_long_segments, freeze_contract_ok '
                             'FROM playback_reports ORDER BY id')
        self.assertIsNone(rows[0]['freeze_long_segments'])     # 缺席 -> NULL
        self.assertIsNone(rows[1]['freeze_long_segments'])     # -1   -> NULL（不是 -1，也不是违反）
        self.assertEqual(rows[2]['freeze_long_segments'], 0)   # 0    -> 0（与"取不到"严格区分）
        for r in rows:
            self.assertEqual(r['freeze_contract_ok'], 1)       # 三者都不影响成组判定

    def test_未知字段仍被忽略且原文留存(self):
        out = self.hub.record_feedback(self.payload(dict(GOOD, freeze_something_new=7)))
        self.assertEqual(out['accepted'], 1)
        self.assertIn('freeze_something_new', self.row()['raw_json'])

    def test_整组齐但阈值边界恰好等于6秒算合规(self):
        self.hub.record_feedback(self.payload(
            dict(GOOD, freeze_seconds=FREEZE_THRESHOLD_SECONDS,
                 freeze_longest_seconds=FREEZE_THRESHOLD_SECONDS)))
        self.assertEqual(self.row()['freeze_contract_ok'], 1)


class TestFreezeSummary(FreezeCase):
    def test_冻结率按已上报记录计算(self):
        self.hub.record_feedback(self.payload(dict(GOOD)))            # 300 / 10
        self.hub.record_feedback(self.payload(
            {'active_seconds': 100.0, 'freeze_seconds': 40.0, 'freeze_segments': 2,
             'freeze_longest_seconds': 25.0, 'picture_progress_events': 40,
             'freeze_long_segments': 1}))
        self.hub.record_feedback(self.payload())                      # 未上报：不得稀释
        s = self.hub.feedback_summary()
        route = s['channels'][0]['routes'][0]
        frz = route['freeze']
        self.assertEqual(frz['reported'], 2)
        self.assertEqual(frz['contract_ok'], 2)
        self.assertEqual(frz['active_seconds'], 400.0)
        self.assertEqual(frz['freeze_seconds'], 50.0)
        self.assertEqual(frz['freeze_ratio'], 0.125)
        self.assertEqual(frz['segments'], 3)
        self.assertEqual(frz['longest_seconds'], 25.0)
        self.assertEqual(frz['long_segments'], 1)
        self.assertEqual(frz['threshold_seconds'], FREEZE_THRESHOLD_SECONDS)
        self.assertEqual(frz['long_threshold_seconds'], FREEZE_REPORT_THRESHOLD_SECONDS)
        self.assertEqual(route['device']['reports'], 3)               # 未上报那条仍在播放统计里
        self.assertEqual(s['totals']['freeze_reported'], 2)
        self.assertEqual(s['totals']['freeze_contract_violation'], 0)

    def test_违反不变式的记录仍计入冻结秒但不计入合规(self):
        self.hub.record_feedback(self.payload(dict(GOOD, freeze_seconds=400.0)))
        s = self.hub.feedback_summary()
        frz = s['channels'][0]['routes'][0]['freeze']
        self.assertEqual(frz['reported'], 1)
        self.assertEqual(frz['contract_ok'], 0)
        self.assertEqual(frz['contract_violation'], 1)
        self.assertEqual(s['totals']['freeze_contract_violation'], 1)

    def test_从未收到冻结字段时聚合为中性值(self):
        self.hub.record_feedback(self.payload())
        frz = self.hub.feedback_summary()['channels'][0]['routes'][0]['freeze']
        self.assertEqual(frz['reported'], 0)
        self.assertEqual(frz['active_seconds'], 0.0)
        self.assertIsNone(frz['freeze_ratio'])       # 分母为 0 -> None，而非 0.0

    def test_旧库无冻结数据时summary不炸(self):
        s = self.hub.feedback_summary()
        self.assertEqual(s['totals']['freeze_reported'], 0)
        self.assertEqual(s['totals']['freeze_seconds'], 0.0)


if __name__ == '__main__':
    unittest.main()
