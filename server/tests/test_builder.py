# -*- coding: utf-8 -*-
"""builder 单测：输出格式与 iptv_pipeline.build() 逐行兼容（固定 sqlite 样例数据）。"""
import json
import os
import shutil
import sys
import threading
import time
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import main as app_main
from app.builder import MEDIA3_SCHEMA_VERSION, OutputBuilder
from app.config import Config
from app.db import utcnow
from app.discovery import SourceDiscovery
from app.hub import Hub
from offline_fixtures import ConfigCase, OutputCase, QUALIFIED_FLV, insert_source, make_root, migrated_db


class TestBuilder(OutputCase):
    def setUp(self):
        super().setUp()
        self.cfg.settings['http']['port'] = 8420

    def _add_source(self, url, h, key, status='active', av='video', score=10):
        return insert_source(self.db, url, key, url_hash=h, status=status, av=av, score=score)

    def test_dead_lineup_slot_still_fills_a_direct_backup(self):
        """死线占满 direct 名额时，补上快照外的直链，已入选的直链仍在前面。"""
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        now = utcnow()

        def add(url, digest, score, status='active'):
            self.db.execute(
                "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
                " av, score, first_seen, last_seen, profile) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (url, digest, 'CCTV1', 'CCTV1', 'test', status, 'video', score, now, now, 'direct'))
            return self.db.query_one('SELECT id FROM sources WHERE url_hash=?', (digest,))['id']

        dead = add('http://x/dead', 'dead', 99, 'dead')
        low = add('http://x/low', 'low', 5)
        add('http://x/live', 'live', 50)
        self._lineup('CCTV1', dead, 0)
        self._lineup('CCTV1', low, 1)
        builder = OutputBuilder(self.cfg, self.db)
        items = builder._collect_items()
        self.assertEqual(items[0]['urls'], ['http://x/low', 'http://x/live'])
        builder.build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as handle:
            m3u = handle.read()
        self.assertIn('http://x/low\n', m3u)
        self.assertNotIn('http://x/dead', m3u)

    def test_other_profiles_do_not_keep_a_direct_lineup_short(self):
        """need-key 占掉 lineups 名额时，direct 清单仍要补上名额之外的直链。"""
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        now = utcnow()

        def add(url, digest, score, profile='direct'):
            self.db.execute(
                "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
                " av, score, first_seen, last_seen, profile) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (url, digest, 'CCTV1', 'CCTV1', 'test', 'active', 'video', score, now, now, profile))
            return self.db.query_one('SELECT id FROM sources WHERE url_hash=?', (digest,))['id']

        blocked = add('http://x/need.mpd', 'need', 99, 'need-key')
        low = add('http://x/low', 'low', 5)
        add('http://x/high', 'high', 50)
        self._lineup('CCTV1', blocked, 0)
        self._lineup('CCTV1', low, 1)
        builder = OutputBuilder(self.cfg, self.db)
        items = builder._collect_items()
        self.assertEqual(items[0]['urls'], ['http://x/low', 'http://x/high'])
        builder.build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as handle:
            m3u = handle.read()
        self.assertIn('http://x/low\n', m3u)
        self.assertNotIn('need.mpd', m3u)

    def test_output_format_compatible(self):
        """2 频道 3 线路 -> live.txt/live.m3u 与旧脚本格式逐行一致。"""
        # CCTV1: 2 条线路（rank 顺序即 '#' 拼接顺序）
        s1 = self._add_source('http://h80/cctv1', 'h1', 'CCTV1', score=80)
        s2 = self._add_source('http://h70/cctv1', 'h2', 'CCTV1', score=70)
        self._lineup('CCTV1', s2, 0)
        self._lineup('CCTV1', s1, 1)
        # TVB翡翠台: 1 条线路（EPG 名映射为 翡翠台）
        s3 = self._add_source('http://x/fct', 'h3', 'TVB翡翠台', score=70)
        self._lineup('TVB翡翠台', s3, 0)

        result = OutputBuilder(self.cfg, self.db).build()
        self.assertEqual(result['channels'], 2)
        self.assertEqual({os.path.basename(p) for p in result['files']},
                         {'live.m3u', 'live.media3.json'})
        self.assertFalse(os.path.exists(os.path.join(self.cfg.output_dir, 'live.txt')))
        self.assertFalse(os.path.exists(
            os.path.join(self.cfg.output_dir, 'tvbox_lives_snippet.json')))

        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            m3u = f.read()
        expected_m3u = (
            '#EXTM3U\n'
            '#EXTM3U x-tvg-url="http://epg.51zmt.top:8000/e.xml"\n'
            '#EXTINF:-1 tvg-id="CCTV1" tvg-name="CCTV1" '
            'tvg-logo="https://gitee.com/suxuang/logo/raw/master/mylogo/CCTV1.png" '
            'group-title="📺央视CCTV",CCTV1\n'
            'http://h70/cctv1\n'
            '#EXTINF:-1 tvg-id="翡翠台" tvg-name="翡翠台" '
            'tvg-logo="https://gitee.com/suxuang/logo/raw/master/mylogo/翡翠台.png" '
            'group-title="🌊港澳台",TVB翡翠台\n'
            'http://x/fct\n')
        self.assertEqual(m3u, expected_m3u)

    def test_group_order_and_fallback(self):
        """分组顺序 央视->卫视->广东->港澳台；无 lineups 时回退直查 sources；dead 不入输出。"""
        self._add_source('http://x/cctv1', 'a1', 'CCTV1', score=10)
        self._add_source('http://x/hnw', 'a2', '湖南卫视', score=10)      # 无 lineups -> 回退
        self._add_source('http://x/gdzj', 'a3', '广东珠江', score=10)     # 无 lineups -> 回退
        self._add_source('http://x/fct', 'a4', 'TVB翡翠台', score=10)     # 无 lineups -> 回退
        self._add_source('http://x/dead', 'a5', 'CCTV1', status='dead')   # dead 排除
        self._add_source('http://x/aud', 'a6', 'CCTV1', av='audio-only(TS:MP3)')  # 纯音频排除

        OutputBuilder(self.cfg, self.db).build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            lines = f.read().splitlines()
        extinf = [l for l in lines if l.startswith('#EXTINF:')]
        groups = [l.split('group-title="', 1)[1].split('"', 1)[0] for l in extinf]
        chans = [l.rsplit(',', 1)[1] for l in extinf]
        self.assertEqual(groups, ['📺央视CCTV', '📶省级卫视', '☘️广东频道', '🌊港澳台'])
        self.assertEqual(chans, ['CCTV1', '湖南卫视', '广东珠江', 'TVB翡翠台'])
        self.assertNotIn('http://x/dead', '\n'.join(lines))

    def test_lineups过滤dead与音频源live_m3u不含(self):
        """lineups JOIN 路径补 status/av 过滤（P2-3）：lineups 混入 dead/音频源时
        live.m3u 输出不含它们（投递窗口期同口径修复，见 0c70114）。"""
        sd = self._add_source('http://x/dead', 'f1', 'CCTV1', status='dead', score=99)
        sa = self._add_source('http://x/aud', 'f2', 'CCTV1', av='audio(AAC音频)', score=98)
        sok = self._add_source('http://x/ok', 'f3', 'CCTV1', score=10)
        self._lineup('CCTV1', sd, 0)
        self._lineup('CCTV1', sa, 1)
        self._lineup('CCTV1', sok, 2)

        OutputBuilder(self.cfg, self.db).build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            m3u = f.read()
        self.assertNotIn('http://x/dead', m3u)
        self.assertNotIn('http://x/aud', m3u)
        self.assertIn('http://x/ok', m3u)

    def test_lineups全被status_av过滤时回退sources抓活线(self):
        """窗口期退化场景：lineups 里全是 dead/音频源 -> 过滤后无合格 lineups
        必须回退 sources（同口径谓词），把仍 active+video 的源写进 live.m3u。"""
        sd = self._add_source('http://x/dead', 'g1', 'CCTV1', status='dead', score=99)
        sa = self._add_source('http://x/aud', 'g2', 'CCTV1', av='audio(AAC音频)', score=98)
        self._lineup('CCTV1', sd, 0)
        self._lineup('CCTV1', sa, 1)
        self._add_source('http://x/live', 'g3', 'CCTV1', score=10)

        OutputBuilder(self.cfg, self.db).build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            m3u = f.read()
        self.assertIn('http://x/live', m3u)
        self.assertNotIn('http://x/dead', m3u)
        self.assertNotIn('http://x/aud', m3u)

    def test_fallback路径status_av过滤行为不变(self):
        """回归锁：回退直查 sources 的 status/av 谓词不因 JOIN 路径修复而改变。"""
        self._add_source('http://x/dead', 'h1', 'CCTV1', status='dead', score=99)
        self._add_source('http://x/aud', 'h2', 'CCTV1', av='audio(AAC音频)', score=98)
        self._add_source('http://x/ok', 'h3', 'CCTV1', score=10)

        OutputBuilder(self.cfg, self.db).build()
        with open(os.path.join(self.cfg.output_dir, 'live.m3u'), encoding='utf-8') as f:
            m3u = f.read()
        self.assertNotIn('http://x/dead', m3u)
        self.assertNotIn('http://x/aud', m3u)
        self.assertIn('http://x/ok', m3u)

    def test_atomic_write(self):
        """写 tmp 阶段不产生残留 .tmp，替换后内容完整。"""
        path = os.path.join(self.tmp, 'out', 'live.txt')
        OutputBuilder.atomic_write(path, 'A' * 10)
        OutputBuilder.atomic_write(path, 'B' * 20)
        with open(path, encoding='utf-8') as f:
            self.assertEqual(f.read(), 'B' * 20)
        self.assertEqual([f for f in os.listdir(os.path.dirname(path)) if f.endswith('.tmp')], [])

    def test_atomic_write_retries_permission_error(self):
        """P2-1 回归：Windows 并发读占用时 PermissionError 延迟重试 3 次。"""
        from unittest import mock
        path = os.path.join(self.tmp, 'out2', 'live.txt')
        real_replace = os.replace
        calls = []

        def flaky_replace(src, dst):
            calls.append(1)
            if len(calls) < 3:
                raise PermissionError(13, 'Permission denied')   # 模拟读占用
            real_replace(src, dst)

        with mock.patch('app.builder.os.replace', side_effect=flaky_replace):
            OutputBuilder.atomic_write(path, 'RETRY_OK')
        with open(path, encoding='utf-8') as f:
            self.assertEqual(f.read(), 'RETRY_OK')
        self.assertEqual(len(calls), 3)   # 前两次被占用, 第 3 次成功

        # 持续被占用: 重试 3 次后抛 PermissionError（调度器下轮重建兜底）
        with mock.patch('app.builder.os.replace', side_effect=PermissionError(13, 'busy')):
            with self.assertRaises(PermissionError):
                OutputBuilder.atomic_write(path, 'SHOULD_FAIL')

        # 非 PermissionError 的 OSError（如 disk full）不重试, 立即抛出
        with mock.patch('app.builder.os.replace', side_effect=OSError('disk full')):
            with self.assertRaises(OSError):
                OutputBuilder.atomic_write(path, 'SHOULD_FAIL2')

    def test_fallback_one_query_keeps_score_order_and_cap(self):
        """无 lineups 的频道一次取 sources：score DESC, id ASC，截断 max_lines。

        已有合格 lineups 的频道不进这条回退查询。dead / 音频 / 非 direct 仍排除。
        """
        self.cfg.settings['limits']['max_lines_per_channel'] = 2
        kept = self._add_source('http://x/kept', 'k1', 'CCTV1', score=1)
        self._lineup('CCTV1', kept, 0)
        self._add_source('http://x/hn-low', 'hn1', '湖南卫视', score=10)
        self._add_source('http://x/hn-mid-a', 'hn2', '湖南卫视', score=30)
        self._add_source('http://x/hn-hi', 'hn3', '湖南卫视', score=50)
        self._add_source('http://x/hn-mid-b', 'hn4', '湖南卫视', score=30)
        self._add_source('http://x/hn-dead', 'hn5', '湖南卫视', status='dead', score=99)
        self._add_source('http://x/hn-aud', 'hn6', '湖南卫视', av='audio(AAC音频)', score=98)
        kodi = self._add_source('http://x/hn-kodi', 'hn7', '湖南卫视', score=90)
        self.db.execute('UPDATE sources SET profile=? WHERE id=?', ('m3u-kodiprop', kodi))
        self._add_source('http://x/gd-lo', 'gd1', '广东珠江', score=3)
        self._add_source('http://x/gd-hi', 'gd2', '广东珠江', score=7)
        self._add_source('http://x/gd-cut', 'gd3', '广东珠江', score=1)

        calls = []
        real = self.db.query

        def wrapped(sql, params=()):
            calls.append((sql, params))
            return real(sql, params)

        self.db.query = wrapped
        items = OutputBuilder(self.cfg, self.db)._collect_items()
        by_name = {it['name']: it['urls'] for it in items}
        self.assertEqual([it['name'] for it in items], ['CCTV1', '湖南卫视', '广东珠江'])
        self.assertEqual(by_name['CCTV1'], ['http://x/kept'])
        self.assertEqual(by_name['湖南卫视'], ['http://x/hn-hi', 'http://x/hn-mid-a'])
        self.assertEqual(by_name['广东珠江'], ['http://x/gd-hi', 'http://x/gd-lo'])

        fallback = [c for c in calls if 'FROM sources WHERE' in c[0]]
        self.assertEqual(len(fallback), 1)
        sql, params = fallback[0]
        self.assertIn('ORDER BY channel_key, score DESC, id ASC', sql)
        self.assertNotIn('LIMIT', sql)
        self.assertNotIn('video%%', sql)
        self.assertFalse(any('channel_key=?' in q for q, _ in calls))
        self.assertNotIn('CCTV1', params)
        self.assertIn('湖南卫视', params)
        self.assertIn('广东珠江', params)
        self.assertIn('direct', params)

    def test_max_lines(self):
        """max_lines_per_channel 限制每频道线路数。"""
        for i in range(5):
            sid = self._add_source('http://x/cctv1-%d' % i, 'm%d' % i, 'CCTV1', score=100 - i)
            self._lineup('CCTV1', sid, i)
        builder = OutputBuilder(self.cfg, self.db)
        items = builder._collect_items()
        self.assertEqual(len(items[0]['urls']), 3)
        builder.build()
        with open(os.path.join(self.cfg.output_dir, 'live.media3.json'), encoding='utf-8') as f:
            obj = json.load(f)
        cctv1 = [c for c in obj['channels'] if c['key'] == 'CCTV1'][0]
        self.assertEqual(len(cctv1['lines']), 3)

    def test_empty_logo_and_nonpositive_limit_keep_valid_m3u(self):
        builder = OutputBuilder(self.cfg, self.db)
        sid = self._add_source('http://x/one.m3u8', 'one', 'CCTV1')
        self._lineup('CCTV1', sid, 0)
        items = builder._collect_items()
        for logo in (None, ''):
            self.cfg.channels['logo_template'] = logo
            self.assertIn('tvg-logo=""', builder.render_m3u(items))
        for limit in (0, -1):
            self.cfg.settings['limits']['max_lines_per_channel'] = limit
            self.assertFalse(builder._collect_items())
            self.assertNotIn('#EXTINF', builder.render_m3u(items))
            self.assertFalse(builder._collect_media3_items())

    def test_output_reset_and_hub_only_changes_keep_published_sequence(self):
        from app.hub import Hub
        sid = self._add_source('http://x/one.m3u8', 'one', 'CCTV1')
        builder = OutputBuilder(self.cfg, self.db)
        hub = Hub(self.cfg, self.db)
        builder.build()
        _, first, original = hub.subscription_response('hls-ts')
        self.assertEqual(first['X-Hub-Seq'], self.db.get_meta('hub_seq'))
        self.cfg.settings['paths']['output_dir'] = os.path.join(self.tmp, 'new')
        self.assertEqual(hub.subscription_response('hls-ts')[2], original)
        builder.build()
        previous = hub.subscription_response('hls-ts')[1]
        self.assertGreater(int(previous['X-Hub-Seq']), int(first['X-Hub-Seq']))
        for change in ('aliases', 'signed_url_params', 'score'):
            if change == 'score':
                self.db.execute("UPDATE sources SET score=88 WHERE id=?", (sid,))
            elif change == 'aliases':
                self.cfg.channels = dict(self.cfg.channels, aliases={'new': 'CCTV1'})
            else:
                self.cfg.settings = dict(self.cfg.settings, signed_url_params=['example'])
            result = builder.build()
            self.assertEqual(result['written'], [])
            code, headers, body = hub.subscription_response('hls-ts', if_none_match=previous['ETag'])
            self.assertEqual(code, 200)
            self.assertGreater(int(headers['X-Hub-Seq']), int(previous['X-Hub-Seq']))
            self.assertEqual(headers['X-Hub-Seq'], self.db.get_meta('hub_seq'))
            self.assertEqual(json.loads(body)['generated_at'], hub._seq_and_generated_at()[1])
            self.assertFalse(builder.build()['changed'])
            self.assertEqual(hub.subscription_response('hls-ts', if_none_match=headers['ETag'])[0], 304)
            previous = headers

    def test_content_diff_skips_write_and_seq_bump_when_unchanged(self):
        """内容未变时跳过原子写、保持 mtime 与 seq 不变（保 304）；内容变化时必写并推进 seq。"""
        from unittest import mock
        from app.hub import Hub
        s1 = self._add_source('http://x/stable-1.m3u8', 's1', 'CCTV1', score=50)
        self._lineup('CCTV1', s1, 0)
        b = OutputBuilder(self.cfg, self.db)
        r1 = b.build()
        self.assertTrue(r1['changed'])
        self.assertEqual(len(r1['written']), 2)
        m3u_path = os.path.join(self.cfg.output_dir, 'live.m3u')
        m3_path = os.path.join(self.cfg.output_dir, 'live.media3.json')
        mtime1 = (os.path.getmtime(m3u_path), os.path.getmtime(m3_path))
        hub = Hub(self.cfg, self.db)
        seq1, _ = hub._seq_and_generated_at()
        _, h1, _ = hub.subscription_response('hls-ts')

        # 未变更再次构建：零原子写、seq 与 ETag 稳定（304 命中）
        with mock.patch.object(OutputBuilder, 'atomic_write',
                               wraps=OutputBuilder.atomic_write) as aw:
            r2 = b.build()
        self.assertFalse(r2['changed'])
        self.assertEqual(r2['written'], [])
        self.assertEqual(aw.call_count, 0)
        self.assertEqual((os.path.getmtime(m3u_path), os.path.getmtime(m3_path)), mtime1)
        self.assertEqual(hub._seq_and_generated_at()[0], seq1)
        self.assertEqual(hub.subscription_response('hls-ts', if_none_match=h1['ETag'])[0], 304)

        # 内容变更（即便同一秒内）：写入并强制推进 seq（严格单调）
        self.db.execute("UPDATE sources SET url='http://x/stable-2.m3u8' WHERE id=?", (s1,))
        r3 = b.build()
        self.assertTrue(r3['changed'])
        self.assertTrue(r3['written'])
        seq3, _ = hub._seq_and_generated_at()
        self.assertGreater(seq3, seq1)
        self.assertEqual(hub.subscription_response('hls-ts', if_none_match=h1['ETag'])[0], 200)


LICENSE_J = ('{"keys": [{"kty": "oct", "k": "22Q4E0SDl+0TWap5BmJG3Q", '
             '"kid": "VmA7Zfodc4O27w5zua5p+g"}], "type": "temporary"}')


BAD_JSON = '{oops not json'


WN_MPD = 'http://fixture-40.example.invalid/__cl/slocalr43/__c/ott_C_hevc/__f/index.mpd?sig=a'


WN_DIRECT = 'http://x/wn-direct.m3u8'


TVBP_MPD = 'http://fixture-40.example.invalid/__cl/slocalr87/__c/ott_B_hevc/__f/index.mpd?sig=b'


NULLKEY_MPD = 'http://x/nullkey.mpd'


BADKEY_MPD = 'http://x/badkey.mpd'


class TestMedia3Clearkey(OutputCase):
    def setUp(self):
        super().setUp()
        self.set_channels('无线新闻', 'TVB Plus', 'CCTV1')
        self.cfg.channels['epg_names'] = {}
        # 无线新闻：一条 direct + 一条 clearkey(合法 JSON) —— 用于隔离验证
        self._lineup('无线新闻', self._add(WN_DIRECT, '无线新闻', profile='direct'), 0)
        self._lineup('无线新闻', self._add(
            WN_MPD, '无线新闻', profile='media3-json', container='dash',
            encryption='cenc', drm='clearkey',
            keyformat='urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e',
            kid='e2367e20a72375639adadea499c55ce6', drm_key=LICENSE_J), 1)
        # TVB Plus：仅 media3-json —— 用于"整体缺席"
        self._lineup('TVB Plus', self._add(
            TVBP_MPD, 'TVB Plus', profile='media3-json', container='dash',
            encryption='cenc', drm='clearkey', kid='56603b65fa1d7383b6ef0e73b9ae69fa',
            drm_key=LICENSE_J), 0)
        # CCTV1：drm_key=NULL 与 drm_key=坏 JSON —— 用于健壮性
        self._lineup('CCTV1', self._add(
            NULLKEY_MPD, 'CCTV1', profile='media3-json', container='dash',
            encryption='cenc', drm='clearkey', drm_key=None), 0)
        self._lineup('CCTV1', self._add(
            BADKEY_MPD, 'CCTV1', profile='media3-json', container='dash',
            encryption='cenc', drm='clearkey', drm_key=BAD_JSON), 1)
        self.result = OutputBuilder(self.cfg, self.db).build()

    def _media3(self):
        return json.loads(self._read('live.media3.json'))

    def _line_by_url(self, url):
        for ch in self._media3()['channels']:
            for ln in ch['lines']:
                if ln['url'] == url:
                    return ln
        return None

    # 1
    def test_schema_version_is_2(self):
        obj = self._media3()
        self.assertEqual(obj['schema_version'], 2)
        self.assertEqual(MEDIA3_SCHEMA_VERSION, 2)

    # 2 + 3
    def test_clearkey_object_bytes_preserved(self):
        ln = self._line_by_url(WN_MPD)
        self.assertIsNotNone(ln)
        self.assertEqual(ln['drm'], 'clearkey')
        expected = json.loads(LICENSE_J)
        self.assertEqual(ln['clearkey'], expected)
        # base64url 逐字节相同（未被改写）
        self.assertEqual(ln['clearkey']['keys'][0]['k'], '22Q4E0SDl+0TWap5BmJG3Q')
        self.assertEqual(ln['clearkey']['keys'][0]['kid'], 'VmA7Zfodc4O27w5zua5p+g')
        self.assertEqual(ln['clearkey']['type'], 'temporary')
        # 3
        self.assertTrue(ln['key_present'])
        self.assertIsNone(ln['key_uri'])
        self.assertIsNone(ln['license_uri'])

    def test_key_present_requires_valid_pair(self):
        row = {'drm': 'clearkey', 'drm_key': '{"keys":[]}'}
        self.assertFalse(OutputBuilder._media3_line(row, 0)['key_present'])
        row['drm_key'] = json.dumps({'k': '12' * 16, 'kid': 'ab' * 16})
        self.assertTrue(OutputBuilder._media3_line(row, 0)['key_present'])

    def test_invalid_keys_excluded_from_media3(self):
        self.assertIsNone(self._line_by_url(NULLKEY_MPD))
        self.assertIsNone(self._line_by_url(BADKEY_MPD))

    # 4
    def test_null_drm_key_yields_none(self):
        ln = OutputBuilder._media3_line(self.db.query_one(
            'SELECT * FROM sources WHERE url=?', (NULLKEY_MPD,)), 0)
        self.assertIsNotNone(ln)
        self.assertIsNone(ln['clearkey'])
        self.assertFalse(ln['key_present'])

    # 5
    def test_bad_json_drm_key_yields_none_no_raise(self):
        ln = OutputBuilder._media3_line(self.db.query_one(
            'SELECT * FROM sources WHERE url=?', (BADKEY_MPD,)), 0)
        self.assertIsNotNone(ln)
        self.assertIsNone(ln['clearkey'])
        self.assertFalse(ln['key_present'])

    # 6
    def test_isolation_drm_url_absent_from_m3u(self):
        m3u = self._read('live.m3u')
        self.assertIn(WN_DIRECT, m3u)                 # direct 正常出现
        self.assertNotIn(WN_MPD, m3u)                 # DRM 线路零次出现
        self.assertNotIn(TVBP_MPD, m3u)
        self.assertFalse(os.path.exists(os.path.join(self.cfg.output_dir, 'live.txt')))

    # 7
    def test_channel_only_media3_absent_from_m3u_present_in_media3(self):
        m3u = self._read('live.m3u')
        self.assertNotIn('TVB Plus', m3u)                                # 频道名不出现
        keys = {c['key'] for c in self._media3()['channels']}
        self.assertIn('TVB Plus', keys)                                  # media3 内含该频道


class TestMedia3RouteExclusion(OutputCase):
    """路由集合漂移回归：Builder 两路均须在 max_lines 截断前过滤无效 route。

    已确认缺陷：旧 `_collect_media3_items` 只按 DELIVERABLE_PROFILES 过滤，会把
    route_of=None 的 HLS DRM / Widevine / sample-aes / 未知容器及未经验证的 FLV
    写进 live.media3.json。
    """

    def setUp(self):
        super().setUp()
        self.set_channels('A', 'B', 'C')
        self.cfg.channels['epg_names'] = {}
        # A：lineups 主路径，高分无效 route 排在有效 route 之前
        self._lineup('A', self._add('http://x/a.flv', 'A', profile='direct',
                                    container='flv', score=99), 0)
        self._lineup('A', self._add('http://x/a-wn.mpd', 'A', profile='media3-json',
                                    container='dash', encryption='cenc',
                                    drm='widevine', score=98), 1)
        self._lineup('A', self._add('http://x/a-sample.m3u8', 'A',
                                    profile='media3-json', encryption='sample-aes',
                                    score=97), 2)
        self._lineup('A', self._add('http://x/a-ok.m3u8', 'A', profile='direct',
                                    score=10), 3)
        # B：无 lineups -> fallback，3 条高分无效 FLV > max_lines，不得遮挡低分有效源
        for i in range(3):
            self._add('http://x/b-bad%d.flv' % i, 'B', profile='direct',
                      container='flv', score=99 - i)
        self._add('http://x/b-ok.m3u8', 'B', profile='direct', score=10)
        # C：lineups 中仅有无效 route，且无其它源 -> 整体缺席
        self._lineup('C', self._add('http://x/c-only.flv', 'C', profile='direct',
                                    container='flv', score=50), 0)
        self.result = OutputBuilder(self.cfg, self.db).build()

    def _media3_urls(self):
        obj = json.loads(self._read('live.media3.json'))
        return {ln['url'] for c in obj['channels'] for ln in c['lines']}

    def test_lineups路径排除无效route(self):
        urls = self._media3_urls()
        self.assertIn('http://x/a-ok.m3u8', urls)
        for bad in ('http://x/a.flv', 'http://x/a-wn.mpd', 'http://x/a-sample.m3u8'):
            self.assertNotIn(bad, urls)

    def test_fallback高分无效route不遮挡低分有效源(self):
        urls = self._media3_urls()
        self.assertIn('http://x/b-ok.m3u8', urls)
        self.assertFalse(any(u.endswith('.flv') for u in urls))

    def test_仅无效route的频道整体缺席media3(self):
        obj = json.loads(self._read('live.media3.json'))
        self.assertNotIn('C', {c['key'] for c in obj['channels']})
        self.assertNotIn('http://x/c-only.flv', self._media3_urls())

    def test_direct_m3u_rejects_flv_in_lineups_and_fallback(self):
        m3u = self._read('live.m3u')
        self.assertNotIn('.flv', m3u)
        self.assertIn('http://x/a-ok.m3u8', m3u)
        self.assertIn('http://x/b-ok.m3u8', m3u)
        # 非 direct 的 DRM 源仍被 live.m3u 物理隔离（与改动前一致）
        self.assertNotIn('http://x/a-wn.mpd', m3u)
        self.assertNotIn('http://x/a-sample.m3u8', m3u)

    def test_qualified_flv_static_json_matches_hub_and_never_enters_m3u(self):
        self._lineup('A', self._add('http://y/a.flv', 'A', score=999, **QUALIFIED_FLV), 4)
        self._add('http://y/b.flv', 'B', score=999, **QUALIFIED_FLV)
        self._add('http://y/c.flv', 'C', **QUALIFIED_FLV)
        OutputBuilder(self.cfg, self.db).build()
        actual = {c['key']: [r['url'] for r in c['lines']]
                  for c in json.loads(self._read('live.media3.json'))['channels']}
        self.assertEqual(actual, {'A': ['http://x/a-ok.m3u8', 'http://y/a.flv'],
                                  'B': ['http://x/b-ok.m3u8', 'http://y/b.flv'],
                                  'C': ['http://y/c.flv']})
        payload = Hub(self.cfg, self.db).build_subscription('hls-ts,flv')
        self.assertEqual(actual, {c['channel_id']: [r['url'] for r in c['routes']]
                                  for c in payload['channels']})
        self.assertEqual([s for s in self._read('live.m3u').splitlines() if s.startswith('http')],
                         ['http://x/a-ok.m3u8', 'http://x/b-ok.m3u8'])


class DeadNet(object):
    """外网全挂的假网络（探活/拉取全部失败）。"""

    ua = 'qa-test-ua'

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        raise OSError('network unreachable (QA simulated)')

    def jsdelivr_url(self, repo, branch, path):
        return 'https://cdn.jsdelivr.net/gh/%s@%s/%s' % (repo, branch, path)

    def ghproxy_url(self, repo, branch, path):
        return 'https://gh-proxy.com/https://raw.githubusercontent.com/%s/%s/%s' % (
            repo, branch, path)


def seeded_root():
    """临时项目根：公开配置与虚构种子，db/output/seed 均在临时目录。"""
    tmp = make_root()
    cfg = Config(tmp)
    cfg.settings['paths']['db'] = os.path.join(tmp, 'data', 'iptv.db')
    cfg.settings['paths']['output_dir'] = os.path.join(tmp, 'data', 'output')
    seed_dir = os.path.join(tmp, 'data', 'seed')
    os.makedirs(seed_dir)
    cfg.settings['paths']['seed_dir'] = seed_dir
    # 保留规模、已验证线路与黑名单路径的回归覆盖；所有 URL 均为虚构值。
    seeds = {'CCTV1': {'all': [
        ['https://seed.example.invalid/%d.m3u8' % i, 'ok' if i < 8 else 'fail']
        for i in range(501)]}}
    with open(os.path.join(seed_dir, '全国频道实测结果.json'), 'w', encoding='utf-8') as f:
        json.dump(seeds, f)
    with open(os.path.join(seed_dir, 'preverified.json'), 'w', encoding='utf-8') as f:
        json.dump({'CCTV2': 'https://preverified.example.invalid/live.m3u8'}, f)
    cfg.rules['blacklist_domains'].append('blocked.example.invalid')
    with open(os.path.join(seed_dir, 'gateway_map.json'), 'w', encoding='utf-8') as f:
        json.dump({'CCTV1': ['https://blocked.example.invalid/live.m3u8']}, f)
    return tmp, cfg


class TestColdStart(unittest.TestCase):
    def setUp(self):
        self.tmp, self.cfg = seeded_root()

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_cold_start_offline_full_chain(self):
        """空库 + 外网全挂：种子仅进候选，未验证时输出为空。"""
        db = migrated_db(self.cfg.db_path)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], 0)

        # main.seed_if_empty 等价链路（外网挂时 run() 内部吞掉仓库拉取失败）
        app_main.seed_if_empty(self.cfg, db, DeadNet())

        total = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        active = db.query_one("SELECT COUNT(*) AS c FROM sources WHERE status='active'")['c']
        self.assertGreater(total, 500)        # 合成账本 + 网关图 + 预验证
        self.assertEqual(active, 0)
        self.assertGreater(db.query_one("SELECT COUNT(*) c FROM sources WHERE status='candidate'")['c'], 5)
        self.assertEqual(db.get_meta('seed_imported') is not None, True)

        # 黑名单规则在种子阶段已生效（合成网关域名被拦截）
        bl = db.query_one("SELECT COUNT(*) AS c FROM sources WHERE status='blacklisted'")['c']
        self.assertGreater(bl, 0)

        result = OutputBuilder(self.cfg, db).build()
        self.assertEqual(result['channels'], 0)
        live = os.path.join(self.cfg.output_dir, 'live.m3u')
        self.assertTrue(os.path.isfile(live))
        self.assertFalse(os.path.exists(os.path.join(self.cfg.output_dir, 'live.txt')))
        with open(live, encoding='utf-8') as f:
            content = f.read()
        self.assertTrue(content.startswith('#EXTM3U\n'))
        self.assertNotIn('#EXTINF', content)
        self.assertTrue(content.endswith('\n'))
        db.close()

    def test_seed_import_idempotent(self):
        """第二轮发现轮：seed_imported 已置位 -> 不重复导入（新增 0）。"""
        db = migrated_db(self.cfg.db_path)
        disc = SourceDiscovery(self.cfg, db, DeadNet())
        disc.run()
        first = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        stats = disc.run()   # 第二轮
        self.assertEqual(stats['new'], 0)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], first)
        db.close()

    def test_seed_if_empty_skips_nonempty(self):
        """非空库不再触发种子导入。"""
        db = migrated_db(self.cfg.db_path)
        now = db.query_one('SELECT COUNT(*) AS c FROM sources')  # noqa: F841
        from app.db import utcnow
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " score, first_seen, last_seen) VALUES ('http://x','h','n','','qa','candidate',"
            "10,?,?)", (utcnow(), utcnow()))
        before = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        app_main.seed_if_empty(self.cfg, db, DeadNet())
        after = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        self.assertEqual(before, after)     # 只有预置的 1 条，种子未导入
        db.close()

    def test_seed_if_empty_makes_zero_network_calls(self):
        """HTTP 绑定前的 seed_if_empty 只导入本地种子与 repos 表，严禁任何网络拉取。"""
        class CountingNet(DeadNet):
            def __init__(self):
                self.calls = []

            def fetch(self, url, ua=None, limit=393216, timeout=None):
                self.calls.append(('fetch', url))
                raise AssertionError('seed_if_empty 不得触发网络请求: ' + url)

            def fetch_retry(self, url, **_kw):
                self.calls.append(('fetch_retry', url))
                raise AssertionError('seed_if_empty 不得触发网络请求: ' + url)

        db = migrated_db(self.cfg.db_path)
        net = CountingNet()
        app_main.seed_if_empty(self.cfg, db, net)
        self.assertEqual(net.calls, [])
        self.assertGreater(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], 500)
        db.close()


