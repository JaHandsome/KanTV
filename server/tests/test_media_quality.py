"""Synthetic evidence only. No network, local configuration or runtime database."""
import json
import random
import socket
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest import mock
from unittest.mock import Mock, patch
from urllib.error import HTTPError

from app import bitstream, schema
from app.builder import OutputBuilder
from app.config import effective_quality_for_channel
from app.db import iso_plus_hours, iso_plus_seconds, utcnow
from app.delivery import active_routes, collect_deliverable_lines, landing_key, migration_waiting
from app.discovery import RepoMinerProvider, SourceDiscovery
from app.health import HealthMonitor
from app.hub import Hub
from app.manifests import best_variant, dash_track
from app.net import NetClient, _resolve_pinned
from app.parser import ChannelParser
from app.status import StatusProvider
from app.throughput import throughput_factor
from app.verifier import (
    Verifier, _RoundExpired, _RoundNet, _media_phase, _sample, classify_verdict, media_score,
    probe, probe_m3u8,
)
from docker_private_sources_fixture import avc, make_ts_video, packet, rbsp, ue
from offline_fixtures import (FlvNet, HD_MEDIA, KID_HEX, LICENSE, QUALIFIED_FLV, ServerCase, insert_source, make_config,
                              migrated_db, minimal_config)
from tools import audit_deliverable_quality as audit
from tools.nas_probe_real import _measurements


# Synthetic x265 SPS generated from a single solid colour frame.
HEVC = bytes.fromhex('420101016000000300900000030000030099a001e020021c5965654a4c2f016808'
                     '0000030008000003019040')
ROOT = 'https://media.example.invalid/'
MASTER = b'''#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=99000000,CODECS="mp4a.40.2"
audio
#EXT-X-STREAM-INF:BANDWIDTH=800000,CODECS="avc1",RESOLUTION=1280x720
sd
#EXT-X-STREAM-INF:BANDWIDTH=3000000,CODECS="hvc1,mp4a",FRAME-RATE=50,RESOLUTION=3840x2160
uhd
#EXT-X-STREAM-INF:BANDWIDTH=4000000,CODECS="av01",RESOLUTION=7680x4320
other
'''
MEDIA = b'#EXTM3U\n#EXTINF:1,\na\n#EXTINF:1,\nb\n#EXTINF:1,\nc\n'
DYNAMIC_MPD = b'''<MPD type="dynamic"><Period>
    <SegmentTemplate initialization="$RepresentationID$" media="$RepresentationID$$Number$"
        duration="1" timescale="1"/>
    <AdaptationSet contentType="video"><Representation id="v"/></AdaptationSet>
    <AdaptationSet contentType="audio"><Representation id="s"/></AdaptationSet>
    </Period></MPD>'''


class FakeNet:
    ua = 'offline'
    enc = staticmethod(str)

    def __init__(self, **options):
        self.calls = []
        self.data = {'master': MASTER, 'uhd': MEDIA}
        for i, name in enumerate('abc'):
            self.data[name] = make_ts_video(marker=i, **{'padding': 330, **options})

    def fetch(self, url, ua=None, limit=None, **kwargs):
        self.calls.append(url)
        data = self.data[url.rsplit('/', 1)[-1]]
        if isinstance(data, Exception):
            raise data
        return 200, data[:limit], ''


def timed_pes(pid, pts, payload):
    pts &= (1 << 33) - 1
    stamp = (0x21 | ((pts >> 29) & 14)).to_bytes(1)
    stamp += (((pts >> 15) & 32767) * 2 + 1).to_bytes(2)
    stamp += ((pts & 32767) * 2 + 1).to_bytes(2)
    stream = b'\xe0' if pid == 256 else b'\xc0'
    return packet(pid, b'\0\0\1' + stream + b'\0\0\x80\x80\x05' + stamp + payload)


def timed_ts(audio_pts, start=0, audio_type=15, frame=b'\xff\xf1', key_ms=0, hevc=False):
    psi = make_ts_video(hevc=hevc and HEVC)[:376]
    psi = psi.replace(b'\x0f\xe1\x01', bytes([audio_type, 225, 1]))
    body = psi + timed_pes(256, start, b'\0\0\1' + (HEVC if hevc else avc()))
    if key_ms is not None:
        nal = b'\x2a\x01' if hevc else b'\x65\x88'
        body += timed_pes(256, start + key_ms * 90, b'\0\0\0\1' + nal)
    return body + b''.join(timed_pes(257, pts, frame) for pts in audio_pts)


def flv_tag(kind, ms, body):
    ts = ms.to_bytes(4, 'big')
    return (bytes([kind]) + len(body).to_bytes(3, 'big') + ts[1:] + ts[:1] + bytes(3)
            + body + (11 + len(body)).to_bytes(4, 'big'))


def flv_body(span=4000, size=400000, *, keyframe=True, config=True, width=1920, height=1080,
             audio='AAC', video=7, start=(1 << 24) - 50):
    # The DTS low 24 bits wrap. Neither metadata nor sequence headers count toward media time.
    sps = avc(width, height)
    avcc = b'\1\x42\0\x2a\xff\xe1' + len(sps).to_bytes(2, 'big') + sps
    header = b'FLV\1\5\0\0\0\11' + bytes(4)
    if config:
        header += flv_tag(9, 0, bytes([16 + video]) + bytes(4) + avcc)
    if audio in ('AAC', 'config'):
        header += flv_tag(8, 0, b'\xaf\0\x12\x10')
    header += flv_tag(18, 0, bytes(60000))

    def frames(ms, key, payload):
        nalu = (b'\x65' if key else b'\x41') + bytes(payload - 10)
        tag = bytes([(16 if key else 32) + video, 1, 0, 0, 0]) + len(nalu).to_bytes(4, 'big') + nalu
        data = flv_tag(9, ms, tag)
        if audio and audio != 'config':
            prefix = {'AAC': b'\xaf\1', 'MP3': b'\x2f\xff\xfb\x90\x00'}.get(audio, b'\x70')
            data += flv_tag(8, ms, prefix.ljust(1000, b'\0'))
        return data

    return (header + frames(start, keyframe, size-1000) + frames(start+span, False, 9002)
            + flv_tag(9, start+span+2000, bytes(50000))[:-20])


class TestBitstream(unittest.TestCase):
    def test_cropping_vui_and_escape(self):
        for func, nal, w, h in [(bitstream.parse_h264_sps, avc(), 1920, 1080),
                                 (bitstream.parse_h265_sps, HEVC, 3840, 2160)]:
            expected = dict(width=w, height=h, fps=50)
            if func == bitstream.parse_h264_sps:
                expected['interlaced'] = 0
            self.assertEqual(func(nal), expected)
            self.assertIsNone(func(nal[:4]))
        self.assertEqual(bitstream.inspect_ts(make_ts_video(hevc=HEVC))['width'], 3840)

    def test_interlaced_sps_preserves_cropped_dimensions(self):
        bits = '1111' + ue(1) + '0' + ue(119) + ue(33) + '0011' + '111' + ue(2) + '0'
        sps = b'\x67\x42\0\x2a' + rbsp(bits)
        self.assertEqual(bitstream.parse_h264_sps(sps),
                         dict(width=1920, height=1080, fps=None, interlaced=1))

    def test_mpeg_audio_layer_from_first_pes_and_pmt_fallback(self):
        for kind in (3, 4):
            for header, codec in ((b'\xff\xfd\x80\0', 'MP2'), (b'\xff\xfb\x90\0', 'MP3'),
                                  (b'\xff\xf7\x80\0', 'MP1'), (b'\xff\xf9\x80\0', 'MP2'),
                                  (b'\xff\xfb\xfc\0', 'MP2'), (b'', 'MP2')):
                with self.subTest(kind=kind, header=header):
                    data = timed_ts([0], audio_type=kind, frame=header)
                    info = bitstream.inspect_ts(data)
                    self.assertEqual(info['audio_codec'], codec)
                    self.assertEqual(info['types'], ['H.264视频', codec])

    def test_wrap_skew_keyframes_and_audio_thresholds_in_ticks(self):
        start = (1 << 33) - 900
        for hevc in (False, True):
            for skew in (-100, 40):
                pts = [start + skew * 90]
                for delta in (16200, 16201, -4500, -4501):
                    pts.append(pts[-1] + delta)
                info = bitstream.inspect_ts(timed_ts(pts, start, key_ms=600, hevc=hevc))
                self.assertEqual(info['first_idr_ms'], 600)
                self.assertEqual(info['av_pts_skew_ms'], skew)
                self.assertEqual(info['audio_pts_jumps'], 2)
        self.assertEqual(bitstream.inspect_ts(timed_ts([0], key_ms=None))['first_idr_ms'], -1)
        self.assertEqual(bitstream.inspect_ts(timed_ts([0]))['first_idr_ms'], 0)
        for field in ('first_idr_ms', 'av_pts_skew_ms', 'audio_pts_jumps'):
            self.assertIsNone(bitstream.inspect_ts(make_ts_video())[field])

    def test_split_idr_after_sps_and_invalid_pts_remain_distinct_from_no_key(self):
        start = timed_ts([], key_ms=None)
        # A split Annex B start code after the existing SPS scan window.
        start += packet(256, bytes(184), False) * 400
        key = timed_pes(256, 9000, bytes(168) + b'\0\0')
        tail = packet(256, b'\1\x65', False)
        self.assertEqual(bitstream.inspect_ts(start + key + tail)['first_idr_ms'], 100)
        broken = key[:17] + b'\0' + key[18:]
        self.assertIsNone(bitstream.inspect_ts(start + broken + tail)['first_idr_ms'])

    def test_split_pes_timestamp_and_audio_frame_header(self):
        head = timed_ts([], audio_type=3, key_ms=None)
        pes = timed_pes(257, 1800, b'\xff\xfb\x90\0')[4:]
        for cut in (8, 12, 15):
            # A long adaptation field leaves only part of the PES header or the frame sync.
            first = b'\x47\x41\x01\x30' + bytes([183 - cut]) + bytes(183 - cut) + pes[:cut]
            info = bitstream.inspect_ts(head + first + packet(257, pes[cut:], False))
            self.assertEqual(info['audio_codec'], 'MP3')
            self.assertEqual(info['av_pts_skew_ms'], 20)
            self.assertIsNone(info['audio_pts_jumps'])

    def test_pes_before_tables_uses_late_codecs_without_restarting_pts(self):
        for hevc, kind, codec in ((False, 15, 'AAC'), (True, 3, 'MP3')):
            with self.subTest(codec=codec):
                tables = timed_ts([], audio_type=kind, hevc=hevc)[:376]
                early = timed_pes(256, 9000, b'') + timed_pes(257, 9900, b'')
                nal = b'\x2a\x01' if hevc else b'\x65\x88'
                late = timed_pes(256, 36000, b'\0\0\1' + nal)
                late += timed_pes(257, 18000, b'\xff\xfb\x90\0')
                late += timed_pes(257, 27000, b'\xff\xfd\x80\0')
                info = bitstream.inspect_ts(early + tables + late)
                self.assertEqual(info['audio_codec'], codec)
                self.assertEqual(info['first_idr_ms'], 300)
                self.assertEqual(info['av_pts_skew_ms'], 10)
                self.assertEqual(info['audio_pts_jumps'], 0)

    def test_late_tables_also_apply_to_continuation_packets(self):
        tables = timed_ts([], audio_type=4)[:376]
        early = timed_pes(256, 0, b'') + timed_pes(257, 0, b'')
        late = packet(256, b'\0\0\1\x65', False) + packet(257, b'\xff\xfb\x90\0', False)
        info = bitstream.inspect_ts(early + tables + late)
        self.assertEqual((info['first_idr_ms'], info['audio_codec']), (0, 'MP3'))

    def test_late_mpeg_continuation_gets_one_complete_pes_for_layer_detection(self):
        tables = timed_ts([], audio_type=3)[:376]
        early = timed_pes(257, 0, b'') + tables
        tail = b'\x47\x01\x01\x30' + bytes([181]) + bytes(181) + b'\xff\xfb'
        mp3 = timed_pes(257, 9000, b'\xff\xfb\x90\0')
        info = bitstream.inspect_ts(early + tail + mp3)
        self.assertEqual((info['audio_codec'], info['types'][-1]), ('MP3', 'MP3'))
        # Never join unrelated PES bytes or keep scanning subsequent PES starts.
        first = timed_pes(257, 4500, b'\x90\0')
        self.assertEqual(bitstream.inspect_ts(early + tail + first + mp3)['audio_codec'], 'MP2')

    def test_bounded_scan_cannot_infer_missing_key_or_audio_end_from_prefix(self):
        head = timed_ts([0], key_ms=None)
        body = head + timed_pes(256, 9000, b'\0\0\1\x65\x88') + timed_pes(257, 9000, b'')
        with patch.object(bitstream, '_TS_LIMIT', len(head)):
            info = bitstream.inspect_ts(body)
        self.assertIsNone(info['first_idr_ms'])
        self.assertIsNone(info['last_audio_pts'])
        self.assertIsNone(info['audio_pts_jumps'])

    def test_pat_pmt_program_and_es_descriptors(self):
        for tag, codec in ((0x6a, 'AC3'), (0x7a, 'EAC3')):
            data = make_ts_video(descriptor=bytes([tag, 0]))
            self.assertEqual(bitstream.parse_ts(data), (['H.264视频', codec], 1, 1))
        # The audio payload itself contains a false E0 prefix.
        data = make_ts_video(video=False) + packet(512, b'\0\0\1\xe0\0\0', False)
        self.assertEqual(bitstream.parse_ts(data), (['AAC'], 0, 1))
        self.assertFalse(bitstream.inspect_ts(data)['has_video'])
        self.assertIsNone(bitstream.inspect_ts(b'\0\0\1\xe0' * 500))

    def test_split_es_and_fragment_tracks(self):
        source = make_ts_video()
        header = b'\0\0\1\xe0\0\0\x80\0\0'
        first = packet(256, header + bytes(184-len(header)-8) + b'\0\0\1' + avc()[:5])
        body = source[:376] + first + packet(256, avc()[5:], False) + source[564:]
        self.assertEqual(bitstream.inspect_ts(body)['height'], 1080)

    def test_mp4_configs_and_flv_avc(self):
        def box(kind, payload):
            return (len(payload)+8).to_bytes(4, 'big') + kind + payload
        config = b'\1\x42\0\x2a\xff\xe1' + len(avc()).to_bytes(2, 'big') + avc()
        hevc = b'\1' + bytes(21) + b'\1\xa1\0\1' + len(HEVC).to_bytes(2, 'big') + HEVC
        for tag, payload, h in ((b'avcC', config, 1080), (b'hvcC', hevc, 2160)):
            info = bitstream.inspect_mp4(box(tag, payload) + box(b'mp4a', bytes(28)))
            self.assertEqual(info['height'], h)
            self.assertTrue(info['has_audio'])
        tag = b'\x17' + bytes(4) + config
        flv = b'FLV\1\5\0\0\0\11' + bytes(4) + b'\11' + len(tag).to_bytes(3, 'big') + bytes(7) + tag
        self.assertEqual(bitstream.inspect_flv(flv)['width'], 1920)

    def test_short_video_tag_does_not_hide_following_audio(self):
        header = b'FLV\1\5\0\0\0\11' + bytes(4)
        audio = b'\x08\0\0\1' + bytes(7) + b'\x20'
        for code in (7, 12):
            video = b'\x09\0\0\1' + bytes(7) + bytes([code]) + bytes(4)
            self.assertTrue(bitstream.inspect_flv(header + video + audio)['has_audio'])

    def test_bad_input_is_bounded(self):
        rng = random.Random(7)
        for parser in (bitstream.inspect_ts, bitstream.inspect_mp4, bitstream.inspect_flv,
                       bitstream.parse_h264_sps, bitstream.parse_h265_sps):
            for data in (b'', None, {}, b'\xff'*500, b'\x42\1' + bytes(12000)):
                self.assertIsNone(parser(data))
            for size in range(400):
                parser(rng.randbytes(size))

    def test_thresholds(self):
        for size, expected in [((3840, 1600), '4K'), ((3000, 2160), '4K'),
                               ((1900, 960), '1080p'), ((1720, 1060), '1080p'),
                               ((1280, 720), '720p'), ((640, 480), 'SD'), ((None, None), None)]:
            self.assertEqual(bitstream.quality_label_for(*size), expected)


