# -*- coding: utf-8 -*-
"""url_key 时效签名归一化单测（AC-N1 ~ AC-N11，全部离线）。

覆盖：
- resolve_signed_params / strip_signed_params / url_key 纯函数边界（AC-N1/N2/N3）；
- DDL_V5 迁移：列 23->26、回填零改键、唯一索引、幂等可重入（AC-N5/N6/N7/N8）；
- 碰撞消解：幸存者优先 active、非破坏性保留（collision-orphan）（AC-N4）；
- ingest：签名轮换去重 + 刷新 url/last_seen 且保留 last_verified（AC-N10/N11）；
- verifier 签名判定改走单一事实来源（含 host 作用域）；
- 干跑工具 tools/migrate_v5_dryrun 只读且能报告碰撞组。
"""
import hashlib
import os
import shutil
import sys
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import schema, urlkey
from app.config import Config
from app.db import Database, utcnow
from app.discovery import SourceDiscovery
from app.schema import COLLISION_ORPHAN_STATUS, DDL_V1, DDL_V2, DDL_V3, DDL_V4, SCHEMA_VERSION
from app.verifier import Verifier, _is_signed_url
from offline_fixtures import DatabasePathCase, make_config, make_root, migrated_db
from tools.migrate_v5_dryrun import dry_run


# 全局名单（与 config/settings.json 中 signed_url_params 一致）
GLOBAL = ['expires', 'expire', 'expires_at', 'token', 'securitykey',
          'sign', 'signature', 'msisdn']
SETTINGS = {
    'signed_url_params': GLOBAL,
    'signed_url_params_by_host': {
        'edgeware.tvb.com': ['sig', 'ts', 'c', 'ext_start_limit', 'int_start_limit'],
    },
}

# HANDOFF §5.2 的真实形态：TVB MPD 源，签名 24h 固定周期轮换（ts = 清单生成 + 86400s）
TVB_A = ('http://edgeware.tvb.com/index.mpd?sig=aaaa1111&ext_start_limit='
         '&int_start_limit=&ts=1700000000&c=')
TVB_B = ('http://edgeware.tvb.com/index.mpd?sig=bbbb2222&ext_start_limit='
         '&int_start_limit=&ts=1700086400&c=')
# 翡翠台最优线路：静态访问 key（非时效签名，必须不剥离）
KEY_URL = 'http://120.196.235.42:9901/tsfile/live/1006_1.m3u8?key=fixture-auth-eec577e289ee'


def make_v4(db):
    """把空库手工构造成 v4（执行 V1~V4 DDL，不执行 V5）。"""
    for stmt in DDL_V1 + DDL_V2 + DDL_V3 + DDL_V4:
        db.conn.execute(stmt)
    db.conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('schema_version','4')")
    db.conn.commit()


def insert_v4(db, url, status='candidate', last_seen=None, url_hash=None):
    now = last_seen or utcnow()
    db.execute(
        "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
        " score, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?)",
        (url, url_hash or hashlib.sha1(url.encode()).hexdigest(), 'n', 'CCTV1',
         'test', status, 10, now, now))
    return db.query_one('SELECT id FROM sources WHERE url_hash=?',
                        (url_hash or hashlib.sha1(url.encode()).hexdigest(),))['id']


# --------------------------- 纯函数（AC-N1/N2/N3） ---------------------------
class TestResolveSignedParams(unittest.TestCase):
    def test_global_plus_host_scope(self):
        ps = urlkey.resolve_signed_params(TVB_A, SETTINGS)
        for p in ('token', 'signature', 'sig', 'ts', 'c', 'ext_start_limit', 'int_start_limit'):
            self.assertIn(p, ps)
        self.assertEqual(len(ps), len(set(ps)))   # 去重

    def test_host_suffix_match_and_lookalike(self):
        # 后缀匹配：等值 / 子域命中；仿冒 / 前缀干扰域名不命中
        self.assertIn('ts', urlkey.resolve_signed_params(TVB_A, SETTINGS))   # 等值
        self.assertIn('ts', urlkey.resolve_signed_params(
            'http://a.edgeware.tvb.com/x.mpd?ts=1', SETTINGS))                      # 子域
        self.assertNotIn('ts', urlkey.resolve_signed_params(
            'http://edgeware.tvb.com.evil.net/x.mpd?ts=1', SETTINGS))               # 仿冒
        self.assertNotIn('ts', urlkey.resolve_signed_params(
            'http://notedgeware.tvb.com/x.mpd?ts=1', SETTINGS))                     # 前缀干扰

    def test_host_with_port_still_matches(self):
        self.assertIn('ts', urlkey.resolve_signed_params(
            'http://edgeware.tvb.com:8420/x.mpd?ts=1', SETTINGS))

    def test_missing_or_invalid_settings(self):
        self.assertEqual(urlkey.resolve_signed_params(TVB_A, {}), [])
        self.assertEqual(urlkey.resolve_signed_params(TVB_A, None), [])
        # 全局名单非法类型 -> 回退空
        self.assertEqual(urlkey.resolve_signed_params('http://h/p', {'signed_url_params': 'x'}), [])


