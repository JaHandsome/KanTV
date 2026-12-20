# -*- coding: utf-8 -*-
"""schema v3/v4 迁移 + 状态视图 + 投递画像不变量（P0 R3，全部离线）。

覆盖：
- 迁移：`PRAGMA table_info(sources)` 含 8 新列、`schema_version==4`（AC-3.1）；
  幂等 + 数据保留 + `profile` 回填（`profile IS NULL` 计数为 0）+ `container` 回填
  （`container IS NULL OR ''` 计数为 0；.mpd->dash / .flv->flv / 其余->hls）；
- `_source_counts()` 显式枚举 unsupported/drm（AC-3.3）；
- `_coverage()` 按 DELIVERABLE_PROFILES 过滤（只有 need-key 线路的频道线路数 0，AC-3.5）；
- `_data_invariant()` 统计 active+video+profile IS NULL（AC-3 不变量）与
  active+video+direct 但持有 DRM/非明文加密（DRM 派生漂移不变量）并入 snapshot；
- `cleanup()` 不回收 unsupported（AC-2.3）。
"""
import json
import os
import sys
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import __version__, main, schema, urlkey
from app.builder import OutputBuilder
from app.db import (
    DELIVERABLE_PROFILES, Database, NON_DELIVERABLE_PROFILES, infer_container_from_url, utcnow,
)
from app.delivery import active_routes, collect_deliverable_lines, migration_waiting, pending_channels
from app.health import HealthMonitor
from app.hub import Hub
from app.range_probe import RangeProbe
from app.scheduler import Scheduler
from app.schema import DDL_V1, DDL_V2, SCHEMA_VERSION
from app.status import STATUS_KEYS, StatusProvider
from app.verifier import Verifier
from offline_fixtures import (
    ConfigCase, DatabasePathCase, HD_MEDIA, QUALIFIED_FLV, ServerCase, insert_source, make_config, migrated_db,
)


NEW_COLUMNS = ('container', 'encryption', 'drm', 'keyformat', 'kid', 'profile',
               'caps_required', 'verdict_reason')
V5_COLUMNS = ('url_key', 'key_source', 'url_observed_at')   # url_key 归一化（DDL_V5）
V6_COLUMNS = ('drm_key',)                                   # 内联 ClearKey 密钥材料（DDL_V6）


def status_source(db, url, key='CCTV1', status='candidate', av=None, profile=None,
                  score=10, explicit_profile=False, last_seen=None, encryption=None, drm=None):
    fields = {'profile': profile} if explicit_profile else {}
    if encryption is not None:
        fields['encryption'] = encryption
    if drm is not None:
        fields['drm'] = drm
    return insert_source(db, url, key, status=status, av=av, score=score, last_seen=last_seen, **fields)