class TestChannelHeight(ServerCase):
    def setUp(self):
        super().setUp()
        self.verifier = Verifier(self.cfg, self.db, None)

    def quality(self, key):
        return effective_quality_for_channel(self.cfg.settings, self.cfg.channels, key)

    def test_hls_probe_classification_and_storage_agree(self):
        cases = [
            ('岭南戏曲', 960, 540, True), ('岭南戏曲', 720, 576, True),
            ('岭南戏曲', 640, 360, False), ('岭南戏曲', 16, 32, False),
            ('广州综合', 1280, 720, True), ('广州综合', 720, 576, False),
            ('广州新闻', 1280, 576, False), ('广州新闻', 1280, 720, True),
            ('CCTV1', 1280, 720, False), ('CCTV1', 720, 576, False),
            ('CCTV1', 1920, 1080, True),
        ]
        for i, (key, width, height, accepted) in enumerate(cases):
            with self.subTest(key=key, height=height, width=width):
                url = ROOT + str(i) + '/uhd'
                net = FakeNet(width=width, height=height)
                quality = self.quality(key)
                result = probe(net, url, quality=quality)
                self.assertEqual((result['width'], result['height']), (width, height))
                self.assertEqual(result.get('verdict_reason', ''), '' if accepted else 'below_min_resolution')
                expected = 'ok' if accepted else 'abnormal'
                self.assertEqual(classify_verdict(result, {}, quality)[0], expected)
                sid = insert_source(self.db, url, key)
                row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                self.assertEqual(self.verifier.record(row, result, 1), expected)
                saved = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                self.assertEqual(saved['quality_tier'], 'qualified' if accepted else 'rejected')
                self.assertEqual(saved['status'], 'active' if accepted else 'candidate')
        self.assertEqual(self.quality('CCTV1')['min_deliverable_height'], 1080)

    def test_global_probe_can_be_reclassified_and_recorded_at_channel_floor(self):
        key = '岭南戏曲'
        for width, height in ((960, 540), (720, 576)):
            with self.subTest(height=height):
                url = ROOT + str(height) + '/uhd'
                result = probe(FakeNet(width=width, height=height), url)
                self.assertEqual(result['verdict_reason'], 'below_min_resolution')
                self.assertEqual(classify_verdict(result, {}, self.quality(key))[:3], ('ok', 'direct', ''))
                self.assertEqual(classify_verdict(result, {})[2], 'below_min_resolution')
                sid = insert_source(self.db, url, key)
                row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                self.assertEqual(self.verifier.record(row, result, 1), 'ok')
                saved = self.db.query_one('SELECT status, quality_tier, verdict_reason FROM sources WHERE id=?',
                                          (sid,))
                self.assertEqual(saved, dict(status='active', quality_tier='qualified', verdict_reason=None))

    def test_reclassification_keeps_upstream_failures_and_rechecks_measured_facts(self):
        quality = self.quality('岭南戏曲')
        media = dict(HD_MEDIA, alive=True, av='video', width=960, height=540, container='hls')
        for reason in ('below_min_resolution', 'low_bitrate', 'slow', 'no_audio', 'audio_only',
                       'unverified_resolution', 'unsupported_codec'):
            result = dict(media, verdict_reason=reason)
            self.assertEqual(classify_verdict(result, {}, quality)[:3], ('ok', 'direct', ''), reason)
            self.assertEqual(classify_verdict(dict(result, bitrate_kbps=100), {}, quality)[2], 'low_bitrate')
        for reason in ('static_loop', 'init_undetermined', 'aes_undecryptable', 'encrypted_unverified',
                       'key_unreachable', 'kid_mismatch', 'incomplete_samples'):
            result = dict(media, verdict_reason=reason)
            self.assertEqual(classify_verdict(result, {}, quality)[:3], ('abnormal', None, reason))

        net = FakeNet(width=960, height=540)
        net.data['uhd'] = b'#EXTM3U\n#EXTINF:1,\na\n'
        self.assertEqual(classify_verdict(probe(net, ROOT+'uhd'), {}, quality)[2], 'incomplete_samples')

    def test_audit_prefers_runtime_channel_floors_and_falls_back_for_empty_config(self):
        net = FakeNet(width=720, height=576)
        net.cfg = self.cfg
        rows = [('岭南戏曲', 'hls-ts', ROOT+'uhd')]
        self.cfg.channels['channel_min_height']['岭南戏曲'] = 720
        self.assertEqual(audit.audit(rows, net)['qualified'], 0)
        self.cfg.channels = {}
        self.assertEqual(audit.audit(rows, net)['qualified'], 1)

    def test_channel_floor_preserves_other_quality_gates_and_flv_minimum(self):
        quality = self.quality('岭南戏曲')
        media = dict(HD_MEDIA, alive=True, av='video', width=960, height=540, container='hls')
        for change, reason in [(dict(has_audio=False), 'no_audio'), (dict(ratio=1.1), 'slow'),
                               (dict(bitrate_kbps=100), 'low_bitrate'),
                               (dict(declared_width=1280, declared_height=360), 'below_min_resolution')]:
            self.assertEqual(classify_verdict(dict(media, **change), {}, quality)[2], reason)
        for width, height in [(720, 576), (1280, 720), (1920, 720)]:
            url = ROOT + str(width) + '.flv'
            net = FlvNet(flv_body(width=width, height=height), 4)
            with patch('app.flv.time', net):
                result = probe(net, url, quality=quality)
            self.assertEqual(result['verdict_reason'], 'below_min_resolution')
            self.assertEqual(classify_verdict(result, {}, quality)[0], 'abnormal')
            sid = insert_source(self.db, url, '岭南戏曲')
            row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
            self.assertEqual(self.verifier.record(row, result, 1), 'abnormal')

    def test_dash_measured_height_uses_channel_floor(self):
        net = FakeNet()
        protection = f'<ContentProtection schemeIdUri="mp4protection" default_KID="{KID_HEX}"/>'
        mpd = DYNAMIC_MPD.replace(b'<Representation id="v"/>', protection.encode() + b'<Representation id="v"/>')
        net.data.update({'live.mpd': mpd, 'v': b'init', 's': b'audio', 's3': b'sound'})
        net.data.update({'v'+str(i): bytes([i])*60000 for i in (1, 2, 3)})
        media = dict(HD_MEDIA, width=720, height=576)
        with (patch.object(bitstream, 'inspect_mp4', return_value=media),
              patch.object(bitstream, 'fragment_info', return_value=media)):
            for key, verdict in [('岭南戏曲', 'ok'), ('广州综合', 'abnormal'), ('CCTV1', 'abnormal')]:
                quality = self.quality(key)
                result = probe(net, ROOT+'live.mpd', expect_drm='clearkey', expect_kid=KID_HEX, quality=quality)
                self.assertEqual(classify_verdict(result, self.cfg.settings['client_caps'], quality)[0], verdict)

    def test_capability_recheck_only_promotes_dash_meeting_channel_floor(self):
        media = dict(HD_MEDIA, alive=True, av='video', container='dash', encryption='cenc',
                     drm='clearkey', kid=KID_HEX, width=720, height=576)
        caps = self.cfg.settings['client_caps']['caps']
        caps['dash_clearkey'] = False
        for i, key in enumerate(('岭南戏曲', '广州综合')):
            sid = insert_source(self.db, ROOT+str(i)+'.mpd', key, drm_key=LICENSE)
            row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
            self.assertEqual(self.verifier.record(row, media, 1), 'need_client_cap')
        caps['dash_clearkey'] = True
        self.assertEqual(self.verifier.reevaluate_drm_pool(), {'scanned': 2, 'promoted': 1})
        self.assertEqual(self.db.query_one("SELECT channel_key FROM sources WHERE status='active'")['channel_key'],
                         '岭南戏曲')

    def test_batch_and_active_reverify_deliver_only_qualified_hls(self):
        self.verifier.net = FakeNet(width=720, height=576)
        for i, key in enumerate(('岭南戏曲', '广州综合', 'CCTV1')):
            insert_source(self.db, ROOT+str(i)+'/uhd', key)
        stats = self.verifier.run()
        self.assertEqual((stats['ok'], stats['abnormal']), (1, 2))
        self.db.execute('UPDATE sources SET media_verified_at=?', (iso_plus_hours(-24),))
        self.assertEqual(self.verifier.run_active_reverify()['ok'], 1)
        self.verifier.net = FakeNet(width=1280, height=720)
        insert_source(self.db, ROOT+'news/uhd', '广州新闻')
        candidates = self.verifier._select_batch(10)
        self.assertEqual([row['channel_key'] for row in candidates], ['广州新闻'])
        self.assertEqual(self.verifier._run_batch(candidates)['ok'], 1)
        HealthMonitor(self.cfg, self.db, None).rebuild_lineups()
        builder = OutputBuilder(self.cfg, self.db)
        expected = ['岭南戏曲', '广州新闻']
        self.assertEqual([item['name'] for item in builder._collect_items()], expected)
        self.assertEqual([item['key'] for item in builder._collect_media3_items()], expected)
        channels = Hub(self.cfg, self.db).build_subscription('hls-ts')['channels']
        self.assertEqual([c['channel_id'] for c in channels if c['routes']], expected)
        coverage = StatusProvider(self.cfg, self.db)._coverage()
        self.assertEqual((coverage['qualified'], coverage['1080p_plus']), (2, 0))
        self.assertEqual(audit.audit(audit.from_db(self.cfg.db_path), self.verifier.net)['qualified'], 2)

    def test_fast_retry_checks_channel_height_and_audio_in_both_queues(self):
        cases = [
            ('岭南戏曲', 'hls', 960, 540, 1, True), ('岭南戏曲', 'dash', 720, 576, 1, True),
            ('岭南戏曲', 'hls', 640, 360, 1, False), ('岭南戏曲', 'hls', 960, 540, 0, False),
            ('广州综合', 'hls', 1280, 720, 1, True), ('广州综合', 'hls', 1280, 576, 1, False),
            ('岭南戏曲', 'flv', 720, 576, 1, False), ('广州新闻', 'flv', 1920, 720, 1, False),
            ('CCTV1', 'hls', 1280, 720, 1, False), ('CCTV1', 'hls', 720, 576, 1, False),
            ('CCTV1', 'flv', 1280, 720, 1, False), ('CCTV1', 'flv', 1920, 720, 1, False),
            ('CCTV1', 'flv', 1920, 1080, 1, True),
            ('CCTV1', 'hls', 1920, 1072, 1, True),
        ]
        expected = set()
        for i, (key, container, w, h, audio, retry) in enumerate(cases):
            sid = insert_source(self.db, ROOT+str(i), key, container=container, width=w, height=h,
                                quality_label=bitstream.quality_label_for(w, h), has_audio=audio,
                                last_verified=iso_plus_hours(-3),
                                verdict_reason='slow' if i % 2 else 'incomplete_samples')
            if retry:
                expected.add(sid)
        for recovery in (True, False):
            batch = self.verifier._select_batch(20, recovery_only=recovery)
            self.assertEqual({row['id'] for row in batch}, expected)


