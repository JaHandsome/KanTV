# -*- coding: utf-8 -*-
"""builder 单测：输出格式与 iptv_pipeline.build() 逐行兼容（固定 sqlite 样例数据）。"""
import json
import os
import shutil
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app.builder import OutputBuilder  # noqa: E402
from offline_fixtures import make_config  # noqa: E402
from app.db import Database, utcnow    # noqa: E402


class TestBuilder(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='iptv-nas-build-')
        cfg = make_config()
        cfg.settings['paths']['output_dir'] = os.path.join(self.tmp, 'output')
        cfg.settings['paths']['db'] = os.path.join(self.tmp, 'test.db')
        cfg.settings['http']['port'] = 8420
        cfg.settings['limits']['max_lines_per_channel'] = 3
        self.cfg = cfg
        self.db = Database(cfg.db_path)
        self.db.migrate()

    def tearDown(self):
        self.db.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _add_source(self, url, h, key, status='active', av='video', score=10):
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?,?)",
            (url, h, key, key, 'test', status, av, score, now, now))
        return self.db.query_one('SELECT id FROM sources WHERE url_hash=?', (h,))['id']

    def _add_lineup(self, key, sid, rank):
        self.db.execute(
            'INSERT INTO lineups(channel_key, source_id, rank, updated_at) VALUES (?,?,?,?)',
            (key, sid, rank, utcnow()))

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
        self._add_lineup('CCTV1', dead, 0)
        self._add_lineup('CCTV1', low, 1)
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
        self._add_lineup('CCTV1', blocked, 0)
        self._add_lineup('CCTV1', low, 1)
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
        self._add_lineup('CCTV1', s2, 0)
        self._add_lineup('CCTV1', s1, 1)
        # TVB翡翠台: 1 条线路（EPG 名映射为 翡翠台）
        s3 = self._add_source('http://x/fct', 'h3', 'TVB翡翠台', score=70)
        self._add_lineup('TVB翡翠台', s3, 0)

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
        self._add_lineup('CCTV1', sd, 0)
        self._add_lineup('CCTV1', sa, 1)
        self._add_lineup('CCTV1', sok, 2)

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
        self._add_lineup('CCTV1', sd, 0)
        self._add_lineup('CCTV1', sa, 1)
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
        self._add_lineup('CCTV1', kept, 0)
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
            self._add_lineup('CCTV1', sid, i)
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
        self._add_lineup('CCTV1', sid, 0)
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
        self._add_lineup('CCTV1', s1, 0)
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


if __name__ == '__main__':
    unittest.main()