class TestStripSignedParams(unittest.TestCase):
    def test_zero_hit_byte_identical(self):
        """★ AC-N1：零命中必须逐字节返回 normalize_url(url)。"""
        urls = [
            'http://a/x.m3u8?foo=1&bar=2',
            'HTTP://A/x.m3u8?Key=1',
            'http://a/x.m3u8?',
            'http://a/x.m3u8',
            KEY_URL,                                   # key= 全局不剥离
        ]
        for u in urls:
            self.assertEqual(urlkey.strip_signed_params(u, GLOBAL),
                             urlkey.normalize_url(u), u)

    def test_all_signed_params_stripped_no_trailing_question(self):
        self.assertEqual(urlkey.strip_signed_params(
            TVB_A, urlkey.resolve_signed_params(TVB_A, SETTINGS)),
            'http://edgeware.tvb.com/index.mpd')

    def test_partial_strip_preserves_order_and_encoding(self):
        out = urlkey.strip_signed_params(
            'http://h/p?b=2&sign=x&a=1', GLOBAL)
        self.assertEqual(out, 'http://h/p?b=2&a=1')

    def test_duplicate_names_both_dropped(self):
        self.assertEqual(urlkey.strip_signed_params(
            'http://h/p?sign=a&sign=b&k=1', GLOBAL), 'http://h/p?k=1')

    def test_percent_encoded_name_not_stripped(self):
        # 不 URL 解码 -> %73ig != sig，不剥离
        self.assertEqual(urlkey.strip_signed_params(
            'http://h/p?%73ig=x', ['sig']), 'http://h/p?%73ig=x')

    def test_no_value_param_stripped(self):
        self.assertEqual(urlkey.strip_signed_params(
            'http://h/p?sign=&k=1', GLOBAL), 'http://h/p?k=1')

    def test_non_http_scheme_untouched(self):
        for u in ('rtmp://h/p?token=x', 'rtsp://h/p?sign=y', 'udp://h/p?token=z'):
            self.assertEqual(urlkey.strip_signed_params(u, GLOBAL),
                             urlkey.normalize_url(u), u)

    def test_fragment_handled_by_normalize(self):
        self.assertEqual(urlkey.strip_signed_params(
            'http://h/p?sign=x#frag', GLOBAL), 'http://h/p')


class TestUrlKey(unittest.TestCase):
    def test_no_params_equals_url_hash(self):
        """★ AC-N1：无签名参数时 url_key == url_hash。"""
        for u in ('http://a/x.m3u8?foo=1', KEY_URL, 'rtmp://h/p?token=x'):
            self.assertEqual(urlkey.url_key(u, GLOBAL),
                             urlkey.url_hash(u), u)

    def test_key_and_authid_not_stripped(self):
        """AC-N2：key/authid 静态凭据不剥离。"""
        p = urlkey.resolve_signed_params(KEY_URL, SETTINGS)
        self.assertEqual(urlkey.url_key(KEY_URL, p), urlkey.url_hash(KEY_URL))

    def test_cross_day_signature_same_key(self):
        """AC-N3：TVB 跨日两组签名 -> url_key 相等、url_hash 不等。"""
        p = urlkey.resolve_signed_params(TVB_A, SETTINGS)
        self.assertEqual(urlkey.url_key(TVB_A, p), urlkey.url_key(TVB_B, p))
        self.assertNotEqual(urlkey.url_hash(TVB_A), urlkey.url_hash(TVB_B))


# --------------------------- 迁移（AC-N1/N4/N5/N6/N7/N8） ---------------------------
class TestV5Migration(DatabasePathCase):
    def test_columns_23_to_27_and_indices(self):
        """AC-N6/N8：v4->(v5..v7) 列数 23->27；url_hash/uq_sources_url 仍在；新唯一索引就位。"""
        db = Database(self.path)
        make_v4(db)
        self.assertEqual(len(db.query('PRAGMA table_info(sources)')), 23)
        insert_v4(db, 'http://a/1.m3u8')
        db.migrate(SETTINGS)
        cols = [r['name'] for r in db.query('PRAGMA table_info(sources)')]
        self.assertEqual(len(cols), 46)          # v5 26 列 + v6 drm_key + v10 base_score + v11 13 列 + v13 5 列
        for c in ('url_key', 'key_source', 'url_observed_at', 'drm_key'):
            self.assertIn(c, cols)
        idx = {r['name'] for r in db.query(
            "SELECT name FROM sqlite_master WHERE type='index'")}
        self.assertIn('uq_sources_url', idx)
        self.assertIn('uq_sources_url_key', idx)
        self.assertNotIn('idx_sources_url_key', idx)
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        db.close()

    def test_backfill_zero_change_on_plain_urls(self):
        """AC-N1：无签名参数行回填后 url_key <> url_hash 计数为 0。"""
        db = Database(self.path)
        make_v4(db)
        for u in ['http://a/1.m3u8?foo=1', KEY_URL, 'http://a/2.mpd',
                  'rtmp://h/p?token=x', 'http://edgeware.tvb.com/index.mpd']:
            insert_v4(db, u)   # url_hash 按字面真实计算
        db.migrate(SETTINGS)
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) c FROM sources WHERE url_key <> url_hash')['c'], 0)
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) c FROM sources WHERE url_key IS NULL')['c'], 0)
        db.close()

    def test_unique_identity_no_duplicate_keys(self):
        """AC-N7：唯一性（含签名轮换两行 -> 1 行保留身份）。"""
        db = Database(self.path)
        make_v4(db)
        insert_v4(db, TVB_A, url_hash='ha')
        insert_v4(db, TVB_B, url_hash='hb')
        db.migrate(SETTINGS)
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) c FROM (SELECT url_key FROM sources WHERE url_key IS NOT NULL '
            'GROUP BY url_key HAVING COUNT(*) > 1)')['c'], 0)
        db.close()

    def test_collision_resolution_non_destructive_prefers_active(self):
        """AC-N4 + 裁定 4/5：优先保留 active；落败行转 collision-orphan 且不删除。"""
        db = Database(self.path)
        make_v4(db)
        # active 行 last_seen 更旧，candidate 行更新 -> 裁定 4 要求保留 active
        act_id = insert_v4(db, TVB_A, status='active', last_seen='2020-01-01T00:00:00Z',
                           url_hash='ha')
        cand_id = insert_v4(db, TVB_B, status='candidate', last_seen='2030-01-01T00:00:00Z',
                            url_hash='hb')
        # 落败行的子历史（CASCADE 目标）：非破坏性必须保留
        db.execute('INSERT INTO verifications(source_id, ts, result) VALUES (?,?,?)',
                   (cand_id, utcnow(), 'ok'))
        before = db.query_one('SELECT COUNT(*) c FROM sources')['c']
        db.migrate(SETTINGS)
        # 行数不变（不 DELETE）
        self.assertEqual(db.query_one('SELECT COUNT(*) c FROM sources')['c'], before)
        keep = db.query_one('SELECT url_key, status FROM sources WHERE id=?', (act_id,))
        loser = db.query_one('SELECT url_key, status, verdict_reason FROM sources WHERE id=?',
                             (cand_id,))
        self.assertIsNotNone(keep['url_key'])
        self.assertEqual(keep['status'], 'active')
        self.assertIsNone(loser['url_key'])
        self.assertEqual(loser['status'], COLLISION_ORPHAN_STATUS)
        self.assertIn(str(act_id), loser['verdict_reason'] or '')
        # CASCADE 未触发：落败行的验证历史仍在
        self.assertEqual(db.query_one(
            'SELECT COUNT(*) c FROM verifications WHERE source_id=?', (cand_id,))['c'], 1)
        db.close()

    def test_migrate_idempotent_reentrant(self):
        """AC-N5：连跑两次 migrate -> 版本 7、列数不变、url_key 不变、0 异常。"""
        db = Database(self.path)
        make_v4(db)
        insert_v4(db, TVB_A, url_hash='ha')
        insert_v4(db, TVB_B, url_hash='hb')
        db.migrate(SETTINGS)
        cols1 = len(db.query('PRAGMA table_info(sources)'))
        keys1 = {r['id']: r['url_key'] for r in db.query('SELECT id, url_key FROM sources')}
        db.migrate(SETTINGS)   # 第二次
        cols2 = len(db.query('PRAGMA table_info(sources)'))
        keys2 = {r['id']: r['url_key'] for r in db.query('SELECT id, url_key FROM sources')}
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertEqual(cols1, cols2)
        self.assertEqual(keys1, keys2)
        self.assertEqual(db.query_one('SELECT COUNT(*) c FROM sources')['c'], 2)
        db.close()

    def test_ddl_v5_column_guard(self):
        """重入守卫：列已存在时 _apply_ddl_v5 不报 duplicate column。"""
        db = Database(self.path)
        make_v4(db)
        insert_v4(db, 'http://a/1')
        db.migrate(SETTINGS)
        # 再次直接调用（列已存在）不应抛异常
        from app.schema import _apply_ddl_v5
        _apply_ddl_v5(db.conn)
        db.conn.commit()
        db.close()