class TestQuality(ServerCase):
    def setUp(self):
        super().setUp()
        self.cfg.channels['channels'] = ['CCTV1']
        self.discovery = SourceDiscovery(self.cfg, self.db, None)
        self.health = HealthMonitor(self.cfg, self.db, FakeNet())
        self.verifier = Verifier(self.cfg, self.db, None)

    def source(self, url=ROOT+'master', origin='jsdelivr:example/repo@main'):
        self.discovery.ingest([dict(url=url, name='CCTV1')], origin)
        return self.db.query_one('SELECT * FROM sources WHERE url=?', (url,))

    def activate(self, url=ROOT+'master', **extra):
        row = self.source(url)
        result = dict(HD_MEDIA, alive=True, av='video', container='hls')
        result.update(extra)
        if result.get('drm') == 'clearkey':
            self.db.execute('UPDATE sources SET drm_key=? WHERE id=?', (LICENSE, row['id']))
            row['drm_key'] = LICENSE
        self.assertEqual(self.verifier.record(row, result, 42), 'ok')
        return self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))

    def test_bom_is_removed_for_master_variant_and_extensionless_discovery(self):
        from app.discovery import parse_playlist
        net = self.health.net
        for k in ('master', 'uhd'):
            net.data[k] = b'\xef\xbb\xbf' + net.data[k]
        self.assertTrue(self.health.probe_alive(ROOT+'master')[0])
        self.assertEqual(self.health.probe_throughput(self.source())[0], 1)
        self.assertEqual(probe_m3u8(net, ROOT+'master', None)['sample_count'], 3)
        net.data['uhd'] += b'#EXT-X-ENDLIST\n'
        self.assertFalse(self.health.probe_alive(ROOT+'master')[0])
        entries = parse_playlist(ChannelParser(self.cfg),
                                 '\ufeff#EXTM3U\n#EXTINF:-1,CCTV1\n' + ROOT + 'master', '')
        self.assertEqual([r.url for r in entries], [ROOT+'master'])

    def test_aes_key_timeout_batch_opens_circuit_but_http_failure_does_not(self):
        net = FakeNet()
        net.data['uhd'] = MEDIA.replace(b'#EXTM3U\n', b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n')
        net.data['key'] = TimeoutError()
        result = probe_m3u8(net, ROOT+'uhd', None)
        self.assertEqual(result['verdict_reason'], 'key_unreachable')
        batch = [({}, result, 1)] * 3
        self.assertTrue(self.verifier._should_circuit_open(batch))
        for change in (dict(code=403), dict(why='key_unreachable')):
            batch[0] = ({}, dict(result, **change), 1)
            self.assertFalse(self.verifier._should_circuit_open(batch))

    def test_manual_offline_wins_over_inflight_failure_and_recovery(self):
        row = self.activate()
        self.db.execute("UPDATE sources SET status='blacklisted', verdict_reason='manual-offline:test'")
        for prior, alive in (('active', False), ('flaky', False), ('dead', True)):
            stale = dict(row, status=prior, fail_streak=1 if prior == 'active' else 2, ok_streak=1)
            self.health.on_check(stale, alive, 10, '')
        after = self.db.query_one('SELECT status,verdict_reason,ok_streak,fail_streak FROM sources')
        self.assertEqual(after, dict(status='blacklisted', verdict_reason='manual-offline:test',
                                     ok_streak=0, fail_streak=0))
        self.assertFalse(self.db.query('SELECT * FROM health_events'))

    def test_slow_tail_rotates_without_displacing_lineup_or_exceeding_quota(self):
        ids = [self.activate(ROOT+str(i))['id'] for i in range(9)]
        self.db.execute("UPDATE sources SET quality_tier='slow', score=1 WHERE id=?", (ids[-1],))
        self.health.rebuild_lineups()
        main = {r['source_id'] for r in self.db.query('SELECT source_id FROM lineups')}
        self.assertEqual(len(main), 3)
        seen = set()
        for _ in range(3):
            targets = [r['id'] for r in self.health._throughput_targets()]
            self.assertEqual(len(targets), 5)
            self.assertTrue(main.issubset(targets))
            seen.update(targets)
        self.assertEqual(seen, set(ids))

    def test_reverified_route_ignores_older_slow_samples_but_keeps_new_checks(self):
        row = self.activate()
        self.db.executemany("INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,2,1)",
                            [(row['id'], '2001-01-01T00:00:00Z')] * 3)
        self.db.execute("UPDATE sources SET quality_tier='slow'")
        self.activate(ratio=0.2)
        self.health.apply_throughput_scores()
        self.health.rebuild_lineups()
        self.assertEqual(self.db.query_one('SELECT quality_tier FROM sources')['quality_tier'], 'qualified')
        self.assertTrue(self.db.query('SELECT * FROM lineups'))
        self.db.executemany("INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,2,1)",
                            [(row['id'], utcnow())] * 2)
        self.health.apply_throughput_scores()
        self.assertEqual(self.db.query_one('SELECT quality_tier FROM sources')['quality_tier'], 'slow')

    def test_discovery_and_recheck_match_uppercase_hosts_without_userinfo_or_port(self):
        self.cfg.rules.update(blacklist_host_prefixes=['EDGE.'], blacklist_domains=['BLOCK.INVALID'],
                              flaky_domains=['SLOW.INVALID'])
        for url in ('HTTP://Edge.example.invalid:80/a', 'HTTPS://sub.BLOCK.invalid/a'):
            self.assertEqual(self.discovery.apply_rules(url), (True, False))
            self.assertTrue(self.verifier._rule_blocked(url))
        url = 'HTTPS://edge.example@slow.invalid:443/a'
        self.assertEqual(self.discovery.apply_rules(url), (False, True))
        self.assertFalse(self.verifier._rule_blocked(url))

    def test_hls_master_and_throughput_agree(self):
        self.assertEqual(best_variant(MASTER.decode())['uri'], 'uhd')
        net = FakeNet(hevc=HEVC)
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(result['quality_label'], '4K')
        self.assertEqual(result['bitrate_kbps'], len(net.data['a'])*8//1000)
        self.assertEqual(classify_verdict(result, {})[0], 'ok')
        self.assertEqual(net.calls, [ROOT+s for s in ('master', 'uhd', 'a', 'b', 'c')])
        self.assertEqual(self.health.probe_throughput(self.source())[0], 1)
        self.assertEqual(self.health.net.calls, [ROOT+s for s in ('master', 'uhd', 'b', 'c')])

    def test_verification_keeps_playlist_pool_and_limits_source_media_phases(self):
        limits = self.cfg.settings['limits']
        self.assertEqual((limits['net_concurrency'], limits['media_concurrency']), (16, 3))
        net = FakeNet()
        client = NetClient(self.cfg)

        def fetch(url, **kwargs):
            if kwargs.get('require_complete'):
                kwargs['timing']['first_byte'] = time.monotonic()
            return (*net.fetch(url), url)

        for requested, expected in ((3, 3), (0, 1), (20, 16)):
            with self.subTest(requested=requested):
                limits['media_concurrency'] = requested
                url = ROOT + 'master' + str(requested)
                net.data[url.split('/')[-1]] = MASTER
                self.source(url)
                gate = Mock(wraps=threading.BoundedSemaphore(expected))
                with (patch.object(client, 'fetch_ex', side_effect=fetch),
                      patch('app.verifier.threading') as threads,
                      patch('app.verifier.ThreadPoolExecutor', wraps=ThreadPoolExecutor) as pool):
                    threads.BoundedSemaphore.return_value = gate
                    stats = Verifier(self.cfg, self.db, client).run()
                self.assertEqual(stats['ok'], 1)
                pool.assert_called_once_with(max_workers=16)
                threads.BoundedSemaphore.assert_called_once_with(expected)
                self.assertEqual((gate.acquire.call_count, gate.release.call_count), (1, 1))

    def test_dash_video_and_audio_share_the_round_media_gate(self):
        net = FakeNet()
        net.data['live.mpd'] = DYNAMIC_MPD
        net.data.update(v=b'init', s=b'audio', v1=b'one', v2=b'two', v3=b'three', s3=b'sound')
        gate = Mock(wraps=threading.BoundedSemaphore(1))
        bounded = _RoundNet(net, time.monotonic() + 60, 8, gate)
        with (patch.object(bitstream, 'inspect_mp4', return_value=HD_MEDIA),
              patch.object(bitstream, 'fragment_info', return_value=HD_MEDIA)):
            result = probe(bounded, ROOT+'live.mpd')
        self.assertEqual(result['sample_count'], 3)
        self.assertIn(ROOT+'s3', net.calls)
        self.assertEqual((gate.acquire.call_count, gate.release.call_count), (1, 1))

    def test_dash_init_failure_preserves_quality_and_counts_only_transport_for_circuit(self):
        net = FakeNet()
        net.data['live.mpd'] = DYNAMIC_MPD
        row = self.activate(ROOT+'live.mpd', container='dash', encryption='cenc',
                            drm='clearkey', key_present=True)
        net.data['v'] = TimeoutError()
        result = probe(net, row['url'])
        self.assertFalse(result['alive'])
        self.assertEqual((result['verdict_reason'], result['why']), ('init_undetermined', 'TimeoutError'))
        self.assertTrue(Verifier._should_circuit_open([(row, result, 1)] * 3))
        net.data['v'] = HTTPError(ROOT, 404, 'missing', {}, None)
        result = probe(net, row['url'])
        self.assertFalse(result['alive'])
        self.assertEqual(result['code'], 404)
        self.assertFalse(Verifier._should_circuit_open([(row, result, 1)] * 3))
        self.assertEqual(self.verifier.record(row, result, 1), 'abnormal')
        after = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
        for field in ('quality_tier', 'width', 'height', 'media_verified_at', 'score'):
            self.assertEqual(after[field], row[field], field)

    def test_short_wait_advances_both_dash_tracks_without_refetch(self):
        from datetime import datetime

        net = FakeNet()
        net.data['live.mpd'] = DYNAMIC_MPD.replace(b'<MPD ', b'<MPD availabilityStartTime="2026-01-01T00:00:00Z" ')
        gate = Mock()
        with (patch('app.verifier.time') as clock, patch('app.manifests.datetime', wraps=datetime) as wall,
              patch('app.verifier._dash_samples') as sample):
            clock.monotonic.return_value = 3
            wall.now.side_effect = lambda tz: datetime(2026, 1, 1, 0, 0, clock.monotonic(), tzinfo=tz)

            def wait(timeout):
                clock.monotonic.return_value = 4
                return True

            gate.acquire.side_effect = wait
            probe(_RoundNet(net, 60, 8, gate), ROOT+'live.mpd')
        self.assertEqual(net.calls, [ROOT+'live.mpd'])
        video, audio = sample.call_args.args[1:3]
        self.assertEqual(video['segments'][-1], (ROOT+'v4', 1000))
        self.assertEqual(audio['segments'][-1], (ROOT+'s4', 1000))

    def test_refresh_at_two_seconds_revalidates_final_playlist_and_releases_slot(self):
        for path, initial, refreshed, reason in (
            ('live.m3u8', MEDIA, MASTER, '非媒体清单'),
            ('live.m3u8', MEDIA, MEDIA + b'#EXT-X-ENDLIST', '点播(ENDLIST)'),
            ('live.mpd', DYNAMIC_MPD, b'<MPD', 'MPD解析失败'),
            ('live.mpd', DYNAMIC_MPD, b'<MPD type="static"/>', '点播(static)'),
        ):
            with self.subTest(reason=reason), patch('app.verifier.time') as clock:
                clock.monotonic.side_effect = [0, 0, 0, 2, 2, 2]
                net, gate = FakeNet(), Mock()
                final = ROOT+'redirect/'+path
                net.fetch_ex = Mock(side_effect=[(200, initial, '', final), (200, refreshed, '', final)])
                result = probe(_RoundNet(net, 60, 8, gate), ROOT+path)
                self.assertFalse(result['alive'])
                self.assertEqual(result['why'], reason)
                self.assertEqual([c.args[0] for c in net.fetch_ex.call_args_list], [ROOT+path, final])
                gate.release.assert_called_once_with()

    def test_vod_does_not_take_a_media_slot(self):
        net, gate = FakeNet(), Mock()
        net.data['uhd'] = MEDIA + b'#EXT-X-ENDLIST'
        net.data['live.mpd'] = b'<MPD type="static"/>'
        bounded = _RoundNet(net, time.monotonic() + 60, 8, gate)
        self.assertEqual(probe(bounded, ROOT+'master')['why'], '点播(ENDLIST)')
        self.assertEqual(probe(bounded, ROOT+'live.mpd')['verdict_reason'], 'vod(static)')
        gate.acquire.assert_not_called()

    def test_refresh_failure_preserves_http_code_unless_round_expired(self):
        for path, body in (('live.m3u8', MEDIA), ('live.mpd', DYNAMIC_MPD)):
            for end in (3, 60):
                with self.subTest(path=path, end=end), patch('app.verifier.time') as clock:
                    clock.monotonic.side_effect = [0, 0, 0, 2, 2, 2, end]
                    net, gate = FakeNet(), Mock()
                    url = ROOT+path
                    net.fetch = Mock(side_effect=[(200, body, ''), HTTPError(url, 503, 'busy', {}, None)])
                    bounded = _RoundNet(net, 60, 8, gate)
                    if end == 60:
                        with self.assertRaises(_RoundExpired):
                            probe(bounded, url)
                    else:
                        self.assertEqual(probe(bounded, url)['code'], 503)
                    gate.release.assert_called_once_with()

    def test_media_wait_consumes_round_budget_but_not_ratio_or_first_byte_time(self):
        gate = Mock()
        raw = NetClient(self.cfg)
        net = _RoundNet(raw, 20, 8, gate)
        now = 1.0

        def wait(timeout):
            nonlocal now
            now += 10
            return True

        def download(url, **kwargs):
            nonlocal now
            kwargs['timing']['first_byte'] = now + .125
            now += .5
            return 200, b'video', '', url

        gate.acquire.side_effect = wait
        with patch('app.verifier.time') as clock, patch.object(raw, 'fetch_ex', side_effect=download) as fetch:
            clock.monotonic.side_effect = lambda: now
            with _media_phase(net, net.deadline) as (media, deadline, waited_s):
                self.assertEqual(waited_s, 10)
                self.assertEqual(deadline, 20)
                _, elapsed, first, _ = _sample(media, ROOT+'a', None, 100, deadline)
        gate.acquire.assert_called_once_with(timeout=19)
        gate.release.assert_called_once_with()
        self.assertEqual(fetch.call_args.kwargs['budget_s'], 9)
        self.assertEqual((elapsed / 1000, first), (.5, 125))

    def test_sample_deadlines_and_download_errors_do_not_leak_permits(self):
        for times, acquired, releases in (([10], None, 0), ([8], False, 0), ([8, 10], True, 1)):
            with self.subTest(times=times), patch('app.verifier.time') as clock:
                clock.monotonic.side_effect = times
                gate = Mock()
                gate.acquire.return_value = acquired
                raw = FakeNet()
                net = _RoundNet(raw, 10, 8, gate)
                with self.assertRaises(TimeoutError):
                    with _media_phase(net, net.deadline):
                        self.fail('expired phase entered')
                if acquired is None:
                    gate.acquire.assert_not_called()
                else:
                    gate.acquire.assert_called_once_with(timeout=2)
                self.assertEqual(gate.release.call_count, releases)
                self.assertFalse(raw.calls)
        raw.data['a'] = OSError()
        deadline = time.monotonic() + 10
        gate = threading.BoundedSemaphore(1)
        with self.assertRaises(OSError):
            with _media_phase(_RoundNet(raw, deadline, 8, gate), deadline) as (media, end, _):
                _sample(media, ROOT+'a', None, 100, end)
        self.assertTrue(gate.acquire(blocking=False))

    def test_round_timeout_in_media_queue_never_records_a_source_failure(self):
        row = self.source()
        for acquired in (False, True):
            with self.subTest(acquired=acquired):
                net = FakeNet()
                now = 0

                def wait(timeout):
                    nonlocal now
                    now += timeout
                    return acquired

                gate = Mock()
                gate.acquire.side_effect = wait
                with (patch('app.verifier.time') as clock, patch('app.verifier.threading') as threads):
                    clock.monotonic.side_effect = lambda: now
                    threads.BoundedSemaphore.return_value = gate
                    stats = Verifier(self.cfg, self.db, net).run()
                gate.acquire.assert_called_once_with(timeout=self.cfg.settings['limits']['verify_budget_min'] * 60)
                self.assertEqual(gate.release.call_count, int(acquired))
                self.assertTrue(stats['timeout'])
                self.assertFalse(stats['circuit_open'])
                self.assertEqual(net.calls, [ROOT+'master', ROOT+'uhd'])
                self.assertFalse(self.db.query('SELECT 1 FROM verifications'))
                self.assertEqual(self.db.query_one('SELECT * FROM sources'), row)

    def test_source_deadline_with_and_without_a_gate(self):
        for gate in (None, Mock()):
            with self.subTest(gate=gate), patch('app.verifier.time') as clock:
                net = _RoundNet(FakeNet(), 300, 8, gate)
                clock.monotonic.return_value = 55
                with _media_phase(net, net.deadline) as (media, deadline, waited_s):
                    self.assertEqual(waited_s, 0.0)
                    self.assertEqual((deadline, media.deadline), (100, 100))
                    clock.monotonic.return_value = 100
                    with self.assertRaises(TimeoutError):
                        _sample(media, ROOT+'a', None, 100, deadline)
                self.assertFalse(net.net.calls)

    def test_direct_probes_share_one_45_second_deadline_without_a_slot(self):
        raw = FakeNet()
        raw.data['live.mpd'] = b'''<MPD type="dynamic"><Period>
            <SegmentTemplate initialization="init" media="v$Number$" duration="1"/>
            <AdaptationSet contentType="video"><Representation id="v"/></AdaptationSet>
            </Period></MPD>'''
        raw.data.update(init=b'init', v1=raw.data['a'], v2=raw.data['b'], v3=raw.data['c'])
        for net in (raw, _RoundNet(raw, 300, 8)):
            for path in ('uhd', 'live.mpd'):
                with (self.subTest(net=type(net).__name__, path=path),
                      patch('app.verifier.time') as clock,
                      patch('app.verifier._sample', wraps=_sample) as sample,
                      patch.object(bitstream, 'inspect_mp4', return_value=HD_MEDIA),
                      patch.object(bitstream, 'fragment_info', return_value=HD_MEDIA)):
                    clock.monotonic.return_value = 10
                    self.assertEqual(probe(net, ROOT+path)['sample_count'], 3)
                    self.assertEqual([c.args[4] for c in sample.call_args_list], [55] * 3)
                    clock.monotonic.return_value = 55
                    with self.assertRaises(TimeoutError):
                        _sample(net, ROOT+'a', None, 100000, 55)

    def test_sixteen_sources_get_full_media_budget_after_queueing(self):
        self.cfg.settings['limits'].update(net_concurrency=16, media_concurrency=3, verify_batch=16)
        net = FakeNet(audio=False, padding=1850)
        net.data['master'] = (b'#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="en",URI="sound"\n'
                              b'#EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="en",RESOLUTION=1920x1080\nuhd\n')
        net.data['live.mpd'] = b'''<MPD type="dynamic"><Period>
            <SegmentTemplate initialization="$RepresentationID$" media="$RepresentationID$$Number$?at=$Time$">
                <SegmentTimeline><S t="%d" d="6" r="2"/></SegmentTimeline>
            </SegmentTemplate>
            <AdaptationSet contentType="video">
                <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011"
                    default_KID="00112233-4455-6677-8899-aabbccddeeff"/>
                <Representation id="v"/></AdaptationSet>
            <AdaptationSet contentType="audio"><Representation id="s"/></AdaptationSet>
            </Period></MPD>'''
        net.data.update(v=b'init', s=b'audio', s3=b'sound')
        for i, name in enumerate('abc'):
            net.data['s'+name] = make_ts_video(video=False, marker=i)
            net.data['v'+str(i+1)] = net.data[name]
        route = self.activate(ROOT+'15/master', ratio=None)
        self.health.rebuild_lineups()
        self.db.execute('UPDATE sources SET media_verified_at=?', (iso_plus_hours(-13),))
        lineup = self.db.query('SELECT source_id FROM lineups')
        self.assertEqual(lineup, [dict(source_id=route['id'])])
        for i in range(15):
            self.source(ROOT + str(i) + ('/master' if i % 2 else '/live.mpd'))
        self.db.execute("UPDATE sources SET drm='clearkey',drm_key=? WHERE url LIKE '%.mpd'", (LICENSE,))

        # Real workers and semaphore, virtual download times. All manifests start at t=0.
        playlists = threading.Barrier(16, timeout=1)
        first_wave = threading.Barrier(3, timeout=1)
        last_slot = threading.Event()
        gate = threading.BoundedSemaphore(3)
        local = threading.local()
        lock = threading.Lock()
        phases = []
        waits = []
        expired = []
        active = peak = 0

        def acquire(timeout):
            nonlocal active, peak
            # Force the in-service route to wait through the entire 20s live window.
            if local.source == '15' and not last_slot.wait(5):
                return False
            if not gate.acquire(timeout=min(timeout, 1)):
                return False
            with lock:
                local.now = len(phases) // 3 * 10.8
                waits.append((local.now, timeout))
                local.requests = []
                phases.append(local.requests)
                if len(phases) == 15:
                    last_slot.set()
                active += 1
                peak = max(peak, active)
            if local.now == 0:
                first_wave.wait()
            return True

        def release():
            nonlocal active
            with lock:
                active -= 1
                local.requests = None
            gate.release()

        def fetch(url, **kwargs):
            _, local.source, path = url.rsplit('/', 2)
            name, _, stamp = path.partition('?at=')
            now = 120 + getattr(local, 'now', 0)
            start = int(now // 6) * 6 - 12
            if getattr(local, 'requests', None) is None:
                net.calls.append(name)
                if name in ('master', 'live.mpd'):
                    playlists.wait()
            else:
                local.requests.append(name)
            if name == 'live.mpd':
                return 200, net.data[name] % start, ''
            if name in ('uhd', 'sound'):
                prefix = 's' if name == 'sound' else ''
                entries = ''.join(f'#EXTINF:6,\n{prefix}{key}?at={start + 6*i}\n'
                                  for i, key in enumerate('abc'))
                return 200, b'#EXTM3U\n' + entries.encode(), ''
            if stamp and now - int(stamp) >= 20:
                expired.append(url)
                raise HTTPError(url, 404, 'outside live window', {}, None)
            if name in ('a', 'b', 'c', 'v1', 'v2', 'v3'):
                local.now += 3.6
            return 200, net.data[name], ''

        net.fetch = fetch

        def tracks(init):
            return dict(HD_MEDIA, has_video=init == b'init', has_audio=init == b'audio')

        with (patch('app.verifier.time') as clock, patch('app.verifier.threading') as threads,
              patch.object(bitstream, 'inspect_mp4', side_effect=tracks),
              patch.object(bitstream, 'fragment_info', side_effect=lambda data, init: tracks(init))):
            clock.monotonic = lambda: getattr(local, 'now', 0)
            threads.BoundedSemaphore.return_value = Mock(acquire=acquire, release=release)
            stats = Verifier(self.cfg, self.db, net).run()
        threads.BoundedSemaphore.assert_called_once_with(3)
        self.assertEqual((peak, active), (3, 0))
        self.assertFalse(expired)
        self.assertEqual((stats['batch'], stats['ok'], stats['timeout']), (16, 16, False))
        self.assertCountEqual(net.calls, ['master', 'uhd', 'live.mpd'] * 8)
        self.assertEqual(self.db.query('SELECT source_id FROM lineups'), lineup)
        self.assertFalse(self.db.query("SELECT id FROM sources WHERE status!='active' OR backoff_until IS NOT NULL"))
        hls = ['a', 'b', 'c', 'sound', 'sa', 'sb', 'sc']
        dash = ['v', 'v1', 'v2', 'v3', 's', 's3']
        for (wait, _), requests in zip(waits, phases):
            if wait >= 2:
                self.assertEqual(requests.pop(0), 'uhd' if 'a' in requests else 'live.mpd')
        self.assertCountEqual(phases, [hls, dash] * 8)
        self.assertGreater(max(wait for wait, _ in waits), 45)
        self.assertTrue(all(wait < budget for wait, budget in waits))
        checks = self.db.query('SELECT ratio FROM throughput_checks')
        self.assertEqual(len(checks), 16)
        for check in checks:
            self.assertAlmostEqual(check['ratio'], .6)

    def test_both_probes_weight_cold_first_segment_by_total_duration(self):
        net = self.health.net
        net.data['uhd'] = b'#EXTM3U\n#EXTINF:0.5,\na\n#EXTINF:1.5,\nb\n'
        for first, second, ratio in ((1, .25, .625), (1, 1, 1.0)):
            with self.subTest(ratio=ratio):
                times = [0, first, first, first + second]
                with patch('app.verifier.time') as clock:
                    clock.monotonic.side_effect = [0, *times]
                    result = probe_m3u8(net, ROOT+'uhd', None)
                self.assertEqual(result['ratio'], ratio)
                self.assertEqual(classify_verdict(result, {})[0], 'ok' if ratio < .95 else 'abnormal')
                with patch('app.health.time') as clock:
                    clock.monotonic.side_effect = times
                    checked = self.health.probe_throughput(dict(url=ROOT+'uhd', container='hls'))
                self.assertEqual(checked, (1, ratio, 2000, ratio * 2000, ''))

    def test_large_segments_use_same_default_for_verification_and_throughput(self):
        net = self.health.net
        net.data['uhd'] = MEDIA.replace(b'EXTINF:1,', b'EXTINF:10,')
        for key in 'abc':
            net.data[key] += bytes(8 * 1024 * 1024)
        result = probe_m3u8(net, ROOT+'uhd', None)
        self.assertEqual(result.get('sample_count'), 3)
        self.assertEqual(result['bitrate_kbps'], len(net.data['a']) * 8 // 10000)
        self.assertEqual(classify_verdict(result, {})[0], 'ok')
        row = self.source()
        self.assertEqual(self.cfg.settings['health'].pop('throughput_max_bytes'), 32 * 1024 * 1024)
        self.assertEqual(self.health.probe_throughput(row)[0], 1)

    def test_aes_only_decrypt_errors_are_undecryptable(self):
        net = FakeNet()
        net.data['uhd'] = b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n#EXTINF:1,\na\n'
        net.data['key'] = bytes(16)
        net.cfg = self.cfg
        self.cfg.settings['health']['throughput_max_bytes'] = 32
        for body, why, reason in ((bytes(48), 'NetBodyLimitError', None), (b'', 'ValueError', None),
                                  (bytes(17), 'ValueError', 'aes_undecryptable')):
            with self.subTest(size=len(body)):
                net.data['a'] = body
                result = probe_m3u8(net, ROOT+'uhd', None)
                self.assertEqual(result['why'], why)
                self.assertEqual(result.get('verdict_reason'), reason)
        net.data['a'] = bytes(16)
        with patch('app.verifier._inspect', side_effect=ValueError):
            result = probe_m3u8(net, ROOT+'uhd', None)
            self.assertEqual(result['why'], 'ValueError')
            self.assertNotIn('verdict_reason', result)

    def check_dependency_failure(self, route, failure, retry):
        net = FakeNet(audio=route != 'fmp4_audio')
        if route == 'dash':
            name = 'live.mpd'
            net.data[name] = b"""<MPD type="dynamic"><Period><AdaptationSet contentType="video">
                <SegmentTemplate initialization="dep"/><Representation id="v"/>
                </AdaptationSet></Period></MPD>"""
            facts = dict(container='dash', encryption='cenc', drm='clearkey', key_present=True)
        elif route == 'fmp4_audio':
            name = 'audio-master.m3u8'
            net.data[name] = MASTER.replace(b'FRAME-RATE=50', b'AUDIO="main",FRAME-RATE=50') + (
                b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",URI="audio"\n')
            net.data['audio'] = MEDIA.replace(b'#EXTM3U\n', b'#EXTM3U\n#EXT-X-MAP:URI="dep"\n')
            facts = {}
        else:
            name = route + '.m3u8'
            tag = b'#EXT-X-MAP:' if route == 'fmp4' else b'#EXT-X-KEY:METHOD=AES-128,'
            net.data[name] = MEDIA.replace(b'#EXTM3U\n', b'#EXTM3U\n' + tag + b'URI="dep"\n')
            facts = {} if route == 'fmp4' else dict(encryption='aes128', key_present=True)
        net.data['dep'] = failure
        row = self.activate(ROOT+name, **facts)
        self.health.rebuild_lineups()
        sid = row['id']
        key = f'verify_fail_streak:{sid}'
        after_key = f'reverify_after:{sid}'
        lineup = 'SELECT 1 FROM lineups WHERE source_id=?'
        self.assertTrue(self.db.query(lineup, (sid,)))
        for attempt in range(3 if retry else 1):
            result = probe(net, row['url'])
            reason = 'key_unreachable' if route == 'aes' else 'init_undetermined'
            self.assertEqual(result.get('verdict_reason'), reason)
            self.assertEqual(self.verifier.record(row, result, 1), 'abnormal')
            row = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
            if retry and attempt < 2:
                self.assertEqual(row['status'], 'active')
                self.assertIsNone(row['media_verified_at'])
                self.assertEqual(self.db.get_meta(key), str(attempt + 1))
                self.assertIsNotNone(self.db.get_meta(after_key))
                self.assertTrue(self.db.query(lineup, (sid,)))
                # 600s 逐源确认冷却期内不得被提前选中；到期后才进入复验队列
                self.assertNotIn(sid, [r['id'] for r in self.verifier._active_reverify()])
                self.db.set_meta(after_key, iso_plus_seconds(-1))
                self.assertIn(sid, [r['id'] for r in self.verifier._active_reverify()])
        self.assertEqual(row['status'], 'candidate')
        self.assertIsNone(self.db.get_meta(key))
        self.assertIsNone(self.db.get_meta(after_key))
        self.assertFalse(self.db.query(lineup, (sid,)))

    def test_active_init_and_key_transport_failures_get_two_retries(self):
        for route in ('fmp4', 'fmp4_audio', 'dash', 'aes'):
            for error in (TimeoutError(), HTTPError(ROOT, 503, 'busy', {}, None)):
                with self.subTest(route=route, error=error):
                    self.check_dependency_failure(route, error, retry=True)

    def test_dependency_timeouts_on_qualified_sources_follow_recovery_cooldown(self):
        for route in ('fmp4', 'aes'):
            self.check_dependency_failure(route, TimeoutError(), retry=True)
        failed = self.db.query('SELECT id, quality_tier, verdict_reason FROM sources')
        self.assertEqual({r['verdict_reason'] for r in failed}, {'init_undetermined', 'key_unreachable'})
        self.assertTrue(all(r['quality_tier'] == 'qualified' for r in failed))
        ids = {r['id'] for r in failed}

        def check(minutes, expected):
            self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_seconds(-60 * minutes),))
            for quick in (False, True):
                batch = self.verifier._select_batch(20, recovery_only=quick)
                self.assertEqual({r['id'] for r in batch}, expected)

        check(14, set())
        check(15, ids)
        self.activate(ROOT+'backup', startup_ms=100)
        check(59, set())
        check(60, ids)
        self.db.execute("UPDATE sources SET quality_tier='unverified' WHERE status='candidate'")
        check(60, set())

    def test_active_permanent_init_and_key_failures_demote_immediately(self):
        for route in ('fmp4', 'fmp4_audio', 'dash', 'aes'):
            for code in (403, 404):
                with self.subTest(route=route, code=code):
                    self.check_dependency_failure(route, HTTPError(ROOT, code, 'missing', {}, None), retry=False)
        self.check_dependency_failure('aes', bytes(15), retry=False)

    def test_flv_dts_rate_and_truncated_tail_require_sufficient_samples(self):
        for span, expected in ((0, None), (1000, 80), (100, 800), (1999, 40)):
            with self.subTest(span=span):
                net = FlvNet(flv_body(span, 10000))
                with patch('app.flv.time', net):
                    result = probe(net, ROOT+'live.flv')
                self.assertEqual(result['media_duration_ms'], span)
                self.assertEqual(result.get('bitrate_kbps'), expected)
                self.assertTrue(result['has_keyframe'])
                self.assertNotIn('ratio', result)
                self.assertEqual(classify_verdict(result, {})[2], 'incomplete_samples')
        for code in (7, 12):
            self.assertTrue(bitstream.inspect_flv(flv_body(video=code, config=False))['has_keyframe'])
            self.assertFalse(bitstream.inspect_flv(flv_body(video=code, keyframe=False))['has_keyframe'])
        for malformed in (flv_body(span=-1000), flv_body(span=0)):
            self.assertFalse(bitstream.inspect_flv(malformed)['media_duration_ms'])

    def test_flv_media_verdict_and_realtime_boundary(self):
        for args, elapsed, expected in (
                (dict(keyframe=False), 4, 'incomplete_samples'),
                (dict(config=False), 4, 'unverified_resolution'),
                (dict(width=1280, height=720), 4, 'below_min_resolution'),
                (dict(width=1920, height=720), 4, 'below_min_resolution'),
                (dict(audio=None), 4, 'no_audio'),
                (dict(audio='config'), 4, 'incomplete_samples'),
                (dict(video=12, config=False), 4, 'unsupported_codec'),
                (dict(audio='unknown'), 4, 'unsupported_codec'),
                (dict(size=224999), 4, 'low_bitrate'),
                (dict(size=225000), 4, ''),
                (dict(span=2000), 2.7, ''),
                (dict(span=2000), 2.701, 'slow'),
                (dict(audio='MP3'), 4, '')):
            with self.subTest(args=args, elapsed=elapsed):
                net = FlvNet(flv_body(**args), elapsed)
                with patch('app.flv.time', net):
                    result = probe(net, ROOT+'live.flv')
                self.assertEqual(result.get('verdict_reason', ''), expected)
                self.assertEqual(classify_verdict(result, {})[2], expected)
                if expected:
                    self.assertEqual(classify_verdict(result, {})[0], 'abnormal')
                else:
                    self.assertEqual(classify_verdict(result, {})[0], 'ok')

    def test_v14_legacy_flv_requires_continuous_verification_before_delivery(self):
        with patch.object(schema, 'SCHEMA_VERSION', 13):
            db = migrated_db(Path(self.tmp) / 'legacy.db')
        self.addCleanup(db.close)
        self.assertEqual(db.get_meta('schema_version'), '13')
        channels = self.cfg.channels['channels'] = ['CCTV1', 'CCTV2']
        now = utcnow()
        hls = insert_source(db, ROOT+'live.m3u8', status='active', av='video',
                            container='hls', quality_tier='qualified', media_verified_at=now,
                            last_verified=now, startup_ms=110)
        legacy = []
        for key, path, status in [('CCTV1', 'live.flv', 'active'), ('CCTV2', 'stream', 'flaky')]:
            sid = insert_source(db, ROOT+path, key, status=status, av='video', last_verified=now,
                                backoff_until=iso_plus_hours(1), **QUALIFIED_FLV)
            legacy.append(sid)
            db.execute('INSERT INTO lineups VALUES (?,?,0,?)', (key, sid, now))
        db.execute("INSERT INTO lineups VALUES ('CCTV1',?,1,?)", (hls, now))
        self.assertFalse(db.query('SELECT * FROM throughput_checks'))
        self.assertEqual({r['id'] for r in active_routes(db)}, {hls, legacy[0]})
        with patch.object(schema, 'SCHEMA_VERSION', 14):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '14')
        db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '15')
        self.assertEqual([r['id'] for r in active_routes(db)], [hls])
        lines = collect_deliverable_lines(db, channels, 3)
        self.assertEqual(list(lines), ['CCTV1'])
        self.assertEqual([r['id'] for r in lines['CCTV1']], [hls])
        self.assertEqual(StatusProvider(self.cfg, db)._coverage()['qualified'], 1)
        net = FlvNet(flv_body(5000), elapsed=5)
        verifier = Verifier(self.cfg, db, net)
        self.assertEqual(verifier._clean_line_counts(channels), {'CCTV1': 1, 'CCTV2': 0})
        self.assertEqual({r['id'] for r in verifier._select_batch(10)}, set(legacy))
        with patch('app.flv.time', net):
            self.assertEqual(verifier.run()['ok'], 2)
        self.assertEqual(len(net.calls), 2)
        self.assertEqual({c[-1] for c in net.calls}, {5})
        self.assertEqual(db.query('SELECT source_id,seg_duration_ms,download_ms,ratio FROM '
                                  'throughput_checks ORDER BY source_id'),
                         [dict(source_id=sid, seg_duration_ms=5000, download_ms=5000, ratio=1)
                          for sid in legacy])
        HealthMonitor(self.cfg, db, net).rebuild_lineups()
        db.migrate()
        self.assertEqual({r['id'] for r in active_routes(db)}, {hls, *legacy})
        lines = collect_deliverable_lines(db, channels, 3)
        self.assertEqual([r['id'] for r in lines['CCTV1']], [hls, legacy[0]])
        self.assertEqual([r['id'] for r in lines['CCTV2']], [legacy[1]])
        self.assertEqual(StatusProvider(self.cfg, db)._coverage()['qualified'], 2)

    def test_flv_slow_first_byte_leaves_full_stream_window_for_both_probes(self):
        url = ROOT+'live.flv'
        net = self.health.net = NetClient(self.cfg)
        self.cfg.settings['health']['throughput_seg_timeout_s'] = 3
        body = flv_body(5000)
        for verify in (True, False):
            clock = Mock()
            clock.monotonic.return_value = 0
            response = mock.MagicMock(status=200, length=None, headers={})
            response.geturl.return_value = url
            sock = response.fp.raw._sock = Mock(spec=socket.socket)
            remaining = memoryview(body)

            def read(n):
                nonlocal remaining
                if not remaining:
                    clock.monotonic.return_value += sock.settimeout.call_args.args[0]
                    raise TimeoutError
                clock.monotonic.return_value = 3.5 if len(remaining) == len(body) else 8.25
                chunk, remaining = remaining[:n], remaining[n:]
                return bytes(chunk)

            response.read1.side_effect = read
            response.__enter__.return_value = response
            with (self.subTest(verify=verify), patch('app.net.time', clock), patch('app.flv.time', clock),
                  patch.object(net._opener, 'open', return_value=response) as opened):
                if verify:
                    result = probe(net, url)
                    self.assertTrue(result['alive'], result.get('why'))
                    self.assertEqual((result['ttfb_ms'], result['stream_read_ms'], result['ratio']),
                                     (3500, 5000, 1))
                else:
                    self.assertEqual(self.health.probe_throughput(dict(url=url, container='flv')),
                                     (1, 1, 5000, 5000, ''))
                self.assertEqual(opened.call_args.kwargs['timeout'], 8)
                self.assertEqual(sock.settimeout.call_args_list[0].args, (8,))
                self.assertEqual(clock.monotonic(), 8.5)

    def test_flv_verification_throughput_recovery_status_and_redacted_audit(self):
        url = ROOT+'live.flv'
        row = self.source(url)
        net = self.health.net = FlvNet(flv_body())
        with patch('app.flv.time', net):
            result = probe(net, url)
            self.assertEqual(self.verifier.record(row, result, 1), 'ok')
            self.assertEqual(self.health.probe_throughput(row), (1, 1., 4000, 4000, ''))
            self.assertEqual(row['sampled_landing'], landing_key('edge.example.org'))
        self.assertEqual(net.calls, [(url, 4 << 20, 8, 13, 5)] * 2)
        saved = self.db.query_one('SELECT * FROM sources')
        self.assertEqual((saved['bitrate_kbps'], saved['ttfb_ms'], saved['has_audio']), (800, 250, 1))
        self.assertEqual(saved['score'], saved['base_score'])
        self.assertEqual(self.db.get_meta('landing:' + str(row['id'])), row['sampled_landing'])
        self.health.rebuild_lineups()
        self.assertEqual(self.verifier._clean_line_counts(['CCTV1']), {'CCTV1': 1})
        self.assertEqual(self.verifier._line_counts(), {'CCTV1': 1})
        builder = OutputBuilder(self.cfg, self.db)
        self.assertNotIn(url, builder.render_m3u(builder._collect_items()))
        self.assertEqual(builder._collect_media3_items()[0]['lines'][0]['url'], url)
        hub = Hub(self.cfg, self.db)
        self.assertEqual(hub.build_subscription('flv')['channels'][0]['routes'][0]['url'], url)
        self.assertEqual(hub.build_subscription('hls-ts')['channels'][0]['coverage'], 'unsupported_for_client')
        rows = audit.from_db(self.cfg.db_path)
        self.assertEqual(rows, [('CCTV1', 'flv', url)])
        with patch('app.flv.time', net):
            report = audit.audit(rows, net)
        self.assertEqual(report['qualified'], 1)
        entry = report['channels'][0]['routes'][0]
        self.assertEqual((entry['ratio'], entry['stream_read_ms'], entry['audio_codec']), (1., 4000, 'AAC'))
        self.assertNotIn('://', json.dumps(report) + audit.markdown(report))
        self.assertEqual(StatusProvider(self.cfg, self.db)._coverage()['qualified'], 1)

        def run_round(body, elapsed=4, eof=False):
            stream = self.health.net = FlvNet(body, elapsed, eof)
            with patch('app.flv.time', stream):
                stats = self.health._run_throughput_round(2)
            self.health.rebuild_lineups()
            return stats

        self.assertEqual(run_round(flv_body())['ok'], 1)
        checks = self.db.query('SELECT * FROM throughput_checks ORDER BY id')
        self.assertEqual([(r['ratio'], r['seg_duration_ms'], r['download_ms'], r['ok']) for r in checks],
                         [(1, 4000, 4000, 1)] * 2)
        self.assertEqual(run_round(flv_body(), eof=True)['fail'], 1)
        self.assertTrue(builder._collect_media3_items())
        self.assertEqual(run_round(TimeoutError())['fail'], 1)
        self.assertFalse(builder._collect_media3_items())
        self.assertFalse(self.db.query('SELECT * FROM lineups'))
        self.assertEqual(StatusProvider(self.cfg, self.db)._coverage()['slow_routes'], 1)
        failed = self.db.query_one('SELECT * FROM sources')
        self.assertEqual(failed['quality_tier'], 'slow')
        self.assertLess(failed['score'], saved['score'] / 10)
        self.assertEqual(run_round(flv_body())['ok'], 1)
        self.assertFalse(builder._collect_media3_items())
        self.assertEqual(run_round(flv_body())['ok'], 1)
        self.assertTrue(builder._collect_media3_items())
        self.assertEqual(run_round(flv_body(3000), 4.05)['ok'], 1)
        self.assertTrue(builder._collect_media3_items())
        for _ in range(2):
            self.assertEqual(run_round(flv_body(3000), 4.051)['ok'], 1)
        self.assertFalse(builder._collect_media3_items())
        self.assertEqual(self.db.query_one('SELECT quality_tier FROM sources')['quality_tier'], 'slow')

    def test_flv_cached_burst_and_silence_are_not_realtime(self):
        url = ROOT+'live.flv'
        for idle, expected in ((0, 1), (.1, 1), (4.95, 0)):
            net = self.health.net = FlvNet(flv_body(5000), elapsed=5, idle=idle)
            with self.subTest(idle=idle), patch('app.flv.time', net):
                result = probe(net, url)
                check = self.health.probe_throughput(dict(container='flv', url=url))
                self.assertEqual(check[0], expected)
                if expected:
                    self.assertEqual(result['ratio'], 1)
                    self.assertEqual(check[1:4], (1, 5000, 5000))
                else:
                    self.assertEqual(result['verdict_reason'], 'incomplete_samples')
                    self.assertEqual(check, (0, None, None, 5000, 'incomplete_samples'))
        # Cut through the final (incomplete) tag, after both complete media timestamps.
        body = flv_body(size=(4 << 20) - 90000)
        self.assertGreater(len(body), 4 << 20)
        net = self.health.net = FlvNet(body, elapsed=1)
        with patch('app.flv.time', net):
            self.assertEqual(self.health.probe_throughput(dict(container='flv', url=url)),
                             (1, .25, 4000, 1000, ''))

    def test_all_slow_hls_leave_one_flv_and_release_migration(self):
        primary = [self.activate(ROOT+str(i), ratio=.2) for i in range(3)]
        self.db.execute('UPDATE throughput_checks SET ratio=.95')
        self.source(ROOT+'pending')
        self.db.execute("UPDATE sources SET status='active',av='video',quality_tier='pending' "
                        "WHERE status='candidate'")
        self.health.rebuild_lineups()
        self.assertTrue(migration_waiting(self.db, ['CCTV1']))
        for i in range(2):
            self.activate(ROOT+str(i)+'.flv', container='flv', has_keyframe=True, ratio=1)
        self.assertFalse(migration_waiting(self.db, ['CCTV1']))
        hub = Hub(self.cfg, self.db)

        def check(expected):
            self.health.rebuild_lineups()
            types = [r['container'] for r in self.db.query(
                'SELECT container FROM sources s JOIN lineups l ON l.source_id=s.id ORDER BY rank')]
            self.assertEqual(types, expected)
            routes = hub.build_subscription('hls-ts,flv')['channels'][0]['routes']
            self.assertEqual([r['container'] for r in routes], expected)
            self.assertEqual(len(hub.build_subscription('hls-ts')['channels'][0]['routes']),
                             expected.count('hls'))
            self.assertEqual(StatusProvider(self.cfg, self.db)._coverage()['channels'][0]['lines'],
                             len(expected))

        check(['flv'])
        self.assertEqual(self.verifier._line_counts(), {'CCTV1': 1})
        self.assertEqual(self.verifier._clean_line_counts(['CCTV1']), {'CCTV1': 1})
        for i, row in enumerate(primary, 1):
            self.db.execute('UPDATE throughput_checks SET ratio=.94 WHERE source_id=?', (row['id'],))
            self.health.apply_throughput_scores()
            check(['hls'] * i + (['flv'] if i < 3 else []))

    def test_flv_feedback_and_two_transient_rechecks_do_not_remove_last_verified_line(self):
        row = self.activate(ROOT+'live.flv', container='flv', has_keyframe=True, ratio=1)
        self.health.rebuild_lineups()
        hub = Hub(self.cfg, self.db)
        status = StatusProvider(self.cfg, self.db)
        event = dict(channel_id='CCTV1', url_key=row['url_key'], outcome='fail', route='flv')
        retry = "reverify_after:" + str(row['id'])
        before = hub.build_subscription('flv')['channels']
        self.assertTrue(before[0]['routes'])
        self.assertEqual(self.verifier._active_reverify(), [])
        hub.record_feedback({'results': [event]})
        self.assertEqual(status._pending_reverify_count(), 1)
        self.assertEqual(hub.feedback_summary()['totals']['conflicts'], 1)
        for _ in range(2):
            queued, = self.verifier._active_reverify()
            self.assertEqual(queued['media_verified_at'], row['media_verified_at'])
            self.verifier.record(queued, dict(alive=False, why='TimeoutError'), 1)
            self.assertGreater(self.verifier.next_reverify_retry_delay(), 0)
            hub.record_feedback({'results': [event]})
            self.assertEqual(self.verifier._active_reverify(), [])
            self.health.rebuild_lineups()
            self.assertEqual(hub.build_subscription('flv')['channels'], before)
            self.db.set_meta(retry, iso_plus_seconds(-1))
        self.verifier.record(row, dict(alive=False, why='TimeoutError'), 1)
        self.assertIsNone(self.db.get_meta(retry))
        self.assertEqual(status._pending_reverify_count(), 0)
        self.assertFalse(hub.build_subscription('flv')['channels'][0]['routes'])

    def test_empty_channel_keys_do_not_count_or_participate_in_rebuild(self):
        row = self.activate()
        self.cfg.channels['channels'] = ['', 'CCTV1']
        self.db.execute('INSERT INTO lineups(channel_key,source_id,rank,updated_at) VALUES (?,?,0,?)',
                        ('', row['id'], utcnow()))
        self.health.rebuild_lineups()
        self.assertTrue(self.db.query("SELECT 1 FROM lineups WHERE channel_key=''"))
        self.assertEqual([r['id'] for r in self.health._throughput_targets()], [row['id']])
        coverage = StatusProvider(self.cfg, self.db).api_status()['coverage']
        self.assertEqual(coverage['total'], 1)
        self.assertEqual([r['name'] for r in coverage['channels']], ['CCTV1'])

    def test_health_encodes_relative_variant_and_segment_paths(self):
        net = self.health.net
        net.enc = NetClient.enc
        net.data['master'] = '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n高清.m3u8\n'.encode()
        variant = '%E9%AB%98%E6%B8%85.m3u8'
        segment = '%E7%89%87.ts?part=1%2F2'
        net.data[variant] = '#EXTM3U\n#EXTINF:2,\n片.ts?part=1%2F2\n'.encode()
        net.data[segment] = b'segment'
        self.assertTrue(self.health.probe_alive(ROOT+'master')[0])
        self.assertEqual(self.health.probe_throughput(self.source())[0], 1)
        self.assertEqual(net.calls, [ROOT+s for s in ('master', variant, 'master', variant, segment)])

    def test_hls_uses_target_duration_only_for_missing_extinf(self):
        net = FakeNet(padding=600)
        net.data['uhd'] = b'#EXTM3U\n#EXT-X-TARGETDURATION:2\na\n#EXTINF:1,\nb\nc\n'
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(result['sample_count'], 3)
        self.assertEqual(result['bitrate_kbps'], sum(len(net.data[k]) for k in 'abc')*8//5000)
        self.assertEqual(classify_verdict(result, {})[0], 'ok')
        net.data['uhd'] = b'#EXTM3U\na\n#EXTINF:1,\nb\nc\n'
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(result['sample_count'], 1)
        self.assertEqual(result['verdict_reason'], 'incomplete_samples')

    def test_audio_boundaries_exclude_discontinuities_and_missing_segments(self):
        net = FakeNet()
        net.data.update(a=timed_ts([0, 90]), b=timed_ts([90000]), c=timed_ts([180000, 210000]))
        for separator, jumps in ((b'', 3), (b'#EXT-X-DISCONTINUITY\n', 2)):
            net.data['uhd'] = MEDIA.replace(b'b\n', separator + b'b\n')
            result = probe_m3u8(net, ROOT+'uhd', None)
            self.assertEqual(result['audio_pts_jumps'], jumps)
        net.data.update(uhd=MEDIA, b=TimeoutError())
        self.assertEqual(probe_m3u8(net, ROOT+'uhd', None)['audio_pts_jumps'], 1)
        net.data.update(a=timed_ts([-90]), b=timed_ts([0]), c=timed_ts([90]))
        self.assertEqual(probe_m3u8(net, ROOT+'uhd', None)['audio_pts_jumps'], 0)

    def test_aes_prefix_cannot_claim_missing_idr_or_jump_across_unread_tail(self):
        net = FakeNet()
        net.data['uhd'] = MEDIA.replace(b'#EXTM3U\n', b'#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n')
        net.data['key'] = bytes(16)
        prefixes = [timed_ts([i * 90000], key_ms=None) for i in range(3)]
        with patch('app.verifier._aes_cbc_decrypt', side_effect=prefixes):
            result = probe_m3u8(net, ROOT+'uhd', None)
        self.assertEqual(result['sample_count'], 3)
        self.assertIsNone(result['startup_ms'])
        self.assertIsNone(result['first_idr_ms'])
        self.assertIsNone(result['audio_pts_jumps'])

    def test_startup_includes_manifests_and_first_byte_but_excludes_queue_and_transfer(self):
        from test_verifier_dash import _dash_net
        client = NetClient(self.cfg)
        for dash in (True, False):
            gate = Mock()
            now = 0
            dash_net = _dash_net()
            net = FakeNet()
            for i, name in enumerate('abc'):
                net.data[name] = timed_ts([i * 9000 + 450, i * 9000 + 1350], i * 9000, key_ms=100)
                net.data[name] += packet(8191, b'', False) * 330

            def wait(timeout):
                nonlocal now
                now += 1.25
                return True

            def fetch(url, **kwargs):
                nonlocal now
                if kwargs.get('require_complete'):
                    kwargs['timing']['first_byte'] = now + (.125 if now < 2 else .6)
                    now += .7
                else:
                    now += .2
                if dash:
                    return dash_net.fetch_ex(url)
                return (*net.fetch(url), url.replace('entry.invalid', 'media.example.invalid'))

            gate.acquire.side_effect = wait
            with (self.subTest(dash=dash), patch.object(client, 'fetch_ex', side_effect=fetch) as call,
                  patch('app.verifier.time') as clock):
                clock.monotonic.side_effect = lambda: now
                url = 'http://x/v.mpd' if dash else 'https://entry.invalid/master'
                result = probe(_RoundNet(client, 60, 8, gate), url)
                self.assertEqual(call.call_count, 5)
                self.assertEqual(result['playlist_ms'], 200 if dash else 400)
                self.assertEqual(result['startup_ms'], 525)
                self.assertEqual(result['ttfb_ms'], 600)
                if not dash:
                    self.assertEqual(net.calls[1], ROOT+'uhd')
                    row = self.source(url)
                    self.assertEqual(self.verifier.record(row, result, 42), 'ok')
                    saved = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
                    self.assertEqual([saved[k] for k in ('startup_ms', 'interlaced', 'first_idr_ms',
                                                        'av_pts_skew_ms', 'audio_pts_jumps')],
                                     [525, 0, 100, 5, 0])

    def test_refreshed_playlist_restarts_startup_clock_for_hls_and_dash(self):
        from test_verifier_dash import _dash_net
        for dash in (False, True):
            client, gate = NetClient(self.cfg), Mock()
            net = _dash_net() if dash else FakeNet()
            now = 0

            def wait(timeout):
                nonlocal now
                now += 2
                return True

            def fetch(url, **kwargs):
                nonlocal now
                if kwargs.get('require_complete'):
                    kwargs['timing']['first_byte'] = now + .05
                    now += .1
                else:
                    now += .2
                return net.fetch_ex(url) if dash else (*net.fetch(url), url)

            gate.acquire.side_effect = wait
            with (self.subTest(dash=dash), patch.object(client, 'fetch_ex', side_effect=fetch) as call,
                  patch('app.verifier.time') as clock):
                clock.monotonic.side_effect = lambda: now
                result = probe(_RoundNet(client, 60, 8, gate), 'http://x/v.mpd' if dash else ROOT+'master')
                self.assertEqual(call.call_count, 6)
                self.assertEqual(result['playlist_ms'], 400 if dash else 600)
                # One new playlist, DASH init if applicable, then first media byte.
                self.assertEqual(result['startup_ms'], 450 if dash else 250)

    def test_ttfb_and_completeness_reach_the_real_client_interface(self):
        client = NetClient(self.cfg)
        data = FakeNet().data

        def fetch(url, **kwargs):
            name = url.rsplit('/', 1)[-1]
            if name in ('a', 'b', 'c'):
                self.assertTrue(kwargs['require_complete'])
                self.assertGreater(kwargs['budget_s'], 0)
                kwargs['timing']['first_byte'] = time.monotonic()
            return 200, data[name], '', url

        with patch.object(client, 'fetch_ex', side_effect=fetch):
            result = probe_m3u8(client, ROOT+'master', None)
        self.assertEqual(result['sample_count'], 3)
        self.assertGreaterEqual(result['ttfb_ms'], 0)
        self.assertEqual(result['host'], 'media.example.invalid')

    def test_separate_hls_audio_requires_real_samples_from_chosen_group(self):
        net = FakeNet(audio=False)
        net.data['master'] = MASTER.replace(b'FRAME-RATE=50', b'AUDIO="main",FRAME-RATE=50') + (
            b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="other",URI="unused"\n'
            b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",DEFAULT=YES,URI="sound"\n')
        net.data['sound'] = MEDIA.replace(b',\n', b',\ns')
        for i, key in enumerate(('sa', 'sb', 'sc')):
            net.data[key] = make_ts_video(video=False, marker=i)
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(classify_verdict(result, {})[0], 'ok')
        self.assertEqual(result['audio_codec'], 'AAC')
        net.data['sb'] = b'invalid'
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(result['verdict_reason'], 'no_audio')

        embedded = FakeNet()
        embedded.data['master'] = net.data['master']
        self.assertTrue(probe_m3u8(embedded, ROOT+'master', None)['has_audio'])
        self.assertNotIn(ROOT+'sound', embedded.calls)

    def test_protected_audio_with_plain_tail_cannot_pass_as_plain_video(self):
        net = FakeNet(audio=False)
        net.data['master'] = MASTER.replace(b'FRAME-RATE=50', b'AUDIO="main",FRAME-RATE=50') + (
            b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",URI="sound"\n')
        net.data['sound'] = (b'#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,KEYFORMAT="widevine"\n'
                             b'#EXTINF:1,\nsa\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\nsb\n')
        for i, name in enumerate(('sa', 'sb')):
            net.data[name] = make_ts_video(video=False, marker=i)
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual((result['encryption'], result['drm']), ('cenc', 'widevine'))
        self.assertEqual(classify_verdict(result, {}, {'require_audio': False})[0], 'need_key')

    def test_downgrades_are_not_deliverable(self):
        for reason, options in [('audio_only', dict(video=False)), ('no_audio', dict(audio=False)),
                                ('low_bitrate', dict(padding=0)),
                                ('below_min_resolution', dict(width=1280, height=720)),
                                ('static_loop', {})]:
            with self.subTest(reason=reason):
                net = FakeNet(**options)
                if reason == 'static_loop':
                    net.data['c'] = net.data['b']
                result = probe_m3u8(net, ROOT+'master', None)
                self.assertEqual(result['verdict_reason'], reason)
                row = self.activate()
                self.health.rebuild_lineups()
                self.assertEqual(self.verifier.record(row, result, 1), 'abnormal')
                saved = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
                self.assertEqual(saved['status'], 'candidate')
                self.assertEqual(self.db.query('SELECT * FROM lineups'), [])
                if reason == 'below_min_resolution':
                    self.assertEqual((saved['height'], saved['quality_label']), (720, '720p'))

    def test_score_thresholds_and_declared_resolution(self):
        self.assertEqual([throughput_factor(r) for r in (.05, .15, .34, .35, .55, .75, .85, .94, .95)],
                         [1, .94, .94, .84, .68, .50, .32, .32, .05])
        base, score = media_score(dict(HD_MEDIA, ttfb_ms=100, ratio=.55), 'test')
        self.assertEqual(base, 450+30+16+50+120+2)
        self.assertEqual(score, round(base*.68))
        for ratio, factor in ((.75, .50), (.86, .32), (.94, .32)):
            result = dict(HD_MEDIA, alive=True, av='video', ratio=ratio)
            self.assertEqual(classify_verdict(result, {})[0], 'ok')
            base, score = media_score(result, 'test')
            self.assertEqual(score, round(base*factor))
            self.assertLess(score, media_score(dict(result, ratio=.34), 'test')[1])
            self.assertEqual(classify_verdict(result, {}, {'max_deliverable_ratio': .75})[2], 'slow')
        for override, reason in [(dict(declared_height=720), 'below_min_resolution'),
                                 (dict(width=None, height=None, declared_width=1280,
                                       declared_height=720), 'below_min_resolution'),
                                 (dict(height=None, width=None), 'unverified_resolution'),
                                 (dict(ratio=.95), 'slow'), (dict(ratio=1.11), 'slow')]:
            out = dict(HD_MEDIA, alive=True, av='video')
            out.update(override)
            self.assertEqual(classify_verdict(out, {})[2], reason)

    def test_startup_and_clean_audio_outweigh_high_bitrate_without_changing_admission(self):
        fast = dict(HD_MEDIA, alive=True, av='video', startup_ms=250, ratio=.03)
        congested = dict(fast, startup_ms=3000, ttfb_ms=50, ratio=.82, bitrate_kbps=9000,
                         audio_codec='MP2', audio_pts_jumps=10)
        self.assertEqual(classify_verdict(congested, {})[0], 'ok')
        self.assertGreater(media_score(fast, 'test')[1], 3 * media_score(congested, 'test')[1])
        self.assertGreater(media_score(fast, 'test')[0],
                           media_score(dict(fast, bitrate_kbps=9000, audio_codec='MP2'), 'test')[0])

        def base(**changes):
            return media_score(dict(HD_MEDIA, **changes), 'test')[0]

        neutral = base()
        self.assertEqual(base(startup_ms=None, ttfb_ms=None, first_idr_ms=None, interlaced=None,
                              av_pts_skew_ms=None, audio_pts_jumps=None, audio_codec=None), neutral)
        self.assertEqual(base(startup_ms=None, ttfb_ms=100), base(startup_ms=100, ttfb_ms=5000))
        self.assertGreater(base(startup_ms=0), neutral)
        self.assertLess(base(startup_ms=2500, ttfb_ms=0), neutral)
        self.assertEqual(base(first_idr_ms=499, audio_pts_jumps=2, av_pts_skew_ms=-499), neutral)
        for field, values in (('audio_pts_jumps', (3, 10)), ('av_pts_skew_ms', (-500, 800)),
                              ('av_pts_skew_ms', (500, -800))):
            light, heavy = (base(**{field: v}) for v in values)
            self.assertGreater(neutral, light)
            self.assertGreater(light, heavy)
        for options in (dict(first_idr_ms=-1), dict(first_idr_ms=500), dict(interlaced=1)):
            self.assertLess(base(**options), neutral)

    def test_coverage_and_clean_line_count_use_the_same_window_as_lineups(self):
        row = self.activate(ratio=.33)
        for ratio in (.34, 2):
            self.db.execute('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,?,1)',
                            (row['id'], utcnow(), ratio))
        self.health.rebuild_lineups()
        self.assertEqual(self.verifier._clean_line_counts(['CCTV1']), {'CCTV1': 1})
        channel, = StatusProvider(self.cfg, self.db)._coverage()['channels']
        self.assertEqual((channel['lines'], channel['ratio']), (1, .34))
        self.db.execute('INSERT INTO throughput_checks(source_id,ts,ratio,ok) VALUES (?,?,.95,1)',
                        (row['id'], utcnow()))
        self.assertEqual(StatusProvider(self.cfg, self.db)._coverage()['channels'][0]['lines'], 0)
        self.health.rebuild_lineups()
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [])

    def test_slow_hd_with_backup_retries_after_one_hour_before_unverified_in_same_tier(self):
        self.assertEqual(self.cfg.settings['quality']['min_deliverable_height'], 1080)
        self.assertEqual(self.cfg.settings['slow_reverify_hours'], 1)
        self.activate(ROOT+'active1', ratio=.8, startup_ms=150)
        unverified = self.source(ROOT+'new')
        self.db.execute('UPDATE sources SET score=999 WHERE id=?', (unverified['id'],))
        slow = self.source(ROOT+'slow')
        short = self.source(ROOT+'short')
        for row, extra in ((slow, dict(ratio=1.2)),
                           (short, dict(width=3840, height=2160, verdict_reason='incomplete_samples'))):
            result = dict(HD_MEDIA, alive=True, av='video', container='hls')
            result.update(extra)
            self.assertEqual(self.verifier.record(row, result, 42), 'abnormal')

        def selected():
            return [r['id'] for r in self.verifier._select_batch(2)]

        self.db.execute('UPDATE sources SET last_verified=? WHERE verdict_reason IS NOT NULL',
                        (iso_plus_seconds(-59 * 60),))
        self.assertEqual(selected(), [unverified['id']])
        self.db.execute('UPDATE sources SET last_verified=? WHERE verdict_reason IS NOT NULL',
                        (iso_plus_hours(-1),))
        self.assertEqual(selected(), [short['id'], unverified['id']])
        self.cfg.settings['slow_reverify_hours'] = 4
        self.assertEqual(selected(), [unverified['id']])
        self.cfg.settings['slow_reverify_hours'] = 1
        self.db.execute('UPDATE sources SET backoff_until=? WHERE id=?', (iso_plus_hours(1), short['id']))
        self.assertEqual(selected(), [slow['id'], unverified['id']])
        self.db.execute("UPDATE sources SET channel_key='CCTV2' WHERE id=?", (unverified['id'],))
        self.cfg.channels['channels'] = ['CCTV1', 'CCTV2']
        self.activate(ROOT+'active2', ratio=.8)
        self.assertEqual(selected(), [unverified['id'], slow['id']])
        self.db.execute("UPDATE sources SET channel_key='CCTV1' WHERE id=?", (unverified['id'],))
        self.assertEqual(selected(), [slow['id'], unverified['id']])

    def test_previously_qualified_candidate_cooldown_follows_live_coverage(self):
        row = self.activate(startup_ms=50, ratio=.259)
        self.assertEqual(self.verifier.record(row, dict(alive=False, why='非m3u8'), 1), 'fail')
        saved = self.db.query_one('SELECT status,quality_tier,verdict_reason,backoff_until FROM sources')
        self.assertEqual(saved, dict(status='candidate', quality_tier='qualified',
                                     verdict_reason=None, backoff_until=None))
        fresh = self.source(ROOT+'fresh')
        self.db.execute('UPDATE sources SET score=999 WHERE id=?', (fresh['id'],))

        def selected(minutes):
            self.db.execute('UPDATE sources SET last_verified=? WHERE id=?',
                            (iso_plus_seconds(-minutes * 60), row['id']))
            return [r['id'] for r in self.verifier._select_batch(2)]

        self.assertEqual(selected(14), [fresh['id']])
        self.assertEqual(selected(15), [row['id'], fresh['id']])
        self.assertEqual(self.verifier._select_batch(1)[0]['id'], row['id'])
        self.activate(ROOT+'backup', startup_ms=100)
        self.cfg.settings['slow_reverify_hours'] = 3
        self.assertEqual(selected(179), [fresh['id']])
        self.assertEqual(selected(180), [row['id'], fresh['id']])

    def test_qualified_retry_respects_backoff_rejections_and_unverified_sources(self):
        for name, reason, backoff, tier in (
            ('blocked', None, iso_plus_hours(1), 'qualified'),
            ('denied', 'expired', None, 'qualified'),
            ('new', None, None, 'unverified'),
            ('bad', None, None, 'rejected'),
        ):
            row = self.source(ROOT+name)
            self.db.execute("""UPDATE sources SET last_verified=?,quality_tier=?,
                               verdict_reason=?,backoff_until=? WHERE id=?""",
                            (iso_plus_hours(-3), tier, reason, backoff, row['id']))
        self.assertEqual(self.verifier._select_batch(10), [])

    def test_fast_retry_never_outlasts_normal_cache(self):
        self.cfg.settings.update(verify_cache_hours=1, slow_reverify_hours=4)
        self.activate(ROOT+'backup', startup_ms=100)
        row = self.source()
        self.assertEqual(self.verifier.record(row, dict(HD_MEDIA, alive=True, av='video', ratio=1.2), 42),
                         'abnormal')
        self.assertEqual(self.verifier._select_batch(1), [])
        self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_hours(-1),))
        self.assertEqual([r['id'] for r in self.verifier._select_batch(1)], [row['id']])

    def test_repeated_slow_and_incomplete_retries_survive_legacy_exhaustion(self):
        old, fresh, new = [self.source(ROOT+name) for name in ('old', 'fresh', 'new')]
        slow = dict(HD_MEDIA, alive=True, av='video', container='hls', ratio=1.1)
        short = dict(slow, ratio=.2, verdict_reason='incomplete_samples')
        self.verifier.record(old, slow, 1)
        self.verifier.record(fresh, short, 1)
        self.db.execute('UPDATE sources SET last_verified=? WHERE id=?', (iso_plus_hours(-2), fresh['id']))
        self.db.execute('UPDATE sources SET last_verified=?,score=1 WHERE id=?', (iso_plus_hours(-5), old['id']))
        self.db.set_meta(f"slow_retry:{old['id']}", 'exhausted')
        self.assertEqual([r['id'] for r in self.verifier._select_batch(2)], [old['id'], new['id']])
        self.assertEqual([r['id'] for r in self.verifier._select_batch(1)], [old['id']])
        self.assertEqual([r['id'] for r in self.verifier._select_batch(2, recovery_only=True)],
                         [old['id'], fresh['id']])
        for result in (short, slow, slow):
            self.assertEqual(self.verifier.record(old, result, 1), 'abnormal')
            for minutes, eligible in ((14, False), (15, True)):
                self.db.execute('UPDATE sources SET last_verified=? WHERE id=?',
                                (iso_plus_seconds(-minutes * 60), old['id']))
                ids = [r['id'] for r in self.verifier._select_batch(2, recovery_only=True)]
                self.assertEqual(old['id'] in ids, eligible)
                self.assertNotIn(new['id'], ids)
        self.assertEqual(self.verifier.record(old, dict(slow, ratio=.6), 1), 'ok')
        self.assertEqual(self.db.query_one("SELECT id FROM sources WHERE status='active'")['id'], old['id'])
        self.assertEqual(self.verifier.record(fresh, slow, 1), 'abnormal')
        self.assertIsNone(self.db.get_meta(f"slow_retry:{fresh['id']}"))
        self.db.execute('UPDATE sources SET last_verified=? WHERE id=?', (iso_plus_seconds(-900), fresh['id']))
        self.assertEqual(self.verifier._select_batch(2, recovery_only=True), [])
        self.db.execute('UPDATE sources SET last_verified=? WHERE id=?', (iso_plus_hours(-1), fresh['id']))
        self.assertEqual([r['id'] for r in self.verifier._select_batch(2)], [fresh['id'], new['id']])
        for row in self.db.query("SELECT fail_streak,backoff_until FROM sources WHERE status='candidate'"):
            self.assertEqual(row, dict(fail_streak=0, backoff_until=None))

    def test_recovery_round_transport_outage_does_not_consume_retries(self):
        for i in range(3):
            self.source(ROOT+str(i))
        self.db.execute("UPDATE sources SET quality_tier='qualified',last_verified=?",
                        (iso_plus_seconds(-900),))
        before = self.db.query('SELECT * FROM sources ORDER BY id')
        self.verifier.net = FakeNet()
        with patch('app.verifier.probe', return_value=dict(alive=False, why='TimeoutError')):
            stats = self.verifier.run_recovery()
        self.assertEqual(stats['batch'], 3)
        self.assertTrue(stats['circuit_open'])
        self.assertFalse(stats['changed'])
        self.assertEqual(self.db.query('SELECT * FROM sources ORDER BY id'), before)
        self.assertFalse(self.db.query('SELECT 1 FROM verifications'))

    def test_unverified_and_missing_audio_keep_normal_cache_even_without_coverage(self):
        wild = self.source(ROOT+'wild')
        incomplete = self.source(ROOT+'incomplete')
        self.assertEqual(self.verifier.record(wild, dict(alive=False, why='TimeoutError'), 1), 'fail')
        short = dict(HD_MEDIA, alive=True, av='video', verdict_reason='incomplete_samples',
                     has_audio=None, audio_incomplete=True)
        self.assertEqual(self.verifier.record(incomplete, short, 1), 'abnormal')
        for hours in (1, 23, 24):
            self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_hours(-hours),))
            self.assertEqual(self.verifier._select_batch(20, recovery_only=True), [])
            expected = {wild['id'], incomplete['id']} if hours == 24 else set()
            self.assertEqual({r['id'] for r in self.verifier._select_batch(20)}, expected)

    def test_fast_retry_resolution_labels_target_filter_and_spare_capacity(self):
        cases = [(1920, 1072, '1080p'), (1440, 1080, None), (3840, 1600, '4K'),
                 (3000, 2160, None), (1280, 720, '720p')]
        ids = []
        verified = iso_plus_hours(-3)
        for i, (width, height, label) in enumerate(cases):
            sid = self.source(ROOT+'label'+str(i))['id']
            ids.append(sid)
            self.db.execute("""UPDATE sources SET verdict_reason='slow', last_verified=?, score=?,
                            width=?, height=?, quality_label=?, has_audio=1 WHERE id=?""",
                            (verified, 100-i, width, height, label, sid))
        removed = self.source(ROOT+'removed')['id']
        self.db.execute("UPDATE sources SET channel_key='removed',score=900 WHERE id=?", (removed,))

        def selected(size=10):
            return [r['id'] for r in self.verifier._select_batch(size)]

        self.assertEqual(selected(), ids[:4])
        self.assertEqual(selected(3), ids[:3])  # No regular candidates, fill every slot.
        self.cfg.channels['channels'] = []
        self.assertEqual(selected(3), [ids[0], ids[1], removed])
        self.cfg.channels['channels'] = ['CCTV1']
        another = self.source(ROOT+'regular')['id']
        self.cfg.channels['channels'] = []
        self.assertEqual(selected(3), [ids[0], removed, another])
        self.cfg.channels['channels'] = ['CCTV1']
        self.cfg.settings['quality']['min_deliverable_height'] = 2160
        self.assertEqual(selected(), [ids[2], ids[3], another])
        self.cfg.settings['quality']['min_deliverable_height'] = 1800
        self.assertEqual(selected(), [ids[3], another])

    def test_fast_retry_requires_verified_height_audio_and_transient_reason(self):
        cases = [('slow', 720, 1), ('incomplete_samples', None, 1), ('slow', 1080, 0),
                 ('incomplete_samples', 1080, None), ('below_min_resolution', 720, 1)]
        cases.extend((reason, 1080, 1) for reason in (
            'audio_only', 'no_audio', 'static_loop', 'low_bitrate', 'blacklisted'))
        for i, (reason, height, audio) in enumerate(cases):
            row = self.source(ROOT+str(i))
            self.db.execute('UPDATE sources SET last_verified=?,verdict_reason=?,height=?,has_audio=? WHERE id=?',
                            (iso_plus_hours(-3), reason, height, audio, row['id']))
        self.assertEqual(self.verifier._select_batch(20), [])
        self.cfg.settings['quality']['require_audio'] = False
        self.assertEqual({r['verdict_reason'] for r in self.verifier._select_batch(20)},
                         {'slow', 'incomplete_samples'})
        self.cfg.settings['quality']['require_audio'] = True
        self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_hours(-25),))
        self.assertEqual(len(self.verifier._select_batch(20)), len(cases))

    def test_reverify_quota_prioritizes_overdue_lineup_and_withdraws_on_regression(self):
        main = self.activate()
        other = self.activate(ROOT+'else')
        self.cfg.settings['active_reverify_per_round'] = 1
        self.cfg.settings['limits']['max_lines_per_channel'] = 1
        self.health.rebuild_lineups()
        self.db.execute('UPDATE sources SET media_verified_at=NULL WHERE id=?', (other['id'],))
        self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?',
                        (iso_plus_hours(-13), main['id']))
        net = FakeNet(video=False)
        net.cfg = self.cfg
        stats = Verifier(self.cfg, self.db, net).run()
        self.assertEqual((stats['batch'], stats['abnormal']), (1, 1))
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [])
        self.assertEqual(self.db.query_one('SELECT status,verdict_reason FROM sources WHERE id=?',
                                          (main['id'],)),
                         dict(status='candidate', verdict_reason='audio_only'))
        self.assertEqual([r['id'] for r in self.verifier._active_reverify()], [other['id']])

    def test_slow_last_route_cannot_return_through_sources_fallback(self):
        self.activate()
        self.db.execute('UPDATE throughput_checks SET ratio=.95')
        self.health.rebuild_lineups()
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [])
        hub = Hub(self.cfg, self.db)
        channel, = hub.build_subscription(caps='hls-ts')['channels']
        self.assertEqual((channel['coverage'], channel['routes']), ('missing', []))

    def test_lineups_diversify_before_flv_and_keep_it_in_throughput_rotation(self):
        rows = [self.activate(ROOT+str(i), host=host, bitrate_kbps=6000-i*100)
                for i, host in enumerate(['edge', 'edge', 'edge', 'next', 'last', 'slow', 'flv'])]
        self.db.execute("UPDATE sources SET container='flv',score=990 WHERE id=?", (rows[-1]['id'],))
        self.db.execute('UPDATE throughput_checks SET ratio=.95 WHERE source_id=?', (rows[-2]['id'],))
        self.health.apply_throughput_scores()
        self.health.rebuild_lineups()
        ids = [r['source_id'] for r in self.db.query('SELECT * FROM lineups ORDER BY rank')]
        self.assertEqual(ids, [rows[i]['id'] for i in (0, 3, 4)])
        self.assertEqual(self.verifier._line_counts(), {'CCTV1': 5})
        self.assertEqual(StatusProvider(self.cfg, self.db)._coverage()['channels'][0]['lines'], 5)
        self.assertEqual(self.verifier._clean_line_counts(['CCTV1']), {'CCTV1': 3})
        self.assertIn(rows[-1]['id'], [r['id'] for r in self.health._throughput_targets()])

    def test_hub_and_static_routes_keep_diverse_rank_even_at_score_floor(self):
        for i, landing in enumerate(('a.cdn.example.com.cn:8000', 'B.example.com.cn.:8443',
                                     'a.other.com.cn')):
            row = self.activate(ROOT+str(i), host=landing)
            self.db.execute('UPDATE sources SET score=? WHERE id=?', (900 - i * 100, row['id']))
        self.health.rebuild_lineups()
        expected = [ROOT+'0', ROOT+'2', ROOT+'1']
        builder = OutputBuilder(self.cfg, self.db)
        items = builder._collect_items()
        self.assertEqual(items[0]['urls'], expected)
        self.assertEqual(builder.render_m3u(items).splitlines()[-1], expected[0])
        lines = builder._collect_media3_items()[0]['lines']
        self.assertEqual([(r['url'], r['rank']) for r in lines], list(zip(expected, (1, 2, 3))))
        hub = Hub(self.cfg, self.db)
        for scores in ([900, 700, 699], [3, 2, 1]):
            routes = hub.build_subscription(caps='hls-ts')['channels'][0]['routes']
            self.assertEqual([r['url'] for r in routes], expected)
            self.assertEqual([r['score'] for r in routes], scores)
            self.assertTrue(all(type(r['score']) is int for r in routes))
            if scores[0] == 900:
                self.assertEqual([r['score'] for r in self.db.query('SELECT score FROM sources ORDER BY id')],
                                 [900, 800, 700])
                self.db.execute('UPDATE sources SET score=0')

    def test_throughput_refreshes_redirected_landing_network_in_one_download(self):
        sources = [self.activate('https://short%d.invalid/start' % i, host='old%d.invalid' % i,
                                 ratio=.02) for i in range(3)]
        net = NetClient(self.cfg)
        edges = ('192.0.2.1:443', '192.0.2.98:8080', '198.51.100.8')

        def fetch(url, **kwargs):
            i = int(url.split('short')[1][0])
            if url.endswith('/start'):
                return 200, MEDIA, '', url
            self.assertTrue(kwargs['require_complete'])
            return 200, b'media', '', 'https://' + edges[i] + '/file'

        monitor = HealthMonitor(self.cfg, self.db, net)
        with patch.object(net, 'fetch_ex', side_effect=fetch) as calls:
            summary = monitor._run_throughput_round(2)
            self.assertEqual(calls.call_count, 9)
            self.assertEqual(summary['ok'], 3)
        landing = [self.db.get_meta('landing:' + str(r['id'])) for r in sources]
        self.assertEqual(landing[0], landing[1])
        self.assertNotEqual(landing[1], landing[2])
        self.assertTrue(all(len(value) == 64 for value in landing))
        monitor.rebuild_lineups()
        routes = Hub(self.cfg, self.db).build_subscription(caps='hls-ts')['channels'][0]['routes']
        self.assertEqual([r['url'] for r in routes], [sources[i]['url'] for i in (0, 2, 1)])

    def test_rotation_and_dead_backoff_cleanup(self):
        rows = [self.activate(ROOT+str(i)) for i in range(14)]
        self.health.rebuild_lineups()
        tiers = [{r['id'] for r in self.health._probe_targets(('active',), i)} for i in range(4)]
        self.assertEqual(len(set.intersection(*tiers)), 8)
        self.assertEqual(len(set.union(*tiers)), 14)
        row = rows[0]
        self.db.execute("UPDATE sources SET status='flaky',fail_streak=2 WHERE id=?", (row['id'],))
        for hours in (6, 24, 72):
            row = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
            self.health.on_check(row, False, 1, 'failed')
            state = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
            self.assertIsNotNone(state['dead_since'])
            self.assertGreater(state['dead_backoff_until'], iso_plus_hours(hours-1))
            self.assertLess(state['dead_backoff_until'], iso_plus_hours(hours+1))
        self.db.execute("UPDATE sources SET dead_since='2001',last_seen=? WHERE id=?",
                        (utcnow(), row['id']))
        for prefix in ('landing:', 'verify_fail_streak:', 'reverify_after:', 'slow_retry:'):
            for source in rows[:2]:
                self.db.set_meta(prefix + str(source['id']), '1')
        self.db.cleanup()
        self.assertIsNone(self.db.query_one('SELECT id FROM sources WHERE id=?', (row['id'],)))
        for prefix in ('landing:', 'verify_fail_streak:', 'reverify_after:', 'slow_retry:'):
            self.assertIsNone(self.db.get_meta(prefix + str(row['id'])))
            self.assertEqual(self.db.get_meta(prefix + str(rows[1]['id'])), '1')

    def test_recovery_prioritizes_media_recheck_only_after_dead(self):
        for status in ('flaky', 'dead'):
            with self.subTest(status=status):
                row = self.activate(ROOT+status, startup_ms=100)
                self.db.execute('UPDATE sources SET status=? WHERE id=?', (status, row['id']))
                for _ in range(self.cfg.settings['health']['recover_ok_streak']):
                    current = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
                    self.assertEqual(current['media_verified_at'], row['media_verified_at'])
                    self.health.on_check(current, True, 1, '')
                recovered = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
                self.assertEqual(recovered['status'], 'active')
                self.assertEqual(recovered['media_verified_at'],
                                 None if status == 'dead' else row['media_verified_at'])
                self.assertEqual([r['id'] for r in self.verifier._active_reverify()],
                                 [row['id']] if status == 'dead' else [])

    def test_v11_idempotence_and_origins(self):
        row = self.source()
        self.source(origin='jsdelivr:other/live@main')
        for _ in range(2):
            self.db.set_meta('schema_version', 10)
            self.db.migrate()
        self.assertEqual(self.db.get_meta('schema_version'), str(schema.SCHEMA_VERSION))
        self.assertEqual(len(self.db.query('SELECT * FROM source_origins WHERE source_id=?',
                                           (row['id'],))), 2)
        self.assertEqual(schema.SCHEMA_VERSION, 15)

    def test_feedback_cannot_reintroduce_pre_verification_outages_into_scores(self):
        row = self.activate(ratio=.02)
        self.db.executemany("INSERT INTO throughput_checks(source_id,ts,ok) VALUES (?,'2000',0)",
                            [(row['id'],)] * 2)
        self.db.execute("INSERT INTO health_checks(source_id,ts,alive,latency_ms) VALUES (?,'2000',1,5000)",
                        (row['id'],))
        self.health.rebuild_lineups()
        hub = Hub(self.cfg, self.db)
        hub.record_feedback({'results': [dict(outcome='fail', url_key=row['url_key'])]})
        self.health.apply_throughput_scores()
        self.health.rebuild_lineups()
        self.assertEqual(self.db.query_one('SELECT score,quality_tier FROM sources'),
                         dict(score=row['score'], quality_tier='qualified'))
        self.assertEqual(self.db.query_one('SELECT source_id FROM lineups')['source_id'], row['id'])

    def test_hub_feedback_reverification_and_status(self):
        row = self.activate(startup_ms=100)
        other = self.activate(ROOT+'else', startup_ms=100)
        hub = Hub(self.cfg, self.db)
        for event in (dict(outcome='fail'), dict(outcome='partial'), dict(freeze_seconds=1)):
            self.db.execute('UPDATE sources SET media_verified_at=?', (utcnow(),))
            self.assertEqual(self.verifier._active_reverify(), [])
            hub.record_feedback({'results': [dict(event, url_key=row['url_key'])]})
            queued = self.verifier._active_reverify()
            self.assertEqual([r['id'] for r in queued], [row['id']])
            self.assertEqual(queued[0]['status'], 'active')
            self.assertEqual(queued[0]['score'], row['score'])
        payload = hub.build_subscription(caps='hls-ts')
        self.assertEqual(payload['hub_schema'], 2)
        route = payload['channels'][0]['routes'][0]
        self.assertIsNone(route['quality'])
        self.assertEqual(route['media']['label'], '1080p')
        self.assertIs(route['media']['has_audio'], True)
        self.assertIs(type(route['score']), int)
        self.assertNotIn('media', hub._route_entry({'url': ROOT, 'container': 'hls'}))
        self.assertNotEqual(row['id'], other['id'])
        provider = StatusProvider(self.cfg, self.db)
        cov = provider.api_status()['coverage']
        self.assertEqual(cov['1080p_plus'], 1)
        self.assertEqual(cov['repositories'][0]['qualified'], 2)
        html = provider.render_html()
        self.assertNotIn(ROOT, html)
        self.assertIn('<th>中位下载比 / FLV 推进比</th>', html)

    def test_ipv4_only(self):
        url = 'http://[2001:db8::1]/live'
        self.assertEqual(self.source(url)['verdict_reason'], 'ipv6_disabled')
        self.assertTrue(probe(None, url)['unsupported'])
        with patch('socket.getaddrinfo', return_value=[
                (socket.AF_INET, socket.SOCK_STREAM, 6, '', ('8.8.8.8', 80))]) as dns:
            _resolve_pinned('fixture.invalid', 80)
        self.assertEqual(dns.call_args.args[2], socket.AF_INET)

    def test_parser_fallback_aliases_and_tvbox(self):
        parser = ChannelParser(self.cfg)
        entry = parser.parse_m3u('#EXTINF:-1 group-title="a,b" tvg-id="CCTV1.cn" '
                                 'tvg-name="CCTV1",unknown\n' + ROOT)[0]
        self.assertEqual((entry.name, entry.group), ('unknown', 'a,b'))
        self.assertEqual(parser.entry_key(entry), 'CCTV1')
        self.assertEqual(parser.parse_txt('CCTV1,'+ROOT+'$HD')[0].url, ROOT)
        cfg = make_config()
        self.addCleanup(cfg._offline_temporary_root.cleanup)
        parser = ChannelParser(cfg)
        for name, key in [('cCtV - 4K HEVC', 'CCTV4K'), ('CCTV8K', 'CCTV8K'),
                          ('hoy   TV 77', 'HOY TV'), ('TVB pearl [Geo-blocked]', 'TVB明珠台'),
                          ('RTHK 31 60FPS', '港台电视31'), ('HOY78', 'HOY资讯台')]:
            self.assertEqual(parser.normalize_channel(name), key)

    def test_miner_cooldown_and_rotation(self):
        self.cfg.settings['discovery'].update(miner_readme_per_round=1, miner_validate_per_round=1)
        for name in ('a', 'b'):
            self.db.execute("INSERT INTO repos(repo,path) VALUES (?, 'live.m3u')", (name,))
        miner = RepoMinerProvider(self.cfg, self.db, None)
        with (patch.object(miner, '_fetch_readme', return_value='readme') as read,
              patch.object(miner, 'extract_candidates', return_value=[
                  ('a/b', 'main', 'bad.txt'), ('a/c', 'main', 'ok.m3u8')]),
              patch.object(miner, '_validate', side_effect=[(False, 0), (True, 4)])):
            self.assertEqual(miner.collect(), 0)
            self.assertEqual(miner.collect(), 1)
            self.assertEqual([c.args[0] for c in read.call_args_list], ['a', 'b'])

    def test_dash_bounded_timeline_and_liveness(self):
        from xml.etree.ElementTree import fromstring
        mpd = b'''<MPD type="dynamic"><Period><BaseURL>v/</BaseURL>
            <AdaptationSet contentType="video"><SegmentTemplate timescale="10"
            media="$RepresentationID$-$Time$-$Number%04d$"><SegmentTimeline>
            <S t="20" d="40" r="5"/></SegmentTimeline></SegmentTemplate>
            <Representation id="v" height="1080"/></AdaptationSet></Period></MPD>'''
        net = self.health.net
        points = dash_track(fromstring(mpd), ROOT)['segments']
        self.assertEqual(points[-1], (ROOT+'v/v-220-0006', 4000))
        net.data['mpd'] = mpd
        net.data.update({uri.split('/')[-1]: b'data' for uri, _ in points})
        self.assertEqual(self.health.probe_throughput({'url': ROOT+'mpd', 'container': 'dash'})[0], 1)
        for playlist in (MEDIA + b'#EXT-X-ENDLIST', b'#EXTM3U\n#EXTINF:3,'):
            net.data['uhd'] = playlist
            self.assertFalse(self.health.probe_alive(ROOT+'master')[0])

    def test_audit_read_only_and_redacted(self):
        self.activate()
        before = self.db.conn.total_changes
        rows = audit.from_db(self.cfg.db_path)
        self.assertEqual(len(rows), 1)
        rows.append(('private?hidden', 'hls-ts', ROOT+'missing'))
        report = audit.audit(rows, FakeNet())
        self.assertEqual(report['qualified'], 1)
        self.assertEqual(report['channels'][0]['routes'][0]['sample_count'], 3)
        for encoded in (json.dumps(report), audit.markdown(report)):
            self.assertNotIn('hidden', encoded)
            self.assertNotIn('://', encoded)
        self.assertEqual(self.db.conn.total_changes, before)
        safe = _measurements(dict(url=ROOT, final_query='hidden',
                                  probe_calls=[dict(final=ROOT, status=200, msg='hidden')]))
        self.assertEqual(safe, dict(probe_calls=[dict(status=200)]))

    def test_two_of_three_is_valid_for_verifier_but_not_audit(self):
        class MissingSegment(FakeNet):
            def fetch(self, url, *args, **kwargs):
                if url == ROOT+'b':
                    raise HTTPError(url, 404, 'missing', {}, None)
                return super().fetch(url, *args, **kwargs)

        net = MissingSegment()
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(result['sample_count'], 2)
        self.assertEqual(classify_verdict(result, {})[0], 'ok')
        report = audit.audit([('CCTV1', 'hls-ts', ROOT+'master')], net)
        self.assertEqual(report['qualified'], 0)
        self.assertEqual(report['channels'][0]['routes'][0]['result'], 'incomplete_samples')

    def test_active_slow_reverify_preserves_lineup_twice_and_success_resets_grace(self):
        row = self.activate()
        self.health.rebuild_lineups()
        self.db.execute('UPDATE sources SET media_verified_at=?', (iso_plus_hours(-13),))
        key = f"verify_fail_streak:{row['id']}"
        after_key = f"reverify_after:{row['id']}"
        slow = dict(HD_MEDIA, alive=True, av='video', container='hls', ratio=.96)
        verifier = Verifier(self.cfg, self.db, FakeNet())
        with patch('app.verifier.probe', return_value=slow) as check:
            self.assertEqual(verifier.run()['abnormal'], 1)
            self.assertEqual(self.db.get_meta(key), '1')
            self.assertIsNotNone(self.db.get_meta(after_key))
            self.assertEqual(verifier._active_reverify(), [])
            self.db.set_meta(after_key, iso_plus_seconds(-1))
            queued, = verifier._active_reverify()
            for field in ('status', 'quality_tier', 'score', 'base_score', 'verdict_reason', 'height'):
                self.assertEqual(queued[field], row[field])
            self.assertEqual(self.db.query('SELECT ratio FROM throughput_checks'), [{'ratio': .2}])
            self.assertTrue(self.db.query('SELECT 1 FROM lineups'))
            self.assertEqual(verifier.run()['abnormal'], 1)
            self.assertEqual(self.db.get_meta(key), '2')
            self.db.set_meta(after_key, iso_plus_seconds(-1))
            check.return_value = dict(slow, ratio=.2)
            self.assertEqual(verifier.run()['ok'], 1)
            self.assertIsNone(self.db.get_meta(key))
            self.assertIsNone(self.db.get_meta(after_key))
            self.db.execute('UPDATE sources SET media_verified_at=?', (iso_plus_hours(-13),))
            check.return_value = slow
            self.assertEqual(verifier.run()['abnormal'], 1)
            self.assertTrue(self.db.query('SELECT 1 FROM lineups'))
            self.db.set_meta(after_key, iso_plus_seconds(-1))
            self.assertEqual(verifier.run()['abnormal'], 1)
            self.assertTrue(self.db.query('SELECT 1 FROM lineups'))
            self.assertEqual(self.db.get_meta(key), '2')
            self.db.set_meta(after_key, iso_plus_seconds(-1))
            self.assertEqual(verifier.run()['abnormal'], 1)
        self.assertIsNone(self.db.get_meta(key))
        self.assertIsNone(self.db.get_meta(after_key))
        self.assertFalse(self.db.query('SELECT 1 FROM lineups'))
        self.assertEqual(self.db.query_one('SELECT status,verdict_reason FROM sources'),
                         dict(status='candidate', verdict_reason='slow'))

    def test_active_transient_keeps_verified_facts_and_queues_retry(self):
        row = self.activate()
        key = 'verify_fail_streak:' + str(row['id'])
        after_key = 'reverify_after:' + str(row['id'])
        self.health.rebuild_lineups()
        for failure in (dict(alive=True, av='video', verdict_reason='incomplete_samples'),
                        dict(alive=False, why='TimeoutError'),
                        dict(alive=False, why='变体:URLError'),
                        dict(alive=False, why='HTTPError', code=503)):
            self.verifier.record(row, failure, 300)
            saved = self.db.query_one('SELECT * FROM sources WHERE id=?', (row['id'],))
            for field in ('status', 'quality_tier', 'av', 'width', 'height', 'score', 'profile'):
                self.assertEqual(saved[field], row[field])
            self.assertIsNotNone(self.db.get_meta(after_key))
            self.assertEqual(self.verifier._active_reverify(), [])
            self.db.set_meta(after_key, iso_plus_seconds(-1))
            self.assertEqual([r['id'] for r in self.verifier._active_reverify()], [row['id']])
            self.assertTrue(self.db.query('SELECT * FROM lineups'))
            self.assertEqual(saved['fail_streak'], 0)
            self.assertEqual(self.db.get_meta(key), '1')
            row = self.activate()
            self.assertIsNone(self.db.get_meta(key))
            self.assertIsNone(self.db.get_meta(after_key))
        self.verifier.record(row, dict(alive=False, why='TimeoutError'), 300)
        self.verifier.record(row, dict(HD_MEDIA, alive=True, av='video', has_audio=False), 1)
        self.assertFalse(self.db.query('SELECT * FROM lineups'))
        self.assertIsNone(self.db.get_meta(key))
        self.assertIsNone(self.db.get_meta(after_key))

    def test_health_failure_does_not_spend_media_retry_and_nonactive_records_clear_it(self):
        for status in ('candidate', 'blacklisted'):
            with self.subTest(status=status):
                row = self.activate(ROOT+status)
                sid = row['id']
                key = f'verify_fail_streak:{sid}'
                self.health.on_check(row, False, 1, 'timeout')
                current = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                failure = dict(alive=False, why='TimeoutError')
                self.verifier.record(current, failure, 1)
                self.assertEqual(self.db.query_one('SELECT status,fail_streak FROM sources WHERE id=?', (sid,)),
                                 dict(status='active', fail_streak=1))
                self.assertEqual(self.db.get_meta(key), '1')
                self.db.execute('UPDATE sources SET status=? WHERE id=?', (status, sid))
                self.verifier.record(self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,)), failure, 1)
                self.assertIsNone(self.db.get_meta(key))

    def test_playlist_success_between_incomplete_verifications_does_not_reset_media_retry(self):
        for case in ('single_segment', 'broken_audio'):
            with self.subTest(case=case):
                net = FakeNet(audio=case != 'broken_audio')
                if case == 'single_segment':
                    net.data['uhd'] = b'#EXTM3U\n#EXTINF:1,\na\n'
                else:
                    net.data['master'] = MASTER.replace(b'FRAME-RATE=50', b'AUDIO="main",FRAME-RATE=50') + (
                        b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",URI="missing"\n')
                health = HealthMonitor(self.cfg, self.db, net)
                row = self.activate()
                sid = row['id']
                key = 'verify_fail_streak:' + str(sid)
                after_key = 'reverify_after:' + str(sid)
                self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?',
                                (iso_plus_hours(-13), sid))
                health.rebuild_lineups()
                for attempt in (1, 2, 3):
                    current = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                    alive, latency, reason = health.probe_alive(current['url'])
                    self.assertTrue(alive)
                    health.on_check(current, alive, latency, reason)
                    queued, = self.verifier._active_reverify()
                    self.assertEqual(queued['fail_streak'], 0)
                    self.assertEqual(self.db.get_meta(key), None if attempt == 1 else str(attempt - 1))
                    result = probe_m3u8(net, queued['url'], None)
                    self.assertEqual(result['verdict_reason'], 'incomplete_samples')
                    self.assertEqual(self.verifier.record(queued, result, 1), 'abnormal')
                    saved = self.db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
                    if attempt < 3:
                        self.assertEqual(saved['status'], 'active')
                        self.assertIsNone(saved['media_verified_at'])
                        self.assertEqual(saved['fail_streak'], 0)
                        self.assertEqual(self.db.get_meta(key), str(attempt))
                        self.assertIsNotNone(self.db.get_meta(after_key))
                        self.assertTrue(self.db.query('SELECT 1 FROM lineups WHERE source_id=?', (sid,)))
                        health.on_check(saved, False, 1, 'timeout')
                        self.db.set_meta(after_key, iso_plus_seconds(-1))
                self.assertEqual(saved['status'], 'candidate')
                self.assertFalse(self.db.query('SELECT 1 FROM lineups WHERE source_id=?', (sid,)))
                self.assertIsNone(self.db.get_meta(key))
                self.assertIsNone(self.db.get_meta(after_key))

    def test_sample_aes_survives_unreadable_and_encrypted_transport_streams(self):
        for key, enc, drm, verdict in (
                ('METHOD=SAMPLE-AES,KEYFORMAT="identity",URI="key"', 'sample-aes', '', 'need_client_cap'),
                ('METHOD=SAMPLE-AES', 'sample-aes', '', 'need_key'),
                ('METHOD=SAMPLE-AES-CTR,KEYFORMAT="widevine",URI="key"', 'cenc', 'widevine', 'need_key')):
            for transport in (False, True):
                net = FakeNet()
                net.data['uhd'] = MEDIA.replace(b'#EXTM3U', b'#EXTM3U\n#EXT-X-KEY:'+key.encode())
                for name in 'abc':
                    net.data[name] = (net.data[name].replace(b'\x1b\xe1\0', b'\xdb\xe1\0')
                                      .replace(b'\x0f\xe1\1', b'\xcf\xe1\1')
                                      if transport else b'opaque'+name.encode())
                result = probe_m3u8(net, ROOT+'master', None)
                self.assertEqual((result['encryption'], result['drm']), (enc, drm))
                self.assertNotEqual(result.get('verdict_reason'), 'audio_only')
                self.assertNotEqual(result.get('verdict'), 'abnormal')
                self.assertEqual(classify_verdict(result, {'version': 1, 'caps': {}})[0], verdict)
                row = self.source()
                self.assertEqual(self.verifier.record(row, result, 10), verdict)
                self.assertEqual(self.db.query_one('SELECT status FROM sources')['status'], 'drm')
        net.data['uhd'] = MEDIA
        result = probe_m3u8(net, ROOT+'master', None)
        self.assertEqual(classify_verdict(result, {})[0], 'need_key')

    def test_ipv6_private_exception_and_rediscovery(self):
        from app.net import NetPolicyError, ipv6_disabled
        origin = 'https://[fd00::ab]:8443'
        self.cfg.settings['network']['private_source_origins'] = [origin]
        net = NetClient(self.cfg)
        self.assertEqual(net._resolve_target('https', 'fd00::ab', 8443)[0][0], socket.AF_INET6)
        with self.assertRaises(NetPolicyError):
            net._resolve_target('https', 'fd00::ab', 8444)
        self.assertFalse(ipv6_disabled(origin+'/a', self.cfg.settings))
        self.assertEqual(self.source(origin+'/a')['status'], 'candidate')
        v6 = 'http://[2001:db8::10]/live'
        row = self.source(v6)
        self.assertEqual(row['status'], 'unsupported')
        self.db.execute("UPDATE sources SET last_verified=?,backoff_until=? WHERE id=?",
                        (utcnow(), iso_plus_hours(24), row['id']))
        self.cfg.settings['network']['ipv4_only'] = False
        self.assertFalse(net.ipv4_only)
        saved = self.source(v6)
        self.assertEqual((saved['status'], saved['verdict_reason']), ('candidate', None))
        self.assertIn(saved['id'], [s['id'] for s in self.verifier._select_batch(10)])
        self.db.execute("UPDATE sources SET status='blacklisted' WHERE id=?", (row['id'],))
        self.cfg.settings['network']['ipv4_only'] = True
        self.assertEqual(self.source(v6)['status'], 'blacklisted')

    def test_abnormal_notes_and_hub_fps_precision(self):
        for fps in (25.0, 50.0, 29.97, 59.941):
            row = self.activate(fps=fps)
            payload = Hub(self.cfg, self.db).build_subscription('hls-ts')
            self.assertEqual(payload['channels'][0]['routes'][0]['media']['fps'], fps)
        for changes, note in [(dict(width=1280, height=720), 'below_min_resolution(1280x720)'),
                              (dict(has_audio=False), 'no_audio'), (dict(ratio=.95), 'slow_throughput'),
                              (dict(bitrate_kbps=100), 'low_bitrate'),
                              (dict(verdict_reason='static_loop'), 'static_loop')]:
            result = dict(HD_MEDIA, av='video', alive=True, note='H.264')
            result.update(changes)
            self.assertEqual(self.verifier.record(row, result, 5), 'abnormal')
            self.assertEqual(self.db.query_one(
                'SELECT note FROM verifications ORDER BY id DESC LIMIT 1')['note'], note)

    def test_coverage_uses_configured_tier_for_repository_and_channel(self):
        self.cfg.settings['quality']['min_deliverable_height'] = 720
        self.activate(width=1280, height=720)
        cov = StatusProvider(self.cfg, self.db).api_status()['coverage']
        self.assertEqual(cov['channels'][0]['height'], 720)
        self.assertEqual(cov['qualified'], 1)
        self.assertEqual(cov['repositories'][0]['qualified'], 1)
        self.assertEqual(cov['1080p_plus'], 0)

    def test_hk_distinct_channels_and_subtitle_suffixes(self):
        cfg = make_config()
        self.addCleanup(cfg._offline_temporary_root.cleanup)
        parser = ChannelParser(cfg)
        for name in ('ViuTVsix', 'ViuTV 6', 'Viu TV Six HD', 'ViuTV-6', 'HOY 76',
                     'HOY IBC', 'HOY TV 76', 'HOY TV IBC', 'xViuTV'):
            self.assertEqual(parser.normalize_channel(name), '', name)
        for name, key in [('天映(字幕)', '天映频道'), ('星影(WebVTT字幕)', ''),
                          ('无线新闻Channel（字幕）', '无线新闻'), ('HOY77', 'HOY TV'),
                          ('ViuTV 60FPS', 'Viutv'), ('ViuTV 99 (WebVTT字幕)', 'Viutv')]:
            self.assertEqual(parser.normalize_channel(name), key)
        entry, = parser.parse_m3u('#EXTINF:-1 tvg-name="ViuTV",ViuTVsix\n' + ROOT)
        self.assertEqual(parser.entry_key(entry), '')

    def test_dynamic_dash_period_offset_and_open_repeat(self):
        from datetime import datetime, timezone
        from xml.etree.ElementTree import fromstring

        class Clock(datetime):
            @classmethod
            def now(cls, tz=None):
                return cls(2026, 1, 1, 1, 1, 22, tzinfo=timezone.utc)

        def points(start, timeline):
            mpd = f'''<MPD type="dynamic" {start}><Period start="PT1H1M2S">
                <AdaptationSet contentType="video"><Representation id="main">
                <SegmentTemplate duration="40" timescale="10" media="$Number$-$Time$">
                {timeline}</SegmentTemplate></Representation></AdaptationSet></Period></MPD>'''
            return dash_track(fromstring(mpd), ROOT)['segments']

        timeline = '<SegmentTimeline><S t="0" r="-1"/></SegmentTimeline>'
        with patch('app.manifests.datetime', Clock):
            for zone in ('', 'Z', '+00:00'):
                start = f'availabilityStartTime="2026-01-01T00:00:00{zone}"'
                for node in ('', timeline):
                    self.assertEqual(points(start, node),
                                     [(ROOT+str(i+1)+'-'+str(i*40), 4000) for i in (2, 3, 4)])
            self.assertEqual(points('', timeline), [(ROOT+'1-0', 4000), (ROOT+'2-40', 4000),
                                                     (ROOT+'3-80', 4000)])

    def test_multiple_id3_and_v24_footer_in_separate_audio(self):
        from app.verifier import _inspect
        tag = b'ID3\4\0\0' + bytes([0, 0, 1, 1]) + bytes(129)
        footer = b'ID3\4\0\x10' + bytes(4) + b'3DI\4\0\x10' + bytes(4)
        aac = b'\xff\xf1\x50\x80\x01\x7f\xfc' + bytes(4)
        self.assertEqual(_inspect(tag + footer + aac, None)['audio_codec'], 'AAC')
        self.assertTrue(_inspect(tag * 8 + aac, None)['has_audio'])
        self.assertIsNone(_inspect(tag * 9 + aac, None))
        self.assertIsNone(_inspect(tag[:-1], None))
        net = FakeNet(audio=False)
        net.data['master'] = MASTER.replace(b'FRAME-RATE=50', b'AUDIO="a",FRAME-RATE=50') + (
            b'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",URI="audio"\n')
        net.data['audio'] = MEDIA.replace(b',\n', b',\ns')
        for i, k in enumerate(('sa', 'sb', 'sc')):
            net.data[k] = tag + footer + aac + bytes([i])
        self.assertEqual(classify_verdict(probe_m3u8(net, ROOT+'master', None), {})[0], 'ok')

    def test_v13_startup_backfill_only_selects_supported_containers(self):
        eligible = set()
        for container in ('hls', 'dash', 'ts', 'm3u8', 'flv', ''):
            row = self.activate(ROOT+'source-'+container, startup_ms=None)
            self.db.execute('UPDATE sources SET container=? WHERE id=?', (container, row['id']))
            if container in ('hls', 'dash', 'ts', 'm3u8'):
                eligible.add(row['id'])
            elif container == 'flv':
                flv = row['id']
        for _ in range(2):
            self.assertEqual({r['id'] for r in self.verifier._active_reverify()}, eligible)
        for stamp in (None, iso_plus_hours(-13)):
            self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?', (stamp, flv))
            self.assertEqual({r['id'] for r in self.verifier._active_reverify()}, eligible | {flv})

    def test_v13_backfill_uses_normal_quota_and_never_blocks_subscription(self):
        primary = self.activate(ROOT+'primary', startup_ms=300)
        stale = self.activate(ROOT+'stale', startup_ms=100)
        missing = self.activate(ROOT+'missing', startup_ms=None)
        complete = self.activate(ROOT+'complete', startup_ms=0)
        now = utcnow()
        for rank, row in enumerate((primary, stale, missing, complete)):
            self.db.execute('INSERT INTO lineups VALUES (?,?,?,?)', ('CCTV1', row['id'], rank, now))
        self.db.execute('UPDATE sources SET media_verified_at=? WHERE id IN (?,?)',
                        (iso_plus_hours(-13), primary['id'], stale['id']))
        self.cfg.settings['active_reverify_per_round'] = 2
        picked = self.verifier._active_reverify()
        self.assertEqual([r['id'] for r in picked], [primary['id'], missing['id']])
        self.assertEqual(picked[1]['media_verified_at'], missing['media_verified_at'])
        self.assertEqual(picked[1]['quality_tier'], 'qualified')
        self.assertEqual(Hub(self.cfg, self.db).subscription_response('hls-ts')[0], 200)
        self.verifier.record(missing, dict(HD_MEDIA, alive=True, av='video', startup_ms=50), 1)
        self.assertEqual([r['id'] for r in self.verifier._active_reverify()], [primary['id'], stale['id']])
        self.cfg.settings['active_reverify_per_round'] = 0
        self.db.execute('UPDATE sources SET startup_ms=NULL')
        self.assertEqual(self.verifier._active_reverify(), [])

    def test_v13_backfill_cannot_spend_legacy_migration_extra_quota(self):
        migrated = self.activate(ROOT+'legacy', startup_ms=None)
        self.db.execute("UPDATE sources SET quality_tier='pending',media_verified_at=NULL WHERE id=?",
                        (migrated['id'],))
        for i in range(3):
            row = self.activate(ROOT+'missing'+str(i), startup_ms=None)
            self.db.execute('INSERT INTO lineups VALUES (?,?,?,?)', ('CCTV1', row['id'], i, utcnow()))
        self.cfg.settings['active_reverify_per_round'] = 1
        self.cfg.settings['limits']['verify_batch'] = 5
        self.assertEqual([r['id'] for r in self.verifier._active_reverify()], [migrated['id']])
        self.assertEqual(Hub(self.cfg, self.db).subscription_response('hls-ts')[0], 200)

    def test_active_reverify_prioritizes_feedback_flagged_over_stale_rank0(self):
        """事件驱动复验：同一频道内被回流清空 media_verified_at 的 rank=2 路线严格优先于超龄 rank=0。"""
        r0 = self.activate(ROOT + 'r0')
        r1 = self.activate(ROOT + 'r1')
        r2 = self.activate(ROOT + 'r2')
        now = utcnow()
        self.db.execute('DELETE FROM lineups')
        for rank, row in enumerate((r0, r1, r2)):
            self.db.execute('INSERT INTO lineups VALUES (?,?,?,?)', ('CCTV1', row['id'], rank, now))
        self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?', (iso_plus_hours(-13), r0['id']))
        self.db.execute('UPDATE sources SET media_verified_at=? WHERE id=?', (now, r1['id']))
        self.db.execute('UPDATE sources SET media_verified_at=NULL WHERE id=?', (r2['id'],))
        self.cfg.settings['active_reverify_per_round'] = 1
        picked = self.verifier._active_reverify()
        self.assertEqual([r['id'] for r in picked], [r2['id']])

    def test_active_transport_failures_need_three_attempts_at_confirmation_intervals(self):
        import datetime
        row = self.activate(ROOT+'unstable', startup_ms=50)
        self.health.rebuild_lineups()
        sid = row['id']
        self.db.execute('UPDATE sources SET media_verified_at=NULL WHERE id=?', (sid,))
        self.verifier.net = FakeNet()
        now = datetime.datetime(2026, 12, 16, 12, tzinfo=datetime.timezone.utc)
        self.assertEqual(self.verifier._reverify_confirm_seconds(), 600)
        with (patch('app.verifier._now_utc', side_effect=lambda: now),
              patch('app.verifier.probe', return_value=dict(alive=False, why='TimeoutError')) as probe):
            for attempt in (1, 2):
                res = self.verifier.run_active_reverify()
                self.assertEqual((res['reverify_retry_pending'], res['demoted']), (1, 0))
                cur = self.db.query_one('SELECT status,media_verified_at,score FROM sources WHERE id=?', (sid,))
                self.assertEqual(cur, dict(status='active', media_verified_at=None, score=row['score']))
                self.assertTrue(self.db.query('SELECT 1 FROM lineups WHERE source_id=?', (sid,)))
                self.assertEqual(self.db.get_meta(f'verify_fail_streak:{sid}'), str(attempt))
                self.assertEqual(self.verifier.next_reverify_retry_delay(), 600)
                now += datetime.timedelta(seconds=599)
                self.assertEqual(self.verifier.run_active_reverify()['batch'], 0)
                now += datetime.timedelta(seconds=1)
            self.assertEqual(self.verifier.run_active_reverify()['demoted'], 1)
            self.assertEqual(probe.call_count, 3)
        self.assertEqual(self.db.query_one('SELECT status,quality_tier,backoff_until FROM sources'),
                         dict(status='candidate', quality_tier='qualified', backoff_until=None))
        self.assertFalse(self.db.query('SELECT 1 FROM lineups'))
        self.assertIsNone(self.db.get_meta(f'reverify_after:{sid}'))
        self.assertIsNone(self.db.get_meta(f'verify_fail_streak:{sid}'))
        self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_seconds(-900),))
        queued, = self.verifier._select_batch(20, recovery_only=True)
        self.assertEqual(queued['id'], sid)
        self.verifier.record(queued, dict(alive=False, why='TimeoutError'), 1)
        self.db.execute('UPDATE sources SET last_verified=?', (iso_plus_hours(-25),))
        self.assertTrue(self.db.query_one('SELECT backoff_until FROM sources')['backoff_until'])
        self.assertEqual(self.verifier._select_batch(20, recovery_only=True), [])
        self.assertEqual(self.verifier._select_batch(20), [])


