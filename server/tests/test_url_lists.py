# -*- coding: utf-8 -*-
"""HK MPD 路线（T1+T2）单测：parse_kodiprop / UrlListProvider / DDL_V6 / ingest 透传。

全部离线（零网络）：NetClient 以计数桩替换。
"""
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock
from unittest.mock import patch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import urlkey
from app.builder import OutputBuilder
from app.config import Config
from app.db import Database, utcnow
from app.discovery import (
    CLEARKEY_KEYFORMAT, DASH_CLEARKEY_CAPS, RepoMinerProvider, RepoProvider, SourceDiscovery,
    UrlListProvider,
)
from app.net import NetClient
from app.parser import ChannelParser, Entry, clearkey_kid
from app.schema import DDL_V1, DDL_V2, DDL_V3, DDL_V4, SCHEMA_VERSION, _apply_ddl_v5, _post_migrate_v5
from offline_fixtures import (
    ConfigCase, DRM_PLAYLIST, DatabasePathCase, KEY_B64 as K_B64, KID_B64, RecordingNet,
    ServerCase, insert_source, migrated_db, write_test_config,
)
from tools.renormalize_channels import renormalize


SETTINGS = {
    'signed_url_params': ['expires', 'token', 'sign'],
    'signed_url_params_by_host': {
        'edgeware.tvb.com': ['sig', 'ts', 'c', 'ext_start_limit', 'int_start_limit'],
    },
}

GOOD_KID_B64 = 'VmA7Zfodc4O27w5zua5p+g'
GOOD_KID_HEX = '56603b65fa1d7383b6ef0e73b9ae69fa'
KID2_B64 = 'AAECAwQFBgcICQoLDA0ODw'
KID2_HEX = '000102030405060708090a0b0c0d0e0f'
LICENSE_J = ('{"keys": [{"kty": "oct", "k": "22Q4E0SDl+0TWap5BmJG3Q", '
             '"kid": "%s"}], "type": "temporary"}' % GOOD_KID_B64)
LICENSE_J2 = ('{"keys": [{"kty": "oct", "k": "EREREREREREREREREREREQ", '
              '"kid": "%s"}], "type": "temporary"}' % KID2_B64)

URL_J_1 = ('http://edgeware-live.edgeware.tvb.com/__cl/slocalr43/__c/ott_J_hevc/'
           '__op/cenc_m/__f/index.mpd?sig=aaa&ts=100&c=2')
URL_J_2 = ('http://edgeware-live.edgeware.tvb.com/__cl/slocalr43/__c/ott_J_hevc/'
           '__op/cenc_m/__f/index.mpd?sig=bbb&ts=200&c=2')
URL_C = ('http://edgeware-live.edgeware.tvb.com/__cl/slocalr43/__c/ott_C_hevc/'
         '__op/cenc_m/__f/index.mpd?sig=ccc&ts=100&c=2')

_BAD_LIC = '#KODIPROP:inputstream.adaptive.license_key={bad json'


def _m3u(url, name, license_line):
    """构造一条 m3u 块：EXTINF -> KODIPROP×3 -> URL（URL 在 KODIPROP 之后）。"""
    return ('#EXTM3U\n#EXTINF:-1,%s\n'
            '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
            '#KODIPROP:inputstream.adaptive.license_type=clearkey\n'
            '%s\n%s\n' % (name, license_line, url))


FAKE_M3U = (_m3u(URL_J_1, '翡翠台',
                 '#KODIPROP:inputstream.adaptive.license_key=' + LICENSE_J)
            + _m3u(URL_C, '無線新聞台', _BAD_LIC))


class _StubNet(object):
    """计数桩：记录所有网络调用；返回预置正文。用于断言 enabled=false 时零网络。"""

    def __init__(self, body=b''):
        self.calls = []
        self.body = body

    def fetch(self, url, ua=None, limit=None, timeout=None):
        self.calls.append(('fetch', url))
        return 200, self.body, 'text/plain'

    def fetch_retry(self, url, ua=None, limit=None, timeout=None, retries=None, backoff=None):
        self.calls.append(('fetch_retry', url))
        return self.body


class _FlakyNet(_StubNet):
    """第一次拉取失败，之后返回正文。"""

    def __init__(self, body):
        _StubNet.__init__(self, body)
        self._failed = False

    def fetch_retry(self, url, ua=None, limit=None, timeout=None, retries=None, backoff=None):
        self.calls.append(('fetch_retry', url))
        if not self._failed:
            self._failed = True
            raise OSError('temporary')
        return self.body


# --------------------------- parse_kodiprop / kid_hex ---------------------------
class TestParseKodiprop(unittest.TestCase):
    def test_binds_kodiprop_to_following_url(self):
        """KODIPROP 在 URL 前：正确绑定到其下方 URL；raw license_key 原样保留。"""
        p = ChannelParser.parse_kodiprop(FAKE_M3U)
        self.assertIn(URL_J_1, p)
        self.assertEqual(p[URL_J_1]['manifest_type'], 'mpd')
        self.assertEqual(p[URL_J_1]['license_type'], 'clearkey')
        self.assertEqual(p[URL_J_1]['license_key'], LICENSE_J)     # 原始字符串原样
        self.assertEqual(p[URL_J_1]['license_key_obj']['keys'][0]['kid'], GOOD_KID_B64)

    def test_no_cross_entry_contamination(self):
        """多条目不串味：坏 JSON 条目自身的 obj 为 None，且不污染上一条。"""
        p = ChannelParser.parse_kodiprop(FAKE_M3U)
        self.assertIn(URL_C, p)
        self.assertEqual(p[URL_C]['manifest_type'], 'mpd')
        self.assertIsNone(p[URL_C]['license_key_obj'])
        # 上一条完好
        self.assertIsNotNone(p[URL_J_1]['license_key_obj'])

    def test_properties_before_extinf_survive_after_consumed_urls(self):
        prop = '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
        text = '#EXTINF:-1,plain\nplain\n' + prop + '#EXTINF:-1,A\na\n' + prop + '#EXTINF:-1,B\nb\n'
        found = ChannelParser.parse_kodiprop(text)
        self.assertEqual({url: v['manifest_type'] for url, v in found.items()}, {'a': 'mpd', 'b': 'mpd'})

    def test_extinf_discards_properties_of_a_missing_or_commented_url(self):
        for skipped in ('', '#http://h/skipped.mpd'):
            text = ('#EXTINF:-1,A\n#KODIPROP:inputstream.adaptive.license_key={}\n'
                    + skipped + '\n#EXTINF:-1,B\nhttp://h/next.mpd')
            self.assertEqual(ChannelParser.parse_kodiprop(text), {})

    def test_prefix_after_skipped_entry(self):
        prefix = '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
        old = '#KODIPROP:inputstream.adaptive.license_key={}\n'
        for skipped in ('\n', old + '\n', old + '#http://h/skipped.mpd\n'):
            text = '#EXTINF:-1,A\n' + skipped + prefix + '#EXTINF:-1,B\nb\n'
            found = ChannelParser.parse_kodiprop(text)
            self.assertEqual(list(found), ['b'])
            self.assertEqual(found['b']['manifest_type'], 'mpd')
            self.assertIsNone(found['b']['license_key'])

    def test_unseparated_properties_stay_with_skipped_entry(self):
        prop = '#KODIPROP:inputstream.adaptive.license_key={}\n'
        for entry in (prop + '#EXTINF:-1,A\n', '#EXTINF:-1,A\n' + prop):
            self.assertEqual(ChannelParser.parse_kodiprop(entry + '#EXTINF:-1,B\nb\n'), {})

    def test_blank_lines_preserve_properties_within_one_entry(self):
        prop = '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
        for entry in (prop + '\n#EXTINF:-1,A\n', '#EXTINF:-1,A\n' + prop + '\n'):
            found = ChannelParser.parse_kodiprop(entry + 'a\n')
            self.assertEqual(found['a']['manifest_type'], 'mpd')

    def test_bad_json_no_raise(self):
        text = ('#EXTM3U\n#EXTINF:-1,x\n'
                '#KODIPROP:inputstream.adaptive.license_key={oops\nhttp://h/x.mpd\n')
        p = ChannelParser.parse_kodiprop(text)
        self.assertIn('http://h/x.mpd', p)
        self.assertIsNone(p['http://h/x.mpd']['license_key_obj'])

    def test_url_without_kodiprop_absent(self):
        p = ChannelParser.parse_kodiprop('#EXTM3U\n#EXTINF:-1,x\nhttp://h/plain.m3u8\n')
        self.assertEqual(p, {})

    def test_kid_hex_variants(self):
        self.assertEqual(ChannelParser.kid_hex(GOOD_KID_B64), GOOD_KID_HEX)
        self.assertEqual(ChannelParser.kid_hex(KID2_B64), KID2_HEX)
        self.assertEqual(ChannelParser.kid_hex('c1ce80ff-bae2-0972-c279-64491e9fc2c6'),
                         'c1ce80ffbae20972c27964491e9fc2c6')
        self.assertEqual(ChannelParser.kid_hex('c1ce80ffbae20972c27964491e9fc2c6'),
                         'c1ce80ffbae20972c27964491e9fc2c6')
        self.assertEqual(ChannelParser.kid_hex(''), '')
        self.assertEqual(ChannelParser.kid_hex('not-a-kid'), '')