class TestSchemaV3Migration(DatabasePathCase):
    def test_fresh_migrate_has_all_columns_and_version6(self):
        db = migrated_db(self.path)
        cols = [r['name'] for r in db.query('PRAGMA table_info(sources)')]
        for c in NEW_COLUMNS:
            self.assertIn(c, cols)
        for c in V5_COLUMNS:
            self.assertIn(c, cols)
        for c in V6_COLUMNS:
            self.assertIn(c, cols)
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))  # v9（含 v7 枢纽回流表）
        db.close()

    def test_indices_created(self):
        db = migrated_db(self.path)
        names = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('idx_sources_container', names)
        self.assertIn('idx_sources_status_profile', names)
        db.close()

    def test_v2_to_v4_backfills_profile_and_container(self):
        """v2 库升 v4：8 列落地 + profile 回填 'direct' + 行数不变。"""
        db = Database(self.path)
        # 手工构造 v2 库（只执行 V1+V2，不执行 V3/V4）
        for stmt in DDL_V1 + DDL_V2:
            db.conn.execute(stmt)
        db.conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('schema_version','2')")
        db.conn.commit()
        now = utcnow()
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES ('http://a/1.m3u8','h1','n','CCTV1','',"
            "'active','video(TS:H.264视频)',10,?,?)", (now, now))
        before = db.query_one('SELECT COUNT(*) c FROM sources')['c']

        db.migrate()   # 触发 DDL_V3 ~ DDL_V6

        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(db.query_one('SELECT COUNT(*) c FROM sources')['c'], before)
        self.assertEqual(
            db.query_one('SELECT COUNT(*) c FROM sources WHERE profile IS NULL')['c'], 0)
        row = db.query_one("SELECT profile, container FROM sources WHERE url_hash='h1'")
        self.assertEqual(row['profile'], 'direct')
        self.assertEqual(row['container'], 'hls')
        db.close()

    def test_container_backfill_by_url_suffix(self):
        """缺陷修复：v2 历史行（container 为 NULL）按 URL 后缀回填，无 NULL/空残留。"""
        urls = [
            'http://a/1.mpd', 'http://a/1.MPD', 'http://a/x.mpd?token=abc',
            'http://a/live.flv', 'http://a/y.flv?x=1',
            'http://a/live.m3u8', 'http://a/stream', 'http://a/no_ext',
        ]
        db = Database(self.path)
        for stmt in DDL_V1 + DDL_V2:
            db.conn.execute(stmt)
        db.conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('schema_version','2')")
        db.conn.commit()
        now = utcnow()
        for i, u in enumerate(urls):
            db.execute(
                "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
                " av, score, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?,?)",
                (u, 'h%d' % i, 'n', 'CCTV1', '', 'active', 'video(TS:x)', 10, now, now))

        db.migrate()

        # 无任何 NULL/空 container 残留
        self.assertEqual(db.query_one(
            "SELECT COUNT(*) c FROM sources WHERE container IS NULL OR container=''")['c'], 0)
        # 按后缀正确归类，且与 Python 推断函数一致（防 SQL/代码漂移）
        for u in urls:
            row = db.query_one('SELECT container FROM sources WHERE url=?', (u,))
            self.assertEqual(row['container'], infer_container_from_url(u), u)
        mapping = {r['url']: r['container'] for r in db.query('SELECT url, container FROM sources')}
        self.assertEqual(mapping['http://a/1.mpd'], 'dash')
        self.assertEqual(mapping['http://a/1.MPD'], 'dash')
        self.assertEqual(mapping['http://a/x.mpd?token=abc'], 'dash')
        self.assertEqual(mapping['http://a/live.flv'], 'flv')
        self.assertEqual(mapping['http://a/y.flv?x=1'], 'flv')
        self.assertEqual(mapping['http://a/live.m3u8'], 'hls')
        self.assertEqual(mapping['http://a/stream'], 'hls')
        self.assertEqual(mapping['http://a/no_ext'], 'hls')
        db.close()

    def test_migrate_idempotent(self):
        db = migrated_db(self.path)
        insert_source(db, 'http://a/1', status='active', av='video(TS:H.264视频)')
        db.close()
        db2 = migrated_db(self.path)   # 二次迁移：不重复执行、数据保留
        self.assertEqual(db2.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(db2.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        db2.close()

    def test_container_backfill_idempotent(self):
        """连续两次 migrate：container 值不变（幂等）。"""
        db = Database(self.path)
        for stmt in DDL_V1 + DDL_V2:
            db.conn.execute(stmt)
        db.conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('schema_version','2')")
        db.conn.commit()
        now = utcnow()
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " av, score, first_seen, last_seen) VALUES ('http://a/z.mpd','hz','n','CCTV1','',"
            "'active','video(TS:x)',10,?,?)", (now, now))
        db.migrate()
        first = db.query_one("SELECT container FROM sources WHERE url_hash='hz'")['container']
        db.migrate()   # 第二次
        second = db.query_one("SELECT container FROM sources WHERE url_hash='hz'")['container']
        self.assertEqual(first, 'dash')
        self.assertEqual(first, second)
        db.close()

    def test_profile_constants(self):
        self.assertIn('direct', DELIVERABLE_PROFILES)
        self.assertIn('media3-json', DELIVERABLE_PROFILES)
        self.assertNotIn('need-key', DELIVERABLE_PROFILES)
        self.assertIn('need-key', NON_DELIVERABLE_PROFILES)
        self.assertIn('unsupported-drm', NON_DELIVERABLE_PROFILES)

    def test_v12_to_v13_keeps_published_routes_and_resumes_partial_migration(self):
        from unittest.mock import patch
        from app import schema
        from app.delivery import migration_waiting

        db = Database(self.path)
        self.addCleanup(db.close)
        with patch.object(schema, 'SCHEMA_VERSION', 12):
            db.migrate()
        sid = insert_source(db, 'http://a/live.m3u8', status='active', av='video')
        db.execute("UPDATE sources SET quality_tier='qualified', media_verified_at=?, base_score=570", (utcnow(),))
        db.execute("INSERT INTO lineups VALUES ('CCTV1', ?, 0, ?)", (sid, utcnow()))
        before = db.query_one('SELECT * FROM sources')
        db.execute('ALTER TABLE sources ADD COLUMN interlaced INTEGER')
        with patch.object(schema, 'SCHEMA_VERSION', 13):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '13')
        names = ('startup_ms', 'interlaced', 'first_idr_ms', 'av_pts_skew_ms', 'audio_pts_jumps')
        columns = {r['name']: (r['type'], r['notnull'], r['dflt_value'])
                   for r in db.query('PRAGMA table_info(sources)')}
        for name in names:
            self.assertEqual(columns[name], ('INTEGER', 0, None))
        self.assertEqual(db.query_one('SELECT * FROM sources'), {**before, **dict.fromkeys(names)})
        self.assertFalse(migration_waiting(db, ['CCTV1']))
        self.assertEqual(db.query_one('SELECT source_id FROM lineups')['source_id'], sid)
        db.execute('UPDATE sources SET startup_ms=321, interlaced=0')
        db.set_meta('schema_version', 12)
        db.migrate()
        db.migrate()
        self.assertEqual(db.query_one('SELECT startup_ms, interlaced FROM sources'),
                         dict(startup_ms=321, interlaced=0))

    def test_v11_to_v12_migration_indexes_and_idempotence(self):
        """B3：v11 -> v12 幂等迁移，补齐 5 张时间索引并清理冗余 idx_sources_url_key。"""
        from unittest.mock import patch
        from app import schema
        db = Database(self.path)
        with patch.object(schema, 'SCHEMA_VERSION', 11):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '11')
        before_idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('idx_sources_url_key', before_idx)
        self.assertIn('uq_sources_url_key', before_idx)
        sid = insert_source(db, 'http://a/v12.m3u8', status='active', av='video')
        db.execute('INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                   (sid, utcnow()))

        with patch.object(schema, 'SCHEMA_VERSION', 12):
            db.migrate()
            db.migrate()   # 幂等重跑
        self.assertEqual(db.get_meta('schema_version'), '12')
        after_idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        for idx_name in ('idx_checks_ts', 'idx_verif_ts', 'idx_tc_ts',
                         'idx_events_source_ts', 'idx_events_ts', 'uq_sources_url_key'):
            self.assertIn(idx_name, after_idx)
        self.assertNotIn('idx_sources_url_key', after_idx)
        plan = ' '.join(
            str(r['detail']) for r in db.query(
                "EXPLAIN QUERY PLAN SELECT COUNT(*) FROM health_checks WHERE ts >= ?",
                ('2026-01-01T00:00:00Z',)))
        self.assertIn('idx_checks_ts', plan)
        db.close()


class TestSchemaV14Migration(DatabasePathCase):
    def setUp(self):
        super().setUp()
        with patch.object(schema, 'SCHEMA_VERSION', 13):
            self.db = migrated_db(self.path)
        self.addCleanup(self.db.close)

    def test_v14_invalidates_only_flv_and_preserves_manual_status_and_other_routes(self):
        db = self.db
        prefixes = ('reverify_after:', 'verify_fail_streak:', 'slow_retry:')
        affected, untouched = {}, {}
        for i, (path, container, status, flv) in enumerate((
                ('stream', ' FlV ', 'active', True),
                ('x.FLV?sig=demo#live', None, 'flaky', True),
                ('x.flv#live?format=hls', 'hls', 'dead', True),
                ('manual.flv#offline', '', 'blacklisted', True),
                ('offline.flv', 'flv', 'candidate', True),
                ('active.m3u8?next=ignored.flv', 'hls', 'active', False),
                ('active.mpd#ignored.flv', 'dash', 'active', False),
                ('stream.flv.m3u8', 'hls', 'active', False))):
            fields = dict(QUALIFIED_FLV, container=container, fail_streak=2, ok_streak=1,
                          verdict_reason='manual-offline:test' if status == 'blacklisted' else None)
            sid = insert_source(db, 'https://example.invalid/'+path, status=status, av='video', **fields)
            db.execute("INSERT INTO lineups VALUES ('CCTV1',?,?,?)", (sid, i, utcnow()))
            for prefix in prefixes:
                db.set_meta(prefix + str(sid), '1')
            if flv:
                affected[sid] = status
            else:
                untouched[sid] = db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
        with patch.object(schema, 'SCHEMA_VERSION', 14):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '14')
        self.assertEqual([(r['source_id'], r['rank']) for r in db.query('SELECT * FROM lineups ORDER BY rank')],
                         list(zip(untouched, (5, 6, 7))))
        for sid, status in affected.items():
            row = db.query_one('SELECT * FROM sources WHERE id=?', (sid,))
            self.assertEqual(row['status'], 'candidate' if status in ('active', 'flaky') else status)
            self.assertEqual(row['container'], 'flv')
            self.assertIsNone(row['quality_tier'])
            self.assertIsNone(row['media_verified_at'])
            self.assertEqual((row['ok_streak'], row['fail_streak']), (0, 0))
            if status == 'blacklisted':
                self.assertEqual(row['verdict_reason'], 'manual-offline:test')
            for prefix in prefixes:
                self.assertIsNone(db.get_meta(prefix + str(sid)))
        for sid, original in untouched.items():
            self.assertEqual(db.query_one('SELECT * FROM sources WHERE id=?', (sid,)), original)
            for prefix in prefixes:
                self.assertEqual(db.get_meta(prefix + str(sid)), '1')

    def test_v14_rollback_retry_and_pending_publication_guard(self):
        db = self.db
        sid = insert_source(db, 'http://x/test.flv', status='active', av='video', **QUALIFIED_FLV)
        insert_source(db, 'http://x/pending.m3u8', status='active', av='video', quality_tier='pending')
        db.execute("INSERT INTO lineups VALUES ('CCTV1',?,0,?)", (sid, utcnow()))
        db.set_meta(f'reverify_after:{sid}', '1')
        self.assertFalse(migration_waiting(db, ['CCTV1']))
        migrate = schema._apply_ddl_v14

        def interrupt(conn):
            migrate(conn)
            raise RuntimeError('simulated interruption')

        with patch.object(schema, '_apply_ddl_v14', interrupt), self.assertRaisesRegex(RuntimeError, 'interruption'):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '13')
        self.assertEqual(db.get_meta(f'reverify_after:{sid}'), '1')
        self.assertEqual(db.query_one('SELECT source_id FROM lineups')['source_id'], sid)
        self.assertFalse(migration_waiting(db, ['CCTV1']))
        with patch.object(schema, 'SCHEMA_VERSION', 14):
            db.migrate()
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '14')
        self.assertTrue(migration_waiting(db, ['CCTV1']))
        self.assertFalse(collect_deliverable_lines(db, ['CCTV1'], 3))


