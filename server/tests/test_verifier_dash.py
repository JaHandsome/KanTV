# -*- coding: utf-8 -*-
"""T3 单测：probe_dash / probe() .mpd 路由 / probe_m3u8 的 302 final_url base 修复。

全部离线：用内联 MPD 文本 + 计数/记录型假网络，零网络依赖。
"""
import os
import sys
import unittest
from urllib.parse import urljoin

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import app.verifier as V
from app.db import utcnow
from app.verifier import (
    CLEARKEY_KEYFORMAT, Verifier, _fetch_ex, classify_verdict, probe, probe_dash, probe_m3u8,
)
from offline_fixtures import (
    ConfigCase, HD_MEDIA, KID_HEX, LICENSE, RecordingNet, insert_source, migrated_db,
)


GOOD_KID_UUID = 'c1ce80ff-bae2-0972-c279-64491e9fc2c6'
GOOD_KID_HEX = 'c1ce80ffbae20972c27964491e9fc2c6'
BAD_KID_HEX = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
LICENSE_J = '{"k":"' + BAD_KID_HEX + '","kid":"' + GOOD_KID_HEX + '"}'

# 典型 TVB MPD：dynamic + mp4protection(default_KID) + Widevine + PlayReady（无 ClearKey 节点）
MPD_DYN = (
    '<?xml version="1.0" encoding="UTF-8"?>\n'
    '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013"\n'
    '     type="dynamic" minimumUpdatePeriod="PT2S">\n'
    '  <Period>\n'
    '    <AdaptationSet contentType="video" mimeType="video/mp4" segmentAlignment="true">\n'
    '      <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"\n'
    '          cenc:default_KID="%s"/>\n'
    '      <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>\n'
    '      <ContentProtection schemeIdUri="urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95"/>\n'
    '      <Representation id="video=5000000" codecs="hev1.1.6.L150.90" bandwidth="5000000">\n'
    '        <SegmentTemplate timescale="90000" duration="90000" initialization="$RepresentationID$/init.cmfv"\n'
    '            media="$RepresentationID$/seg-$Number$.cmfv"/>\n'
    '      </Representation>\n'
    '    </AdaptationSet>\n'
    '    <AdaptationSet contentType="audio" mimeType="audio/mp4">\n'
    '      <Representation id="audio=128000" codecs="mp4a.40.2" bandwidth="128000"/>\n'
    '    </AdaptationSet>\n'
    '  </Period>\n'
    '</MPD>' % GOOD_KID_UUID)

# static（点播）——不上线
MPD_STATIC = ('<?xml version="1.0"?>\n'
              '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">\n'
              '  <Period><AdaptationSet contentType="video" mimeType="video/mp4">\n'
              '    <Representation id="v"><SegmentTemplate initialization="$RepresentationID$/i"/>\n'
              '    </Representation></AdaptationSet></Period>\n'
              '</MPD>')

# 仅 mp4protection、无任何 DRM 具体节点（expect_drm=None 时应判 cenc-unknown，不得判 clearkey）
MPD_ONLY_PROT = ('<?xml version="1.0"?>\n'
                 '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013"\n'
                 '     type="dynamic">\n'
                 '  <Period><AdaptationSet contentType="video" mimeType="video/mp4">\n'
                 '    <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" '
                 'value="cenc" cenc:default_KID="%s"/>\n'
                 '    <Representation id="v"><SegmentTemplate '
                 'initialization="$RepresentationID$/i"/></Representation>\n'
                 '  </AdaptationSet></Period>\n'
                 '</MPD>' % GOOD_KID_UUID)

# Period 级 BaseURL（实测 TVB 为 '6/' / '8/'）：init/分片寻址必须拼接
MPD_DYN_BASEURL = MPD_DYN.replace('  <Period>\n', '  <Period>\n    <BaseURL>6/</BaseURL>\n')

MPD_NO_KID = ('<?xml version="1.0"?>\n'
              '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic">\n'
              '  <Period><AdaptationSet contentType="video" mimeType="video/mp4">\n'
              '    <Representation id="v"><SegmentTemplate initialization="$RepresentationID$/i"/>'
              '</Representation></AdaptationSet></Period>\n'
              '</MPD>')


def box(tag, body):
    return (8 + len(body)).to_bytes(4, 'big') + tag + body