class TestBroadcastTS(unittest.TestCase):
    @staticmethod
    def transport(start, kind, filler=b''):
        data = make_ts_video()
        psi = data[:376].replace(b'\x1b\xe1\0', bytes([kind, 225, 0]))
        header = b'\0\0\1\xe0\0\0\x80\0\0'
        return (psi + packet(256, header) + filler + packet(256, start, False)
                + data[564:])

    def test_late_sps_after_two_megabytes_of_ts_and_600k_of_es(self):
        filler = packet(8191, bytes(184), False) * 9000 + packet(256, bytes(184), False) * 3900
        data = self.transport(b'\0\0\1' + avc(), 0x1b, filler)
        info = bitstream.inspect_ts(data)
        self.assertEqual((info['width'], info['height'], info['fps']), (1920, 1080, 50))
        self.assertTrue(info['has_audio'])

    def test_mpeg2_sequence_and_transport(self):
        for width, height, code, rate in ((720, 576, 3, 25), (1920, 1080, 4, 29.97),
                                          (1920, 1080, 6, 50)):
            seq = b'\0\0\1\xb3' + ((width << 12) | height).to_bytes(3, 'big') + bytes([0x30 | code])
            self.assertEqual(bitstream.parse_mpeg2_seq(seq), dict(width=width, height=height, fps=rate))
            info = bitstream.inspect_ts(self.transport(seq, 2))
            self.assertEqual((info['video_codec'], info['width'], info['height'], info['fps']),
                             ('MPEG2', width, height, rate))
        self.assertIsNone(bitstream.parse_mpeg2_seq(seq[:-1]))
        self.assertIsNone(bitstream.parse_mpeg2_seq(b'\0\0\1\xb3' + bytes(4)))