class TestSchemaV15Migration(DatabasePathCase):
    def setUp(self):
        super().setUp()
        with patch.object(schema, 'SCHEMA_VERSION', 14):
            db = self.db = migrated_db(self.path)
        self.addCleanup(db.close)
        sid = insert_source(db, 'https://example.invalid/media.flv', status='active', av='video',
                            **QUALIFIED_FLV)
        db.execute("INSERT INTO lineups VALUES ('CCTV1',?,0,?)", (sid, utcnow()))
        db.execute("INSERT INTO throughput_checks(source_id,ts,ok,ratio) VALUES (?,?,1,.3)", (sid, utcnow()))
        self.old_source = db.query_one('SELECT * FROM sources')
        self.old_line = db.query_one('SELECT * FROM lineups')
        self.old_check = db.query_one('SELECT * FROM throughput_checks')

    def test_reentry_from_partial_upgrade_keeps_old_samples_and_active_line(self):
        db = self.db
        db.execute("ALTER TABLE throughput_checks ADD COLUMN ttfb_ms INTEGER")
        db.migrate()
        db.migrate()
        self.assertEqual(db.get_meta('schema_version'), '15')
        columns = {r['name']: (r['type'], r['notnull'], r['dflt_value'])
                   for r in db.query("PRAGMA table_info(throughput_checks)")}
        fields = dict(ttfb_ms='INTEGER', transfer_ms='INTEGER', playlist_ms='INTEGER', dual_ratio='REAL')
        for name, datatype in fields.items():
            self.assertEqual(columns[name], (datatype, 0, None))
        self.assertEqual(db.query('SELECT * FROM throughput_checks'), [{**self.old_check, **dict.fromkeys(fields)}])
        self.assertEqual(db.query('SELECT * FROM sources'), [self.old_source])
        self.assertEqual(db.query('SELECT * FROM lineups'), [self.old_line])
        db.execute('UPDATE throughput_checks SET transfer_ms=123')
        db.set_meta('schema_version', 14)
        db.migrate()
        self.assertEqual(db.query_one('SELECT transfer_ms FROM throughput_checks')['transfer_ms'], 123)

    def test_interrupted_ddl_rolls_back_all_columns_and_version_then_retries(self):
        migrate = schema._apply_ddl_v15

        def interrupt(conn):
            migrate(conn)
            raise RuntimeError('simulated interruption')

        with patch.object(schema, '_apply_ddl_v15', interrupt), self.assertRaisesRegex(RuntimeError, 'interruption'):
            self.db.migrate()
        self.assertEqual(self.db.get_meta('schema_version'), '14')
        self.assertEqual(self.db.query('SELECT * FROM throughput_checks'), [self.old_check])
        self.db.migrate()
        self.assertEqual(self.db.get_meta('schema_version'), '15')
        self.assertEqual(self.db.query('SELECT * FROM lineups'), [self.old_line])
        with patch.object(schema, 'SCHEMA_VERSION', 14), self.assertRaisesRegex(RuntimeError, '拒绝降级'):
            self.db.migrate()