# --------------------------- UrlListProvider ---------------------------
class UrlListCase(ConfigCase):
    def setUp(self):
        super().setUp()
        from app import discovery
        for cache in (discovery._URL_LIST_LAST_FETCH, discovery._URL_LIST_FAILURES):
            cache.clear()
            self.addCleanup(cache.clear)


class TestUrlListProvider(UrlListCase):
    def _lists(self, lst):
        self.cfg.url_lists['lists'] = lst

    def test_disabled_zero_network(self):
        """★ enabled=false -> collect() 零网络调用。"""
        net = _StubNet(FAKE_M3U.encode())
        self._lists([{'id': 'x', 'url': 'http://list/x.m3u', 'enabled': False}])
        self.assertEqual(UrlListProvider(self.cfg, net).collect(), [])
        self.assertEqual(net.calls, [])

    def test_invalid_key_collection_does_not_stop_subsequent_entries(self):
        text = FAKE_M3U.replace(LICENSE_J, '{"keys":{"bad":1}}')
        entries = UrlListProvider(self.cfg, None)._entries({}, text)
        by_url = {e['url']: e for e in entries}
        self.assertNotIn('kid', by_url[URL_J_1])
        self.assertNotIn('drm_key', by_url[URL_J_1])
        self.assertIn(URL_C, by_url)

    def test_jwk_requires_oct(self):
        pair = {'k': GOOD_KID_B64, 'kid': KID2_B64}
        self.assertEqual(clearkey_kid({'keys': [dict(pair, kty='oct')]}), KID2_HEX)
        for jwk in (pair, dict(pair, kty='RSA'), dict(pair, kty='OCT')):
            self.assertFalse(clearkey_kid({'keys': [jwk]}))

    def test_clearkey_requires_both_128_bit_values(self):
        provider = UrlListProvider(self.cfg, None)
        jwk = {'kty': 'oct', 'k': GOOD_KID_B64 + '==', 'kid': KID2_B64}
        flat = {'k': GOOD_KID_HEX, 'kid': KID2_HEX.upper()}
        for obj in ({}, {'keys': []}, {'keys': [None]}, {'kid': KID2_HEX}, dict(flat, k='x'*32),
                    *({'keys': [dict(jwk, **{field: value})]} for field in ('k', 'kid')
                      for value in (None, [], 'AAAA', KID2_B64 + '!!!!'))):
            with self.subTest(obj=obj):
                entries = provider._entries({}, FAKE_M3U.replace(LICENSE_J, json.dumps(obj)))
                self.assertNotIn('drm_key', next(e for e in entries if e['url'] == URL_J_1))
        for obj in (flat, {'keys': [jwk]}, {'keys': [dict(jwk, k=GOOD_KID_B64.replace('+', '-'))]}):
            raw = json.dumps(obj)
            entries = provider._entries({}, FAKE_M3U.replace(LICENSE_J, raw))
            good = next(e for e in entries if e['url'] == URL_J_1)
            self.assertEqual((good['kid'], good['drm_key']), (KID2_HEX, raw))

    def test_parse_failure_uses_backoff_and_does_not_advance_success_time(self):
        from app import discovery
        self._lists([dict(id=k, enabled=True, url='http://list/'+k, refresh_minutes=60)
                     for k in ('bad', 'good')])
        provider = UrlListProvider(self.cfg, _StubNet(FAKE_M3U.encode()))
        with mock.patch.object(provider, '_entries', side_effect=[ValueError(), [{'name': 'ok'}]]):
            self.assertEqual(provider.collect(), [('urllist:good', [{'name': 'ok'}])])
        self.assertEqual(set(discovery._URL_LIST_LAST_FETCH), {'good'})
        self.assertEqual(set(discovery._URL_LIST_FAILURES), {'bad'})

    def test_enabled_maps_drm_fields(self):
        net = _StubNet(FAKE_M3U.encode())
        self._lists([{'id': 'x', 'url': 'http://list/x.m3u', 'enabled': True}])
        out = UrlListProvider(self.cfg, net).collect()
        self.assertEqual(len(out), 1)
        origin, entries = out[0]
        self.assertEqual(origin, 'urllist:x')
        by_url = {e['url']: e for e in entries}
        good = by_url[URL_J_1]
        self.assertEqual(good['container'], 'dash')
        self.assertEqual(good['drm'], 'clearkey')
        self.assertEqual(good['encryption'], 'cenc')
        self.assertEqual(good['keyformat'], CLEARKEY_KEYFORMAT)
        self.assertEqual(good['kid'], GOOD_KID_HEX)
        self.assertEqual(good['drm_key'], LICENSE_J)
        self.assertEqual(json.loads(good['caps_required']), DASH_CLEARKEY_CAPS)
        bad = by_url[URL_C]
        self.assertEqual(bad['container'], 'dash')          # container 非 DRM 信息，保留
        for k in ('drm', 'kid', 'drm_key', 'caps_required'):
            self.assertNotIn(k, bad)                         # 坏 JSON -> 不带 DRM 字段

    def test_txt_and_auto_formats_parse_tvbox_txt_lists(self):
        """UrlListProvider 支持 format='txt' 及 format='auto'（含非 .txt 扩展名）的 TXT 直播源。"""
        txt_body = (
            "央视,#genre#\n"
            "CCTV1,http://example.com/cctv1.m3u8\n"
            "港澳台,#genre#\n"
            "翡翠台,http://example.com/jade.m3u8\n"
        )
        net = _StubNet(txt_body.encode('utf-8'))
        self._lists([
            {'id': 'txt-explicit', 'url': 'http://list/tv.png', 'format': 'txt', 'enabled': True},
            {'id': 'txt-auto', 'url': 'http://list/zb', 'format': 'auto', 'enabled': True},
        ])
        out = UrlListProvider(self.cfg, net).collect()
        self.assertEqual(len(out), 2)
        for origin, entries in out:
            self.assertIn(origin, ('urllist:txt-explicit', 'urllist:txt-auto'))
            by_url = {e['url']: e for e in entries}
            self.assertEqual(by_url['http://example.com/cctv1.m3u8']['channel_key'], 'CCTV1')
            self.assertEqual(by_url['http://example.com/jade.m3u8']['channel_key'], 'TVB翡翠台')

    def test_auto_format_keeps_headerless_m3u_and_kodiprop(self):
        """format='auto' 时，缺少 #EXTM3U 文件头且无扩展名的 M3U 仍保留条目及 KODIPROP DRM 字段。"""
        headerless_m3u = '\n'.join(
            line for line in FAKE_M3U.splitlines() if not line.strip().startswith('#EXTM3U')
        )
        entries = UrlListProvider(self.cfg, None)._entries(
            {'id': 'no-header', 'url': 'http://list/feed', 'format': 'auto'},
            headerless_m3u,
        )
        by_url = {e['url']: e for e in entries}
        self.assertIn(URL_J_1, by_url)
        self.assertEqual(by_url[URL_J_1]['container'], 'dash')
        self.assertEqual(by_url[URL_J_1]['drm'], 'clearkey')
        self.assertEqual(by_url[URL_J_1]['kid'], GOOD_KID_HEX)

    def test_failed_fetch_does_not_start_refresh_window(self):
        """一次拉取失败走短退避（300s），不占掉 360m refresh_minutes，退避到期后即重试成功。"""
        net = _FlakyNet(FAKE_M3U.encode())
        self._lists([{'id': 'x', 'url': 'http://list/x.m3u', 'enabled': True,
                      'refresh_minutes': 360}])
        mono = [1000.0]
        with mock.patch('app.discovery.time.monotonic', side_effect=lambda: mono[0]):
            prov = UrlListProvider(self.cfg, net)
            self.assertEqual(prov.collect(), [])
            # 失败后进入 300s 退避：不再每秒空转，也不会占掉 360m 刷新窗口
            self.assertEqual(prov.next_due_seconds(), 300.0)
            self.assertFalse(prov.has_due_lists())
            mono[0] = 1001.0
            self.assertEqual(prov.collect(), [])
            self.assertEqual(len(net.calls), 1)
            # 300s 退避到期（远早于 360 分钟）立即重试成功，随后进入正常 360m 窗口
            mono[0] = 1300.0
            self.assertTrue(prov.has_due_lists())
            out = prov.collect()
            self.assertEqual(len(net.calls), 2)
            self.assertEqual(len(out), 1)
            self.assertEqual(prov.next_due_seconds(), 360.0 * 60.0)

    def test_successful_fetch_still_honors_refresh_window(self):
        net = _StubNet(FAKE_M3U.encode())
        self._lists([{'id': 'x', 'url': 'http://list/x.m3u', 'enabled': True,
                      'refresh_minutes': 360}])
        self.assertEqual(len(UrlListProvider(self.cfg, net).collect()), 1)
        self.assertEqual(UrlListProvider(self.cfg, net).collect(), [])
        self.assertEqual(len(net.calls), 1)

    def test_failed_list_exponential_backoff_and_run_url_lists_due_only_filtering(self):
        """P2-1 回归：失败清单按条目指数退避（封顶 3600s），且 run_url_lists 仅拉配置了 refresh_minutes 的到期清单。"""
        class _SelectiveNet(_StubNet):
            def fetch_retry(self, url, ua=None, limit=None, timeout=None, retries=None, backoff=None):
                self.calls.append(('fetch_retry', url))
                if 'bad.m3u' in url:
                    raise OSError('upstream timeout')
                return self.body

        net = _SelectiveNet(FAKE_M3U.encode())
        db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.addCleanup(db.close)
        self._lists([
            {'id': 'bad', 'url': 'http://list/bad.m3u', 'enabled': True, 'refresh_minutes': 10},
            {'id': 'fresh', 'url': 'http://list/fresh.m3u', 'enabled': True, 'refresh_minutes': 720},
            {'id': 'plain', 'url': 'http://list/plain.m3u', 'enabled': True},
        ])
        from app import discovery
        mono = [2000.0]
        # 预置 fresh 刚刚拉取过（未到期）
        discovery._URL_LIST_LAST_FETCH['fresh'] = mono[0]
        disc = SourceDiscovery(self.cfg, db, net)
        with mock.patch('app.discovery.time.monotonic', side_effect=lambda: mono[0]):
            expected_delays = [300.0, 600.0, 1200.0, 2400.0, 3600.0, 3600.0]
            for idx, expected in enumerate(expected_delays, 1):
                self.assertTrue(disc.has_due_url_lists())
                disc.run_url_lists()
                # 只拉了 bad，未碰无 refresh_minutes 的 plain，也未碰未到期的 fresh
                fetched_urls = [u for _, u in net.calls]
                self.assertEqual(fetched_urls, ['http://list/bad.m3u'] * idx)
                self.assertFalse(disc.has_due_url_lists())
                self.assertEqual(disc.next_url_list_wait(), expected)
                # 退避期内再次调用不发起任何网络请求
                mono[0] += expected - 1.0
                self.assertFalse(disc.has_due_url_lists())
                disc.run_url_lists()
                self.assertEqual(len(net.calls), idx)
                # 推进到退避窗口结束
                mono[0] += 1.0
            # 退避期内跑完整 discovery._ingest_url_lists(scheduled_only=False) 仍会拉取普通 plain 清单，但不碰退避中的 bad
            disc.run_url_lists()  # 再记一次失败（进入 3600s 退避）
            before_full = len(net.calls)
            mono[0] += 10.0
            disc._ingest_url_lists(scheduled_only=False)
            new_urls = [u for _, u in net.calls[before_full:]]
            self.assertIn('http://list/plain.m3u', new_urls)
            self.assertNotIn('http://list/bad.m3u', new_urls)