# --------------------------- ingest（AC-N10/N11） ---------------------------
class DiscoveryCase(unittest.TestCase):
    def setUp(self):
        self.root = make_root()
        self.cfg = Config(self.root)
        self.db = migrated_db(self.cfg.db_path, self.cfg.settings)
        self.disc = SourceDiscovery(self.cfg, self.db, None)

    def tearDown(self):
        self.db.close()
        shutil.rmtree(self.root, ignore_errors=True)


class TestIngestDedupRefresh(DiscoveryCase):
    def test_ac_n10_dedup_across_signature(self):
        """AC-N10：连续两次 ingest 同一源、签名不同 -> 首次 new=1，二次 new=0/dup=1，行数不增。"""
        n1, d1, _ = self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        self.assertEqual((n1, d1), (1, 0))
        n2, d2, _ = self.disc.ingest([{'url': TVB_B, 'name': '翡翠台'}], 'test')
        self.assertEqual((n2, d2), (0, 1))
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)

    def test_ac_n11_refresh_keeps_last_verified(self):
        """AC-N11：二次 ingest 后 url 刷新为最新签名、last_seen 更新、last_verified 不变。"""
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        sid = self.db.query_one('SELECT id FROM sources')['id']
        self.db.execute('UPDATE sources SET last_verified=? WHERE id=?',
                        ('2020-01-01T00:00:00Z', sid))
        self.disc.ingest([{'url': TVB_B, 'name': '翡翠台'}], 'test')
        row = self.db.query_one('SELECT url, last_seen, last_verified, url_observed_at,'
                                ' status FROM sources WHERE id=?', (sid,))
        self.assertEqual(row['url'], TVB_B)                    # 最新签名 URL
        self.assertEqual(row['last_verified'], '2020-01-01T00:00:00Z')   # 保留
        self.assertIsNotNone(row['url_observed_at'])
        self.assertEqual(row['status'], 'candidate')

    def test_same_url_only_touches_last_seen(self):
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        sid = self.db.query_one('SELECT id FROM sources')['id']
        first = self.db.query_one('SELECT last_seen FROM sources WHERE id=?', (sid,))['last_seen']
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        self.assertEqual(
            self.db.query_one('SELECT last_seen FROM sources WHERE id=?', (sid,))['last_seen'],
            first)

    def test_new_row_records_url_key_and_key_source(self):
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        row = self.db.query_one('SELECT url, url_hash, url_key, key_source FROM sources')
        self.assertEqual(row['url'], TVB_A)                    # url 始终存完整签名 URL
        self.assertEqual(row['key_source'], 'normalized')      # 剥离过签名
        self.assertNotEqual(row['url_key'], row['url_hash'])
        p = self.disc._signed_params(TVB_A)
        self.assertEqual(row['url_key'], urlkey.url_key(TVB_A, p))

    def test_signature_rotation_unfreezes_backed_off_candidate(self):
        """签名轮换解冻：处于 403/过期退避的 candidate 收到新签名后清退避并立即进入待验证队列。"""
        from app.db import iso_plus_hours
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        sid = self.db.query_one('SELECT id FROM sources')['id']
        self.db.execute(
            "UPDATE sources SET status='candidate', fail_streak=3, backoff_until=?, "
            "startup_ms=4000,interlaced=1,first_idr_ms=-1,av_pts_skew_ms=800,audio_pts_jumps=7, "
            "verdict_reason='expired', last_verified='2020-01-01T00:00:00Z' WHERE id=?",
            (iso_plus_hours(720), sid))
        v = Verifier(self.cfg, self.db, None)
        self.assertEqual(v._select_batch(10), [])   # 退避中不可选

        self.disc.ingest([{'url': TVB_B, 'name': '翡翠台'}], 'test')
        row = self.db.query_one(
            'SELECT url, status, fail_streak, backoff_until, last_verified, startup_ms, interlaced, '
            'first_idr_ms, av_pts_skew_ms, audio_pts_jumps FROM sources WHERE id=?',
            (sid,))
        self.assertEqual(row['url'], TVB_B)
        self.assertEqual(row['status'], 'candidate')
        self.assertEqual(row['fail_streak'], 0)
        self.assertIsNone(row['backoff_until'])
        self.assertIsNone(row['last_verified'])
        for name in ('startup_ms', 'interlaced', 'first_idr_ms', 'av_pts_skew_ms', 'audio_pts_jumps'):
            self.assertIsNone(row[name], name)
        self.assertEqual([r['id'] for r in v._select_batch(10)], [sid])

    def test_signature_rotation_promotes_dead_back_to_candidate(self):
        """签名轮换复活：dead 源收到新签名后清退避并转回 candidate 待验证。"""
        from app.db import iso_plus_hours
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        sid = self.db.query_one('SELECT id FROM sources')['id']
        self.db.execute(
            "UPDATE sources SET status='dead', fail_streak=5, dead_since='2020-01-01T00:00:00Z', "
            "dead_backoff_until=?, backoff_until=?, last_verified='2020-01-01T00:00:00Z' WHERE id=?",
            (iso_plus_hours(168), iso_plus_hours(720), sid))

        self.disc.ingest([{'url': TVB_B, 'name': '翡翠台'}], 'test')
        row = self.db.query_one(
            'SELECT url, status, fail_streak, backoff_until, dead_since, dead_backoff_until, '
            'last_verified FROM sources WHERE id=?', (sid,))
        self.assertEqual(row['url'], TVB_B)
        self.assertEqual(row['status'], 'candidate')
        self.assertEqual(row['fail_streak'], 0)
        self.assertIsNone(row['backoff_until'])
        self.assertIsNone(row['dead_since'])
        self.assertIsNone(row['dead_backoff_until'])
        self.assertIsNone(row['last_verified'])

    def test_signature_rotation_never_unfreezes_blacklisted(self):
        """黑名单源即使收到新签名也不得自动解冻或转回 candidate。"""
        self.disc.ingest([{'url': TVB_A, 'name': '翡翠台'}], 'test')
        sid = self.db.query_one('SELECT id FROM sources')['id']
        self.db.execute("UPDATE sources SET status='blacklisted', fail_streak=2 WHERE id=?", (sid,))
        self.disc.ingest([{'url': TVB_B, 'name': '翡翠台'}], 'test')
        row = self.db.query_one('SELECT status, fail_streak FROM sources WHERE id=?', (sid,))
        self.assertEqual(row['status'], 'blacklisted')
        self.assertEqual(row['fail_streak'], 2)


