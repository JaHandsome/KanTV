# -*- coding: utf-8 -*-
"""verifier 单测：媒体级判定（本地构造十六进制/字节样本 + FakeNet，全部离线）。

P0 收口新增：
- AES-128 核心的外部已知答案测试（NIST FIPS-197 C.1 / SP 800-38A CBC）——独立于
  fixture 自造样本，避免"加密解密同一实现、AES 全错也恒过"的陷阱；
- parse_ext_x_key 表驱动（逐分片对齐）+ classify_encryption；
- AES-128 加密 HLS fixture（AC-1.1）+ 末分片失败回退首分片必须改用 keys[0]（§8-⑧）；
- R2 scheme 前置拦截（AC-2.1/2.5）；R4 能力门禁 + 只读重判（AC-4.x）；R3 签名 403（AC-3.6）。
"""
import contextlib
import os
import shutil
import ssl
import subprocess
import sys
import threading
import unittest
from unittest import mock
from unittest.mock import patch
from urllib.error import HTTPError, URLError

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import app.verifier as verifier_module
from app.db import iso_plus_hours, utcnow
from app.discovery import SourceDiscovery
from app.net import NetResolveError
from app.verifier import (
    Verifier, _AES_SBOX, _aes_cbc_decrypt, _aes_decrypt_block, _derive_hls_iv, _expand_key,
    _gf_mul, _is_signed_url, build_caps_required, check_caps, classify_encryption, mp4_judge,
    parse_ext_x_key, probe, probe_m3u8, sniff_segment, ts_judge,
)
from docker_private_sources_fixture import avc, make_ts_video, packet
from offline_fixtures import FakeNet, FlvNet, HD_MEDIA, LICENSE, ProbeNet, ServerCase, insert_source


class RecordingFakeNet(FakeNet):
    def __init__(self, responses, final_map=None):
        super().__init__(responses)
        self.final_map = final_map or {}
        self.requested = []

    def fetch_ex(self, url, ua=None, limit=393216, timeout=None):
        self.requested.append(url)
        return (*super().fetch(url, ua, limit, timeout), self.final_map.get(url, url))

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        return self.fetch_ex(url, ua, limit, timeout)[:3]


# ---------- 样本构造 ----------


def make_ts_pes_only():
    return packet(256, b'\0\0\1\xe0\0\0\x80\0\0') * 8


def make_fmp4():
    config = b'\1\x42\0\x2a\xff\xe1' + len(avc()).to_bytes(2, 'big') + avc()
    return b'\0\0\0\x0cftypisom' + (len(config)+8).to_bytes(4, 'big') + b'avcC' + config


def make_flv_video():
    """含视频 tag(9) 的 FLV 样本。"""
    return (b'FLV\x01\x05\x00\x00\x00\x09' +          # header(9) + prevtagsize(4)
            b'\x00\x00\x00\x00' +
            b'\x09\x00\x00\x04' + b'\x00' * 8 +        # tag9 header(11)
            b'\x01\x02\x03\x04' +                      # payload
            b'\x00\x00\x00\x00')                       # prev tag size


M3U_MEDIA = (b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg.ts\n'
             b'#EXTINF:6,\nseg0.ts\n')


class TestTsJudge(unittest.TestCase):
    def test_pmt_video(self):
        self.assertEqual(ts_judge(make_ts_video()), 'video(TS:H.264视频)')

    def test_pes_video(self):
        self.assertIn('video(TS:PES视频', ts_judge(make_ts_pes_only()))

    def test_too_small(self):
        self.assertEqual(ts_judge(b'\x47' * 100), '分片过小(100B)')


class TestMp4Judge(unittest.TestCase):
    def test_ftyp_avcC(self):
        j = mp4_judge(make_fmp4())
        self.assertTrue(j.startswith('video(fMP4(ftyp):H.264)'))

    def test_audio_only(self):
        data = b'\0\0\0\x0cftypisom\0\0\0\x24mp4a' + bytes(28)
        self.assertEqual(mp4_judge(data), 'audio-only(fMP4(ftyp):AAC)')

    def test_unknown(self):
        data = b'\x00\x00\x00\x20ftypisom' + b'\x00' * 32
        self.assertIn('未知编码', mp4_judge(data))


class TestSniffSegment(unittest.TestCase):
    def test_ts(self):
        j = sniff_segment(FakeNet({'http://x/seg.ts': (200, make_ts_video(), 'video/mp2t')}),
                          'http://x/seg.ts', None)
        self.assertEqual(j, 'video(TS:H.264视频)')

    def test_adts_audio(self):
        j = sniff_segment(FakeNet({'http://x/a.ts': (200, b'\xff\xf1' + b'\x00' * 1200, '')}),
                          'http://x/a.ts', None)
        self.assertEqual(j, 'audio-only(ADTS/MP3)')

    def test_html(self):
        j = sniff_segment(FakeNet({'http://x/s': (200, b'<!DOCTYPE html>' + b'x' * 500, 'text/html')}),
                          'http://x/s', None)
        self.assertEqual(j, 'html页')