# --------------------------- ingest 透传 + 签名轮换刷新 ---------------------------
class TestIngestDrmPassthrough(UrlListCase):
    def setUp(self):
        super().setUp()
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.addCleanup(self.db.close)
        self.net = _StubNet(FAKE_M3U.encode())
        self.disc = SourceDiscovery(self.cfg, self.db, self.net)
        self.cfg.url_lists['lists'] = [{'id': 'x', 'url': 'http://list/x.m3u',
                                        'enabled': True}]

    def _collect_ingest(self, m3u):
        self.net.body = m3u.encode()
        res = (0, 0, 0)
        for origin, entries in UrlListProvider(self.cfg, self.net).collect():
            res = self.disc.ingest(entries, origin)
        return res

    def test_good_and_bad_rows(self):
        self._collect_ingest(FAKE_M3U)
        good = self.db.query_one('SELECT * FROM sources WHERE url=?', (URL_J_1,))
        self.assertIsNotNone(good)
        self.assertEqual(good['container'], 'dash')
        self.assertEqual(good['drm'], 'clearkey')
        self.assertEqual(good['encryption'], 'cenc')
        self.assertEqual(good['keyformat'], CLEARKEY_KEYFORMAT)
        self.assertEqual(good['kid'], GOOD_KID_HEX)
        self.assertEqual(good['drm_key'], LICENSE_J)
        self.assertEqual(json.loads(good['caps_required']), DASH_CLEARKEY_CAPS)
        bad = self.db.query_one('SELECT * FROM sources WHERE url=?', (URL_C,))
        self.assertIsNotNone(bad)
        self.assertEqual(bad['container'], 'dash')
        self.assertIsNone(bad['drm'])
        self.assertIsNone(bad['kid'])
        self.assertIsNone(bad['drm_key'])

    def test_signature_rotation_refreshes_url_kid_drm_key(self):
        """AC（§4.3）：仅签名不同 -> 不新增行，url / drm_key / kid 同源刷新。"""
        self._collect_ingest(FAKE_M3U)
        before = self.db.query_one('SELECT COUNT(*) c FROM sources')['c']
        m3u2 = (_m3u(URL_J_2, '翡翠台',
                     '#KODIPROP:inputstream.adaptive.license_key=' + LICENSE_J2)
                + _m3u(URL_C, '無線新聞台', _BAD_LIC))
        n, d, _b = self._collect_ingest(m3u2)
        self.assertEqual(n, 0)
        self.assertEqual(d, 2)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], before)
        row = self.db.query_one('SELECT url, drm_key, kid FROM sources WHERE channel_name=?',
                                ('翡翠台',))
        self.assertEqual(row['url'], URL_J_2)         # 签名刷新
        self.assertEqual(row['drm_key'], LICENSE_J2)  # 密钥同源刷新
        self.assertEqual(row['kid'], KID2_HEX)        # kid 同步