# --------------------------- verifier 对齐 ---------------------------
class TestVerifierSignedParams(unittest.TestCase):
    def test_signed_params_single_source_of_truth(self):
        root = make_root()
        try:
            cfg = Config(root)
            db = migrated_db(cfg.db_path, cfg.settings)
            v = Verifier(cfg, db, None)
            ps = v._signed_params(TVB_A)
            self.assertIn('sig', ps)
            self.assertIn('ts', ps)
            # 非 TVB host -> 仅全局名单
            self.assertNotIn('ts', v._signed_params('http://other/x.m3u8?ts=1'))
            # 无参调用向后兼容（仅全局）
            self.assertEqual(v._signed_params(), [p.lower() for p in GLOBAL])
            # 单一事实来源：_is_signed_url 用解析结果判定 TVB 为签名 URL
            self.assertTrue(_is_signed_url(TVB_A, v._signed_params(TVB_A)))
            self.assertFalse(_is_signed_url(KEY_URL, v._signed_params(KEY_URL)))
            db.close()
        finally:
            shutil.rmtree(root, ignore_errors=True)


# --------------------------- 干跑工具 ---------------------------
class TestDryRunTool(DatabasePathCase):
    def test_dry_run_reports_collision_and_is_read_only(self):
        db = Database(self.path)
        make_v4(db)
        insert_v4(db, TVB_A, status='active', url_hash='ha')
        insert_v4(db, TVB_B, url_hash='hb')
        insert_v4(db, 'http://a/plain.m3u8', url_hash='hp')
        db.close()
        before = os.path.getsize(self.path)
        # 工具会加载其项目根配置；本用例只验证迁移报告/只读性，注入合成配置。
        with mock.patch('tools.migrate_v5_dryrun.Config', return_value=make_config()):
            rep = dry_run(self.path, SETTINGS)
        # 只读：文件大小不变、schema_version 仍为 4、数据不变
        self.assertEqual(os.path.getsize(self.path), before)
        chk = Database(self.path)
        self.assertEqual(chk.get_meta('schema_version'), '4')
        self.assertEqual(chk.query_one('SELECT COUNT(*) c FROM sources')['c'], 3)
        chk.close()
        # 报告：1 个碰撞组、待回填 3、非破坏性 0 增减
        self.assertEqual(rep['rows'], 3)
        self.assertEqual(rep['pending_backfill'], 3)
        self.assertEqual(len(rep['collisions']), 1)
        self.assertEqual(rep['collisions'][0]['keep_status'], 'active')
        self.assertEqual(rep['row_delta'], 0)