class TestStatusView(ServerCase):
    def setUp(self):
        super().setUp()
        self.cfg.channels['channels'] = ['CCTV1', 'CCTV2']

    def test_source_counts_explicit_enumeration(self):
        status_source(self.db, 'http://x/a', status='unsupported')
        status_source(self.db, 'http://x/b', status='drm')
        status_source(self.db, 'http://x/c', status='weird-unknown')   # 归 other
        p = StatusProvider(self.cfg, self.db, None)
        counts = p._source_counts()
        for k in ('unsupported', 'drm', 'blacklisted', 'other'):
            self.assertIn(k, counts)
        self.assertEqual(counts['unsupported'], 1)
        self.assertEqual(counts['drm'], 1)
        self.assertEqual(counts['other'], 1)
        # 键集与 STATUS_KEYS 对齐
        for k in STATUS_KEYS:
            self.assertIn(k, counts)

    def test_api_status_exposes_unsupported_and_drm(self):
        p = StatusProvider(self.cfg, self.db, None)
        snap = p.api_status()
        self.assertIn('unsupported', snap['sources'])
        self.assertIn('drm', snap['sources'])
        self.assertIn('data_invariant', snap)

    def test_url_key_rebuild统计暴露(self):
        """ARCH P1-6：重建统计从 ensure_url_keys_fresh 落到 meta，/api/status 可见。"""
        import json
        from app import schema
        p = StatusProvider(self.cfg, self.db, None)
        self.assertIsNone(p.api_status()['url_key_rebuild'])   # 从未重建
        stats = schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        self.assertIsNotNone(stats)
        raw = json.loads(self.db.get_meta(schema.URL_KEY_REBUILD_STATS_META))
        for k in ('at', 'recomputed', 'unchanged', 'collisions'):
            self.assertIn(k, raw)
        self.assertEqual(raw['recomputed'], stats['recomputed'])
        seen = p.api_status()['url_key_rebuild']
        self.assertEqual(seen['unchanged'], stats['unchanged'])
        self.assertEqual(seen['collisions'], stats['collisions'])
        # 幂等：指纹不变 -> 零操作，统计锚点保持上一次值
        self.assertIsNone(schema.ensure_url_keys_fresh(self.db, self.cfg.settings))
        self.assertEqual(p.api_status()['url_key_rebuild']['recomputed'],
                         stats['recomputed'])

    def test_coverage_filters_non_deliverable_profile(self):
        """只有 need-key 线路的频道 coverage 线路数为 0（不呈现假绿，AC-3.5）。"""
        status_source(self.db, 'http://x/nk', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile='need-key', explicit_profile=True)
        status_source(self.db, 'http://x/ok', key='CCTV2', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True)
        p = StatusProvider(self.cfg, self.db, None)
        cov = p._coverage()
        by = {c['name']: c for c in cov['channels']}
        self.assertEqual(by['CCTV1']['lines'], 0)     # need-key 不算有效线路
        self.assertEqual(by['CCTV2']['lines'], 1)

    def test_data_invariant_flags_null_profile(self):
        status_source(self.db, 'http://x/null', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile=None, explicit_profile=True)
        p = StatusProvider(self.cfg, self.db, None)
        snap = p.snapshot()
        self.assertGreaterEqual(snap['data_invariant']['active_video_profile_null'], 1)
        page = p.render_html()
        self.assertIn('数据不变量告警', page)
        # 分布表行数 >= 6（含 unsupported/drm）
        self.assertGreaterEqual(page.count('<tr><td>'), 6)

    def test_data_invariant_flags_direct_with_drm_facts(self):
        """新增不变量：active+video+direct 但持有 DRM/非明文加密 -> 计数命中并告警。

        规范 direct（明文/aes128/空 drm）不得误报；非 active / 非 video 不计入。
        """
        # 命中：direct + drm 非空
        status_source(self.db, 'http://x/d1', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      drm='clearkey')
        # 命中：direct + encryption 非明文（drm 缺失）
        status_source(self.db, 'http://x/d2', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      encryption='cenc')
        # 命中：空白/大小写归一后仍命中
        status_source(self.db, 'http://x/d3', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile=' DIRECT ', explicit_profile=True,
                      encryption=' SAMPLE-AES ')
        # 不误报：明文 / aes128 / 空白归一 / 空 drm
        status_source(self.db, 'http://x/ok1', key='CCTV2', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True)
        status_source(self.db, 'http://x/ok2', key='CCTV2', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      encryption='aes128', drm='')
        status_source(self.db, 'http://x/ok3', key='CCTV2', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      encryption=' AES128 ', drm='   ')
        # 不计入：非 active / 非 video
        status_source(self.db, 'http://x/no1', key='CCTV1', status='drm',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      drm='clearkey')
        status_source(self.db, 'http://x/no2', key='CCTV1', status='active',
                      av='audio-only', profile='direct', explicit_profile=True, drm='clearkey')
        p = StatusProvider(self.cfg, self.db, None)
        inv = p.snapshot()['data_invariant']
        self.assertEqual(inv['active_video_direct_with_drm'], 3)
        self.assertEqual(inv['active_video_profile_null'], 0)
        self.assertIn('但持有 DRM', p.render_html())

    def test_data_invariant_direct_with_drm_zero_no_warn(self):
        """规范 direct 源：新不变量计数为 0（不误报）。"""
        status_source(self.db, 'http://x/plain', key='CCTV1', status='active',
                      av='video(TS:H.264视频)', profile='direct', explicit_profile=True,
                      encryption='', drm='')
        p = StatusProvider(self.cfg, self.db, None)
        self.assertEqual(p.snapshot()['data_invariant']['active_video_direct_with_drm'], 0)

    def test_html_includes_collision_orphans_and_mobile_dark_styles(self):
        status_source(self.db, 'sample', status='collision-orphan')
        page = StatusProvider(self.cfg, self.db).render_html()
        self.assertIn('collision-orphan</td><td class="num">1</td>', page)
        self.assertIn('name="viewport"', page)
        self.assertIn('@media (prefers-color-scheme: dark)', page)

    def test_html_has_status_rows(self):
        p = StatusProvider(self.cfg, self.db, None)
        page = p.render_html()
        for token in ('unsupported', 'drm', 'blacklisted', 'other'):
            self.assertIn(token, page)

    def test_source_origins_uses_sql_group_by(self):
        """P1：source_origins 聚合在 SQLite 侧 GROUP BY，不做全表 Python 扫描。"""
        sid = status_source(self.db, 'http://x/o1', status='active', av='video')
        self.db.execute(
            "INSERT INTO source_origins(source_id, origin, first_seen, last_seen) "
            "VALUES (?,'jsdelivr:a/b@main',?,?)", (sid, utcnow(), utcnow()))
        p = StatusProvider(self.cfg, self.db, None)
        sqls = []
        orig = self.db.query

        def capture(sql, params=()):
            sqls.append(sql)
            return orig(sql, params)

        self.db.query = capture
        cov = p._coverage()
        self.assertEqual([r['origin'] for r in cov['repositories']], ['jsdelivr:a/b@main'])
        self.assertEqual(cov['repositories'][0]['total'], 1)
        self.assertTrue(any('GROUP BY origin' in s and 'source_origins' in s for s in sqls))

    def test_healthz_probe_rate_24h_cached_30s(self):
        """P1：/healthz 的 24h 探活率复用 30s 缓存，到期后刷新。"""
        from unittest.mock import patch
        sid = status_source(self.db, 'http://x/hz', status='active', av='video')
        self.db.execute('INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                        (sid, utcnow()))
        p = StatusProvider(self.cfg, self.db, None)
        hits = []
        orig = self.db.query_one

        def spy(sql, params=()):
            if 'FROM health_checks' in sql:
                hits.append(sql)
            return orig(sql, params)

        self.db.query_one = spy
        clock = [1000.0]
        with patch('app.status.time.monotonic', side_effect=lambda: clock[0]):
            self.assertEqual(p.healthz()[1]['probe_alive_rate'], 1.0)
            self.assertEqual(p.healthz()[1]['probe_alive_rate'], 1.0)
            self.assertEqual(len(hits), 1)
            clock[0] += 31.0
            self.assertEqual(p.healthz()[1]['probe_alive_rate'], 1.0)
            self.assertEqual(len(hits), 2)

    def test_api_status_counts_active_target_dual_sources_and_live_cooldowns(self):
        for i, (key, status) in enumerate((('CCTV1', 'active'), ('CCTV2', 'active'),
                                           ('CCTV1', 'dead'), ('old', 'active'))):
            sid = status_source(self.db, f'http://x/{i}', key=key, status=status, av='video')
            self.db.execute("UPDATE sources SET quality_tier='dual' WHERE id=?", (sid,))
        status_source(self.db, 'http://x/other', key='CCTV1', status='active', av='video')
        self.assertEqual(StatusProvider(self.cfg, self.db).api_status()['range_cooldown_sites'], 0)
        probe = RangeProbe()
        provider = StatusProvider(self.cfg, self.db, range_probe=probe)
        with patch('app.range_probe.time.monotonic', return_value=1):
            probe.cooldown('a' * 64, None, 'http_403')
            snap = provider.api_status()
        self.assertEqual(snap['dual_sources'], 2)
        self.assertEqual(snap['range_cooldown_sites'], 1)
        with patch('app.range_probe.time.monotonic', return_value=3601):
            self.assertEqual(provider.api_status()['range_cooldown_sites'], 0)

    def test_api_status_exposes_pending_reverify_and_slow_routes(self):
        """P1：/api/status 暴露待复验数与慢线路数。"""
        s1 = status_source(self.db, 'http://x/pr1', key='CCTV1', status='active', av='video')
        s2 = status_source(self.db, 'http://x/pr2', key='CCTV2', status='active', av='video')
        self.db.execute('UPDATE sources SET media_verified_at=NULL WHERE id=?', (s1,))
        self.db.execute(
            "UPDATE sources SET media_verified_at=?, quality_tier='slow' WHERE id=?",
            (utcnow(), s2))
        snap = StatusProvider(self.cfg, self.db, None).api_status()
        self.assertEqual(snap['pending_reverify_count'], 1)
        self.assertEqual(snap['slow_routes_count'], 1)

    def test_successful_full_verify_clears_only_older_subset_circuits(self):
        class FakeSched:
            history = []

        provider = StatusProvider(self.cfg, self.db, FakeSched())

        def task(name, circuit, ok=True, timeout=False):
            stats = dict(circuit_open=circuit, timeout=timeout)
            provider.scheduler.history.append(dict(task=name, ok=ok, stats=stats))
            return provider._operator_faults({})['circuit_open']

        task('probe', True)
        task('reverify', True)
        task('recovery', True)
        self.assertEqual(task('verify', False, ok=False), ['probe', 'recovery', 'reverify'])
        self.assertEqual(task('verify', False, timeout=True), ['probe', 'recovery', 'reverify'])
        self.assertEqual(task('verify', True), ['probe', 'recovery', 'reverify', 'verify'])
        self.assertEqual(task('verify', False), ['probe'])
        self.assertEqual(task('recovery', True), ['probe', 'recovery'])

    def test_html_fault_banners_only_when_faults_exist_and_no_js(self):
        """P1：无故障时不显示告警横幅；有故障时输出纯 HTML 横幅（零 JS、无冻结图）。"""
        import json
        from app import schema
        p = StatusProvider(self.cfg, self.db, None)
        # 无故障态：全部告警字段均为假/空/0，HTML 不渲染任何告警卡片
        clean_snap = p.snapshot()
        self.assertEqual(clean_snap['faults'], {
            'migration_waiting': False,
            'circuit_open': [],
            'schema_unsupported': 0,
            'url_key_collisions': 0,
            'stale_repos': 0,
        })
        clean_html = p.render_html()
        self.assertNotIn('card alert', clean_html)
        self.assertNotIn('<script', clean_html.lower())

        # 构造 5 类运维故障
        sid = status_source(self.db, 'http://x/mw', key='CCTV1', status='active', av='video')
        self.db.execute("UPDATE sources SET quality_tier='pending' WHERE id=?", (sid,))
        self.db.execute(
            "INSERT INTO hub_notices(reported_at, code, detail) VALUES (?,'schema_unsupported','v3')",
            (utcnow(),))
        self.db.set_meta(schema.URL_KEY_REBUILD_STATS_META,
                         json.dumps({'at': utcnow(), 'recomputed': 1, 'unchanged': 0, 'collisions': 2}))
        self.db.execute(
            "INSERT INTO repos(repo, branch, path, channel, enabled, last_fetch, last_ok, note)"
            " VALUES ('stale/repo','main','live.m3u','jsdelivr',1,'2020-01-01T00:00:00Z',"
            "'2020-01-01T00:00:00Z','')")

        class FakeSched:
            last_tick_time = None
            running = {}
            history = [{'task': 'probe', 'ts': utcnow(), 'ok': True, 'detail': '熔断',
                        'stats': {'circuit_open': True}}]

        p2 = StatusProvider(self.cfg, self.db, FakeSched())
        faults = p2.snapshot()['faults']
        self.assertTrue(faults['migration_waiting'])
        self.assertEqual(faults['circuit_open'], ['probe'])
        p2.scheduler.history.append({'task': 'recovery', 'stats': {'circuit_open': True}})
        self.assertEqual(p2.snapshot()['faults']['circuit_open'], ['probe', 'recovery'])
        p2.scheduler.history.append({'task': 'recovery', 'stats': {'circuit_open': False}})
        self.assertEqual(p2.snapshot()['faults']['circuit_open'], ['probe'])
        self.assertEqual(faults['schema_unsupported'], 1)
        self.assertEqual(faults['url_key_collisions'], 2)
        self.assertEqual(faults['stale_repos'], 1)
        html_out = p2.render_html()
        self.assertIn('card alert', html_out)
        self.assertIn('最近任务触发熔断', html_out)
        self.assertIn('schema_unsupported', html_out)
        self.assertIn('url_key 重建发生撞键', html_out)
        self.assertIn('超 7 天未成功拉取', html_out)
        self.assertNotIn('<script', html_out.lower())
        self.assertNotIn('freeze_seconds', html_out)


class TestCleanupKeepsUnsupported(ServerCase):

    def test_cleanup_does_not_reclaim_unsupported(self):
        """AC-2.3：unsupported 源不被任何删除路径回收（即使 last_seen 陈旧）。"""
        old = '2020-01-01T00:00:00Z'
        status_source(self.db, 'rtmp://x/old', status='unsupported', last_seen=old)
        status_source(self.db, 'http://x/dead-old', status='dead', last_seen=old)
        self.db.cleanup(retention_days=90, dead_retention_days=30, orphan_retention_days=30)
        urls = {r['url'] for r in self.db.query('SELECT url FROM sources')}
        self.assertIn('rtmp://x/old', urls)              # unsupported 保留
        self.assertNotIn('http://x/dead-old', urls)      # dead 过期被回收


class TestMigrationWindow(unittest.TestCase):
    def setUp(self):
        self.cfg = make_config()
        self.addCleanup(self.cfg._offline_temporary_root.cleanup)
        self.db = Database(self.cfg.db_path)
        self.addCleanup(self.db.close)
        with patch.object(schema, 'SCHEMA_VERSION', 10):
            self.db.migrate(self.cfg.settings)
        self.assertEqual(self.db.get_meta('schema_version'), '10')
        self.assertFalse(schema._column_exists(self.db.conn, 'sources', 'quality_tier'))
        self.keys = ('CCTV1', 'CCTV2', '无线新闻')
        now = utcnow()
        for index, key in enumerate(self.keys):
            for rank in range(3):
                url = f'https://fixture.invalid/{index}/{rank}.m3u8'
                digest = urlkey.url_hash(url)
                sid = self.db.execute("""
                    INSERT INTO sources(url,url_hash,url_key,channel_key,channel_name,status,
                                        av,profile,container,score,first_seen,last_seen)
                    VALUES (?,?,?,?,?,'active','video','direct','hls',?,?,?)""",
                    (url, digest, digest, key, key, 900-index*300-rank, now, now)).lastrowid
                self.db.execute('INSERT INTO lineups VALUES (?,?,?,?)', (key, sid, rank, now))
        self.before = self.lineups()

    def lineups(self):
        return self.db.query('SELECT * FROM lineups ORDER BY source_id')

    def test_main_startup_does_not_publish_empty_refresh_before_first_tick(self):
        folder = Path(self.cfg.output_dir)
        folder.mkdir(parents=True, exist_ok=True)
        products = [folder / name for name in ('live.m3u', 'live.media3.json')]
        for path in products:
            path.write_bytes(b'previous')
            os.utime(path, (1234567890, 1234567890))
        self.addCleanup(setattr, threading, 'excepthook', threading.excepthook)
        ran = []

        def first_tick(scheduler):
            self.addCleanup(scheduler.db.close)
            self.assertEqual(self.db.get_meta('schema_version'), str(schema.SCHEMA_VERSION))
            self.assertEqual(Hub(self.cfg, self.db)._seq_and_generated_at()[0], 1234567890)
            self.assertTrue(all(p.read_bytes() == b'previous' for p in products))
            hub = Hub(self.cfg, self.db)
            code, headers, body = hub.subscription_response('hls-ts', if_none_match='*')
            self.assertEqual((code, headers.get('Retry-After')), (503, '60'))
            self.assertNotIn('ETag', headers)
            self.assertNotIn(b'://', body)
            self.assertIn('error', json.loads(body))
            scheduler.health.rebuild_lineups()
            self.assertEqual(self.lineups(), self.before)
            cfg = scheduler.cfg
            cfg.settings['active_reverify_per_round'] = 1
            cfg.settings['limits']['verify_batch'] = 2
            picked = scheduler.verifier._active_reverify()
            self.assertEqual({r['id'] for r in picked[:3]}, {1, 4, 7})
            self.assertEqual(len(picked), 3)
            cfg.settings['limits']['verify_batch'] = 6
            picked = scheduler.verifier._active_reverify()
            self.assertEqual({r['id'] for r in picked[3:6]}, {2, 5, 8})
            ok = dict(HD_MEDIA, alive=True, av='video', container='hls')
            with (patch.object(cfg, 'reload'), patch.object(scheduler.discovery, 'run'),
                  patch('app.verifier.probe', return_value=ok),
                  patch.object(scheduler.health, 'probe_alive', return_value=(True, 1, ''))):
                scheduler.tick()
            self.assertTrue(all(item['ok'] for item in scheduler.history))
            ran.extend(item['task'] for item in scheduler.history)
            code, headers, body = hub.subscription_response('hls-ts')
            self.assertEqual(code, 200)
            self.assertGreater(int(headers['X-Hub-Seq']), 1234567890)
            channels = {c['channel_id']: c['routes'] for c in json.loads(body)['channels']}
            for key in self.keys:
                self.assertEqual(len(channels[key]), 2)
                self.assertEqual(channels[key][0]['media']['label'], '1080p')
            self.assertEqual(len(json.loads(products[1].read_bytes())['channels']), 3)

        with (patch.object(main, 'ROOT', self.cfg.root), patch.object(main, 'setup_logging'),
              patch.object(main, 'HttpServer') as http, patch.object(main.signal, 'signal'),
              patch.object(Scheduler, 'start', first_tick), patch.object(Scheduler, 'join')):
            self.assertEqual(main.main([]), 0)
            provider = http.call_args.args[1]
            self.assertIs(provider.range_probe, provider.scheduler.net.range_probe)
        self.assertEqual(ran, ['verify', 'rebuild', 'probe', 'discovery'])

    def test_no_artifacts_and_partial_channel_recovery(self):
        self.db.migrate()
        hub = Hub(self.cfg, self.db)
        OutputBuilder(self.cfg, self.db).build()
        self.assertEqual(hub._seq_and_generated_at()[0], 0)
        self.assertEqual(hub.subscription_response('hls-ts')[0], 503)
        self.db.execute("UPDATE sources SET quality_tier='qualified',container='flv' WHERE id=1")
        self.assertEqual(hub.subscription_response('hls-ts')[0], 503)
        self.db.execute("UPDATE sources SET container='hls' WHERE id=1")
        self.db.execute("UPDATE sources SET status='candidate' WHERE channel_key='CCTV2'")
        HealthMonitor(self.cfg, self.db, None).rebuild_lineups()
        self.assertEqual([r['source_id'] for r in self.lineups()], [1, 7, 8, 9])
        self.assertEqual(hub.subscription_response('hls-ts')[0], 200)

    def test_non_video_pending_does_not_block_cached_or_fresh_subscription(self):
        self.db.migrate()
        self.db.execute("UPDATE sources SET av='audio-only',quality_tier='rejected'")
        hub = Hub(self.cfg, self.db)
        self.assertEqual(hub.subscription_response('hls-ts')[0], 200)
        self.db.execute("UPDATE sources SET quality_tier='pending' WHERE id=1")
        for reader in (hub, Hub(self.cfg, self.db)):
            self.assertEqual(reader.subscription_response('hls-ts')[0], 200)
        self.db.execute("UPDATE sources SET av='video' WHERE id=1")
        self.assertEqual(hub.subscription_response('hls-ts')[0], 503)

    def test_empty_cold_start_still_serves_200(self):
        self.db.execute("UPDATE sources SET status='candidate'")
        self.db.migrate()
        self.assertEqual(Hub(self.cfg, self.db).subscription_response('hls-ts')[0], 200)

    def test_seeds_and_removed_channels_cannot_hold_migration_open_after_rejection(self):
        targets = self.cfg.channels['channels'] = ['CCTV1']
        self.cfg.settings['active_reverify_per_round'] = 1
        self.cfg.settings['limits']['verify_batch'] = 2
        self.db.execute("UPDATE sources SET status='candidate' WHERE id IN (2,3)")
        for sid, status in enumerate(('active', 'flaky', 'dead'), 4):
            self.db.execute("UPDATE sources SET channel_key='',origin='seed',status=? WHERE id=?",
                            (status, sid))
        self.db.execute("UPDATE sources SET channel_key='J2',score=999 WHERE id >= 7")
        self.db.execute('UPDATE lineups SET channel_key=(SELECT channel_key FROM sources WHERE id=source_id)')
        self.db.migrate()
        self.assertEqual(self.db.get_meta('schema_version'), str(schema.SCHEMA_VERSION))
        self.assertEqual(self.db.query("SELECT status,quality_tier,media_verified_at FROM sources WHERE channel_key=''"),
                         [dict(status='candidate', quality_tier='unverified', media_verified_at=None)] * 3)
        self.assertFalse(self.db.query('SELECT 1 FROM lineups WHERE source_id BETWEEN 4 AND 6'))
        verifier = Verifier(self.cfg, self.db, None)
        hub = Hub(self.cfg, self.db)
        self.assertEqual(pending_channels(self.db, targets), {'CCTV1'})
        self.assertEqual(hub.subscription_response('hls-ts')[0], 503)
        first, = verifier._active_reverify()
        self.assertEqual(first['id'], 1)
        rejected = dict(HD_MEDIA, alive=True, av='video', has_audio=False)
        self.assertEqual(verifier.record(first, rejected, 1), 'abnormal')
        self.assertEqual(pending_channels(self.db), {'J2'})
        self.assertEqual(pending_channels(self.db, targets), set())
        self.assertFalse(migration_waiting(self.db, targets))
        self.assertEqual(hub.subscription_response('hls-ts')[0], 200)
        self.assertTrue(OutputBuilder(self.cfg, self.db).build()['files'])
        self.assertEqual(verifier._active_reverify(), [])
        self.db.execute("UPDATE sources SET status='active',quality_tier='qualified' WHERE id IN (2,3)")
        self.assertEqual([r['id'] for r in verifier._active_reverify()], [2])

    def test_existing_v11_scopes_pending_and_delivery_to_nonempty_targets(self):
        self.db.migrate()
        self.db.execute("UPDATE sources SET channel_key='' WHERE id=1")
        self.db.execute("UPDATE lineups SET channel_key='' WHERE source_id=1")
        self.assertEqual(pending_channels(self.db), set(self.keys))
        self.db.execute("UPDATE sources SET quality_tier='qualified'")
        verifier = Verifier(self.cfg, self.db, None)
        for targets in ([], set(), [''], ['CCTV2', '']):
            with self.subTest(targets=targets):
                self.cfg.channels['channels'] = targets
                expected = {'CCTV2'} if 'CCTV2' in targets else set()
                self.assertEqual({r['channel_key'] for r in active_routes(self.db, targets)}, expected)
                self.assertEqual(set(collect_deliverable_lines(self.db, targets, 3)), expected)
                self.assertEqual({i['name'] for i in OutputBuilder(self.cfg, self.db)._collect_items()}, expected)
                self.assertEqual(set(Hub(self.cfg, self.db).channel_ids()), expected)
                self.assertEqual({r['channel_key'] for r in verifier._active_reverify()}, expected)
        self.db.execute("UPDATE sources SET quality_tier='pending'")
        self.assertEqual(pending_channels(self.db, []), set())
        self.assertEqual(pending_channels(self.db, set()), set())
        self.assertFalse(migration_waiting(self.db, ['']))

    def test_retired_channels_stay_in_history_only(self):
        self.db.migrate()
        self.db.execute("UPDATE sources SET quality_tier='qualified'")
        self.db.execute("UPDATE sources SET channel_key='东方财经' WHERE id BETWEEN 4 AND 6")
        self.db.execute("UPDATE sources SET channel_key='星影台' WHERE id >= 7")
        self.db.execute('UPDATE lineups SET channel_key=(SELECT channel_key FROM sources WHERE id=source_id)')
        history = self.lineups()[3:]
        self.db.execute("UPDATE sources SET profile=NULL WHERE id=5")
        self.db.execute("UPDATE sources SET drm='clearkey' WHERE id=6")
        self.db.execute("UPDATE sources SET status='blacklisted' WHERE id=7")
        self.db.execute("UPDATE sources SET status='drm' WHERE id=8")
        self.db.execute("UPDATE sources SET quality_tier='pending' WHERE id=9")

        health = HealthMonitor(self.cfg, self.db, None)
        health.rebuild_lineups()
        self.assertEqual(self.lineups()[3:], history)
        builder = OutputBuilder(self.cfg, self.db)
        self.assertEqual([i['name'] for i in builder._collect_items()], ['CCTV1'])
        self.assertEqual([i['key'] for i in builder._collect_media3_items()], ['CCTV1'])
        code, _, body = Hub(self.cfg, self.db).subscription_response('hls-ts')
        self.assertEqual(code, 200)
        channels = json.loads(body)['channels']
        self.assertEqual([c['channel_id'] for c in channels], self.cfg.channels['channels'])
        self.assertEqual([c['channel_id'] for c in channels if c['coverage'] != 'missing'], ['CCTV1'])
        status = StatusProvider(self.cfg, self.db, None)
        self.assertEqual(status._coverage()['total'], 76)
        self.assertEqual(status._pending_reverify_count(), 3)
        self.assertEqual(status._data_invariant(), {
            'active_video_profile_null': 0, 'active_video_direct_with_drm': 0})
        self.assertEqual([r['id'] for r in health._probe_targets(('active',), 1)], [1, 2, 3])
        verifier = Verifier(self.cfg, self.db, None)
        self.assertEqual(verifier._select_blacklist_recheck(1), [])
        self.assertEqual(verifier.reevaluate_drm_pool(), {'scanned': 0, 'promoted': 0})
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS n FROM sources')['n'], 9)

    def test_removed_primaries_do_not_expand_quota_or_reorder_startup_tasks(self):
        self.cfg.channels['channels'] = ['CCTV1']
        self.cfg.settings['active_reverify_per_round'] = 1
        self.cfg.settings['limits']['verify_batch'] = 1
        scheduler = Scheduler(self.cfg.root, cfg=self.cfg)
        self.addCleanup(scheduler.db.close)
        self.assertEqual([r['id'] for r in scheduler.verifier._active_reverify()], [1])
        self.db.execute("UPDATE sources SET status='candidate' WHERE channel_key='CCTV1'")
        with patch.object(self.cfg, 'reload'), patch.object(scheduler, '_run_task', return_value=False) as run:
            scheduler.tick()
        self.assertEqual([call.args[0] for call in run.call_args_list[:2]], ['probe', 'verify'])

    def test_unranked_sources_also_rotate_by_channel(self):
        self.db.migrate()
        self.db.execute("UPDATE sources SET quality_tier='qualified'")
        self.db.execute('DELETE FROM lineups')
        self.cfg.settings['active_reverify_per_round'] = 3
        picked = Verifier(self.cfg, self.db, None)._active_reverify()
        self.assertEqual({r['channel_key'] for r in picked}, set(self.keys))


class TestHealthzHeartbeat(ConfigCase):
    """P1-E：healthz 暴露调度心跳，超龄 503（healthcheck 升级判定依据）。"""

    def setUp(self):
        super().setUp()
        self.s = Scheduler(self.tmp)
        self.addCleanup(self.s.db.close)

    def test_healthz_ok_with_fresh_heartbeat(self):
        self.s.last_tick_time = time.monotonic()
        p = StatusProvider(self.s.cfg, self.s.db, self.s)
        code, data = p.healthz()
        self.assertEqual(code, 200)
        self.assertEqual(data['status'], 'ok')
        self.assertTrue(data['scheduler_alive'])
        self.assertIn('probe_alive_rate', data)
        self.assertIn('active_sources', data)
        self.assertIn('last_tick_age_s', data)

    def test_healthz_503_when_heartbeat_stale(self):
        self.s.last_tick_time = time.monotonic() - 999999    # 远超 5 x probe 周期
        p = StatusProvider(self.s.cfg, self.s.db, self.s)
        code, data = p.healthz()
        self.assertEqual(code, 503)
        self.assertEqual(data['status'], 'degraded')
        self.assertFalse(data['scheduler_alive'])

    def test_healthz_without_scheduler_not_false_alarm(self):
        p = StatusProvider(self.s.cfg, self.s.db, None)
        code, data = p.healthz()
        self.assertEqual(code, 200)
        self.assertIsNone(data['scheduler_alive'])


class TestStatusPage(ServerCase):
    """P1-G：/api/status 覆盖矩阵 + /status 预渲染 HTML + 任务历史。"""

    def setUp(self):
        super().setUp()
        self.cfg.channels['channels'] = ['CCTV1', 'CCTV2', 'CCTV3']
        self.cfg.channels['channel_groups'] = {'CCTV1': '央视'}

    def _seed(self):
        insert_source(self.db, 'http://x/s1', key='CCTV1', status='active', av='video(TS)', score=50)
        insert_source(self.db, 'http://x/s2', key='CCTV1', status='active', av='video(TS)', score=40)
        insert_source(self.db, 'http://x/s3', key='CCTV2', status='active', av='video(TS)', score=30)
        insert_source(self.db, 'http://x/s4', key='CCTV3', status='candidate')

    def test_api_status_coverage_matrix(self):
        self._seed()
        p = StatusProvider(self.cfg, self.db, None)
        api = p.api_status()
        cov = api['coverage']
        self.assertEqual(cov['total'], 3)
        self.assertEqual(cov['ok'], 1)          # CCTV1 双线路
        self.assertEqual(cov['partial'], 1)     # CCTV2 单线路
        self.assertEqual(cov['missing'], 1)     # CCTV3 缺失
        by_name = {c['name']: c for c in cov['channels']}
        self.assertEqual(by_name['CCTV1']['lines'], 2)
        self.assertEqual(by_name['CCTV1']['color'], 'ok')
        self.assertEqual(by_name['CCTV2']['color'], 'warn')
        self.assertEqual(by_name['CCTV3']['color'], 'bad')
        self.assertEqual(by_name['CCTV1']['group'], '央视')
        self.assertEqual(api['sources']['active'], 3)
        self.assertEqual(api['sources']['candidate'], 1)
        self.assertEqual(api['version'], __version__)

    def test_api_status_recent_tasks_from_scheduler_history(self):
        self._seed()
        s = Scheduler(self.tmp)
        try:
            s.history.append({'task': 'probe', 'ts': utcnow(), 'ok': True, 'detail': '完成'})
            p = StatusProvider(s.cfg, s.db, s)
            api = p.api_status()
            self.assertEqual(api['recent_tasks'][0]['task'], 'probe')
        finally:
            s.db.close()

    def test_render_html_contains_channels(self):
        self._seed()
        p = StatusProvider(self.cfg, self.db, None)
        page = p.render_html()
        for token in ('CCTV1', 'CCTV2', 'CCTV3', '<table', 'iptv-nas', __version__):
            self.assertIn(token, page)

    def test_scheduler_records_task_history(self):
        self._seed()
        s = Scheduler(self.tmp)
        try:
            # 替换业务组件避免触网（与 P0 测试同手法）
            class FakeComp(object):
                def run(self):
                    return {}

                def build(self):
                    return {}

                def rebuild_lineups(self):
                    pass
            s.health, s.verifier = FakeComp(), FakeComp()
            s.discovery, s.builder = FakeComp(), FakeComp()
            s.last_run = {t: 0.0 for t in s.running}
            s.tick()
            tasks = [h['task'] for h in s.history]
            for t in ('probe', 'verify', 'discovery', 'rebuild'):
                self.assertIn(t, tasks)
            self.assertTrue(all(h['ok'] for h in s.history))
            self.assertIsNotNone(s.last_tick_time)   # P1-E 心跳被刷新
        finally:
            s.db.close()


if __name__ == '__main__':
    unittest.main()