# --------------------------- DDL_V6 ---------------------------
def _make_v5(db, settings):
    for stmt in DDL_V1 + DDL_V2 + DDL_V3 + DDL_V4:
        db.conn.execute(stmt)
    _apply_ddl_v5(db.conn)
    _post_migrate_v5(db.conn, settings)
    db.conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('schema_version','5')")
    db.conn.commit()


class TestDdlV6(DatabasePathCase):
    def test_v5_to_v6_adds_drm_key_null_and_idempotent(self):
        db = Database(self.path)
        _make_v5(db, SETTINGS)
        self.assertEqual(len(db.query('PRAGMA table_info(sources)')), 26)
        now = utcnow()
        db.execute('INSERT INTO sources(url, url_hash, url_key, channel_name, channel_key,'
                   ' origin, status, score, first_seen, last_seen)'
                   " VALUES ('http://a/1.m3u8','h1','k1','n','CCTV1','t','active',10,?,?)",
                   (now, now))
        db.migrate(SETTINGS)                       # v5 -> v6（migrate 直跑到当前版本，v10 会再追加 base_score）
        cols = [r['name'] for r in db.query('PRAGMA table_info(sources)')]
        self.assertEqual(len(cols), 46)
        self.assertIn('drm_key', cols)
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))  # v9（含 v7/v8/v9）
        self.assertEqual(db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)   # 行数不变
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) c FROM sources WHERE drm_key IS NULL')['c'], 1)        # 全 NULL
        db.migrate(SETTINGS)                       # 幂等
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(len(db.query('PRAGMA table_info(sources)')), 46)
        db.close()


class TestIngestBatch(ServerCase):
    """P0-4（discovery 侧）：批量入库语义保持。"""

    def setUp(self):
        super().setUp()
        self.disc = SourceDiscovery(self.cfg, self.db, NetClient(self.cfg))

    @staticmethod
    def _entry(url, key='CCTV1'):
        return {'url': url, 'name': key, 'channel_key': key, 'status': 'candidate',
                'av': None, 'origin': 'seed', 'score': 10}

    def test_counts_dedup_and_blacklist(self):
        entries = [self._entry('http://a.example/1.m3u8'),
                   self._entry('http://a.example/1.m3u8'),          # 同批重复
                   self._entry('http://39.134.99.99/iptv/CCTV1.m3u8')]  # 黑名单网关
        new, dup, blocked = self.disc.ingest(entries, 'seed')
        self.assertEqual(new, 2)                    # 含黑名单（入库但 status=blacklisted）
        self.assertEqual(blocked, 1)
        rows = self.db.query('SELECT url, status FROM sources ORDER BY id')
        self.assertEqual(len(rows), 2)
        self.assertEqual([r for r in rows if r['status'] == 'blacklisted'][0]['url'],
                         'http://39.134.99.99/iptv/CCTV1.m3u8')

    def test_reingest_refreshes_last_seen(self):
        self.disc.ingest([self._entry('http://a.example/1.m3u8')], 'seed')
        time.sleep(1.1)
        new, dup, _ = self.disc.ingest([self._entry('http://a.example/1.m3u8')], 'seed')
        self.assertEqual((new, dup), (0, 1))
        row = self.db.query_one('SELECT first_seen, last_seen FROM sources')
        self.assertGreater(row['last_seen'], row['first_seen'])

    def test_entry_namedtuple_path(self):
        new, _, _ = self.disc.ingest(
            [Entry('CCTV2', '央视', 'http://b.example/2.m3u8', None)], 'repo:x@main')
        self.assertEqual(new, 1)
        row = self.db.query_one("SELECT channel_key FROM sources WHERE url LIKE '%b.example%'")
        self.assertEqual(row['channel_key'], 'CCTV2')     # 频道归一化生效

    def test_chunked_query_over_500(self):
        big = [self._entry('http://c.example/%d.m3u8' % i) for i in range(1200)]
        new, _, _ = self.disc.ingest(big, 'seed')
        self.assertEqual(new, 1200)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1200)


class RepositoryCase(ConfigCase):
    def setUp(self):
        super().setUp()
        self.db = migrated_db(os.path.join(self.tmp, 't.db'))
        self.addCleanup(self.db.close)

    def add_repo(self, name):
        self.db.execute(
            "INSERT OR IGNORE INTO repos(repo, branch, path, channel, enabled, note)"
            " VALUES (?,'main','live.m3u','jsdelivr',1,'')", (name,))


class TestRenormalize(RepositoryCase):
    """存量源重归一化：认领 / 跳过 / 幂等 / dry-run 不写库。"""

    def setUp(self):
        super().setUp()
        self.parser = ChannelParser(self.cfg)

    def _insert(self, name, url):
        stamp = '2026-09-08T00:00:00Z'
        insert_source(self.db, url, '', url_hash=urlkey.url_hash(url), channel_name=name,
                      score=10.0, first_seen=stamp, last_seen=stamp)

    def test_claim_and_skip(self):
        self._insert('第一财经频道', 'http://a.example/1.m3u8')
        self._insert('TVBS欢乐台', 'http://a.example/2.m3u8')
        self._insert('猫和老鼠', 'http://a.example/3.m3u8')
        scanned, n, _ = renormalize(self.db, self.parser)
        self.assertEqual(scanned, 3)
        self.assertEqual(n, 2)
        rows = {r['channel_name']: r['channel_key'] for r in self.db.query(
            'SELECT channel_name, channel_key FROM sources')}
        self.assertEqual(rows['第一财经频道'], '第一财经')
        self.assertEqual(rows['TVBS欢乐台'], 'TVBS')
        self.assertEqual(rows['猫和老鼠'], '')

    def test_idempotent_and_dry_run(self):
        self._insert('第一财经频道', 'http://a.example/1.m3u8')
        renormalize(self.db, self.parser)
        _scanned, n2, _ = renormalize(self.db, self.parser)
        self.assertEqual(n2, 0)          # 第二次无可认领（幂等）
        self._insert('TVBS欢乐台', 'http://a.example/2.m3u8')
        _s, n3, _ = renormalize(self.db, self.parser, dry_run=True)
        self.assertEqual(n3, 1)          # dry-run 仍可统计
        row = self.db.query_one(
            "SELECT channel_key FROM sources WHERE channel_name='TVBS欢乐台'")
        self.assertEqual(row['channel_key'], '')  # dry-run 未写库