OLD_LIST = {'signed_url_params': ['token'], 'signed_url_params_by_host': {}}


NEW_LIST = {'signed_url_params': ['token'],
            'signed_url_params_by_host': {
                'fixture-53.example.invalid': ['sig', 'ts', 'c', 'ext_start_limit', 'int_start_limit']}}


ROTATED_A = ('http://fixture-53.example.invalid/index.mpd?sig=aaaa1111&ext_start_limit='
         '&int_start_limit=&ts=1700000000&c=')


ROTATED_B = ('http://fixture-53.example.invalid/index.mpd?sig=bbbb2222&ext_start_limit='
         '&int_start_limit=&ts=1700086400&c=')


ROTATED_C = ('http://fixture-53.example.invalid/index.mpd?sig=cccc3333&ts=1700172800&c=')


class FingerprintCase(DiscoveryCase):
    def use_list(self, lst):
        self.cfg.settings['signed_url_params'] = list(lst['signed_url_params'])
        self.cfg.settings['signed_url_params_by_host'] = dict(lst['signed_url_params_by_host'])

    def row(self):
        return self.db.query_one('SELECT * FROM sources')


class TestFingerprint(unittest.TestCase):
    def test_same_list_same_fingerprint(self):
        fp1 = urlkey.signed_params_fingerprint(NEW_LIST)
        fp2 = urlkey.signed_params_fingerprint(NEW_LIST)
        self.assertEqual(fp1, fp2)
        self.assertEqual(len(fp1), 12)
        self.assertTrue(all(c in '0123456789abcdef' for c in fp1))

    def test_order_independent(self):
        """顺序无关性（实现定义）：名单书写顺序、JSON 键序不改变指纹。"""
        a = {'signed_url_params': ['token', 'sign', 'expires'],
             'signed_url_params_by_host': {'h1.com': ['a', 'b'], 'h2.com': ['c']}}
        b = {'signed_url_params': ['expires', 'token', 'sign', 'token'],
             'signed_url_params_by_host': {'h2.com': ['c', 'c'], 'h1.com': ['b', 'a']}}
        self.assertEqual(urlkey.signed_params_fingerprint(a),
                         urlkey.signed_params_fingerprint(b))

    def test_case_and_whitespace_normalized(self):
        """大小写 / 空白差异不改变生效名单 -> 指纹不变（与 resolve 语义一致）。"""
        a = {'signed_url_params': ['Token', ' sign ']}
        b = {'signed_url_params': ['token', 'sign']}
        self.assertEqual(urlkey.signed_params_fingerprint(a),
                         urlkey.signed_params_fingerprint(b))
        host_a = {'signed_url_params': [], 'signed_url_params_by_host': {'fixture-53.example.invalid': ['Sig']}}
        host_b = {'signed_url_params': [], 'signed_url_params_by_host': {'fixture-53.example.invalid': ['sig']}}
        self.assertEqual(urlkey.signed_params_fingerprint(host_a),
                         urlkey.signed_params_fingerprint(host_b))

    def test_any_effective_change_moves_fingerprint(self):
        base = urlkey.signed_params_fingerprint(NEW_LIST)
        add_global = dict(NEW_LIST, signed_url_params=['token', 'newparam'])
        self.assertNotEqual(urlkey.signed_params_fingerprint(add_global), base)
        add_host = {'signed_url_params': ['token'],
                    'signed_url_params_by_host': {'fixture-53.example.invalid': ['sig', 'ts', 'c', 'x']}}
        self.assertNotEqual(urlkey.signed_params_fingerprint(add_host), base)
        drop_host = {'signed_url_params': ['token'], 'signed_url_params_by_host': {}}
        self.assertNotEqual(urlkey.signed_params_fingerprint(drop_host), base)

    def test_invalid_settings_stable_and_never_raises(self):
        self.assertEqual(urlkey.signed_params_fingerprint(None),
                         urlkey.signed_params_fingerprint({}))
        self.assertEqual(urlkey.signed_params_fingerprint(
            {'signed_url_params': 'not-a-list', 'signed_url_params_by_host': 42}),
            urlkey.signed_params_fingerprint({}))