def fmp4_video():
    tkhd = bytes(12) + (1).to_bytes(4, 'big') + bytes(60)
    tkhd += (1920 << 16).to_bytes(4, 'big') + (1080 << 16).to_bytes(4, 'big')
    return box(b'moov', box(b'trak', box(b'tkhd', tkhd) + box(b'hvc1', bytes(78))
                            + box(b'mp4a', bytes(28))))


def fragment(index):
    return (box(b'moof', box(b'traf', box(b'tfhd', bytes(4) + (1).to_bytes(4, 'big'))))
            + box(b'mdat', bytes([index]) * 80000))


class DashNet(RecordingNet):
    ua = 'test-ua'

    def __init__(self, responses, final_map=None):
        super().__init__(responses, final_map)
        self.limits = []

    def fetch_ex(self, url, ua=None, limit=None, timeout=None):
        self.limits.append(limit)
        return super().fetch_ex(url, ua, limit, timeout)


def _dash_net(mpd=MPD_DYN):
    init = 'http://x/video=5000000/init.cmfv'
    segments = {'http://x/video=5000000/seg-%d.cmfv' % i: (200, fragment(i), 'video/mp4')
                for i in (1, 2, 3)}
    return DashNet({**segments, 'http://x/v.mpd': (200, mpd.encode(), 'application/dash+xml'),
                    init: (200, fmp4_video(), 'video/mp4')})