class FakeMinerNet(object):
    """离线假网络：按 URL 返回预置字节或抛异常。"""

    def __init__(self, bodies):
        self.bodies = bodies

    def jsdelivr_url(self, repo, branch, path):
        return 'https://cdn.jsdelivr.net/gh/%s@%s/%s' % (repo, branch, path)

    def ghproxy_url(self, repo, branch, path):
        return 'https://gh-proxy.com/https://raw.githubusercontent.com/%s/%s/%s' % (
            repo, branch, path)

    def fetch(self, url, ua=None, limit=None, timeout=None):
        v = self.bodies[url]
        if isinstance(v, Exception):
            raise v
        return (200, v, 'text/plain')   # 与 NetClient.fetch 三元组契约一致

    def fetch_retry(self, url, **_kw):
        return self.fetch(url)[1]   # 与 NetClient.fetch_retry 契约一致：返回 body bytes


README = """
# Hub 仓库
- 直链A: https://raw.githubusercontent.com/newa/repo/main/live.m3u
- 直链B: https://cdn.jsdelivr.net/gh/newb/repo@master/tv/iptv.m3u
- 自引用: https://raw.githubusercontent.com/hub/repo/main/self.m3u
- 已知仓: https://raw.githubusercontent.com/hub/repo/main/live.m3u
- 直链A重复: https://raw.githubusercontent.com/newa/repo/main/live.m3u
"""


HOME_README = """
# Hub2 仓库
- 主页推荐: [YueChan](https://github.com/newc/repo)
- blob 形态: https://github.com/newd/repo/blob/main/live.m3u
- 镜像直链: https://testingcf.jsdelivr.net/gh/newe/repo@main/itvlist.m3u
- 自身主页: https://github.com/hub/repo
- 尾随斜杠(不认): https://github.com/newf/repo/
- 主页重复: https://github.com/newc/repo
"""


HOME_LIST_JSON = ('{"type":"gh","name":"newc/repo","files":['
                  '{"type":"file","name":"IPTV.m3u","size":100},'
                  '{"type":"file","name":"README.md","size":10},'
                  '{"type":"file","name":"GNTV.m3u","size":50},'
                  '{"type":"file","name":"Global.m3u","size":50},'
                  '{"type":"file","name":"Radio.m3u","size":50}'
                  ']}').encode('utf-8')


M3U_OK = ('#EXTM3U\n#EXTINF:-1,CCTV1\nhttp://a.example/1.m3u8\n'
          '#EXTINF:-1,CCTV2\nhttp://a.example/2.m3u8\n'
          '#EXTINF:-1,CCTV3\nhttp://a.example/3.m3u8\n')


class TestRepoProviderContract(RepositoryCase):
    """通道契约：collect 返回 [(origin, entries)]，单仓失败不中断。"""

    def setUp(self):
        super().setUp()
        self.net = FakeMinerNet({
            'https://cdn.jsdelivr.net/gh/ok/repo@main/live.m3u':
                M3U_OK.encode('utf-8'),
        })
        self.add_repo('ok/repo')
        self.add_repo('dead/repo')

    def test_collect_groups_and_error_isolation(self):
        prov = RepoProvider(self.cfg, self.db, self.net)
        groups = prov.collect()
        self.assertEqual(len(groups), 1)
        origin, entries = groups[0]
        self.assertEqual(origin, 'jsdelivr:ok/repo@main')
        self.assertEqual(len(entries), 3)
        dead = self.db.query_one("SELECT * FROM repos WHERE repo='dead/repo'")
        self.assertIsNotNone(dead['last_fetch'])
        self.assertIsNone(dead['last_ok'])
        ok = self.db.query_one("SELECT * FROM repos WHERE repo='ok/repo'")
        self.assertIsNotNone(ok['last_ok'])

    def test_parallel_fetch_and_jsdelivr_fallback_warning_level(self):
        """RepoProvider 并发拉取仓库，jsDelivr 失败切 ghproxy 成功时仅记 WARNING（非 ERROR）。"""
        import threading
        self.db.execute('DELETE FROM repos')
        for name in ('p1/repo', 'p2/repo', 'fb/repo'):
            self.db.execute(
                "INSERT INTO repos(repo, branch, path, channel, enabled, note)"
                " VALUES (?,'main','live.m3u','jsdelivr',1,'')", (name,))
        self.cfg.settings['limits']['net_concurrency'] = 4
        barrier = threading.Barrier(2, timeout=3.0)

        class ParallelFallbackNet(FakeMinerNet):
            def fetch(self, url, ua=None, limit=None, timeout=None):
                if 'p1/repo' in url or 'p2/repo' in url:
                    barrier.wait()   # 串行执行必然超时，通过即证明真实并发
                    return (200, M3U_OK.encode('utf-8'), 'text/plain')
                if 'cdn.jsdelivr.net' in url and 'fb/repo' in url:
                    raise OSError('jsdelivr timeout')
                if 'gh-proxy.com' in url and 'fb/repo' in url:
                    return (200, M3U_OK.encode('utf-8'), 'text/plain')
                raise OSError('unexpected: ' + url)

        prov = RepoProvider(self.cfg, self.db, ParallelFallbackNet({}))
        with self.assertLogs('discovery', level='WARNING') as logs:
            groups = prov.collect()
        origins = {o for o, _ in groups}
        self.assertEqual(origins, {'jsdelivr:p1/repo@main', 'jsdelivr:p2/repo@main',
                                   'jsdelivr:fb/repo@main'})
        fb_records = [r for r in logs.records if 'fb/repo' in r.getMessage()]
        self.assertTrue(fb_records)
        self.assertTrue(all(r.levelname == 'WARNING' for r in fb_records))