class TestMediaSnapshot(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.cfg = minimal_config()
        self.cfg.settings['signed_url_params'] = ['sig']
        self.db = migrated_db(str(Path(self.tmp.name) / 'test.sqlite'), self.cfg.settings)
        self.discovery = SourceDiscovery(self.cfg, self.db, None)
        self.entry = {'url': 'https://synthetic.invalid/a.mpd?sig=one', 'name': 'CCTV1',
                      'origin': 'urllist:synthetic', 'container': 'dash', 'encryption': 'cenc',
                      'drm': 'clearkey', 'kid': 'synthetic-kid', 'drm_key': 'synthetic-key',
                      'keyformat': 'synthetic-format', 'caps_required': '{"dash":true}'}
        self.discovery.ingest([self.entry], 'urllist:synthetic')
        self.db.execute("UPDATE sources SET status='active', av='video', last_verified='2026-01-01', verdict_reason='ok'")
        self.sid = self.row()['id']
        self.db.execute('INSERT INTO lineups(channel_key,rank,source_id,updated_at) VALUES (?,?,?,?)', ('CCTV1', 1, self.sid, '2026-01-01'))

    def tearDown(self):
        self.db.close()
        self.tmp.cleanup()

    def row(self):
        return self.db.query_one('SELECT * FROM sources')

    def test_same_url_metadata_change_invalidates_old_proof_and_lineup(self):
        self.db.execute('UPDATE sources SET startup_ms=100, interlaced=0, first_idr_ms=50, '
                        'av_pts_skew_ms=-10, audio_pts_jumps=4')
        self.db.set_meta(f'slow_retry:{self.sid}', 'exhausted')
        changed = dict(self.entry, drm='widevine', kid='new-kid', drm_key=None,
                       encryption='cbcs', keyformat='new-format', caps_required='{"widevine":true}')
        self.discovery.ingest([changed], changed['origin'])
        row = self.row()
        for field in ('container', 'drm', 'kid', 'drm_key', 'encryption', 'keyformat', 'caps_required'):
            self.assertEqual(row[field], changed[field])
        self.assertEqual(row['status'], 'candidate')
        self.assertIsNone(row['av'])
        for name in ('startup_ms', 'interlaced', 'first_idr_ms', 'av_pts_skew_ms', 'audio_pts_jumps'):
            self.assertIsNone(row[name], name)
        self.assertIsNone(row['last_verified'])
        self.assertIsNone(self.db.get_meta(f'slow_retry:{self.sid}'))
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [])

    def test_only_signature_rotation_keeps_verification_and_source_identity(self):
        old = self.row()
        self.discovery.ingest([dict(self.entry, url=self.entry['url'].replace('one', 'two'))], self.entry['origin'])
        row = self.row()
        self.assertEqual(row['id'], old['id'])
        self.assertEqual(row['url_key'], old['url_key'])
        self.assertEqual(row['last_verified'], old['last_verified'])
        self.assertEqual(row['status'], 'active')

    def test_plain_hls_preserves_probe_facts_and_revocation_does_not_loop(self):
        plain = {'url': 'https://synthetic.invalid/plain', 'origin': 'urllist:plain', 'name': 'CCTV1'}
        self.discovery.ingest([plain], plain['origin'])
        self.db.execute("UPDATE sources SET status='active', av='video', container='hls', "
                        "encryption='none', last_verified='2026-01-01' WHERE origin=?", (plain['origin'],))
        self.discovery.ingest([plain], plain['origin'])
        row = self.db.query_one('SELECT * FROM sources WHERE origin=?', (plain['origin'],))
        self.assertEqual(row['status'], 'active')
        self.assertEqual(row['container'], 'hls')
        self.assertEqual(row['last_verified'], '2026-01-01')
        revoked = {'url': self.entry['url'], 'origin': self.entry['origin'], 'name': 'CCTV1'}
        self.discovery.ingest([revoked], revoked['origin'])
        self.db.execute("UPDATE sources SET status='active', av='video', container='dash', "
                        "encryption='none', last_verified='2026-02-01' WHERE id=?", (self.sid,))
        self.discovery.ingest([revoked], revoked['origin'])
        row = self.db.query_one('SELECT * FROM sources WHERE id=?', (self.sid,))
        self.assertEqual(row['status'], 'active')
        self.assertEqual(row['last_verified'], '2026-02-01')

    def test_unchanged_container_declaration_preserves_probe_enrichment(self):
        entry = {'url': 'https://synthetic.invalid/container-only',
                 'origin': 'urllist:container', 'name': 'CCTV1', 'container': 'dash'}
        self.discovery.ingest([entry], entry['origin'])
        self.db.execute("UPDATE sources SET status='drm', av=NULL, drm='widevine', "
                        "encryption='cenc', profile='need-key', last_verified='2026-01-01' "
                        "WHERE origin=?", (entry['origin'],))
        self.discovery.ingest([entry], entry['origin'])
        row = self.db.query_one('SELECT * FROM sources WHERE origin=?', (entry['origin'],))
        self.assertEqual(row['status'], 'drm')
        self.assertEqual(row['drm'], 'widevine')
        self.assertEqual(row['profile'], 'need-key')
        self.assertEqual(row['last_verified'], '2026-01-01')

    def test_signed_url_with_changed_key_replaces_entire_media_snapshot(self):
        changed = dict(self.entry, url=self.entry['url'].replace('one', 'two'),
                       drm='widevine', drm_key=None, kid='new-kid',
                       encryption='cbcs', keyformat=None, caps_required='{"widevine":true}')
        self.discovery.ingest([changed], changed['origin'])
        row = self.row()
        self.assertEqual(row['id'], self.sid)
        self.assertEqual(row['url'], changed['url'])
        self.assertEqual(row['drm'], 'widevine')
        self.assertIsNone(row['drm_key'])
        self.assertIsNone(row['keyformat'])
        self.assertEqual(row['status'], 'candidate')
        self.assertIsNone(row['last_verified'])

    def test_cross_origin_new_url_with_explicit_media_is_one_new_snapshot(self):
        before = self.row()
        changed = dict(self.entry, origin='urllist:other',
                       url=self.entry['url'].replace('one', 'two'), drm='widevine',
                       encryption='cbcs', drm_key=None, kid='new-kid',
                       keyformat=None, caps_required='{"widevine":true}')
        self.discovery.ingest([changed], changed['origin'])
        row = self.row()
        self.assertEqual(row['id'], before['id'])
        self.assertEqual(row['url_key'], before['url_key'])
        self.assertEqual(row['url'], changed['url'])
        self.assertEqual(row['origin'], changed['origin'])
        self.assertEqual(row['drm'], 'widevine')
        self.assertIsNone(row['drm_key'])
        self.assertIsNone(row['keyformat'])
        self.assertEqual(row['status'], 'candidate')
        self.assertIsNone(row['last_verified'])
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [])

    def test_cross_origin_signature_only_with_same_media_keeps_verification(self):
        before = self.row()
        rotated = dict(self.entry, origin='urllist:other',
                       url=self.entry['url'].replace('one', 'two'))
        self.discovery.ingest([rotated], rotated['origin'])
        row = self.row()
        self.assertEqual(row['id'], before['id'])
        self.assertEqual(row['url'], rotated['url'])
        self.assertEqual(row['url_key'], before['url_key'])
        self.assertEqual(row['drm_key'], before['drm_key'])
        self.assertEqual(row['status'], 'active')
        self.assertEqual(row['last_verified'], before['last_verified'])

    def test_removal_clears_same_origin_facts_but_other_origin_cannot_mix_them(self):
        self.discovery.ingest([dict(self.entry, origin='urllist:other', drm='widevine')], 'urllist:other')
        self.assertEqual(self.row()['drm'], 'clearkey')
        self.discovery.ingest([{'url': self.entry['url'], 'origin': self.entry['origin'], 'name': 'CCTV1'}], self.entry['origin'])
        self.assertIsNone(self.row()['drm'])
        self.assertIsNone(self.row()['drm_key'])
        self.assertEqual(self.row()['profile'], 'direct')
        self.assertIsNone(self.row()['last_verified'])