class TestAtomicBuildIntegrity(ConfigCase):
    def setUp(self):
        super().setUp()
        self.cfg.settings['paths'].update(output_dir=os.path.join(self.tmp, 'output'),
                                          db=os.path.join(self.tmp, 'test.db'))
        self.db = migrated_db(self.cfg.db_path)
        self.addCleanup(self.db.close)
        insert_source(self.db, 'http://x/c1', 'CCTV1', url_hash='h1', origin='qa', status='active', av='video')
        self.builder = OutputBuilder(self.cfg, self.db)
        self.builder.build()

    def _live_m3u(self):
        p = os.path.join(self.cfg.output_dir, 'live.m3u')
        if not os.path.isfile(p):
            return None
        with open(p, encoding='utf-8') as f:
            return f.read()

    def test_interrupted_render_keeps_old_file_intact(self):
        """渲染中途崩溃（live.media3.json 渲染抛异常）-> live.m3u 保持上一版完整内容。"""
        old_m3u = self._live_m3u()
        self.assertIn('CCTV1', old_m3u)

        with mock.patch.object(self.builder, 'render_media3_json', side_effect=RuntimeError('render boom')):
            with self.assertRaises(RuntimeError):
                self.builder.build()
        # live.m3u 未被破坏（上一版完好，而不是空/半截）
        self.assertEqual(self._live_m3u(), old_m3u)
        # 没有残留 .tmp
        self.assertEqual([f for f in os.listdir(self.cfg.output_dir) if f.endswith('.tmp')], [])

    def test_crash_before_replace_keeps_old_file(self):
        """os.replace 前一刻崩溃 -> 目标文件仍是旧内容（读者永远看不到半截）。"""
        old_m3u = self._live_m3u()
        # 变更内容确保触发原子写，验证 os.replace 崩溃不损坏旧产物
        insert_source(self.db, 'http://x/c2', 'CCTV2', url_hash='h2', origin='qa',
                      status='active', av='video', score=20)
        with mock.patch('app.builder.os.replace', side_effect=OSError('disk full')):
            with self.assertRaises(OSError):
                self.builder.build()
        self.assertEqual(self._live_m3u(), old_m3u)

    def test_concurrent_read_never_partial(self):
        """重建期间并发读取：读到的永远是完整合法内容（原子性验收 P0-5②）。"""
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
                    self.builder.build()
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