class TestProbeM3u8(unittest.TestCase):
    def test_endlist_rejected(self):
        """ENDLIST = 点播，拒绝（直播源验收硬规则）。"""
        pl = b'#EXTM3U\n#EXT-X-ENDLIST\nseg.ts\n'
        r = probe_m3u8(FakeNet({'http://x/v.m3u8': (200, pl, '')}), 'http://x/v.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], '点播(ENDLIST)')

    def test_media_video(self):
        net = FakeNet({'http://x/live.m3u8': (200, M3U_MEDIA, ''),
                       'http://x/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/live.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))

    def test_master_follow_and_codecs(self):
        master = (b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS="avc1.4d401f,mp4a.40.2"\n'
                  b'media.m3u8\n')
        net = FakeNet({'http://x/master.m3u8': (200, master, ''),
                       'http://x/media.m3u8': (200, M3U_MEDIA, ''),
                       'http://x/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/master.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertEqual(r['av'], 'video')
        self.assertEqual(r['video_codec'], 'H.264')

    def test_not_m3u8(self):
        r = probe_m3u8(FakeNet({'http://x/a': (200, b'<html>404</html>', 'text/html')}),
                       'http://x/a', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], '非m3u8')

    def test_last_seg_retry(self):
        """末分片失败换第一个分片重试。"""
        net = FakeNet({'http://x/live.m3u8': (200, M3U_MEDIA, ''),
                       'http://x/seg.ts': (200, b'x' * 10, ''),          # 末分片过小
                       'http://x/seg0.ts': (200, make_ts_video(), '')})  # 首分片可用
        r = probe_m3u8(net, 'http://x/live.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))


class TestProbeM3u8NestedMaster(unittest.TestCase):
    """多级 master 修复：每层独立选变体、CODECS 不串层、循环/深度 fail-closed。

    根因：旧实现 variants 在循环外创建且恒取 variants[0]，第二层起重复抓第一层，
    把嵌套 master 的 URI 当分片，绕过嵌套 ENDLIST / AES-128 识别。
    """

    def test_master_master_media_each_level_once(self):
        top = (b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS="avc1.4d401f"\n'
               b'mid.m3u8\n')
        mid = (b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS="avc1.4d401f"\n'
               b'sub/media.m3u8\n')
        media = b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg.ts\n'
        net = RecordingFakeNet({'http://x/top.m3u8': (200, top, ''),
                                'http://x/mid.m3u8': (200, mid, ''),
                                'http://x/sub/media.m3u8': (200, media, ''),
                                'http://x/sub/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/top.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))
        # 每级 master 只请求一次，且最终嗅探真实分片
        self.assertEqual(net.requested.count('http://x/top.m3u8'), 1)
        self.assertEqual(net.requested.count('http://x/mid.m3u8'), 1)
        self.assertEqual(net.requested.count('http://x/sub/media.m3u8'), 1)
        self.assertIn('http://x/sub/seg.ts', net.requested)
        self.assertEqual(r['codecs'], ['avc1.4d401f', 'avc1.4d401f'])

    def test_nested_endlist_rejected_not_treated_as_segment(self):
        top = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmid.m3u8\n'
        mid = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nsub/media.m3u8\n'
        media = b'#EXTM3U\n#EXT-X-ENDLIST\n#EXTINF:6,\nseg.ts\n'
        net = RecordingFakeNet({'http://x/top.m3u8': (200, top, ''),
                                'http://x/mid.m3u8': (200, mid, ''),
                                'http://x/sub/media.m3u8': (200, media, ''),
                                'http://x/sub/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/top.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], '点播(ENDLIST)')
        # 嵌套 media 清单被当作下一层正文抓取，而非把其 URI 当分片
        self.assertIn('http://x/sub/media.m3u8', net.requested)
        self.assertNotIn('http://x/sub/seg.ts', net.requested)

    def test_nested_aes128_key_fetched_and_decrypted(self):
        top = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmid.m3u8\n'
        mid = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nenc.m3u8\n'
        media = (b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n'
                 b'#EXT-X-KEY:METHOD=AES-128,URI="key.bin"\n#EXTINF:6,\nseg.ts\n')
        ct = _cbc_encrypt(make_ts_video(), KEY16, bytes(16))   # media_seq 0 + idx 0 -> IV=0
        net = RecordingFakeNet({'http://x/top.m3u8': (200, top, ''),
                                'http://x/mid.m3u8': (200, mid, ''),
                                'http://x/enc.m3u8': (200, media, ''),
                                'http://x/key.bin': (200, KEY16, ''),
                                'http://x/seg.ts': (200, ct, 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/top.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))
        self.assertEqual(r['encryption'], 'aes128')
        self.assertTrue(r['key_present'])
        self.assertIn('http://x/key.bin', net.requested)

    def test_sibling_codecs_does_not_pollute_selected_branch(self):
        """跳过纯音频变体。视频变体却只收到音频时必须拦截。"""
        master = (b'#EXTM3U\n'
                  b'#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS="mp4a.40.2"\nfirst.m3u8\n'
                  b'#EXT-X-STREAM-INF:BANDWIDTH=2,CODECS="avc1.4d401f"\nsecond.m3u8\n')
        media = b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nseg.ts\n'
        net = RecordingFakeNet({'http://x/master.m3u8': (200, master, ''),
                                'http://x/second.m3u8': (200, media, ''),
                                'http://x/seg.ts': (200, b'\xff\xf1' + b'\x00' * 1200, '')})
        r = probe_m3u8(net, 'http://x/master.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertEqual(r['codecs'], ['avc1.4d401f'])
        self.assertEqual(r['av'], 'audio-only')
        self.assertEqual(r['verdict_reason'], 'audio_only')
        self.assertNotIn('http://x/first.m3u8', net.requested)

    def test_self_reference_bounded(self):
        top = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\ntop.m3u8\n'
        net = RecordingFakeNet({'http://x/top.m3u8': (200, top, '')})
        r = probe_m3u8(net, 'http://x/top.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], 'master循环')
        self.assertEqual(net.requested.count('http://x/top.m3u8'), 1)

    def test_ab_a_cycle_bounded(self):
        a = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nb.m3u8\n'
        b = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8\n'
        net = RecordingFakeNet({'http://x/a.m3u8': (200, a, ''),
                                'http://x/b.m3u8': (200, b, '')})
        r = probe_m3u8(net, 'http://x/a.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], 'master循环')
        self.assertEqual(net.requested.count('http://x/a.m3u8'), 1)
        self.assertEqual(net.requested.count('http://x/b.m3u8'), 1)

    def test_three_master_descents_then_media_ok(self):
        l0 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nl1.m3u8\n'
        l1 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nl2.m3u8\n'
        l2 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmedia.m3u8\n'
        media = b'#EXTM3U\n#EXTINF:6,\nseg.ts\n'
        net = RecordingFakeNet({'http://x/l0.m3u8': (200, l0, ''),
                                'http://x/l1.m3u8': (200, l1, ''),
                                'http://x/l2.m3u8': (200, l2, ''),
                                'http://x/media.m3u8': (200, media, ''),
                                'http://x/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/l0.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))

    def test_over_three_masters_fail_closed(self):
        l0 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nl1.m3u8\n'
        l1 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nl2.m3u8\n'
        l2 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nl3.m3u8\n'
        l3 = b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmedia.m3u8\n'
        media = b'#EXTM3U\n#EXTINF:6,\nseg.ts\n'
        net = RecordingFakeNet({'http://x/l0.m3u8': (200, l0, ''),
                                'http://x/l1.m3u8': (200, l1, ''),
                                'http://x/l2.m3u8': (200, l2, ''),
                                'http://x/l3.m3u8': (200, l3, ''),
                                'http://x/media.m3u8': (200, media, ''),
                                'http://x/seg.ts': (200, make_ts_video(), 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/l0.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['why'], 'master嵌套过深')
        # 嵌套 master 不得当媒体列表：第 4 层 child 与分片都不应被嗅探
        self.assertNotIn('http://x/media.m3u8', net.requested)
        self.assertNotIn('http://x/seg.ts', net.requested)


class TestProbeFlv(unittest.TestCase):
    def test_flv_video(self):
        r = probe(FlvNet(make_flv_video()), 'http://x/live.flv', None)
        self.assertEqual(r['type'], 'FLV')
        self.assertTrue(r['alive'])
        self.assertEqual(r['av'], 'video')
        self.assertEqual(r['verdict_reason'], 'no_audio')
        self.assertFalse(r['has_keyframe'])

    def test_flv_not_flv(self):
        r = probe(FlvNet(b'NOTFLV' + b'x' * 200), 'http://x/bad.flv', None)
        self.assertFalse(r['alive'])
        self.assertIn('非FLV', r['why'])

    def test_flv_uses_media_slot_and_remaining_round_budget(self):
        net = FlvNet(TimeoutError())
        gate = threading.BoundedSemaphore(1)
        wrapped = verifier_module._RoundNet(net, 3, 8, gate)
        with patch('app.flv.time', net), patch('app.verifier.time', net):
            self.assertEqual(probe(wrapped, 'http://x/live.flv')['why'], 'TimeoutError')
            self.assertEqual(net.calls, [('http://x/live.flv', 4 << 20, 8, 3, 5)])
            self.assertTrue(gate.acquire(False))
            net.now = 3
            with self.assertRaises(verifier_module._RoundExpired):
                probe(wrapped, 'http://x/live.flv')
            self.assertEqual(len(net.calls), 1)

    def test_flv_http_status_retained_for_backoff(self):
        url = 'http://x/live.flv'
        result = probe(FlvNet(HTTPError(url, 403, 'denied', {}, None)), url)
        self.assertFalse(result['alive'])
        self.assertEqual(result['code'], 403)


# =====================================================================================
# P0 收口：AES-128 / 加密解析 / 门禁 / 6 分类
# =====================================================================================

# ---------- 本地 AES-128 加密（fixture 构造用；只用 verifier 的 S-box/密钥扩展，
#            正确性由下方 NIST KAT 独立保证）----------
def _ark(s, rk):
    for i in range(16):
        s[i] ^= rk[i]


def _shift_rows(s):
    out = list(s)
    for r in range(4):
        for c in range(4):
            out[r + 4 * c] = s[r + 4 * ((c + r) % 4)]
    return out


def _mix_columns(s):
    for c in range(4):
        a0, a1, a2, a3 = s[4 * c], s[4 * c + 1], s[4 * c + 2], s[4 * c + 3]
        s[4 * c] = _gf_mul(a0, 2) ^ _gf_mul(a1, 3) ^ a2 ^ a3
        s[4 * c + 1] = a0 ^ _gf_mul(a1, 2) ^ _gf_mul(a2, 3) ^ a3
        s[4 * c + 2] = a0 ^ a1 ^ _gf_mul(a2, 2) ^ _gf_mul(a3, 3)
        s[4 * c + 3] = _gf_mul(a0, 3) ^ a1 ^ a2 ^ _gf_mul(a3, 2)


def _encrypt_block(block, rk):
    s = list(block)
    _ark(s, rk[0])
    for rnd in range(1, 10):
        s = [_AES_SBOX[b] for b in s]
        s = _shift_rows(s)
        _mix_columns(s)
        _ark(s, rk[rnd])
    s = [_AES_SBOX[b] for b in s]
    s = _shift_rows(s)
    _ark(s, rk[10])
    return bytes(s)


def _cbc_encrypt(plaintext, key, iv):
    """AES-128-CBC + PKCS7（与真实 HLS 分片一致）。"""
    pad = 16 - (len(plaintext) % 16)
    data = plaintext + bytes([pad]) * pad
    rk = _expand_key(key)
    out, prev = bytearray(), iv
    for i in range(0, len(data), 16):
        enc = _encrypt_block(bytes(a ^ b for a, b in zip(data[i:i + 16], prev)), rk)
        out += enc
        prev = enc
    return bytes(out)


KEY16 = bytes.fromhex('000102030405060708090a0b0c0d0e0f')


class TestAesKat(unittest.TestCase):
    """外部已知答案测试：独立于自造 fixture，钉死 AES 实现正确性。"""

    def test_fips_197_appendix_c1_block(self):
        # FIPS-197 C.1：key=000102...0f, pt=00112233...ff, ct=69c4e0d86a7b0430d8cdb78070b4c55a
        ct = bytes.fromhex('69c4e0d86a7b0430d8cdb78070b4c55a')
        pt = bytes.fromhex('00112233445566778899aabbccddeeff')
        self.assertEqual(_aes_decrypt_block(ct, _expand_key(KEY16)), pt)

    def test_sp800_38a_aes128_cbc(self):
        # SP 800-38A F.2.1（AES-128-CBC）：4 块密文解出 4 块明文（含 IV 链式）
        key = bytes.fromhex('2b7e151628aed2a6abf7158809cf4f3c')
        iv = bytes.fromhex('000102030405060708090a0b0c0d0e0f')
        ct = bytes.fromhex('7649abac8119b246cee98e9b12e9197d'
                           '5086cb9b507219ee95db113a917678b2')
        pt = _aes_cbc_decrypt(ct, key, iv)
        self.assertEqual(pt.hex(),
                         '6bc1bee22e409f96e93d7e117393172a'
                         'ae2d8a571e03ac9c9eb76fac45af8e51')

    def test_cbc_prefix_mode_no_unpad_and_chain(self):
        # 前缀模式：仅解前 ceil(N/16) 块、不去 PKCS7；整段模式去填充
        data = bytes(range(48))
        ct = _cbc_encrypt(data, KEY16, bytes(16))
        full = _aes_cbc_decrypt(ct, KEY16, bytes(16))
        self.assertEqual(full, data)                       # 整段 -> 去填充还原
        pref = _aes_cbc_decrypt(ct, KEY16, bytes(16), max_bytes=20)
        self.assertEqual(pref, data[:20])                  # 20 字节 -> 2 块(32B)截前 20


class TestParseExtXKey(unittest.TestCase):
    """parse_ext_x_key 表驱动 + 逐分片对齐（AC-1.6）。"""

    def test_multi_key_aligned_per_segment(self):
        pl = ('#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:0\n'
              '#EXTINF:6,\nseg0.ts\n#EXTINF:6,\nseg1.ts\n#EXTINF:6,\nseg2.ts\n'
              '#EXT-X-KEY:METHOD=AES-128,URI="k.bin"\n'
              '#EXTINF:6,\nseg3.ts\n#EXTINF:6,\nseg4.ts\n')
        kv = parse_ext_x_key(pl)
        self.assertEqual(len(kv['segs']), 5)
        self.assertEqual(len(kv['keys']), 5)
        self.assertIsNone(kv['keys'][0])                   # 前 3 段无 KEY
        self.assertIsNone(kv['keys'][2])
        self.assertIsNotNone(kv['keys'][3])                # 后 2 段生效
        self.assertIsNotNone(kv['keys'][4])
        self.assertEqual(kv['keys'][3]['method'], 'AES-128')
        self.assertEqual(kv['keys'][3]['uri'], 'k.bin')

    def test_method_none_resets(self):
        pl = ('#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="k"\nseg0.ts\n'
              '#EXT-X-KEY:METHOD=NONE\nseg1.ts\n')
        kv = parse_ext_x_key(pl)
        self.assertIsNotNone(kv['keys'][0])
        self.assertIsNone(kv['keys'][1])

    def test_media_sequence_and_iv(self):
        pl = ('#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n'
              '#EXT-X-KEY:METHOD=AES-128,URI="k",IV=0x00000000000000000000000000000009\n'
              'seg0.ts\n')
        kv = parse_ext_x_key(pl)
        self.assertEqual(kv['media_sequence'], 7)
        self.assertEqual(kv['keys'][0]['iv'],
                         '0x00000000000000000000000000000009')


class TestClassifyEncryption(unittest.TestCase):
    def test_triples(self):
        cases = [
            (None, ('', '', '')),
            ({'method': 'NONE'}, ('', '', '')),
            ({'method': 'AES-128', 'keyformat': 'identity'}, ('aes128', '', 'identity')),
            ({'method': 'SAMPLE-AES', 'keyformat': 'identity'}, ('sample-aes', '', 'identity')),
            ({'method': 'SAMPLE-AES',
              'keyformat': 'urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed'},
             ('cbcs', 'widevine', 'urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed')),
            ({'method': 'SAMPLE-AES-CTR',
              'keyformat': 'urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95'},
             ('cenc', 'playready', 'urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95')),
        ]
        for key, want in cases:
            with self.subTest(key=key):
                self.assertEqual(classify_encryption(key), want)


class TestAesHlsFixture(unittest.TestCase):
    """AC-1.1：AES-128 加密 HLS fixture 解出 video 且 encryption='aes128'。"""

    def test_map_follows_segment_and_uses_key_at_map_declaration(self):
        iv = bytes(range(16))
        pl = (b'#EXTM3U\n#EXT-X-MAP:URI="old"\n#EXTINF:1,\na\n'
              b'#EXT-X-KEY:METHOD=AES-128,URI="key",IV=0x' + iv.hex().encode() + b'\n'
              b'#EXT-X-MAP:URI="new"\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nb\n#EXTINF:1,\nc\n')
        responses = {'live': pl, 'old': b'first', 'new': _cbc_encrypt(b'second', KEY16, iv),
                     'key': KEY16, 'a': b'a', 'b': b'b', 'c': b'c'}
        net = RecordingFakeNet({'http://x/'+k: (200, v, '') for k, v in responses.items()})
        capture = []
        with mock.patch('app.verifier._inspect', return_value=HD_MEDIA) as inspect:
            result = probe_m3u8(net, 'http://x/live', None, capture=capture)
        self.assertEqual((result['encryption'], result['key_present']), ('aes128', True))
        self.assertEqual([c.args for c in inspect.call_args_list],
                         [(b'a', b'first'), (b'b', b'second'), (b'c', b'second')])
        self.assertEqual(capture, [b'first', b'a', b'second', b'b', b'c'])
        self.assertEqual(net.requested.count('http://x/new'), 1)

    def test_encrypted_map_without_iv_cannot_borrow_segment_sequence(self):
        pl = (b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n'
              b'#EXT-X-MAP:URI="init"\n#EXTINF:1,\na\n')
        net = RecordingFakeNet({'http://x/live': (200, pl, '')})
        result = probe_m3u8(net, 'http://x/live', None)
        self.assertFalse(result['alive'])
        self.assertEqual(result['verdict_reason'], 'init_undetermined')
        self.assertEqual(net.requested, ['http://x/live'])

    def test_plain_tail_cannot_clear_aes128_or_its_key(self):
        pl = (b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key.bin",KEYFORMAT="identity"\n'
              b'#EXTINF:1,\nvideo.ts\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nslate.ts\n')
        net = FakeNet({'http://x/live.m3u8': (200, pl, ''),
                       'http://x/key.bin': (200, KEY16, ''),
                       'http://x/video.ts': (200, _cbc_encrypt(make_ts_video(), KEY16, bytes(16)), ''),
                       'http://x/slate.ts': (200, make_ts_video(marker=2), '')})
        result = probe_m3u8(net, 'http://x/live.m3u8', None)
        self.assertEqual(result['sample_count'], 2)
        self.assertEqual((result['encryption'], result['keyformat'], result['key_present']),
                         ('aes128', 'identity', True))

    def test_aes128_encrypted_segment_detected_as_video(self):
        plain = make_ts_video()
        ct = _cbc_encrypt(plain, KEY16, bytes(16))     # media_seq 0 + idx 0 -> IV=0
        pl = (b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n'
              b'#EXT-X-KEY:METHOD=AES-128,URI="key.bin"\n'
              b'#EXTINF:6,\nseg.ts\n')
        net = FakeNet({'http://x/enc.m3u8': (200, pl, ''),
                       'http://x/key.bin': (200, KEY16, 'application/octet-stream'),
                       'http://x/seg.ts': (200, ct, 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/enc.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))
        self.assertEqual(r['encryption'], 'aes128')
        self.assertTrue(r['key_present'])

    def test_key_unreachable_is_not_fail(self):
        """密钥 URI 不可达 -> alive False 但 verdict_reason='key_unreachable'（判 abnormal）。"""
        pl = (b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="nope.bin"\n'
              b'#EXTINF:6,\nseg.ts\n')
        net = FakeNet({'http://x/enc.m3u8': (200, pl, '')})
        r = probe_m3u8(net, 'http://x/enc.m3u8', None)
        self.assertFalse(r['alive'])
        self.assertEqual(r['verdict_reason'], 'key_unreachable')
        self.assertEqual(r['encryption'], 'aes128')

    def test_retry_first_segment_uses_keys0(self):
        """§8-⑧：末分片解密失败回退首分片时必须改用 keys[0]（此处首段为明文）。"""
        plain = make_ts_video()
        # seg_plain 为明文 TS（keys[0]=None）；seg_bad 触发 aes-undecryptable（长度非对齐）
        pl = (b'#EXTM3U\n#EXTINF:6,\nseg_plain.ts\n'
              b'#EXT-X-KEY:METHOD=AES-128,URI="key.bin"\n#EXTINF:6,\nseg_bad.ts\n')
        net = FakeNet({'http://x/live.m3u8': (200, pl, ''),
                       'http://x/key.bin': (200, KEY16, ''),
                       'http://x/seg_plain.ts': (200, plain, 'video/mp2t'),
                       'http://x/seg_bad.ts': (200, b'\x01' * 17, '')})   # 17B 非对齐
        r = probe_m3u8(net, 'http://x/live.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))     # 若误用 keys[-1] 解明文会判不出
        self.assertEqual(r['encryption'], '')            # 回退到首段（明文）


class _RecordingNet(object):
    """记录 fetch 调用的假网络（验证 scheme 拦截不发起任何请求）。"""

    ua = 'test-ua'

    def __init__(self):
        self.fetched = []

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        self.fetched.append(url)
        raise OSError('should not be called')


class TestSchemeInterception(unittest.TestCase):
    """R2：不支持协议前置拦截（AC-2.1/2.5）。"""

    SCHEMES = ['rtmp', 'rtsp', 'rtp', 'udp', 'p2p', 'mitv', 'zlive', 'tvbus']

    def test_unsupported_scheme_no_network(self):
        for s in self.SCHEMES:
            net = _RecordingNet()
            r = probe(net, '%s://x/y' % s, None, unsupported_schemes=self.SCHEMES)
            self.assertTrue(r['unsupported'])
            self.assertEqual(r['reason'], 'scheme:' + s)
            self.assertEqual(net.fetched, [])            # 零网络请求

    def test_case_insensitive(self):
        net = _RecordingNet()
        r = probe(net, 'RTMP://x/y', None, unsupported_schemes=self.SCHEMES)
        self.assertTrue(r['unsupported'])

    def test_http_path_with_rtmp_not_blocked(self):
        """http://host/live.rtmp 的 scheme 是 http -> 不拦。"""
        r = probe(_RecordingNet(), 'http://host/live.rtmp', None,
                  unsupported_schemes=self.SCHEMES)
        self.assertNotIn('unsupported', r)


class TestCapsGate(unittest.TestCase):
    """R4：能力门禁纯函数（AC-4.1/4.4/4.5/4.6）。"""

    def test_build_caps_required(self):
        self.assertEqual(build_caps_required('hls', 'aes128', ''), {})
        self.assertEqual(build_caps_required('hls', '', ''), {})
        self.assertEqual(build_caps_required('hls', 'sample-aes', ''),
                         {'hls_sample_aes': True})
        self.assertEqual(build_caps_required('dash', 'cenc', 'clearkey'),
                         {'dash_clearkey': True})
        self.assertEqual(build_caps_required('hls', 'cenc', 'widevine'),
                         {'hls_cenc': True, 'widevine': True})

    def test_missing_cap_not_allowed(self):
        allowed, missing = check_caps({'dash_clearkey': True},
                                      {'version': '1.0.0', 'caps': {'dash_clearkey': False}})
        self.assertFalse(allowed)
        self.assertEqual(missing, 'dash_clearkey')

    def test_config_invalid_conservative_fail(self):
        for bad in (None, {}, {'caps': {'dash_clearkey': True}},
                    {'version': '1.0.0'}):
            allowed, missing = check_caps({'dash_clearkey': True}, bad)
            self.assertFalse(allowed)
            self.assertEqual(missing, 'caps_config_invalid')

    def test_plaintext_unaffected_by_bad_config(self):
        # 明文源 caps_required 为空 -> 恒通过（配置缺失不影响明文）
        self.assertEqual(check_caps({}, None), (True, ''))
        self.assertEqual(check_caps({}, {}), (True, ''))


def _insert(db, url, **kw):
    fields = dict(encryption='', container='', caps_required=None, profile='direct',
                  verdict_reason=None, drm=None, drm_key=None, kid=None)
    fields.update(kw)
    return insert_source(db, url, **fields)


# =====================================================================================
# 首次验证整批传输故障熔断（candidate 批次）
# =====================================================================================

class _RouteNet(object):
    """离线假网络：routes[url] 为异常实例/类（抛出）或 (status, body, ct)（返回）。"""

    ua = 'test-ua'

    def __init__(self, routes):
        self.routes = dict(routes)
        self.fetched = []
        self.lock = threading.Lock()

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=393216, timeout=None, budget_s=None):
        with self.lock:
            self.fetched.append(url)
        if url not in self.routes:
            raise OSError('no route: %s' % url)
        action = self.routes[url]
        if isinstance(action, BaseException):
            raise action
        if isinstance(action, type) and issubclass(action, BaseException):
            raise action('route error')
        st, body, ct = action
        return st, body[:limit], ct


class _MainThreadClock(object):
    """只让主线程的单调钟计数，并在第 trigger_call 次跳到 big。

    Verifier.run 的预算检查在主线程；worker 的 t0/耗时读取在子线程一律返回 now。
    time() 与 monotonic() 共用这一计数，旧桩替换整个 time 模块时两条路径一致。
    由此可确定性地"收齐 3 条结果后超时"，不依赖真实等待。
    """

    def __init__(self, trigger_call=4, now=1000.0, big=99999.0):
        self.main = threading.current_thread()
        self.trigger_call = trigger_call
        self.now = now
        self.big = big
        self.main_calls = 0

    def time(self):
        if threading.current_thread() is self.main:
            self.main_calls += 1
            if self.main_calls >= self.trigger_call:
                return self.big
        return self.now

    def monotonic(self):
        return self.time()


class TestBatchCircuitBreaker(ServerCase):
    """首次验证：整批传输层失败零落库；非传输/超时/不完整一律按原逻辑落库。"""

    def setUp(self):
        super().setUp()
        self.cfg.settings['limits']['verify_batch'] = 8
        self.cfg.settings['limits']['net_concurrency'] = 1

    def _run(self, routes):
        return Verifier(self.cfg, self.db, _RouteNet(routes)).run()

    def _verifications(self):
        return self.db.query_one('SELECT COUNT(*) AS c FROM verifications')['c']

    def _source(self, sid):
        return self.db.query_one(
            'SELECT status, fail_streak, last_verified, backoff_until '
            'FROM sources WHERE id=?', (sid,))

    def _check_transport_batch(self, prefix, failures, *, opens):
        urls = [f'http://x/{prefix}{i}.m3u8' for i in range(len(failures))]
        sids = [_insert(self.db, url) for url in urls]
        res = self._run(dict(zip(urls, failures)))
        self.assertIs(res['circuit_open'], opens)
        self.assertEqual(self._verifications(), 0 if opens else len(urls))
        self.assertEqual(res['fail'], 0 if opens else len(urls))
        for sid in sids:
            row = self._source(sid)
            self.assertEqual(row['fail_streak'], 0 if opens else 1)
            if opens:
                self.assertEqual(row['status'], 'candidate')
                self.assertIsNone(row['last_verified'])
                self.assertIsNone(row['backoff_until'])
        return res

    def test_all_urlerror_opens_circuit_without_db_writes(self):
        res = self._check_transport_batch('c', [URLError('dns') for _ in range(3)], opens=True)
        self.assertIs(res['timeout'], False)
        self.assertEqual(res['batch'], 3)

    def test_all_net_resolve_error_opens_circuit(self):
        errors = [NetResolveError('blocked non-public') for _ in range(3)]
        self._check_transport_batch('r', errors, opens=True)

    def test_all_ssl_errors_open_circuit(self):
        self._check_transport_batch('s', [
            ssl.SSLError('tls'), ssl.SSLEOFError('tls eof'),
            ssl.SSLError('tls again'), ssl.SSLEOFError('tls eof again'),
        ], opens=True)

    def test_two_transport_failures_do_not_open_circuit(self):
        self._check_transport_batch('two', [URLError('dns'), OSError('down')], opens=False)

    def test_two_transport_plus_http_error_records_all(self):
        self._check_transport_batch('mix', [
            URLError('dns'), OSError('down'), HTTPError('http://x/mix2.m3u8', 500, 'err', {}, None),
        ], opens=False)

    def test_all_http_and_html_failures_do_not_open_circuit(self):
        self._check_transport_batch('h', [
            HTTPError('http://x/h0.m3u8', 404, 'nf', {}, None),
            HTTPError('http://x/h1.m3u8', 500, 'err', {}, None),
            (200, b'<html>blocked</html>' + b'x' * 100, 'text/html'),
        ], opens=False)

    def test_exhausted_budget_never_counts_as_a_failed_source(self):
        sid = _insert(self.db, 'expired')
        self.cfg.settings['limits']['verify_budget_min'] = 0
        with mock.patch.object(verifier_module, 'probe') as probe:
            result = self._run({})
        probe.assert_not_called()
        self.assertTrue(result['timeout'])
        self.assertEqual(self._verifications(), 0)
        self.assertEqual(self._source(sid)['fail_streak'], 0)

    def test_all_workers_stalled_stop_at_deadline_without_late_writes(self):
        _insert(self.db, 'slow')
        _insert(self.db, 'queued')
        self.cfg.settings['limits']['verify_budget_min'] = 0.002
        release = threading.Event()
        done = threading.Event()

        def stall(*args, **kwargs):
            release.wait(3)
            done.set()
            return {'alive': False}

        with mock.patch.object(verifier_module, 'probe', side_effect=stall) as probe:
            try:
                result = self._run({})
                self.assertTrue(result['timeout'])
                self.assertFalse(done.is_set())
                self.assertFalse(result['circuit_open'])
            finally:
                release.set()
            self.assertTrue(done.wait(1))
            self.assertEqual(probe.call_count, 1)
        self.assertEqual(self._verifications(), 0)

    def test_worker_elapsed_and_nested_requests_use_remaining_budget(self):
        _insert(self.db, 'sample')
        self.cfg.settings['limits']['verify_budget_min'] = 0.1
        net = mock.Mock(ua='test')
        net.fetch_ex.return_value = (200, b'', '', 'sample')
        main = threading.current_thread()
        worker_times = iter([10.0, 10.25, 10.5, 10.75])

        def probe(client, url, ua, **kwargs):
            client.fetch_ex(url, ua, 1)
            client.fetch(url, ua, 1)
            return {'alive': False}

        with (mock.patch.object(verifier_module, 'time') as clock,
              mock.patch.object(verifier_module, 'probe', side_effect=probe)):
            clock.monotonic.side_effect = lambda: (
                10.0 if threading.current_thread() is main else next(worker_times))
            result = Verifier(self.cfg, self.db, net).run()
            clock.time.assert_not_called()
        self.assertFalse(result['timeout'])
        self.assertEqual(net.fetch_ex.call_args.kwargs['budget_s'], 5.75)
        self.assertEqual(net.fetch.call_args.kwargs['budget_s'], 5.5)
        self.assertEqual(self.db.query_one('SELECT duration_ms FROM verifications')['duration_ms'], 750)

    def test_wall_clock_jump_does_not_expire_verify_budget(self):
        """墙上时钟前跳不得提前用完验证预算；预算按单调钟走。"""
        urls = ['http://x/jump%d.m3u8' % i for i in range(4)]
        for url in urls:
            _insert(self.db, url)
        self.cfg.settings['limits']['verify_budget_min'] = 1
        main = threading.current_thread()
        wall_calls = [0]

        def wall_time():
            if threading.current_thread() is main:
                wall_calls[0] += 1
                if wall_calls[0] >= 2:
                    return 1_010_000.0
            return 1_000_000.0

        routes = {url: HTTPError(url, 404, 'nf', {}, None) for url in urls}
        with mock.patch('app.verifier.time.time', side_effect=wall_time), \
                mock.patch('app.verifier.time.monotonic', return_value=5_000.0):
            res = self._run(routes)
        self.assertIs(res['timeout'], False)
        self.assertEqual(self._verifications(), 4)
        self.assertEqual(res['fail'], 4)

    def test_verify_budget_expires_on_monotonic_clock_when_wall_steps_back(self):
        """单调钟走完预算就必须停；墙上时钟回拨不能把预算重新撑开。"""
        urls = ['http://x/back%d.m3u8' % i for i in range(4)]
        for url in urls:
            _insert(self.db, url)
        self.cfg.settings['limits']['verify_budget_min'] = 1
        main = threading.current_thread()
        mono_calls = [0]

        def mono_time():
            if threading.current_thread() is main:
                mono_calls[0] += 1
                if mono_calls[0] >= 3:  # 建立截止、提交后换算剩余预算、收齐第一条
                    return 1_120.0
            return 1_000.0

        def wall_time():
            if threading.current_thread() is main and mono_calls[0] >= 1:
                return 900_000.0
            return 1_000_000.0

        routes = {url: HTTPError(url, 404, 'nf', {}, None) for url in urls}
        with mock.patch('app.verifier.time.time', side_effect=wall_time), \
                mock.patch('app.verifier.time.monotonic', side_effect=mono_time):
            res = self._run(routes)
        self.assertIs(res['timeout'], True)
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(self._verifications(), 1)
        self.assertEqual(res['fail'], 1)

    def test_timeout_blocks_circuit(self):
        """mock 时钟：收齐 3 条传输失败后超时 -> 谓词为真但完整性门禁拒绝熔断。"""
        urls = ['http://x/to%d.m3u8' % i for i in range(4)]
        for u in urls:
            _insert(self.db, u)
        self.cfg.settings['limits']['verify_budget_min'] = 1
        clock = _MainThreadClock(trigger_call=5)  # 含提交后换算剩余预算的一次读钟
        with mock.patch.object(verifier_module, 'time', clock):
            res = self._run({u: URLError('dns') for u in urls})
        self.assertIs(res['timeout'], True)
        self.assertIs(res['circuit_open'], False)      # 不得用超时前的部分样本代表整批
        self.assertEqual(self._verifications(), 3)     # 已收齐的 3 条按原逻辑落库
        self.assertEqual(res['fail'], 3)
        self.assertEqual(
            self.db.query_one('SELECT COUNT(*) AS c FROM sources WHERE fail_streak=1')['c'], 3)

    def test_incomplete_results_block_circuit(self):
        """future 异常导致结果未收齐（3 传输 + 1 异常）-> 谓词为真但不得熔断。"""
        urls = ['http://x/inc%d.m3u8' % i for i in range(4)]
        sids = [_insert(self.db, u) for u in urls]
        boom = urls[0]

        def fake_probe(net, url, ua=None, **kwargs):
            if url == boom:
                raise RuntimeError('boom')
            return {'alive': False, 'why': 'URLError'}

        with mock.patch.object(verifier_module, 'probe', side_effect=fake_probe):
            res = self._run({u: URLError('dns') for u in urls})
        self.assertIs(res['timeout'], False)
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(self._verifications(), 3)
        boom_row = self._source(sids[0])
        self.assertIsNone(boom_row['last_verified'])
        self.assertEqual(boom_row['fail_streak'], 0)

    def test_batch_predicate_transport_only(self):
        def r(why, alive=False, vr=None):
            d = {'alive': alive, 'why': why}
            if vr is not None:
                d['verdict_reason'] = vr
            return ({'id': 1}, d, 1)

        self.assertTrue(Verifier._should_circuit_open(
            [r('URLError'), r('NetResolveError'), r('SSLError')]))
        self.assertTrue(Verifier._should_circuit_open(
            [r('x', vr='SSLEOFError'), r('x', vr='URLError'), r('x', vr='OSError')]))
        self.assertFalse(Verifier._should_circuit_open([r('URLError'), r('OSError')]))
        self.assertFalse(Verifier._should_circuit_open(
            [r('URLError'), r('OSError'), r('URLError', alive=True)]))
        self.assertFalse(Verifier._should_circuit_open(
            [r('URLError'), r('OSError'), r('HTTPError')]))
        self.assertFalse(Verifier._should_circuit_open(
            [r('URLError'), r('OSError'), r('NetPolicyError')]))
        self.assertFalse(Verifier._should_circuit_open([r(''), r(''), r('')]))

    def _spy_transactions(self):
        calls = []
        real = self.db.transaction

        @contextlib.contextmanager
        def wrapped():
            calls.append(1)
            with real() as conn:
                yield conn

        self.db.transaction = wrapped
        return calls

    def test_verify_round_writes_the_batch_in_one_transaction(self):
        """非熔断轮把整批 verifications 和 sources 更新放进同一次提交。"""
        urls = ['http://x/batch-ok-%d.m3u8' % i for i in range(2)]
        sids = [_insert(self.db, u) for u in urls]
        calls = self._spy_transactions()
        ok = {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'container': 'hls'}
        with mock.patch.object(verifier_module, 'probe', return_value=ok):
            res = self._run({})
        self.assertEqual(len(calls), 1)
        self.assertEqual(res['ok'], 2)
        self.assertIs(res['circuit_open'], False)
        self.assertEqual(self._verifications(), 2)
        for sid in sids:
            self.assertEqual(self._source(sid)['status'], 'active')

    def test_verify_round_isolates_one_failed_record(self):
        """单条落库失败只回滚该条；同批另一条的验证记录和状态保留。"""
        good = _insert(self.db, 'http://x/iso-good.m3u8')
        bad = _insert(self.db, 'http://x/iso-bad.m3u8')
        calls = self._spy_transactions()
        real = Verifier._apply_record

        def apply(verifier, conn, source, result, duration_ms):
            verdict = real(verifier, conn, source, result, duration_ms)
            if source['id'] == bad:
                raise RuntimeError('record failed')
            return verdict

        ok = {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'container': 'hls'}
        with mock.patch.object(Verifier, '_apply_record', apply):
            with mock.patch.object(verifier_module, 'probe', return_value=ok):
                res = self._run({})
        self.assertEqual(len(calls), 1)
        self.assertEqual(res['ok'], 1)
        self.assertEqual(self._source(good)['status'], 'active')
        self.assertEqual(self._source(bad)['status'], 'candidate')
        self.assertIsNone(self._source(bad)['last_verified'])
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM verifications WHERE source_id=?', (good,))['c'], 1)
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) AS c FROM verifications WHERE source_id=?', (bad,))['c'], 0)


class TestRecordSixClass(ServerCase):
    """R3/R4：record() 6 分类 + 密钥缺口优先 + 签名 403 expired（AC-3.6/4.4）。"""

    def setUp(self):
        super().setUp()
        self.v = Verifier(self.cfg, self.db, _RecordingNet())

    def test_guarded_record_release_rolls_back_with_batch(self):
        sid = _insert(self.db, 'synthetic')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        with self.assertRaisesRegex(RuntimeError, 'abort'):
            with self.db.transaction() as conn:
                self.v._guarded_record(conn, row, {'alive': False, 'why': 'offline'}, 5)
                self.assertTrue(conn.in_transaction)
                self.assertEqual(conn.execute('SELECT COUNT(*) FROM verifications').fetchone()[0], 1)
                raise RuntimeError('abort')
        self.assertFalse(self.db.query('SELECT 1 FROM verifications'))
        self.assertIsNone(self.db.query_one('SELECT last_verified FROM sources')['last_verified'])

    def test_need_key_when_key_missing(self):
        sid = _insert(self.db, 'http://x/c.mpd', encryption='cenc', container='dash')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'container': 'dash',
                            'encryption': 'cenc', 'drm': 'widevine', 'key_present': False}, 50)
        cur = self.db.query_one('SELECT status, profile, verdict_reason FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'drm')
        self.assertEqual(cur['profile'], 'need-key')
        self.assertEqual(cur['verdict_reason'], 'missing_key')
        vr = self.db.query_one('SELECT result FROM verifications WHERE source_id=?', (sid,))
        self.assertEqual(vr['result'], 'need_key')

    def test_need_client_cap_when_caps_missing(self):
        # caps.hls_sample_aes=false -> sample-aes 且密钥可取 -> need_client_cap
        sid = _insert(self.db, 'http://x/s.m3u8', encryption='sample-aes', container='hls')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'container': 'hls',
                            'encryption': 'sample-aes', 'drm': '', 'key_present': True}, 50)
        cur = self.db.query_one('SELECT status, profile, verdict_reason FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'drm')
        self.assertEqual(cur['profile'], 'unsupported-drm')
        self.assertEqual(cur['verdict_reason'], 'caps:hls_sample_aes')

    def test_aes128_is_direct_ok(self):
        sid = _insert(self.db, 'http://x/a.m3u8')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'container': 'hls',
                            'encryption': 'aes128', 'drm': '', 'key_present': True}, 50)
        cur = self.db.query_one('SELECT status, profile, encryption FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'direct')
        self.assertEqual(cur['encryption'], 'aes128')

    # ---------- DRM/profile 派生漂移修复：探针未携带 DRM 事实时的有效事实 ----------
    def _stored_drm_source(self):
        return _insert(
            self.db, 'http://x/stored.mpd', encryption='cenc', container='dash',
            drm='clearkey', drm_key=LICENSE,
            caps_required='{"dash_clearkey": true}', profile='direct')

    def test_stored_drm_without_probe_facts_never_direct(self):
        """存量 cenc+clearkey+drm_key：探针结果未带 DRM 事实也不得漂移成 active/direct。"""
        sid = self._stored_drm_source()
        self.cfg.settings['client_caps'] = {'version': 'test', 'caps': {'dash_clearkey': True}}
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        # 探针只报视频存活，container 缺失，无 encryption/drm/key_present
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)'}, 50)
        cur = self.db.query_one(
            'SELECT status, profile, drm, encryption, caps_required, kid FROM sources WHERE id=?',
            (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'media3-json')          # 不得为 direct
        self.assertEqual(cur['drm'], 'clearkey')                 # provenance 保留
        self.assertEqual(cur['encryption'], 'cenc')
        self.assertIn('dash_clearkey', cur['caps_required'])     # caps 基于有效事实
        # 不变量守卫：active/direct 与 DRM 事实互斥
        self.assertFalse(cur['profile'] == 'direct' and (cur['drm'] or ''))

    def test_stored_drm_without_probe_facts_requires_cap(self):
        """有效事实需要客户端不具备的能力 -> need_client_cap/unsupported-drm（而非 direct/need_key）。"""
        sid = self._stored_drm_source()
        self.cfg.settings['client_caps'] = {'version': 'test', 'caps': {}}   # 缺 dash_clearkey
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)'}, 50)
        cur = self.db.query_one(
            'SELECT status, profile, verdict_reason, drm FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'drm')
        self.assertEqual(cur['profile'], 'unsupported-drm')
        self.assertTrue(cur['verdict_reason'].startswith('caps:'))
        self.assertEqual(cur['drm'], 'clearkey')

    def test_stored_drm_key_prevents_false_missing_key(self):
        """库内已有非空 drm_key -> enc 存在也不算 missing_key（探针无 key_present）。"""
        sid = self._stored_drm_source()
        self.cfg.settings['client_caps'] = {'version': 'test', 'caps': {'dash_clearkey': True}}
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)', 'encryption': 'cenc'}, 50)
        cur = self.db.query_one('SELECT status, profile, verdict_reason FROM sources WHERE id=?',
                                (sid,))
        self.assertNotEqual(cur['verdict_reason'], 'missing_key')
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'media3-json')

    def test_failed_probe_keeps_stored_drm_provenance(self):
        """失败探针不得清空 drm/encryption provenance。"""
        sid = self._stored_drm_source()
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'why': 'URLError'}, 10)
        cur = self.db.query_one('SELECT status, drm, encryption FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['drm'], 'clearkey')
        self.assertEqual(cur['encryption'], 'cenc')
        self.assertEqual(cur['status'], 'candidate')

    def test_stored_plain_without_probe_facts_stays_direct(self):
        """无 DRM 的明文源（探针未带事实）仍 direct —— 修复不得把明文误判为 DRM。"""
        sid = _insert(self.db, 'http://x/plain.m3u8', encryption='', container='hls')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)'}, 50)
        cur = self.db.query_one('SELECT status, profile FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'direct')

    def test_aes128_stored_without_probe_encryption_stays_direct(self):
        """存量 aes128（探针未带 encryption，但报告 key 可取）仍 direct —— 不误判为 DRM。"""
        sid = _insert(self.db, 'http://x/aes.m3u8', encryption='aes128', container='hls')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)',
                            'key_present': True}, 50)
        cur = self.db.query_one('SELECT status, profile, encryption FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'direct')
        self.assertEqual(cur['encryption'], 'aes128')

    def test_unsupported_scheme_writes_unsupported(self):
        sid = _insert(self.db, 'rtmp://x/y')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'unsupported': True, 'reason': 'scheme:rtmp'}, 10)
        cur = self.db.query_one('SELECT status, fail_streak, backoff_until, verdict_reason '
                                'FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'unsupported')
        self.assertEqual(cur['fail_streak'], 0)
        self.assertIsNone(cur['backoff_until'])
        self.assertEqual(cur['verdict_reason'], 'scheme:rtmp')

    def test_key_unreachable_is_abnormal_not_fail(self):
        sid = _insert(self.db, 'http://x/k.m3u8', encryption='aes128', container='hls')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'why': 'key_unreachable',
                            'verdict_reason': 'key_unreachable', 'encryption': 'aes128',
                            'container': 'hls'}, 30)
        cur = self.db.query_one('SELECT status, fail_streak FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'candidate')       # 保持 candidate，不进 fail 退避
        self.assertEqual(cur['fail_streak'], 0)
        vr = self.db.query_one('SELECT result FROM verifications WHERE source_id=?', (sid,))
        self.assertEqual(vr['result'], 'abnormal')

    def test_signed_403_is_expired_short_backoff(self):
        from app.db import iso_plus_hours
        sid = _insert(self.db, 'http://x/l.m3u8?token=abc&playlive=1')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'why': 'HTTPError', 'code': 403}, 30)
        cur = self.db.query_one('SELECT verdict_reason, backoff_until FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['verdict_reason'], 'expired')
        self.assertIsNotNone(cur['backoff_until'])
        self.assertLess(cur['backoff_until'], iso_plus_hours(48))   # < 48h（非 30 天）

    def test_unsigned_403_still_long_cooldown(self):
        from app.db import iso_plus_hours
        sid = _insert(self.db, 'http://x/plain.m3u8')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'why': 'HTTPError', 'code': 403}, 30)
        cur = self.db.query_one('SELECT backoff_until FROM sources WHERE id=?', (sid,))
        self.assertGreater(cur['backoff_until'], iso_plus_hours(20 * 24))

    def test_key_authid_not_treated_as_signed(self):
        """静态访问 key/authid 不算时效签名（403 -> 30 天长冷却）。"""
        from app.db import iso_plus_hours
        sid = _insert(self.db, 'http://x/l.m3u8?key=fixture-auth-eec577e289ee&authid=0')
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {'alive': False, 'why': 'HTTPError', 'code': 403}, 30)
        cur = self.db.query_one('SELECT backoff_until FROM sources WHERE id=?', (sid,))
        self.assertGreater(cur['backoff_until'], iso_plus_hours(20 * 24))


class TestReevaluateDrmPool(ServerCase):
    """R4：能力版本变更后的只读重判（AC-4.1/4.2/4.3）。"""

    def setUp(self):
        super().setUp()
        self.v = Verifier(self.cfg, self.db, _RecordingNet())

    def _drm_source(self):
        return _insert(
            self.db, 'http://x/d.mpd', status='drm', encryption='cenc', container='dash',
            profile='unsupported-drm', caps_required='{"dash_clearkey": true}',
            verdict_reason='caps:dash_clearkey')

    def test_toggle_cap_promotes_then_demotes_without_reprobe(self):
        sid = self._drm_source()
        self.db.execute("UPDATE sources SET quality_tier='qualified', media_verified_at=? WHERE id=?",
                        (utcnow(), sid))
        last_verified = self.db.query_one(
            'SELECT last_verified FROM sources WHERE id=?', (sid,))['last_verified']
        before = self.db.query_one('SELECT COUNT(*) c FROM verifications')['c']

        # 关闭 dash_clearkey -> 仍 drm / unsupported-drm，reason 含键名
        self.cfg.settings['client_caps']['caps']['dash_clearkey'] = False
        res = self.v.reevaluate_drm_pool()
        self.assertEqual(res['scanned'], 1)
        self.assertEqual(res['promoted'], 0)
        cur = self.db.query_one('SELECT status, profile, verdict_reason, last_verified '
                                'FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'drm')
        self.assertEqual(cur['profile'], 'unsupported-drm')
        self.assertIn('dash_clearkey', cur['verdict_reason'])
        self.assertEqual(cur['last_verified'], last_verified)      # 不重探
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM verifications')['c'], before)

        # 改回 true -> 提升 active/media3-json，仍不写 verifications
        self.cfg.settings['client_caps']['caps']['dash_clearkey'] = True
        res = self.v.reevaluate_drm_pool()
        self.assertEqual(res['promoted'], 1)
        cur = self.db.query_one('SELECT status, profile, last_verified FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertIn(cur['profile'], ('direct', 'm3u-kodiprop', 'media3-json'))
        self.assertEqual(cur['profile'], 'media3-json')
        self.assertEqual(cur['last_verified'], last_verified)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM verifications')['c'], before)

    def test_key_gap_stays_need_key(self):
        sid = _insert(self.db, 'http://x/w.mpd', status='drm', encryption='cenc',
                      container='dash', profile='need-key',
                      caps_required='{"dash_clearkey": true}', verdict_reason='missing_key')
        self.cfg.settings['client_caps']['caps']['dash_clearkey'] = True
        self.v.reevaluate_drm_pool()
        cur = self.db.query_one('SELECT status, profile FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'drm')             # 密钥缺口不受能力变更影响
        self.assertEqual(cur['profile'], 'need-key')

    def test_inline_key_is_not_stuck_need_key(self):
        """库内已有非空内联密钥 -> 不存在缺口，按能力提升为 media3-json（非 need-key/direct）。"""
        sid = _insert(self.db, 'http://x/wk.mpd', status='drm', encryption='cenc',
                      container='dash', profile='need-key', drm='clearkey',
                      drm_key=LICENSE,
                      caps_required='{"dash_clearkey": true}', verdict_reason='missing_key')
        self.db.execute("UPDATE sources SET quality_tier='qualified', media_verified_at=? WHERE id=?",
                        (utcnow(), sid))
        self.cfg.settings['client_caps']['caps']['dash_clearkey'] = True
        res = self.v.reevaluate_drm_pool()
        self.assertEqual(res['promoted'], 1)
        cur = self.db.query_one('SELECT status, profile, drm FROM sources WHERE id=?', (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'media3-json')
        self.assertEqual(cur['drm'], 'clearkey')


class TestFailBackoff(ServerCase):
    """P1-C：指数退避 + 403/404 长冷却 + 冷却候选跳过。"""

    def setUp(self):
        super().setUp()
        self.v = Verifier(self.cfg, self.db, ProbeNet())

    def _row(self, url):
        """取 source 行；不存在则插入（同 URL 多轮复用，不触发 UNIQUE 冲突）。"""
        if self.db.query_one('SELECT 1 AS x FROM sources WHERE url=?', (url,)) is None:
            insert_source(self.db, url)
        return self.db.query_one('SELECT * FROM sources WHERE url=?', (url,))

    def test_schema_v2_backoff_column_and_index(self):
        cols = [r['name'] for r in self.db.query('PRAGMA table_info(sources)')]
        self.assertIn('backoff_until', cols)
        idx = self.db.query(
            "SELECT name FROM sqlite_master WHERE type='index' AND name='idx_sources_status'")
        self.assertEqual(len(idx), 1)

    def test_exponential_backoff_on_consecutive_fail(self):
        fail = {'alive': False, 'why': 'TimeoutError'}
        url = 'http://x/a.m3u8'
        for expected_days in (None, 3, 7, 30, 30):
            row = self._row(url)
            self.v.record(row, fail, 100)
            cur = self.db.query_one('SELECT fail_streak, backoff_until FROM sources WHERE url=?',
                                    (url,))
            if expected_days is None:
                self.assertIsNone(cur['backoff_until'])
            else:
                lo = iso_plus_hours(expected_days * 24 - 1)
                hi = iso_plus_hours(expected_days * 24 + 1)
                self.assertTrue(lo < cur['backoff_until'] < hi,
                                'streak=%s 期望 %s 天' % (cur['fail_streak'], expected_days))

    def test_http_403_404_long_cooldown(self):
        for code in (403, 404):
            url = 'http://x/%d.m3u8' % code
            row = self._row(url)
            self.v.record(row, {'alive': False, 'why': 'HTTPError', 'code': code}, 100)
            cur = self.db.query_one('SELECT backoff_until FROM sources WHERE url=?', (url,))
            self.assertTrue(iso_plus_hours(30 * 24 - 1) < cur['backoff_until']
                            < iso_plus_hours(30 * 24 + 1))

    def test_ok_clears_backoff(self):
        url = 'http://x/b.m3u8'
        sid = insert_source(self.db, url)
        self.db.execute('UPDATE sources SET fail_streak=3, backoff_until=? WHERE id=?',
                        (iso_plus_hours(72), sid))
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)',
                            'note': 'video', 'type': 'HLS'}, 100)
        cur = self.db.query_one('SELECT status, backoff_until, fail_streak FROM sources WHERE id=?',
                                (sid,))
        self.assertEqual(cur['status'], 'active')
        self.assertIsNone(cur['backoff_until'])
        self.assertEqual(cur['fail_streak'], 0)

    def test_run_skips_cooldown_candidates(self):
        hot = 'http://x/hot.m3u8'      # 冷却中
        cold = 'http://x/cold.m3u8'    # 正常候选
        insert_source(self.db, hot)
        self.db.execute("UPDATE sources SET backoff_until=? WHERE url=?",
                        (iso_plus_hours(72), hot))
        insert_source(self.db, cold)
        net = ProbeNet()
        self.v.net = net
        self.v.run()
        fetched = [u for u, _ in net.fetched]
        self.assertIn(cold, fetched)
        self.assertNotIn(hot, fetched)


class TestWeakChannelPriority(ServerCase):
    """P1-F：有效线路 <2 的频道候选验证排序靠前。"""

    def setUp(self):
        super().setUp()
        self.v = Verifier(self.cfg, self.db, ProbeNet())

    def test_weak_channel_first(self):
        # CCTV1：2 条 active video（强），候选 score 100；CCTV2：0 线路（弱），score 10
        insert_source(self.db, 'http://x/s1', key='CCTV1', status='active', av='video(TS)', score=50)
        insert_source(self.db, 'http://x/s2', key='CCTV1', status='active', av='video(TS)', score=40)
        insert_source(self.db, 'http://x/strong.m3u8', key='CCTV1', score=100)
        insert_source(self.db, 'http://x/weak.m3u8', key='CCTV2', score=10)
        self.cfg.settings['limits']['verify_batch'] = 1
        batch = self.v._select_batch(1)
        self.assertEqual(len(batch), 1)
        self.assertEqual(batch[0]['url'], 'http://x/weak.m3u8')

    def test_strong_channel_order_by_score_when_both_weak_or_both_strong(self):
        insert_source(self.db, 'http://x/a.m3u8', key='CCTV1', score=30)
        insert_source(self.db, 'http://x/b.m3u8', key='CCTV2', score=90)
        batch = self.v._select_batch(10)
        self.assertEqual([r['url'] for r in batch],
                         ['http://x/b.m3u8', 'http://x/a.m3u8'])   # 同级 score DESC


HAS_OPENSSL = shutil.which('openssl') is not None


def _ossl_encrypt(plain, key, iv):
    """openssl AES-128-CBC 无填充加密（独立于 verifier 的 AES 实现）。"""
    p = subprocess.run(['openssl', 'enc', '-aes-128-cbc', '-K', key.hex(), '-iv', iv.hex(),
                        '-nopad'], input=plain, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode())
    return p.stdout


@unittest.skipUnless(HAS_OPENSSL, '需要 openssl 作为独立 AES oracle')
class TestAesCrossOpenssl(unittest.TestCase):
    """用 openssl 独立交叉验证 CBC 整段/前缀模式（非同一实现，防恒过）。"""

    KEY = bytes.fromhex('2b7e151628aed2a6abf7158809cf4f3c')
    IV = bytes.fromhex('000102030405060708090a0b0c0d0e0f')

    def test_full_decrypt_matches_openssl(self):
        pt = bytes((i * 7 + 1) & 0xFF for i in range(100))
        ct = _ossl_encrypt(pt + bytes([12]) * 12, self.KEY, self.IV)  # PKCS7 手工补齐
        self.assertEqual(_aes_cbc_decrypt(ct, self.KEY, self.IV), pt)

    def test_prefix_mode_no_unpad(self):
        # 明文末尾恰为合法 padding 形状（0x01），前缀模式不得误删
        pt = b'A' * 15 + b'\x01'
        ct = _ossl_encrypt(pt, self.KEY, self.IV)
        self.assertEqual(_aes_cbc_decrypt(ct, self.KEY, self.IV, max_bytes=16), pt)

    def test_prefix_mode_non_multiple_of_16(self):
        pt = bytes((i * 13 + 5) & 0xFF for i in range(64))
        ct = _ossl_encrypt(pt, self.KEY, self.IV)
        for nb in (1, 17, 20, 33):
            got = _aes_cbc_decrypt(ct, self.KEY, self.IV, max_bytes=nb)
            self.assertEqual(got, pt[:nb])


class TestHlsIvDerivation(unittest.TestCase):
    def test_explicit_iv_priority(self):
        iv = bytes.fromhex('00' * 15 + '09')
        self.assertEqual(_derive_hls_iv(5, 3, iv), iv)

    def test_default_iv_big_endian(self):
        self.assertEqual(_derive_hls_iv(100, 2, None), (102).to_bytes(16, 'big'))

    @unittest.skipUnless(HAS_OPENSSL, '需要 openssl 构造密文')
    def test_media_sequence_derived_iv_end_to_end(self):
        """media_seq=100、末段 idx=2 -> IV=(102).to_bytes；真解密应判 video。"""
        key = bytes.fromhex('000102030405060708090a0b0c0d0e0f')
        plain = make_ts_video()
        aligned = plain + b'\x00' * ((16 - len(plain) % 16) % 16)
        ct = _ossl_encrypt(aligned, key, (102).to_bytes(16, 'big'))
        pl = (b'#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:100\n#EXT-X-KEY:METHOD=AES-128,URI="k"\n'
              b'#EXTINF:6,\ns0.ts\n#EXTINF:6,\ns1.ts\n#EXTINF:6,\ns2.ts\n')
        net = FakeNet({'http://x/l.m3u8': (200, pl, ''), 'http://x/k': (200, key, ''),
                       'http://x/s2.ts': (200, ct, 'video/mp2t')})
        r = probe_m3u8(net, 'http://x/l.m3u8', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))
        self.assertEqual(r['encryption'], 'aes128')


class TestParseExtXKeyRobust(unittest.TestCase):
    def test_lowercase_attr_names(self):
        kv = parse_ext_x_key('#EXTM3U\n#EXT-X-KEY:method=aes-128,uri="k"\nseg.ts\n')
        self.assertEqual(kv['keys'][0]['method'].upper(), 'AES-128')
        self.assertEqual(kv['keys'][0]['uri'], 'k')

    def test_uri_with_comma_and_equals(self):
        kv = parse_ext_x_key('#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="http://x/k?a=b,c"\nseg.ts\n')
        self.assertEqual(kv['keys'][0]['uri'], 'http://x/k?a=b,c')

    def test_key_after_segment_not_applied(self):
        kv = parse_ext_x_key('#EXTM3U\nseg.ts\n#EXT-X-KEY:METHOD=AES-128,URI="k"\n')
        self.assertIsNone(kv['keys'][0])


class TestSignedUrlPreciseMatch(unittest.TestCase):
    PARAMS = ['expires', 'expire', 'expires_at', 'token', 'securitykey', 'sign',
              'signature', 'msisdn']

    def test_table(self):
        cases = [
            ('http://x/a.m3u8?expires=1', True),
            ('http://x/a.m3u8?EXPIRES=1', True),
            ('http://x/a.m3u8?design=1', False),      # 不得子串命中 sign
            ('http://x/a.m3u8?tokenizer=1', False),   # 不得子串命中 token
            ('http://x/a.m3u8?signature=1', True),
            ('http://x/a.m3u8?key=fixture-auth-eec577e289ee&authid=0', False),   # 静态 access key 不算签名
            ('http://x/a.m3u8?SecurityKey=1', True),
            ('http://x/a.m3u8?playlive=1', False),
        ]
        for url, want in cases:
            with self.subTest(url=url):
                self.assertEqual(_is_signed_url(url, self.PARAMS), want)


class TestExtensionlessDispatch(unittest.TestCase):
    def test_extensionless_hls_dispatches_by_content(self):
        pl = b'#EXTM3U\n#EXTINF:6,\nseg.ts\n'
        net = FakeNet({'http://x/s': (200, pl, ''), 'http://x/seg.ts': (200, make_ts_video(), '')})
        r = probe(net, 'http://x/s', None)
        self.assertTrue(r['alive'])
        self.assertTrue(r['av'].startswith('video'))


def recheck_source(db, url, key='CCTV1', profile=None, last_verified=None, **fields):
    return insert_source(db, url, key, profile=profile, last_verified=last_verified, **fields)


def insert_throughput(db, sid, ratio, ok=1):
    db.execute(
        'INSERT INTO throughput_checks(source_id, ts, seg_duration_ms, download_ms,'
        ' ratio, ok, reason) VALUES (?,?,?,?,?,?,?)',
        (sid, utcnow(), 5000, 1000, ratio, ok, ''))


def make_deliverable_line(db, url, key, score, ratio=None):
    """一条 active+video+可投递 profile 的有效线；ratio 给定时落一条吞吐记录。"""
    sid = recheck_source(db, url, key=key, status='active', av='video(TS)',
                        score=score, profile='direct')
    if ratio is not None:
        insert_throughput(db, sid, ratio)
    return sid


class RecheckCase(ServerCase):
    def setUp(self):
        super().setUp()
        self.v = Verifier(self.cfg, self.db, net=None)


class TestQualityWeakPriority(RecheckCase):
    """方案A：质量弱频道候选验证排序（三层）。"""

    def test_recovery_caps_probes_and_prioritizes_uncovered_targets(self):
        self.cfg.channels['channels'] = ['A', 'B']
        make_deliverable_line(self.db, 'http://x/a.m3u8', 'A', 100)
        for i in range(22):
            sid = recheck_source(self.db, f'http://x/{i}.m3u8', key='A', last_verified=iso_plus_hours(-3))
            self.db.execute("UPDATE sources SET quality_tier='qualified' WHERE id=?", (sid,))
        urgent = recheck_source(self.db, 'http://x/b.m3u8', key='B', last_verified=iso_plus_hours(-1))
        self.db.execute("UPDATE sources SET verdict_reason='slow',height=1080,has_audio=1 WHERE id=?", (urgent,))
        removed = recheck_source(self.db, 'http://x/removed.m3u8', key='C', last_verified=iso_plus_hours(-5))
        self.db.execute("UPDATE sources SET quality_tier='qualified' WHERE id=?", (removed,))
        with patch.object(self.v, '_run_batch', side_effect=lambda batch: batch):
            batch = self.v.run_recovery()
            self.assertEqual(len(batch), 20)
            self.assertEqual(batch[0]['id'], urgent)
            self.assertNotIn(removed, [s['id'] for s in batch])
            self.cfg.settings['limits']['verify_batch'] = 2
            self.assertEqual(len(self.v.run_recovery()), 2)
            self.cfg.channels['channels'] = []
            self.assertEqual(self.v.run_recovery(), [])

    def _setup_quality_weak_vs_healthy(self):
        self.cfg.channels['channels'] = ['CHAN_A', 'CHAN_B', 'CHAN_C']
        # 频道A：3 条有效线但 2 条吞吐脏（干净=1 < 2）-> 质量弱；候选 score 10
        make_deliverable_line(self.db, 'http://x/a1.m3u8', 'CHAN_A', 90, ratio=0.2)
        make_deliverable_line(self.db, 'http://x/a2.m3u8', 'CHAN_A', 80, ratio=1.5)
        make_deliverable_line(self.db, 'http://x/a3.m3u8', 'CHAN_A', 70, ratio=2.0)
        recheck_source(self.db, 'http://x/a-cand.m3u8', key='CHAN_A', score=10)
        # 频道B：3 条干净线 -> 健康；候选 score 100
        make_deliverable_line(self.db, 'http://x/b1.m3u8', 'CHAN_B', 90, ratio=0.2)
        make_deliverable_line(self.db, 'http://x/b2.m3u8', 'CHAN_B', 80, ratio=0.3)
        make_deliverable_line(self.db, 'http://x/b3.m3u8', 'CHAN_B', 70, ratio=0.1)
        recheck_source(self.db, 'http://x/b-cand.m3u8', key='CHAN_B', score=100)

    def test_select_batch_loads_full_rows_only_for_the_slice(self):
        """候选排序只读 id/频道/分数；drm 整行只取本轮名额。"""
        self._setup_quality_weak_vs_healthy()
        calls = []
        real = self.db.query

        def wrapped(sql, params=()):
            calls.append(sql)
            return real(sql, params)

        self.db.query = wrapped
        batch = self.v._select_batch(1)
        self.assertEqual(batch[0]['url'], 'http://x/a-cand.m3u8')
        self.assertIn('drm', batch[0])
        scans = [q for q in calls if "status='candidate'" in q]
        self.assertEqual(len(scans), 1)
        self.assertIn('SELECT id, channel_key, score', scans[0])
        self.assertNotIn('drm_key', scans[0])
        full = [q for q in calls if 'WHERE id IN' in q]
        self.assertEqual(len(full), 1)
        self.assertIn('SELECT *', full[0])

    def test_clean_counts_batch_preserves_ties_window_failures_and_empty_keys(self):
        self.cfg.settings['health']['throughput_window'] = 1
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        first = make_deliverable_line(self.db, 'first', 'A', 10, ratio=2.0)
        insert_throughput(self.db, first, 0.1)
        self.db.execute("UPDATE throughput_checks SET ts=?", (utcnow(),))
        failed = make_deliverable_line(self.db, 'failed', 'A', 10)
        insert_throughput(self.db, failed, None, ok=0)
        make_deliverable_line(self.db, 'third', 'A', 10)
        make_deliverable_line(self.db, 'no-check', 'B', 2)
        unknown = make_deliverable_line(self.db, 'null', 'B', 1)
        insert_throughput(self.db, unknown, None)
        missing = {str(i): 0 for i in range(510)}
        with patch.object(self.db, 'query', wraps=self.db.query) as query:
            counts = self.v._clean_line_counts(['', 'A', 'B', 'A', *missing])
        self.assertEqual(counts, dict(missing, A=1, B=2))
        self.assertEqual(query.call_count, 2)

    def test_quality_weak_beats_healthy(self):
        self._setup_quality_weak_vs_healthy()
        batch = self.v._select_batch(1)
        self.assertEqual(len(batch), 1)
        self.assertEqual(batch[0]['url'], 'http://x/a-cand.m3u8')

    def test_count_weak_still_beats_quality_weak(self):
        self._setup_quality_weak_vs_healthy()
        # 频道C：0 有效线（数量弱），候选 score 仅 5
        recheck_source(self.db, 'http://x/c-cand.m3u8', key='CHAN_C', score=5)
        batch = self.v._select_batch(2)
        self.assertEqual([r['url'] for r in batch],
                         ['http://x/c-cand.m3u8', 'http://x/a-cand.m3u8'])

    def test_no_throughput_data_is_not_quality_weak(self):
        # 频道D：3 条有效线、无任何吞吐数据 -> clean=3 -> 健康
        for i in range(3):
            make_deliverable_line(self.db, 'http://x/d%d.m3u8' % i, 'CHAN_D', 50)
        counts = self.v._clean_line_counts({'CHAN_D'})
        self.assertEqual(counts['CHAN_D'], 3)

    def test_toggle_off_falls_back_to_two_tiers(self):
        self._setup_quality_weak_vs_healthy()
        self.cfg.settings['verify_quality_weak_enabled'] = False
        batch = self.v._select_batch(1)
        self.assertEqual(batch[0]['url'], 'http://x/b-cand.m3u8')   # 仅按 score

    def test_failed_probe_counts_dirty(self):
        # ok=0 的吞吐检查按 2.0 罚分计入窗口 -> 该线为脏
        make_deliverable_line(self.db, 'http://x/e1.m3u8', 'CHAN_E', 90, ratio=0.2)
        sid2 = make_deliverable_line(self.db, 'http://x/e2.m3u8', 'CHAN_E', 80)
        sid3 = make_deliverable_line(self.db, 'http://x/e3.m3u8', 'CHAN_E', 70)
        insert_throughput(self.db, sid2, None, ok=0)
        insert_throughput(self.db, sid3, None, ok=0)
        recheck_source(self.db, 'http://x/e-cand.m3u8', key='CHAN_E', score=1)
        counts = self.v._clean_line_counts({'CHAN_E'})
        self.assertEqual(counts['CHAN_E'], 1)     # 只有 e1 干净 -> 质量弱


class TestBlacklistRecheck(RecheckCase):
    """方案C：陈旧拉黑复核。"""

    STALE = 'http://203.0.113.9/live/jade.m3u8'        # 不命中任何现行规则
    STALE2 = 'http://203.0.113.10/live/jade2.m3u8'
    RULED = 'http://live.264788.xyz/x.m3u8'            # 命中 rules.json 现行域名

    def test_manual_offline_survives_rediscovery_and_does_not_consume_quota(self):
        disc = SourceDiscovery(self.cfg, self.db, None)
        entry = dict(url=self.STALE, name='CCTV1', score=100)
        disc.ingest([entry], 'test')
        marker = 'manual-offline: broken'
        self.db.execute("UPDATE sources SET status='blacklisted', verdict_reason=?, last_verified=?",
                        (marker, iso_plus_hours(-720)))
        recheck_source(self.db, self.STALE2, status='blacklisted', score=1)
        for change in ({}, {'container': 'hls', 'encryption': 'aes128'}):
            with self.subTest(change=change):
                disc.ingest([dict(entry, **change)], 'test')
                row = self.db.query_one('SELECT * FROM sources WHERE url=?', (self.STALE,))
                self.assertEqual((row['status'], row['verdict_reason']), ('blacklisted', marker))
                self.assertEqual([r['url'] for r in self.v._select_blacklist_recheck(1)],
                                 [self.STALE2])

    def test_offline_during_probe_wins_over_late_success(self):
        sid = recheck_source(self.db, self.STALE)
        snapshot = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        self.db.execute("UPDATE sources SET status='blacklisted', verdict_reason='manual-offline: bad' "
                        "WHERE id=?", (sid,))
        self.v.record(snapshot, dict(HD_MEDIA, alive=True, av='video', container='hls'), 1)
        self.assertEqual(self.db.query_one('SELECT status, verdict_reason FROM sources WHERE id=?', (sid,)),
                         dict(status='blacklisted', verdict_reason='manual-offline: bad'))

    def test_stale_selected_ruled_and_orphan_skipped(self):
        old = iso_plus_hours(-24 * 30)
        recheck_source(self.db, self.STALE, key='TVB翡翠台', status='blacklisted',
                      score=70, last_verified=old)
        recheck_source(self.db, self.RULED, key='TVB翡翠台', status='blacklisted',
                      score=60, last_verified=old)
        recheck_source(self.db, 'http://203.0.113.11/o.m3u8', key='',
                      status='blacklisted', score=50, last_verified=old)
        picked = self.v._select_blacklist_recheck(5)
        self.assertEqual([r['url'] for r in picked], [self.STALE])

    def test_quota_and_order(self):
        old = iso_plus_hours(-24 * 30)
        recheck_source(self.db, self.STALE, key='CCTV1', status='blacklisted',
                      score=10, last_verified=old)
        recheck_source(self.db, self.STALE2, key='CCTV2', status='blacklisted',
                      score=70, last_verified=old)
        recheck_source(self.db, 'http://203.0.113.12/z.m3u8', key='CCTV3',
                      status='blacklisted', score=50, last_verified=old)
        calls = []
        real = self.db.query

        def wrapped(sql, params=()):
            calls.append(sql)
            return real(sql, params)

        self.db.query = wrapped
        picked = self.v._select_blacklist_recheck(2)
        self.assertEqual([r['url'] for r in picked], [self.STALE2,
                                                      'http://203.0.113.12/z.m3u8'])
        self.assertEqual(len(calls), 2)
        self.assertIn('SELECT id, url FROM sources', calls[0])
        self.assertNotIn('drm_key', calls[0])
        self.assertIn('SELECT * FROM sources WHERE id IN', calls[1])
        self.assertEqual(picked[0]['status'], 'blacklisted')
        self.assertIn('drm_key', picked[0])

    def test_fresh_last_verified_skipped(self):
        recheck_source(self.db, self.STALE, key='CCTV1', status='blacklisted',
                      score=70, last_verified=utcnow())   # 7 天缓存未到期
        self.assertEqual(self.v._select_blacklist_recheck(5), [])

    def test_fail_keeps_blacklisted_with_backoff(self):
        recheck_source(self.db, self.STALE, key='CCTV1', status='blacklisted',
                      score=70, last_verified=iso_plus_hours(-24 * 30))
        row = self.db.query_one('SELECT * FROM sources WHERE url=?', (self.STALE,))
        verdict = self.v.record(row, {'alive': False, 'why': 'timeout'}, 1000)
        self.assertEqual(verdict, 'fail')
        cur = self.db.query_one(
            'SELECT status, fail_streak, last_verified FROM sources WHERE url=?',
            (self.STALE,))
        self.assertEqual(cur['status'], 'blacklisted')    # 不因为复核改变身份
        self.assertEqual(cur['fail_streak'], 1)
        self.assertIsNotNone(cur['last_verified'])        # 计入 7 天复核缓存

    def test_ok_revives_to_active(self):
        recheck_source(self.db, self.STALE, key='CCTV1', status='blacklisted',
                      score=70, last_verified=iso_plus_hours(-24 * 30))
        row = self.db.query_one('SELECT * FROM sources WHERE url=?', (self.STALE,))
        verdict = self.v.record(row, {**HD_MEDIA, 'alive': True, 'av': 'video(TS:H.264视频)',
                                      'container': 'hls', 'encryption': '',
                                      'drm': '', 'key_present': False}, 50)
        self.assertEqual(verdict, 'ok')
        cur = self.db.query_one('SELECT status, profile FROM sources WHERE url=?',
                                (self.STALE,))
        self.assertEqual(cur['status'], 'active')
        self.assertEqual(cur['profile'], 'direct')


class TestRecheckIntegration(RecheckCase):
    """方案C 与 run() 的集成：复核配额被追加进批次并真正探测。"""

    def test_run_appends_recheck_and_probes(self):
        old = iso_plus_hours(-24 * 30)
        recheck_source(self.db, TestBlacklistRecheck.STALE, key='CCTV1',
                      status='blacklisted', score=70, last_verified=old)
        net = ProbeNet()
        self.v.net = net
        stats = self.v.run()
        self.assertEqual(stats['batch'], 1)               # 无候选，只有复核 1 条
        self.assertIn((TestBlacklistRecheck.STALE, 393216),
                      [(u, l) for u, l in net.fetched])
        cur = self.db.query_one('SELECT status FROM sources WHERE url=?',
                                (TestBlacklistRecheck.STALE,))
        self.assertEqual(cur['status'], 'blacklisted')    # fail 后保持

    def test_run_skips_recheck_when_disabled(self):
        old = iso_plus_hours(-24 * 30)
        recheck_source(self.db, TestBlacklistRecheck.STALE, key='CCTV1',
                      status='blacklisted', score=70, last_verified=old)
        self.cfg.settings['blacklist_recheck_enabled'] = False
        net = ProbeNet()
        self.v.net = net
        stats = self.v.run()
        self.assertEqual(stats['batch'], 0)
        self.assertEqual(net.fetched, [])


if __name__ == '__main__':
    unittest.main()