class TestRebuild(FingerprintCase):
    def test_rebuild_recomputes_stale_keys_and_is_idempotent(self):
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']
        stale_key = self.row()['url_key']
        self.assertEqual(stale_key, urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, OLD_LIST)))

        self.use_list(NEW_LIST)
        stats = schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        self.assertIsNotNone(stats)
        self.assertEqual(stats['recomputed'], 1)
        row = self.row()
        self.assertEqual(row['id'], sid)               # 仍是同一行（不增删）
        self.assertEqual(row['url'], ROTATED_A)            # url 不被重建改动
        self.assertEqual(row['url_key'],
                         urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST)))
        self.assertEqual(row['key_source'], 'normalized')
        # 幂等：指纹已落锚点，再次调用零操作
        self.assertIsNone(schema.ensure_url_keys_fresh(self.db, self.cfg.settings))

    def test_rebuild_collision_prefers_active_non_destructive(self):
        """两行陈旧 key 重算到同一新 key -> 裁定 4：active 优先；落败行转孤儿不删除。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.disc.ingest([{'url': ROTATED_C, 'name': '翡翠台'}], 'test')
        act_id = self.db.query_one('SELECT id FROM sources WHERE url=?', (ROTATED_A,))['id']
        cand_id = self.db.query_one('SELECT id FROM sources WHERE url=?', (ROTATED_C,))['id']
        # active 行 last_seen 更旧也要赢（裁定 4）
        self.db.execute("UPDATE sources SET status='active', last_seen='2020-01-01T00:00:00Z'"
                        ' WHERE id=?', (act_id,))
        self.db.execute("UPDATE sources SET status='candidate', last_seen='2030-01-01T00:00:00Z'"
                        ' WHERE id=?', (cand_id,))
        self.db.execute('INSERT INTO verifications(source_id, ts, result) VALUES (?,?,?)',
                        (cand_id, utcnow(), 'ok'))
        before = self.db.query_one('SELECT COUNT(*) c FROM sources')['c']

        self.use_list(NEW_LIST)
        stats = schema.rebuild_url_keys(self.db.conn, self.cfg.settings)
        self.db.conn.commit()
        self.assertEqual(stats['collisions'], 1)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], before)
        keep = self.db.query_one('SELECT url_key, status FROM sources WHERE id=?', (act_id,))
        loser = self.db.query_one('SELECT url_key, status, verdict_reason FROM sources WHERE id=?',
                                  (cand_id,))
        self.assertIsNotNone(keep['url_key'])
        self.assertEqual(keep['status'], 'active')
        self.assertIsNone(loser['url_key'])
        self.assertEqual(loser['status'], COLLISION_ORPHAN_STATUS)
        self.assertIn(str(act_id), loser['verdict_reason'])
        # 非破坏性：落败行子历史保留
        self.assertEqual(self.db.query_one(
            'SELECT COUNT(*) c FROM verifications WHERE source_id=?', (cand_id,))['c'], 1)

    def test_rebuild_skips_existing_orphans(self):
        """历史 collision-orphan 行保持脱离身份空间，不被重建复活。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']
        self.db.execute("UPDATE sources SET url_key=NULL, status=? WHERE id=?",
                        (COLLISION_ORPHAN_STATUS, sid))
        self.use_list(NEW_LIST)
        schema.rebuild_url_keys(self.db.conn, self.cfg.settings)
        self.db.conn.commit()
        row = self.db.query_one('SELECT url_key, status FROM sources WHERE id=?', (sid,))
        self.assertIsNone(row['url_key'])
        self.assertEqual(row['status'], COLLISION_ORPHAN_STATUS)

    def test_rebuild_unchanged_rows_untouched(self):
        self.use_list(NEW_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']
        key_before = self.row()['url_key']
        seen_before = self.row()['last_seen']
        stats = schema.rebuild_url_keys(self.db.conn, NEW_LIST)
        self.db.conn.commit()
        self.assertEqual(stats['recomputed'], 0)
        row = self.db.query_one('SELECT url_key, last_seen FROM sources WHERE id=?', (sid,))
        self.assertEqual(row['url_key'], key_before)
        self.assertEqual(row['last_seen'], seen_before)   # last_seen 不得被重建刷新

    def test_rebuild_two_phase_collision_loser_already_holds_target_key(self):
        """二阶段重建：落败行已占用目标 url_key 时不得抛 IntegrityError。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.disc.ingest([{'url': ROTATED_C, 'name': '翡翠台'}], 'test')
        win_id = self.db.query_one('SELECT id FROM sources WHERE url=?', (ROTATED_A,))['id']
        lose_id = self.db.query_one('SELECT id FROM sources WHERE url=?', (ROTATED_C,))['id']
        target_key = urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST))
        # 构造最坏场景：获胜行(active)仍持陈旧 key，落败行(candidate)已先占用了 target_key
        self.db.execute(
            "UPDATE sources SET status='active', url_key=? WHERE id=?",
            ('1' * 40, win_id))
        self.db.execute(
            "UPDATE sources SET status='candidate', url_key=? WHERE id=?",
            (target_key, lose_id))

        self.use_list(NEW_LIST)
        stats = schema.rebuild_url_keys(self.db.conn, self.cfg.settings)
        self.db.conn.commit()
        self.assertEqual(stats['collisions'], 1)
        win = self.db.query_one('SELECT url_key, status FROM sources WHERE id=?', (win_id,))
        lose = self.db.query_one('SELECT url_key, status FROM sources WHERE id=?', (lose_id,))
        self.assertEqual(win['url_key'], target_key)
        self.assertEqual(win['status'], 'active')
        self.assertIsNone(lose['url_key'])
        self.assertEqual(lose['status'], COLLISION_ORPHAN_STATUS)

    def test_rebuild_two_phase_key_swap_chain_no_integrity_error(self):
        """二阶段重建：两行互换旧/新 url_key 链（A->K_b, B->K_a）不触发 UNIQUE 冲突。"""
        self.use_list(NEW_LIST)
        u1 = 'http://fixture-53.example.invalid/ch1.m3u8'
        u2 = 'http://fixture-53.example.invalid/ch2.m3u8'
        self.disc.ingest([{'url': u1, 'name': 'CCTV1'}, {'url': u2, 'name': 'CCTV2'}], 'test')
        r1 = self.db.query_one('SELECT id, url_key FROM sources WHERE url=?', (u1,))
        r2 = self.db.query_one('SELECT id, url_key FROM sources WHERE url=?', (u2,))
        k1, k2 = r1['url_key'], r2['url_key']
        self.assertNotEqual(k1, k2)
        # 人工互换两行 url_key 制造 swap 冲突链
        self.db.execute('UPDATE sources SET url_key=NULL WHERE id=?', (r1['id'],))
        self.db.execute('UPDATE sources SET url_key=? WHERE id=?', (k1, r2['id']))
        self.db.execute('UPDATE sources SET url_key=? WHERE id=?', (k2, r1['id']))

        stats = schema.rebuild_url_keys(self.db.conn, self.cfg.settings)
        self.db.conn.commit()
        self.assertEqual(stats['collisions'], 0)
        self.assertEqual(stats['recomputed'], 2)
        self.assertEqual(
            self.db.query_one('SELECT url_key FROM sources WHERE id=?', (r1['id'],))['url_key'], k1)
        self.assertEqual(
            self.db.query_one('SELECT url_key FROM sources WHERE id=?', (r2['id'],))['url_key'], k2)


class TestEnsureFresh(FingerprintCase):
    def test_first_call_sets_anchor_then_zero_ops(self):
        # migrate 后锚点不存在：第一次调用必重建（可能 0 行重算，但锚点要落）
        self.use_list(OLD_LIST)
        self.assertIsNotNone(schema.ensure_url_keys_fresh(self.db, self.cfg.settings))
        self.assertEqual(self.db.get_meta(schema.SIGNED_PARAMS_FP_META_KEY),
                         urlkey.signed_params_fingerprint(OLD_LIST))
        self.assertIsNone(schema.ensure_url_keys_fresh(self.db, self.cfg.settings))

    def test_list_change_triggers_rebuild_again(self):
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        schema.ensure_url_keys_fresh(self.db, self.cfg.settings)   # 落旧锚点
        self.use_list(NEW_LIST)
        stats = schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        self.assertIsNotNone(stats)
        self.assertEqual(stats['recomputed'], 1)
        self.assertEqual(self.row()['url_key'],
                         urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST)))


class TestIngestHashFallback(FingerprintCase):
    def test_rotation_to_orphan_url_preserves_survivor_history_and_rest_of_batch(self):
        self.use_list(OLD_LIST)
        self.disc.ingest([dict(url=u, name='CCTV1') for u in (ROTATED_A, ROTATED_B)], 'test')
        survivor, orphan = self.db.query('SELECT id FROM sources ORDER BY id')
        self.db.execute("UPDATE sources SET status='active', last_verified=? WHERE id=?",
                        ('2025-01-01T00:00:00Z', survivor['id']))
        self.db.execute("INSERT INTO verifications(source_id,ts,result) VALUES (?,?,'fail')",
                        (orphan['id'], utcnow()))
        self.use_list(NEW_LIST)
        self.assertEqual(schema.ensure_url_keys_fresh(self.db, self.cfg.settings)['collisions'], 1)
        other = dict(url='https://media.example.invalid/other.m3u8', name='CCTV2')
        for url, new in ((ROTATED_B, 1), (ROTATED_B, 0), (ROTATED_A, 0)):
            with self.subTest(url=url):
                self.assertEqual(self.disc.ingest([dict(url=url, name='CCTV1'), other], 'test'),
                                 (new, 2-new, 0))
                win, lose, extra = self.db.query('SELECT * FROM sources ORDER BY id')
                self.assertEqual((win['id'], win['url'], win['status'], win['last_verified']),
                                 (survivor['id'], url, 'active', '2025-01-01T00:00:00Z'))
                self.assertEqual((lose['id'], lose['url_key'], lose['status']),
                                 (orphan['id'], None, COLLISION_ORPHAN_STATUS))
                self.assertEqual(extra['url'], other['url'])
                for row in (win, lose, extra):
                    self.assertEqual(row['url_hash'], urlkey.url_hash(row['url']))
        self.assertEqual(self.db.query_one('SELECT source_id FROM verifications')['source_id'],
                         orphan['id'])

    def test_conflicting_non_orphan_owner_is_not_overwritten(self):
        self.use_list(NEW_LIST)
        self.disc.ingest([dict(url=ROTATED_A, name='CCTV1')], 'test')
        owner = self._insert_stale_row(ROTATED_B, '0' * 40)
        other = 'https://media.example.invalid/other.m3u8'
        self.assertEqual(self.disc.ingest([dict(url=ROTATED_B, name='CCTV1', drm='widevine'),
                                           dict(url=other, name='CCTV2')], 'test'), (1, 1, 0))
        first, second, third = self.db.query('SELECT * FROM sources ORDER BY id')
        self.assertEqual((first['url'], first['drm']), (ROTATED_A, None))
        self.assertEqual((second['id'], second['url'], second['url_key']), (owner, ROTATED_B, '0' * 40))
        self.assertEqual(third['url'], other)

    def test_narrower_rules_split_orphan_and_stale_survivor_in_one_batch(self):
        plain = ROTATED_A.split('?')[0]
        entries = [dict(url=url, name='CCTV1') for url in (plain, ROTATED_A)]
        self.use_list(OLD_LIST)
        self.disc.ingest(entries, 'test')
        before = self.db.query('SELECT id, url, url_hash, url_key FROM sources ORDER BY id')
        self.use_list(NEW_LIST)
        schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        self.assertEqual(self.row()['status'], COLLISION_ORPHAN_STATUS)
        # 名单收窄，尚未全表重建。签名行的旧身份键此时属于无签名行。
        self.use_list(OLD_LIST)
        self.assertEqual(self.disc.ingest(entries, 'test'), (0, 2, 0))
        self.assertEqual(self.db.query('SELECT id, url, url_hash, url_key FROM sources ORDER BY id'), before)
        self.assertEqual([r['status'] for r in self.db.query('SELECT status FROM sources')],
                         ['candidate', 'candidate'])

    def _insert_stale_row(self, url, stale_key):
        now = utcnow()
        self.db.execute(
            "INSERT INTO sources(url, url_hash, url_key, key_source, channel_name,"
            " channel_key, origin, status, score, first_seen, last_seen) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (url, urlkey.url_hash(url), stale_key, 'raw', 'n', 'CCTV1', 'test',
             'candidate', 10, '2020-01-01T00:00:00Z', '2020-01-01T00:00:00Z'))
        return self.db.query_one('SELECT id FROM sources WHERE url_hash=?',
                                 (urlkey.url_hash(url),))['id']

    def test_stale_key_row_heals_via_hash_fallback(self):
        """陈旧 key 行（url 字面未变）被 url_hash 兜底命中 -> 重算 key 刷新，吞并路径消除。"""
        self.use_list(NEW_LIST)
        sid = self._insert_stale_row(ROTATED_A, '0' * 40)   # 陈旧/伪造 key
        n, d, _ = self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.assertEqual((n, d), (0, 1))                # 视为重复而非新源
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        row = self.db.query_one('SELECT id, url_key, key_source, last_seen FROM sources')
        self.assertEqual(row['id'], sid)
        self.assertEqual(row['url_key'],
                         urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST)))
        self.assertEqual(row['key_source'], 'normalized')
        self.assertGreater(row['last_seen'], '2020-01-01T00:00:00Z')   # 冻结解除

    def test_fallback_resurrects_orphan_with_same_url(self):
        """collision-orphan 行（url_key=NULL）被同 url 命中时恢复身份（物理源仍活跃）。"""
        self.use_list(NEW_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']
        self.db.execute('UPDATE sources SET url_key=NULL, status=? WHERE id=?',
                        (COLLISION_ORPHAN_STATUS, sid))
        n, d, _ = self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.assertEqual((n, d), (0, 1))
        row = self.db.query_one('SELECT url_key, status FROM sources WHERE id=?', (sid,))
        self.assertIsNotNone(row['url_key'])
        self.assertEqual(row['status'], 'candidate')


class TestAuditDisputePinned(FingerprintCase):
    """QA 审计（P1-2）与 ARCH 审计（P0-2）对「名单变更后发生什么」定级分歧的实测钉死。

    QA 实测：签名已轮换时 INSERT 成功 -> 同一物理源变成两行（双身份，重复投递）。
    ARCH 假设：INSERT 被 uq_sources_url 静默吞掉 -> 行冻结（仅当 url 字面不变时成立，
    此时兜底匹配已就地自愈，见 TestIngestHashFallback）。
    """

    def test_rebuild_then_reingest_single_row(self):
        """回归（方案 C 全链路）：旧名单建库 -> 名单变更 -> 启动重建 -> 重新 ingest
        同一物理源（签名轮换后的 url）-> 仍一行、url 已刷新、url_key 已更新。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']

        self.use_list(NEW_LIST)
        schema.ensure_url_keys_fresh(self.db, self.cfg.settings)   # 启动重建（挂点语义）

        n, d, _ = self.disc.ingest([{'url': ROTATED_B, 'name': '翡翠台'}], 'test')
        self.assertEqual((n, d), (0, 1))
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        row = self.row()
        self.assertEqual(row['id'], sid)
        self.assertEqual(row['url'], ROTATED_B)    # url 刷新为最新签名
        self.assertEqual(row['url_key'],
                         urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST)))

    def test_control_no_rebuild_yields_duplicate_identity_then_heals(self):
        """对照（不重建、直改名单）：QA 实测后果钉死 —— 同一物理源插入成两行；
        随后跑启动重建 -> 撞键消解回一行 + 孤儿，系统自愈。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.use_list(NEW_LIST)
        # 旧路径：新名单下 ROTATED_B 的 url_key/url_hash 都与存量行不同 -> INSERT 成功
        n, d, _ = self.disc.ingest([{'url': ROTATED_B, 'name': '翡翠台'}], 'test')
        self.assertEqual((n, d), (1, 0))
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 2)
        keys = {r['url_key'] for r in self.db.query('SELECT url_key FROM sources')}
        self.assertEqual(len(keys), 2)   # 双身份（同一物理源两个 url_key）

        # 方案 C 自愈：重建把两行消解回一个身份
        stats = schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
        self.assertIsNotNone(stats)
        self.assertEqual(stats['collisions'], 1)
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 2)
        live = self.db.query_one('SELECT COUNT(*) c FROM sources WHERE url_key IS NOT NULL')['c']
        orphan = self.db.query_one(
            'SELECT COUNT(*) c FROM sources WHERE status=?', (COLLISION_ORPHAN_STATUS,))['c']
        self.assertEqual((live, orphan), (1, 1))

    def test_arch_swallow_path_only_when_url_identical(self):
        """ARCH 假设的适用边界钉死：url 字面不变时旧路径确会被 uq_sources_url 吞并
        （行冻结）；方案 C 的 url_hash 兜底使该路径就地自愈（本测试即其证据）。"""
        self.use_list(OLD_LIST)
        self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        sid = self.row()['id']
        # 手动把 last_seen 拨到过去，排除 utcnow 秒级精度造成的相等
        self.db.execute("UPDATE sources SET last_seen='2020-01-01T00:00:00Z' WHERE id=?", (sid,))
        frozen_last_seen = '2020-01-01T00:00:00Z'
        self.use_list(NEW_LIST)
        # url 未变：旧路径下 INSERT OR IGNORE 被 uq_sources_url 静默吞掉，行冻结。
        # 新代码 url_hash 兜底命中 -> 重算 key + 刷 last_seen。
        n, d, _ = self.disc.ingest([{'url': ROTATED_A, 'name': '翡翠台'}], 'test')
        self.assertEqual((n, d), (0, 1))
        self.assertEqual(self.db.query_one('SELECT COUNT(*) c FROM sources')['c'], 1)
        row = self.db.query_one('SELECT id, url_key, last_seen FROM sources')
        self.assertEqual(row['id'], sid)
        self.assertGreater(row['last_seen'], frozen_last_seen)   # 未冻结
        self.assertEqual(row['url_key'],
                         urlkey.url_key(ROTATED_A, urlkey.resolve_signed_params(ROTATED_A, NEW_LIST)))


if __name__ == '__main__':
    unittest.main()