class TestRepoMiner(RepositoryCase):
    """挖矿：提取/过滤/校验/限量入库。"""

    def setUp(self):
        super().setUp()
        self.cfg.settings['discovery']['miner_enabled'] = True
        self.net = FakeMinerNet({
            'https://cdn.jsdelivr.net/gh/hub/repo@main/README.md':
                README.encode('utf-8'),
            'https://cdn.jsdelivr.net/gh/newa/repo@main/live.m3u':
                M3U_OK.encode('utf-8'),
            'https://cdn.jsdelivr.net/gh/newb/repo@master/tv/iptv.m3u':
                RuntimeError('404'),
        })
        self.add_repo('hub/repo')

    def test_extract_candidates_filters_self_and_known(self):
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        known = {('hub/repo', 'main', 'live.m3u')}
        cands = miner.extract_candidates(README, 'hub/repo', 'main', known)
        self.assertEqual(cands, [('newa/repo', 'main', 'live.m3u'),
                                 ('newb/repo', 'master', 'tv/iptv.m3u')])

    def test_collect_validates_and_limits(self):
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        with patch.object(self.db, 'query', wraps=self.db.query) as query:
            added = miner.collect()
        self.assertEqual(sum('FROM repos' in call.args[0] for call in query.call_args_list), 2)
        self.assertEqual(added, 1)   # newa 校验通过; newb 404 被拒
        rows = self.db.query("SELECT * FROM repos WHERE repo LIKE 'new%'")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['repo'], 'newa/repo')
        self.assertEqual(rows[0]['enabled'], 1)
        self.assertIn('miner:', rows[0]['note'])
        # 幂等：再挖一轮，README 候选已在 known 中，不再新增
        self.assertEqual(miner.collect(), 0)

    def test_disabled_miner_is_noop(self):
        self.cfg.settings['discovery']['miner_enabled'] = False
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        self.assertEqual(miner.collect(), 0)


class TestRepoMinerHomeAndMirror(RepositoryCase):
    """挖矿 2026-09-08 扩展：主页形态 + 镜像域名直链 + 主页展开入库。"""

    def setUp(self):
        super().setUp()
        self.cfg.settings['discovery']['miner_enabled'] = True
        self.net = FakeMinerNet({
            'https://cdn.jsdelivr.net/gh/hub/repo@main/README.md':
                HOME_README.encode('utf-8'),
            'https://cdn.jsdelivr.net/gh/newd/repo@main/live.m3u':
                M3U_OK.encode('utf-8'),
            'https://cdn.jsdelivr.net/gh/newe/repo@main/itvlist.m3u':
                M3U_OK.encode('utf-8'),
            'https://data.jsdelivr.com/v1/packages/gh/newc/repo@main':
                HOME_LIST_JSON,
            'https://cdn.jsdelivr.net/gh/newc/repo@main/IPTV.m3u':
                M3U_OK.encode('utf-8'),
        })
        self.add_repo('hub/repo')

    def test_extract_home_and_mirror_candidates(self):
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        known = {('hub/repo', 'main', 'live.m3u')}
        cands = miner.extract_candidates(HOME_README, 'hub/repo', 'main', known)
        # 按 _MINER_PATTERNS 顺序(jsDelivr 先于 blob) + 主页候选殿后;
        # 尾随斜杠/自身主页/重复主页均排除
        self.assertEqual(cands, [('newe/repo', 'main', 'itvlist.m3u'),
                                 ('newd/repo', 'main', 'live.m3u'),
                                 ('newc/repo', '', '')])

    def test_collect_home_expansion_ingests_repo(self):
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        added = miner.collect()
        # 主页展开默认每仓每轮只收 1 个文件(根目录首个 m3u: IPTV.m3u);
        # blob/镜像两个直链候选也各自入库
        self.assertEqual(added, 3)
        rows = {r['repo']: (r['branch'], r['path'], r['enabled'])
                for r in self.db.query("SELECT * FROM repos WHERE repo LIKE 'new%'")}
        self.assertEqual(rows['newc/repo'], ('main', 'IPTV.m3u', 1))
        self.assertEqual(rows['newd/repo'], ('main', 'live.m3u', 1))
        self.assertEqual(rows['newe/repo'], ('main', 'itvlist.m3u', 1))
        self.assertIn('home展开', self.db.query_one(
            "SELECT note FROM repos WHERE repo='newc/repo'")['note'])
        # 幂等：同 repo 已在表, 再挖不重复入库
        self.assertEqual(miner.collect(), 0)

    def test_expand_home_takes_first_m3u_capped_at_3(self):
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        out = miner._expand_home('newc/repo')
        self.assertEqual(out, [('main', 'IPTV.m3u'), ('main', 'GNTV.m3u'),
                               ('main', 'Global.m3u')])   # 根目录清单文件, 上限 3, README 排除

    def test_disabled_repo_readme_still_mined(self):
        """禁用仓库(last_ok 非空)的 README 仍可作挖矿入口。"""
        self.db.execute(
            "UPDATE repos SET enabled=0, last_ok='2026-09-08T00:00:00' "
            "WHERE repo='hub/repo'")
        miner = RepoMinerProvider(self.cfg, self.db, self.net)
        added = miner.collect()
        self.assertGreaterEqual(added, 1)   # 禁用仓库的 README 候选仍被提取入库


class TestDiscoveryRunOffline(RepositoryCase):
    """run() 聚合：挖矿异常不杀整轮，仓库通道正常入库。"""

    def test_run_survives_miner_crash(self):
        class BoomNet(FakeMinerNet):
            def fetch(self, url, **kw):
                raise RuntimeError('boom')
        self.add_repo('hub/repo')
        disc = SourceDiscovery(self.cfg, self.db, BoomNet({}))
        stats = disc.run()   # 不应抛异常
        self.assertIn('discovered', stats)


class TestEnabledGate(ConfigCase):
    def setUp(self):
        super().setUp()
        self.cfg.url_lists = {'lists': [
            {'id': 'disabled', 'url': 'https://disabled.example.invalid/list.m3u',
             'enabled': False},
            {'id': 'enabled', 'url': 'https://enabled.example.invalid/list.m3u',
             'enabled': True},
        ]}

    def test_disabled_lists_zero_network(self):
        lists = self.cfg.url_lists['lists']
        disabled = {it['url'] for it in lists if not it.get('enabled')}
        enabled = {it['url'] for it in lists if it.get('enabled')}
        # 同时包含禁用和启用条目，独立于部署清单的内容与顺序。
        self.assertTrue(disabled, '前置：合成配置包含禁用清单')
        self.assertTrue(enabled, '前置：合成配置包含启用清单')
        net = RecordingNet()
        UrlListProvider(self.cfg, net).collect()
        self.assertFalse(disabled & set(net.requested),
                         'enabled=false 的清单不得产生任何网络请求: %s' % net.requested)
        self.assertEqual(enabled & set(net.requested), enabled,
                         'enabled=true 的清单应全部进入拉取流程（桩内无响应体不影响判定）')

    def test_run_level_urllist_channel_makes_no_request(self):
        """run() 级：即便仓库/挖矿通道被桩掉，禁用清单 URL 也不得被请求。"""
        net = RecordingNet()
        disc = SourceDiscovery(self.cfg, Database(self.cfg.db_path), net)
        disc.db.migrate(self.cfg.settings)
        urls = {it['url'] for it in self.cfg.url_lists['lists']
                if not it.get('enabled')}

        orig_repo = __import__('app.discovery', fromlist=['RepoProvider']).RepoProvider
        orig_miner = RepoMinerProvider

        class _NoRepo(object):
            def __init__(self, *a, **k):
                pass

            def collect(self):
                return []

        class _NoMiner(object):
            def __init__(self, *a, **k):
                pass

            def collect(self):
                return 0

        import app.discovery as D
        D.RepoProvider = _NoRepo
        D.RepoMinerProvider = _NoMiner
        try:
            disc.run()
        finally:
            D.RepoProvider = orig_repo
            D.RepoMinerProvider = orig_miner
            disc.db.close()
        self.assertFalse(urls & set(net.requested),
                         '禁用的清单 URL 不得出现在任何请求中: %s' % net.requested)