class TestThroughputEvidence(unittest.TestCase):
    def test_final_base_is_used_at_every_master_depth_and_for_segment(self):
        class Net:
            ua = 'synthetic'
            calls = []
            def fetch_ex(self, url, **kwargs):
                self.calls.append(url)
                if len(self.calls) == 1:
                    return 200, b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nchild.m3u8', '', 'https://synthetic.invalid/redirected/master.m3u8'
                if kwargs.get('require_complete'):
                    return 200, b'segment', '', 'https://edge.invalid/media.ts'
                return 200, b'#EXTM3U\n#EXTINF:4,\nsegment.ts', '', 'https://cdn.invalid/session/media.m3u8'
        net = Net()
        result = HealthMonitor(minimal_config(), None, net).probe_throughput({'container': 'hls', 'url': 'https://synthetic.invalid/initial'})
        self.assertEqual(result[0], 1)
        self.assertEqual(net.calls, ['https://synthetic.invalid/initial', 'https://synthetic.invalid/redirected/child.m3u8', 'https://cdn.invalid/session/segment.ts'])

    def test_wall_clock_jump_does_not_inflate_segment_ratio(self):
        """分片耗时用单调钟。墙上时钟在下载期间前跳不得把快线算成慢于实时。"""
        class Net:
            ua = 'synthetic'

            def fetch_ex(self, url, **kwargs):
                if kwargs.get('require_complete'):
                    wall[0] += 30.0
                    mono[0] += 0.5
                    return 200, b'segment-bytes', '', url
                return 200, b'#EXTM3U\n#EXTINF:4.0,\nseg.ts', '', url

        wall = [1_000_000.0]
        mono = [10_000.0]
        net = Net()
        with mock.patch('app.health.time.time', side_effect=lambda: wall[0]), \
                mock.patch('app.health.time.monotonic', side_effect=lambda: mono[0]):
            ok, ratio, _seg_ms, download_ms, _reason = HealthMonitor(
                minimal_config(), None, net).probe_throughput(
                    {'container': 'hls', 'url': 'https://synthetic.invalid/a.m3u8'})
        self.assertEqual(ok, 1)
        self.assertEqual(download_ms, 500)
        self.assertLess(ratio, 1.0)

    def test_prefix_without_completion_evidence_is_not_a_success(self):
        class Net:
            ua = 'synthetic'
            def fetch(self, url, **kwargs):
                return (200, b'#EXTM3U\n#EXTINF:4,\nseg.ts', '') if 'm3u8' in url else (200, b'abcd', '')
        cfg = minimal_config()
        cfg.settings['health']['throughput_max_bytes'] = 4
        result = HealthMonitor(cfg, None, Net()).probe_throughput({'container': 'hls', 'url': 'https://synthetic.invalid/a.m3u8'})
        self.assertEqual(result[0], 0)
        self.assertIsNone(result[1])