# --------------------------- probe_dash 纯判定 ---------------------------
class TestProbeDash(unittest.TestCase):
    def test_protected_audio_requires_matching_kid_and_scheme(self):
        marker = '<Representation id="audio=128000"'
        for kid, scheme, ok in ((GOOD_KID_UUID, 'cenc', True), (BAD_KID_HEX, 'cenc', False),
                                ('', 'cenc', False), (GOOD_KID_UUID, 'cbcs', False)):
            protection = ('<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" '
                          f'value="{scheme}" cenc:default_KID="{kid}"/>')
            with self.subTest(kid=kid, scheme=scheme):
                net = _dash_net(MPD_DYN.replace(marker, protection + marker))
                result = probe_dash(net, 'http://x/v.mpd', None, expect_drm='clearkey',
                                    expect_kid=GOOD_KID_HEX)
                self.assertEqual(result['alive'], ok)
                if not ok:
                    self.assertEqual(net.requested, ['http://x/v.mpd'])
                    self.assertIn(result['verdict_reason'], ('kid_mismatch', 'no_kid'))

    def test_period_accepts_zero_calendar_components_only(self):
        from app.manifests import _period_seconds
        for stamp in ('P0Y0M0DT0H0M1.5S', 'P0MT1.5S', 'P0YT1.5S'):
            self.assertEqual(_period_seconds(stamp), 1.5)
        for stamp in ('P1YT1S', 'P1MT1S'):
            with self.assertRaises(ValueError):
                _period_seconds(stamp)

    def test_http_exception_on_first_segment_allows_next_adjacent_pair(self):
        import http.client
        from unittest.mock import patch
        sample = V._sample

        def first_incomplete(net, uri, *args):
            if 'seg-1.' in uri:
                raise http.client.IncompleteRead(b'')
            return sample(net, uri, *args)

        with patch.object(V, '_sample', first_incomplete):
            result = probe_dash(_dash_net(), 'http://x/v.mpd', None, expect_drm='clearkey')
        self.assertEqual(result['sample_count'], 2)

    def test_static_is_abnormal(self):
        r = probe_dash(_dash_net(MPD_STATIC), 'http://x/v.mpd', None)
        self.assertFalse(r['alive'])
        v, _p, _reason, _caps = classify_verdict(r, {'version': '1', 'caps': {}})
        self.assertEqual(v, 'abnormal')

    def test_non_mpd(self):
        net = DashNet({'http://x/v.mpd': (200, b'<html>no</html>', 'text/html')})
        r = probe_dash(net, 'http://x/v.mpd', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], '非MPD')

    def test_fragment_does_not_change_dash_routing_or_reach_fetch(self):
        net = _dash_net()
        result = probe(net, 'http://x/v.mpd#channel')
        self.assertEqual(result['type'], 'DASH')
        self.assertEqual(net.requested[0], 'http://x/v.mpd')

    def test_default_kid_alone_is_not_a_key(self):
        result = probe_dash(_dash_net(), 'http://x/v.mpd', None, expect_drm='clearkey')
        self.assertTrue(result['alive'])
        self.assertFalse(result['key_present'])
        self.assertEqual(classify_verdict(result, {})[0], 'need_key')

    def test_clearkey_manifest_first_not_downgraded(self):
        """★ expect_drm='clearkey' + 非零 default_KID：即便 MPD 含 Widevine/PlayReady 也不降级。"""
        r = probe_dash(_dash_net(), 'http://x/v.mpd', None,
                       expect_drm='clearkey', expect_kid=GOOD_KID_HEX)
        self.assertTrue(r['alive'])
        self.assertEqual(r['drm'], 'clearkey')
        self.assertEqual(r['encryption'], 'cenc')
        self.assertEqual(r['keyformat'], CLEARKEY_KEYFORMAT)
        self.assertEqual(r['kid'], GOOD_KID_HEX)
        self.assertTrue(r['key_present'])
        self.assertEqual(r['av'], 'video')
        v, profile, _reason, caps = classify_verdict(
            r, {'version': '1', 'caps': {'dash': True, 'dash_clearkey': True}})
        self.assertEqual(v, 'ok')
        self.assertEqual(profile, 'media3-json')
        self.assertEqual(caps, {'dash_clearkey': True})

    def test_kid_mismatch_abnormal(self):
        r = probe_dash(_dash_net(), 'http://x/v.mpd', None,
                       expect_drm='clearkey', expect_kid=BAD_KID_HEX)
        self.assertFalse(r['alive'])
        self.assertEqual(r['verdict_reason'], 'kid_mismatch')
        v, _p, _reason, _caps = classify_verdict(r, {'version': '1', 'caps': {}})
        self.assertEqual(v, 'abnormal')

    def test_missing_default_kid_abnormal(self):
        r = probe_dash(_dash_net(MPD_NO_KID), 'http://x/v.mpd', None,
                       expect_drm='clearkey')
        self.assertFalse(r['alive'])
        self.assertEqual(r['verdict_reason'], 'no_kid')
        self.assertEqual(r['drm'], 'cenc-unknown')

    def test_expect_none_only_mp4protection_is_cenc_unknown(self):
        """未走清单：只有 mp4protection -> cenc-unknown，不得判 clearkey。"""
        net = _dash_net(MPD_ONLY_PROT)
        # 此清单的 Representation id 为 v，初始化片路径与 MPD_DYN 不同。
        net.responses['http://x/v/i'] = (200, fmp4_video(), 'video/mp4')
        r = probe_dash(net, 'http://x/v.mpd', None)
        self.assertTrue(r['alive'])
        self.assertEqual(r['drm'], 'cenc-unknown')
        self.assertNotEqual(r['drm'], 'clearkey')
        self.assertEqual(r['kid'], GOOD_KID_HEX)

    def test_init_uses_final_url_as_base(self):
        """init 段 URL 以 MPD 的 final_url 为 base 拼接。"""
        final = 'http://x/session/abc/index.mpd'
        net = DashNet({'http://x/req.mpd': (200, MPD_DYN.encode(), 'application/dash+xml'),
                       'http://x/session/abc/video=5000000/init.cmfv':
                           (200, fmp4_video(), 'video/mp4')},
                      final_map={'http://x/req.mpd': final})
        r = probe_dash(net, 'http://x/req.mpd', None, expect_drm='clearkey')
        self.assertIn('http://x/session/abc/video=5000000/init.cmfv', net.requested)
        self.assertNotIn('http://x/video=5000000/init.cmfv', net.requested)
        self.assertEqual(r['av'], 'video')

    def test_period_baseurl_joined_into_init_url(self):
        """★ Period 级 BaseURL（'6/'）必须拼进 init URL（否则真实 TVB 源 404 -> av 未判定）。"""
        net = DashNet({'http://x/req.mpd': (200, MPD_DYN_BASEURL.encode(),
                                            'application/dash+xml'),
                       'http://x/6/video=5000000/init.cmfv': (200, fmp4_video(), 'video/mp4')})
        r = probe_dash(net, 'http://x/req.mpd', None, expect_drm='clearkey')
        self.assertIn('http://x/6/video=5000000/init.cmfv', net.requested)
        self.assertNotIn('http://x/video=5000000/init.cmfv', net.requested)
        self.assertEqual(r['av'], 'video')
        self.assertEqual(r['drm'], 'clearkey')

    def test_mpd_fetch_limit_raised_above_512k(self):
        """MPD 抓取下限 4MB（TVB MPD 实测 ~975KB，512KB 会截断）。"""
        net = _dash_net()
        probe_dash(net, 'http://x/v.mpd', None, limit=393216)
        self.assertGreaterEqual(net.limits[0], 4 * 1024 * 1024)