class TestMinerRedline(unittest.TestCase):
    SRC = open(os.path.join(ROOT, 'app', 'discovery.py'), encoding='utf-8').read()

    def _slice(self, start, end):
        i = self.SRC.index(start)
        j = self.SRC.index(end, i)
        return self.SRC[i:j]

    def test_patterns_block_has_no_mpd_xml_json(self):
        block = self._slice('_MINER_PATTERNS = (', 'def parse_playlist')
        for bad in ('.mpd', '.xml', '.json', 'mpd', 'xml', 'json'):
            self.assertNotIn(bad, block, '红线块不得出现 %s' % bad)
        # 3 条正则的扩展名 alternation 必须恰为 m3u|m3u8|txt
        self.assertEqual(block.count('m3u|m3u8|txt'), 3)
        self.assertIn(r'\.(?:m3u|m3u8|txt)', block)

    def test_expand_home_only_playlist_exts(self):
        block = self._slice('def _expand_home(self, repo):', '# ---------- 校验')
        # 候选过滤只认这三个扩展名（json 一词可出现在 json.loads 解析 API 响应处，故只查字面扩展名）
        self.assertIn("n.lower().endswith(('.m3u', '.m3u8', '.txt'))", block)
        for bad in ('.mpd', '.xml', '.json'):
            self.assertNotIn(bad, block, '_expand_home 扩展名过滤不得含 %s' % bad)

    def test_parse_playlist_only_m3u(self):
        block = self._slice('def parse_playlist(parser, text, path):', 'class SeedProvider')
        for bad in ('.mpd', '.xml', '.json'):
            self.assertNotIn(bad, block, 'parse_playlist 不得出现 %s' % bad)
        self.assertIn("('.m3u', '.m3u8')", block)

    def test_behavior_mpd_xml_json_not_mined(self):
        """行为级：README 里的 .mpd/.xml/.json 直链不得被提取为候选。"""
        tmp = tempfile.mkdtemp(prefix='qa2-miner-')
        write_test_config(tmp)
        cfg = Config(tmp)
        db = migrated_db(os.path.join(tmp, 'data', 't.db'), cfg.settings)
        miner = RepoMinerProvider(cfg, db, RecordingNet())
        text = (
            'a https://raw.githubusercontent.com/u/r/main/a.m3u\n'
            'b https://raw.githubusercontent.com/u/r/main/b.mpd\n'
            'c https://raw.githubusercontent.com/u/r/main/c.json\n'
            'd https://raw.githubusercontent.com/u/r/main/d.xml\n'
            'e https://raw.githubusercontent.com/u/r/main/e.txt\n')
        cands = miner.extract_candidates(text, 'self/repo', 'main', set())
        paths = [p for _r, _b, p in cands]
        self.assertTrue(any(p.endswith('.m3u') for p in paths))
        self.assertTrue(any(p.endswith('.txt') for p in paths))
        for p in paths:
            self.assertFalse(p.endswith(('.mpd', '.json', '.xml')),
                             '不得提取非白名单扩展名: %s' % p)
        db.close()
        shutil.rmtree(tmp, ignore_errors=True)


class TestKeyBytesFidelitySyntheticEntry(ConfigCase):
    """翡翠台(tvb-id=J)：parse_kodiprop -> _entries -> ingest -> builder 渲染，逐字节。"""

    def setUp(self):
        self.text = DRM_PLAYLIST
        super().setUp()
        self.cfg.settings['paths']['output_dir'] = os.path.join(self.tmp, 'output')

    def _raw_entry(self):
        """从清单原文取 翡翠台 的 (url, raw_k, raw_kid, raw_license_key)。"""
        lines = [l.rstrip('\r') for l in self.text.splitlines()]
        for i, ln in enumerate(lines):
            if ln.startswith('#EXTINF') and ln.split(',')[-1].strip() == '翡翠台':
                lk = url = None
                for j in range(i + 1, min(i + 8, len(lines))):
                    if lines[j].startswith('#KODIPROP:') and 'license_key=' in lines[j]:
                        lk = lines[j].split('license_key=', 1)[1]
                    elif not lines[j].startswith('#') and lines[j].startswith('http'):
                        url = lines[j]
                        break
                return url, lk
        return None, None

    def test_four_stage_byte_fidelity(self):
        url, raw_lk = self._raw_entry()
        self.assertIsNotNone(url)
        self.assertIsNotNone(raw_lk)
        self.assertNotEqual(K_B64, K_B64.lower(), '前置：该合成密钥必须含大写，能检出大小写折叠')
        # 从**原文**抠 k/kid（不经任何解析）
        raw_k = re.search(r'"k"\s*:\s*"([^"]*)"', raw_lk).group(1)
        raw_kid = re.search(r'"kid"\s*:\s*"([^"]*)"', raw_lk).group(1)
        self.assertEqual(raw_k, K_B64)
        self.assertEqual(raw_kid, KID_B64)

        # 环节1：parse_kodiprop
        props = ChannelParser.parse_kodiprop(self.text)
        self.assertIn(url, props)
        self.assertEqual(props[url]['license_key'], raw_lk)              # 原始串原样
        obj = props[url]['license_key_obj']
        self.assertEqual(obj['keys'][0]['k'], raw_k)
        self.assertEqual(obj['keys'][0]['kid'], raw_kid)

        # 环节2：UrlListProvider._entries（真实映射）+ SourceDiscovery.ingest（真实落库）
        list_item = {'id': 'tvb-xiaotan', 'url': 'x', 'enabled': True}
        entries = UrlListProvider(self.cfg, RecordingNet())._entries(list_item, self.text)
        rec = next(e for e in entries if e['url'] == url)
        self.assertEqual(rec['drm'], 'clearkey')
        self.assertEqual(rec['drm_key'], raw_lk)                          # 未改写
        self.assertEqual(rec['kid'], ChannelParser.kid_hex(raw_kid))
        db = migrated_db(self.cfg.db_path, self.cfg.settings)
        disc = SourceDiscovery(self.cfg, db, RecordingNet())
        disc.ingest(entries, 'urllist:tvb-xiaotan')
        row = db.query_one('SELECT * FROM sources WHERE url=?', (url,))
        self.assertIsNotNone(row)
        self.assertEqual(row['drm_key'], raw_lk)                         # 落库逐字节
        self.assertEqual(row['kid'], ChannelParser.kid_hex(raw_kid))
        self.assertEqual(row['drm'], 'clearkey')

        # 环节3：builder 渲染 live.media3.json
        now = utcnow()
        db.execute("UPDATE sources SET status='active', av='video', profile='media3-json' "
                   'WHERE id=?', (row['id'],))
        db.execute('INSERT INTO lineups(channel_key, source_id, rank, updated_at) '
                   'VALUES (?,?,?,?)', (row['channel_key'], row['id'], 0, now))
        out = OutputBuilder(self.cfg, db).render_media3_json(
            OutputBuilder(self.cfg, db)._collect_media3_items())
        doc = json.loads(out)
        ch = next((c for c in doc['channels'] if c['key'] == row['channel_key']), None)
        self.assertIsNotNone(ch, 'channel_key=%r 未出现在 media3' % row['channel_key'])
        line = next(ln for ln in ch['lines'] if ln['url'] == url)
        self.assertEqual(line['clearkey']['keys'][0]['k'], raw_k)
        self.assertEqual(line['clearkey']['keys'][0]['kid'], raw_kid)
        self.assertEqual(line['clearkey']['type'], 'temporary')
        self.assertEqual(line['kid'], ChannelParser.kid_hex(raw_kid))
        self.assertTrue(line['key_present'])
        db.close()


class TestParseKodipropReturnType(unittest.TestCase):
    TEXT = ('#EXTM3U\n#EXTINF:-1,x\n'
            '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
            '#KODIPROP:inputstream.adaptive.license_type=clearkey\n'
            '#KODIPROP:inputstream.adaptive.license_key={"keys": [{"kty": "oct", '
            '"k": "_-7dzLuqmYh3ZlVEMyIRAA", "kid": "ABEiM0RVZneImaq7zN3u_w"}], '
            '"type": "temporary"}\nhttp://h/x.mpd\n')

    def test_license_key_is_raw_string_not_object(self):
        """实测：license_key 返回**原始字符串**（设计 §3.4 措辞为"解析为对象"，实现用
        并列的 license_key_obj 承载对象）。二者并存；消费方用 obj 解析、用 raw 落 drm_key。"""
        p = ChannelParser.parse_kodiprop(self.TEXT)
        e = p['http://h/x.mpd']
        self.assertIsInstance(e['license_key'], str)
        self.assertTrue(e['license_key'].startswith('{"keys"'))
        self.assertIsInstance(e['license_key_obj'], dict)
        self.assertEqual(e['license_key_obj']['keys'][0]['k'], K_B64)
        # 两者一致性：obj 由 raw 解析而来
        self.assertEqual(json.loads(e['license_key']), e['license_key_obj'])

    def test_bad_json_obj_none_raw_kept(self):
        p = ChannelParser.parse_kodiprop(
            '#KODIPROP:inputstream.adaptive.license_key={oops\nhttp://h/y.mpd\n')
        e = p['http://h/y.mpd']
        self.assertEqual(e['license_key'], '{oops')
        self.assertIsNone(e['license_key_obj'])


class _NoNet(object):   # 本用例不触网
    ua = 'qa'

    @staticmethod
    def enc(url):
        return url


class TestIngestDedup(ConfigCase):
    def setUp(self):
        super().setUp()
        self.cfg.settings['paths']['db'] = os.path.join(self.tmp, 'test.db')
        self.db = migrated_db(self.cfg.db_path)
        self.addCleanup(self.db.close)
        self.disc = SourceDiscovery(self.cfg, self.db, _NoNet())

    def test_duplicate_url_no_reinsert(self):
        """同 URL（含大小写/空白差异）二次入库 -> 新增 0、last_seen 被刷新。"""
        entries1 = [Entry('CCTV1', '央视', 'http://Srv.example/a.m3u8?token=abc', None),
                    Entry('CCTV1', '央视', 'http://other/b.m3u8', None)]
        n1, d1, b1 = self.disc.ingest(entries1, 'qa')
        self.assertEqual((n1, d1, b1), (2, 0, 0))

        # 第二轮：URL 归一化后等价（host 大小写 + 空白 + fragment）
        entries2 = [Entry('CCTV1', '央视', 'http://srv.example/a.m3u8?token=abc#frag ', None),
                    Entry('CCTV1', '央视', 'http://other/b.m3u8', None),
                    Entry('CCTV2', '央视', 'http://new/c.m3u8', None)]
        n2, d2, b2 = self.disc.ingest(entries2, 'qa')
        self.assertEqual((n2, d2, b2), (1, 2, 0))
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], 3)
        # url 原样保留（含 query），未被归一化破坏
        row = self.db.query_one("SELECT url FROM sources WHERE url LIKE '%srv.example%'")
        self.assertIn('token=abc', row['url'])

    def test_blacklist_blocks_at_ingest(self):
        """39.134 网关段入库即拉黑，不进验证队列。"""
        entries = [Entry('CCTV1', '', 'http://39.134.115.163:8080/iptv/1.m3u8', None),
                  Entry('CCTV1', '', 'http://hls-gateway.vpstv.com/x.m3u8', None)]
        n, d, b = self.disc.ingest(entries, 'qa')
        self.assertEqual(b, 2)
        rows = self.db.query("SELECT status FROM sources WHERE url LIKE '%39.134%'"
                             " OR url LIKE '%vpstv%'")
        self.assertEqual([r['status'] for r in rows], ['blacklisted', 'blacklisted'])

    def test_flaky_domain_downweighted(self):
        """t.061899.xyz 降权（score 压到 5 以下）。"""
        entries = [Entry('CCTV1', '', 'http://t.061899.xyz/live.m3u8', None)]
        self.disc.ingest(entries, 'qa')
        row = self.db.query_one("SELECT score FROM sources WHERE url LIKE '%061899%'")
        self.assertLessEqual(row['score'], 5.0)

    def test_invalid_urls_skipped(self):
        entries = [Entry('CCTV1', '', 'not-a-url', None),
                   Entry('CCTV1', '', '', None)]
        n, d, b = self.disc.ingest(entries, 'qa')
        self.assertEqual((n, d, b), (0, 0, 0))

    def test_parse_playlist_handles_txt_with_extm3u_banner(self):
        """带 #EXTM3U 装饰头的 TVBox TXT 清单应回退 TXT 解析，不因伪头丢失全部条目。"""
        from app.discovery import parse_playlist
        hybrid = (
            '#EXTM3U\n'
            '#EXTINF:-1 tvg-name="地方台直播",地方台直播\n'
            '广东频道,#genre#\n'
            '岭南戏曲,http://live.example.invalid/lnxq.m3u8\n'
            '广东影视,http://live.example.invalid/gdys.m3u8\n'
        )
        entries = parse_playlist(self.disc.parser, hybrid, 'tvbox/live/local.txt')
        self.assertEqual([(e.name, e.group, e.url) for e in entries], [
            ('岭南戏曲', '广东频道', 'http://live.example.invalid/lnxq.m3u8'),
            ('广东影视', '广东频道', 'http://live.example.invalid/gdys.m3u8'),
        ])

        # 纯 M3U 含逗号 URL 仍走 M3U，不被 TXT 误切
        m3u_comma = '#EXTM3U\n#EXTINF:-1,CCTV1\nhttp://live.example.invalid/a,b/index.m3u8\n'
        entries_m3u = parse_playlist(self.disc.parser, m3u_comma, 'list.m3u')
        self.assertEqual([(e.name, e.url) for e in entries_m3u], [
            ('CCTV1', 'http://live.example.invalid/a,b/index.m3u8'),
        ])

        # UrlListProvider auto 模式同等兼容带 #EXTM3U 装饰头的 TXT 清单
        provider = UrlListProvider(self.cfg, _NoNet(), self.disc.parser)
        recs = provider._entries({'id': 'hybrid', 'url': 'https://example.invalid/local.txt', 'format': 'auto'}, hybrid)
        self.assertEqual([(r['name'], r['url']) for r in recs], [
            ('岭南戏曲', 'http://live.example.invalid/lnxq.m3u8'),
            ('广东影视', 'http://live.example.invalid/gdys.m3u8'),
        ])


if __name__ == '__main__':
    unittest.main()