# --------------------------- _fetch_ex 退化为 fetch ---------------------------
class _FetchOnlyNet(object):
    ua = 'ua'

    def __init__(self, body):
        self.body = body
        self.calls = []

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        self.calls.append(url)
        return 200, self.body[:limit], 'text/plain'


class TestFetchExFallback(unittest.TestCase):
    def test_fallback_uses_request_url_as_final(self):
        net = _FetchOnlyNet(b'abc')
        st, body, ct, final = _fetch_ex(net, 'http://x/a', 'ua', 10)
        self.assertEqual((st, body, ct, final), (200, b'abc', 'text/plain', 'http://x/a'))
        self.assertEqual(net.calls, ['http://x/a'])


# --------------------------- probe_m3u8 302 base 修复 ---------------------------
class TestProbeM3u8RedirectBase(unittest.TestCase):
    def test_mixed_fmp4_keeps_strongest_sample_protection(self):
        for method, fmt, enc, drm in [('SAMPLE-AES-CTR', 'widevine', 'cenc', 'widevine'),
                                      ('SAMPLE-AES', 'playready', 'cbcs', 'playready'),
                                      ('SAMPLE-AES', 'identity', 'sample-aes', '')]:
            with self.subTest(method=method, fmt=fmt):
                media = ('#EXTM3U\n#EXT-X-MAP:URI="init"\n'
                         f'#EXT-X-KEY:METHOD={method},KEYFORMAT="{fmt}",URI="k"\n#EXTINF:1,\na\n'
                         '#EXT-X-KEY:METHOD=SAMPLE-AES,URI="k"\n#EXTINF:1,\nb\n'
                         '#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nc\n')
                net = DashNet({'http://x/live.m3u8': (200, media.encode(), ''),
                               'http://x/init': (200, fmp4_video(), ''),
                               **{'http://x/' + name: (200, fragment(i), '') for i, name in enumerate('abc')}})
                result = probe_m3u8(net, 'http://x/live.m3u8', None)
                self.assertEqual(result['sample_count'], 3)
                self.assertEqual((result['encryption'], result['drm'], result['keyformat']),
                                 (enc, drm, fmt))
                self.assertEqual(result['key_present'], not drm)
                self.assertEqual(classify_verdict(result, {'version': '1', 'caps': {}})[0],
                                 'need_key' if drm else 'need_client_cap')

    def test_segment_base_uses_final_url(self):
        """请求 URL 与最终 URL 不同：分片 URL 必须基于 final_url 拼接（否则 403）。"""
        media = (b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg1.ts\n')
        net = DashNet({
            'http://x/req.m3u8': (200, media, 'application/vnd.apple.mpegurl'),
            'http://x/session/abc/seg1.ts': (200, fmp4_video() * 200, 'video/mp2t')},
            final_map={'http://x/req.m3u8': 'http://x/session/abc/index.m3u8'})
        r = probe_m3u8(net, 'http://x/req.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertIn('http://x/session/abc/seg1.ts', net.requested)
        self.assertNotIn('http://x/seg1.ts', net.requested)

    def test_nested_master_relative_child_and_segment_use_final_url(self):
        """嵌套层 302：child 以 master 的 final_url 为 base，segment 以 child 的 final_url 为 base。"""
        top = (b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nchild.m3u8\n')
        media = b'#EXTM3U\n#EXTINF:6,\nseg.ts\n'
        net = DashNet({
            'http://x/req.m3u8': (200, top, 'application/vnd.apple.mpegurl'),
            'http://x/a/child.m3u8': (200, media, 'application/vnd.apple.mpegurl'),
            'http://x/b/seg.ts': (200, fmp4_video() * 200, 'video/mp2t')},
            final_map={'http://x/req.m3u8': 'http://x/a/index.m3u8',
                       'http://x/a/child.m3u8': 'http://x/b/media.m3u8'})
        r = probe_m3u8(net, 'http://x/req.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertIn('http://x/a/child.m3u8', net.requested)
        self.assertIn('http://x/b/seg.ts', net.requested)
        self.assertNotIn('http://x/child.m3u8', net.requested)
        self.assertNotIn('http://x/a/seg.ts', net.requested)

    def test_nested_redirect_back_to_seen_url_is_cycle(self):
        """子请求 302 回已访问的顶层 final_url，必须在解析下一层前拒绝。"""
        top = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nchild.m3u8\n'
        net = DashNet({
            'http://x/req.m3u8': (200, top, 'application/vnd.apple.mpegurl'),
            'http://x/a/child.m3u8': (200, top, 'application/vnd.apple.mpegurl')},
            final_map={'http://x/req.m3u8': 'http://x/a/index.m3u8',
                       'http://x/a/child.m3u8': 'http://x/a/index.m3u8'})
        r = probe_m3u8(net, 'http://x/req.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], 'master循环')
        self.assertEqual(net.requested.count('http://x/a/child.m3u8'), 1)


# --------------------------- probe() 路由 ---------------------------
class TestProbeRouting(unittest.TestCase):
    def test_mpd_routes_to_probe_dash_with_expect(self):
        called = {}
        orig = V.probe_dash

        def stub(net, url, ua, limit=524288, expect_drm=None, expect_kid=None, quality=None):
            called.update(url=url, drm=expect_drm, kid=expect_kid, quality=quality)
            return {'alive': True, 'container': 'dash', 'type': 'DASH'}

        V.probe_dash = stub
        try:
            r = probe(DashNet({}), 'http://x/a.mpd?sig=1', None,
                      expect_drm='clearkey', expect_kid=GOOD_KID_HEX, quality={'min_deliverable_height': 720})
        finally:
            V.probe_dash = orig
        self.assertEqual(called.get('url'), 'http://x/a.mpd?sig=1')
        self.assertEqual(called.get('drm'), 'clearkey')
        self.assertEqual(called.get('kid'), GOOD_KID_HEX)
        self.assertEqual(called.get('quality'), {'min_deliverable_height': 720})
        self.assertEqual(r['type'], 'DASH')
        self.assertEqual(r['container'], 'dash')


# --------------------------- record() 不清空清单 DRM ---------------------------


class DashRecordCase(ConfigCase):
    def seed_drm(self, url, digest, name, channel, kid, license_json, **fields):
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.addCleanup(self.db.close)
        self.sid = insert_source(
            self.db, url, channel, channel_name=name, url_hash=digest, origin='urllist:tvb',
            container='dash', encryption='cenc', drm='clearkey', keyformat=CLEARKEY_KEYFORMAT,
            kid=kid, drm_key=license_json, **fields,
        )


class TestRecordKeepsManifestDrm(DashRecordCase):
    """record() 不得用 MPD 声明覆盖清单 drm，也不得把 drm_key 写成 NULL（§5.3/§7.2）。"""

    def setUp(self):
        super().setUp()
        self.seed_drm('http://x/v.mpd?sig=1', 'h', '無線新聞台', '无线新闻', GOOD_KID_HEX, LICENSE_J)
        self.v = Verifier(self.cfg, self.db, DashNet({}))

    def test_invalid_inline_key_cannot_activate_even_with_probe_kid_or_caps_change(self):
        result = probe_dash(_dash_net(), 'http://x/v.mpd', None,
                            expect_drm='clearkey', expect_kid=GOOD_KID_HEX)
        for raw in (None, '{bad', '{}', '{"keys":[{"k":"AAAA"}]}',
                    '{"k":"' + GOOD_KID_HEX + '","kid":"' + BAD_KID_HEX + '"}'):
            with self.subTest(raw=raw):
                self.db.execute("UPDATE sources SET drm_key=?,quality_tier='qualified',media_verified_at=?",
                                (raw, utcnow()))
                row = self.db.query_one('SELECT * FROM sources')
                self.assertEqual(self.v.record(row, result, 5), 'need_key')
                self.db.execute("UPDATE sources SET quality_tier='qualified',media_verified_at=?", (utcnow(),))
                self.assertEqual(self.v.reevaluate_drm_pool()['promoted'], 0)
                self.assertEqual(self.db.query_one('SELECT profile FROM sources')['profile'], 'need-key')

    def test_drm_key_and_drm_preserved(self):
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (self.sid,))
        result = {**HD_MEDIA, 'alive': True, 'container': 'dash', 'type': 'DASH', 'encryption': 'cenc',
                  'drm': 'clearkey', 'keyformat': CLEARKEY_KEYFORMAT, 'kid': GOOD_KID_HEX,
                  'key_present': True, 'av': 'video', 'note': 'MPD:dynamic'}
        verdict = self.v.record(row, result, 5)
        self.assertEqual(verdict, 'ok')
        after = self.db.query_one('SELECT * FROM sources WHERE id=?', (self.sid,))
        self.assertEqual(after['drm'], 'clearkey')          # 未被宽泛声明覆盖
        self.assertEqual(after['drm_key'], LICENSE_J)        # drm_key 未被清空
        self.assertEqual(after['kid'], GOOD_KID_HEX)
        self.assertEqual(after['status'], 'active')
        self.assertEqual(after['profile'], 'media3-json')


FMP4 = b'\x00\x00\x00\x20ftypisom' + b'\x00' * 8 + b'hvcC\x01\x02\x03'


M3U_MEDIA = b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg1.ts\n'


class TestRedirectBaseEquivalence(unittest.TestCase):
    def test_non_redirect_is_byte_identical_to_old_logic(self):
        """不重定向：新逻辑 base=final_url 与旧逻辑 base=请求URL 产生的分片 URL 相同。"""
        req = 'http://h/dir/index.m3u8'
        net = RecordingNet({req: (200, M3U_MEDIA, 'application/vnd.apple.mpegurl'),
                            'http://h/dir/seg1.ts': (200, FMP4 * 200, 'video/mp2t')})
        # final_map 为空 -> fetch_ex 返回 final==req（等价于"无重定向"）
        r = probe_m3u8(net, req, None)
        self.assertTrue(r['alive'])
        old_logic = urljoin(req, 'seg1.ts')          # 改动前：以请求 URL 为 base
        new_logic = urljoin(req, 'seg1.ts')
        self.assertEqual(old_logic, new_logic)
        self.assertIn(old_logic, net.requested)
        self.assertNotIn('http://h/seg1.ts', net.requested)

    def test_redirect_uses_final_url(self):
        req = 'http://h/gw.m3u8'
        final = 'http://h/sess/xyz/index.m3u8'
        net = RecordingNet({req: (200, M3U_MEDIA, 'application/vnd.apple.mpegurl'),
                            'http://h/sess/xyz/seg1.ts': (200, FMP4 * 200, 'video/mp2t')},
                           final_map={req: final})
        r = probe_m3u8(net, req, None)
        self.assertTrue(r['alive'])
        self.assertIn('http://h/sess/xyz/seg1.ts', net.requested)
        self.assertNotIn('http://h/seg1.ts', net.requested)


class TestRecordTransientFailureKeepsManifestDrm(DashRecordCase):
    """B：单次瞬时网络失败后，record() 不得清空清单 drm/kid。

    失败即缺陷：probe_dash 失败结果不带 drm/kid，record() 的 fail/abnormal 分支
    仍无条件 UPDATE drm/kid 列为 ''，于是清单 provenance 丢失；下一轮
    _select_batch 用 expect_drm='' 重探 -> MPD 的 Widevine 节点使分类漂移为
    widevine/need-key，源被永久踢出 media3-json 投递。
    """

    def setUp(self):
        super().setUp()
        self.seed_drm('http://x/transient.mpd', 'h1', '翡翠台', 'TVB翡翠台', KID_HEX, LICENSE,
                      url_key='k1', profile='direct')

    def test_transient_failure_preserves_drm_and_kid(self):
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (self.sid,))
        net = RecordingNet(responses={}, fail={'http://x/transient.mpd'})
        res = probe(net, row['url'], 'qa', expect_drm=row['drm'], expect_kid=row['kid'])
        self.assertFalse(res['alive'])
        Verifier(self.cfg, self.db, net).record(row, res, 1)
        after = self.db.query_one('SELECT drm, kid FROM sources WHERE id=?', (self.sid,))
        self.assertEqual(after['drm'], 'clearkey',
                         '瞬时失败后 drm 被清空 -> 下一轮 expect_drm 丢失，分类漂移')
        self.assertEqual(after['kid'], KID_HEX,
                         '瞬时失败后 kid 被清空')


OTHER_KID_HEX = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'


URL = 'http://fixture-40.example.invalid/__cl/slocalr43/__c/ott_J_hevc/__f/index.mpd'


class TestRecordDrmProvenance(DashRecordCase):
    def setUp(self):
        super().setUp()
        self.cfg.settings['verify_cache_hours'] = -1  # cutoff in the future for _select_batch
        self.seed_drm(URL, 'h1', '無線新聞台', '无线新闻', KID_HEX, LICENSE,
                      url_key='k1', profile='direct')
        self.v = Verifier(self.cfg, self.db, None)

    def _row(self):
        return self.db.query_one('SELECT * FROM sources WHERE id=?', (self.sid,))

    def test_transient_failure_preserves_manifest_drm_and_kid(self):
        """瞬时失败结果不含 drm/kid -> record 后库中清单身份原值保留。"""
        res = {'alive': False, 'why': 'OSError', 'container': 'dash', 'type': 'DASH'}
        verdict = self.v.record(self._row(), res, 1)
        self.assertEqual(verdict, 'fail')
        after = self._row()
        self.assertEqual(after['drm'], 'clearkey')
        self.assertEqual(after['kid'], KID_HEX)
        self.assertEqual(after['drm_key'], LICENSE)      # drm_key 任何分支都不写
        # 下一轮：_select_batch 取到的行 expect_drm 仍为 clearkey（不漂移成 widevine）
        batch = self.v._select_batch(50)
        hit = [r for r in batch if r['id'] == self.sid]
        self.assertEqual(len(hit), 1, '该源应仍在 _select_batch 中')
        self.assertEqual(hit[0]['drm'], 'clearkey')
        self.assertEqual(hit[0]['kid'], KID_HEX)

    def test_abnormal_kid_mismatch_keeps_manifest_identity(self):
        """kid_mismatch（结果带 MPD 的 kid）不得用 MPD kid 覆盖清单 kid。"""
        res = {'alive': False, 'why': 'kid不一致', 'verdict_reason': 'kid_mismatch',
               'container': 'dash', 'type': 'DASH', 'encryption': 'cenc', 'kid': OTHER_KID_HEX}
        self.v.record(self._row(), res, 1)
        after = self._row()
        self.assertEqual(after['drm'], 'clearkey')       # 保留清单 drm
        self.assertEqual(after['kid'], KID_HEX)          # 不被 MPD 的 kid 篡改
        self.assertEqual(after['drm_key'], LICENSE)

    def test_static_vod_preserves_identity(self):
        """static(点播) 的 abnormal 结果不带 drm -> 清单身份保留。"""
        res = {'alive': False, 'why': '点播(static)', 'verdict_reason': 'vod(static)',
               'container': 'dash', 'type': 'DASH'}
        self.v.record(self._row(), res, 1)
        after = self._row()
        self.assertEqual(after['drm'], 'clearkey')
        self.assertEqual(after['kid'], KID_HEX)

    def test_fail_preserves_container_encryption_keyformat(self):
        """同类面：container/encryption/keyformat 也不被空结果覆盖。"""
        res = {'alive': False, 'why': 'URLError', 'type': 'DASH'}
        self.v.record(self._row(), res, 1)
        after = self._row()
        self.assertEqual(after['container'], 'dash')
        self.assertEqual(after['encryption'], 'cenc')
        self.assertEqual(after['keyformat'], CLEARKEY_KEYFORMAT)

    def test_ok_branch_still_writes_probe_values(self):
        """ok 分支照常写探测值（result 优先）。"""
        res = {**HD_MEDIA, 'alive': True, 'container': 'dash', 'type': 'DASH', 'encryption': 'cenc',
               'drm': 'clearkey', 'keyformat': CLEARKEY_KEYFORMAT, 'kid': KID_HEX,
               'key_present': True, 'av': 'video'}
        verdict = self.v.record(self._row(), res, 1)
        self.assertEqual(verdict, 'ok')
        after = self._row()
        self.assertEqual(after['drm'], 'clearkey')
        self.assertEqual(after['kid'], KID_HEX)
        self.assertEqual(after['profile'], 'media3-json')
        self.assertEqual(after['drm_key'], LICENSE)


if __name__ == '__main__':
    unittest.main()
