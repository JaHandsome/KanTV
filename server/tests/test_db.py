# -*- coding: utf-8 -*-
"""db 单测：建表/迁移幂等/去重/清理（临时目录，离线）。"""
import os
import shutil
import sqlite3
import sys
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app.db import Database, utcnow  # noqa: E402
from app.schema import SCHEMA_VERSION  # noqa: E402

EXPECTED_TABLES = {'meta', 'sources', 'repos', 'verifications',
                   'health_checks', 'health_events', 'lineups'}


class TestDb(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='iptv-nas-test-')
        self.path = os.path.join(self.tmp, 'test.db')

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _db(self):
        db = Database(self.path)
        db.migrate()
        return db

    def test_read_then_write_waits_for_concurrent_writer_before_snapshot(self):
        db = self._db()
        self.addCleanup(db.close)
        writer = Database(self.path)
        self.addCleanup(writer.close)
        beginning, read, committed = threading.Event(), threading.Event(), threading.Event()
        db.set_meta('counter', 0)
        db.conn.set_trace_callback(lambda sql: beginning.set() if sql.startswith('BEGIN') else None)

        def increment():
            with db.transaction() as conn:
                value = conn.execute("SELECT value FROM meta WHERE key='counter'").fetchone()[0]
                read.set()
                self.assertTrue(committed.wait(2))
                conn.execute("UPDATE meta SET value=? WHERE key='counter'", (int(value) + 1,))

        with ThreadPoolExecutor(max_workers=1) as pool:
            with writer.transaction() as conn:
                conn.execute("UPDATE meta SET value='1' WHERE key='counter'")
                pending = pool.submit(increment)
                self.assertTrue(beginning.wait(2))
                # Deferred BEGIN can read the old snapshot here, but cannot upgrade it after commit.
                read_before_commit = read.wait(0.1)
            committed.set()
            pending.result(timeout=3)
        self.assertFalse(read_before_commit)
        self.assertEqual(db.get_meta('counter'), '2')

    def test_released_savepoint_is_private_until_outer_commit(self):
        db = self._db()
        self.addCleanup(db.close)
        reader = Database(self.path)
        self.addCleanup(reader.close)
        for rollback in (True, False):
            try:
                with db.transaction() as conn:
                    conn.execute('SAVEPOINT one')
                    conn.execute("INSERT INTO meta VALUES ('batch', 'done')")
                    conn.execute('RELEASE one')
                    self.assertTrue(conn.in_transaction)
                    self.assertIsNone(reader.get_meta('batch'))
                    if rollback:
                        raise RuntimeError('abort')
            except RuntimeError as exc:
                self.assertEqual(str(exc), 'abort')
            self.assertFalse(db.conn.in_transaction)
            self.assertEqual(reader.get_meta('batch'), None if rollback else 'done')

    def test_partial_legacy_columns_resume_under_one_write_lock(self):
        from app import schema
        db = Database(self.path)
        self.addCleanup(db.close)
        for statement in [*schema.DDL_V1, schema.DDL_V2[0], schema.DDL_V3[0],
                          schema.DDL_V3[5], schema.DDL_V6[0]]:
            db.execute(statement)
        sql = []
        db.conn.set_trace_callback(sql.append)
        db.migrate()
        self.assertEqual(sql[0], 'BEGIN IMMEDIATE')
        self.assertEqual(sql.count('COMMIT'), 1)
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))
        self.assertTrue(schema._column_exists(db.conn, 'sources', 'verdict_reason'))

    def test_interrupted_migration_rolls_back_all_versions_and_can_retry(self):
        from unittest.mock import patch
        db = Database(self.path)
        self.addCleanup(db.close)
        with patch('app.schema._apply_ddl_v9', side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                db.migrate()
        self.assertFalse(db.conn.in_transaction)
        self.assertFalse(db.query("SELECT name FROM sqlite_master WHERE type='table'"))
        other = Database(self.path)
        self.addCleanup(other.close)
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda d: d.migrate(), [db, other]))
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))

    def test_migrate_rejects_future_schema(self):
        db = self._db()
        self.addCleanup(db.close)
        db.set_meta('schema_version', SCHEMA_VERSION + 1)
        with self.assertRaisesRegex(RuntimeError, 'schema_version'):
            db.migrate()
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION + 1))

    def test_cleanup_checks_all_limits_before_deleting(self):
        db = self._db()
        self.addCleanup(db.close)
        for key in ('retention_days', 'checks_retention_days',
                    'dead_retention_days', 'orphan_retention_days'):
            values = [-1, -0.5, True] + ([0] if key in ('retention_days', 'checks_retention_days') else [])
            for value in values:
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    db.cleanup(**{key: value})
        self.assertIs(db.cleanup(1, 0, 1, 0), True)

    def test_migrate_creates_all_tables(self):
        db = self._db()
        rows = db.query("SELECT name FROM sqlite_master WHERE type='table'")
        tables = {r['name'] for r in rows} - {'sqlite_sequence'}
        self.assertTrue(EXPECTED_TABLES.issubset(tables))
        self.assertEqual(db.get_meta('schema_version'), str(SCHEMA_VERSION))   # v9（含 v5/v6/v7/v9）
        db.close()

    def test_migrate_idempotent_keeps_data(self):
        """二次启动不报错、数据保留（升级保留数据机制）。"""
        db = self._db()
        now = utcnow()
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " score, first_seen, last_seen) VALUES ('http://a/1','h1','n','CCTV1','','candidate',10,?,?)",
            (now, now))
        db.close()
        # 模拟重启：再次 migrate
        db2 = Database(self.path)
        db2.migrate()
        row = db2.query_one("SELECT * FROM sources WHERE url_hash='h1'")
        self.assertIsNotNone(row)
        self.assertEqual(row['channel_key'], 'CCTV1')
        self.assertEqual(db2.get_meta('schema_version'), str(SCHEMA_VERSION))  # 迁移到当前版本
        db2.close()

    def test_url_hash_unique_and_ignore(self):
        db = self._db()
        now = utcnow()
        sql = ("INSERT OR IGNORE INTO sources(url, url_hash, channel_name, channel_key, origin,"
               " status, score, first_seen, last_seen) VALUES (?,?,?,?,?,?,10,?,?)")
        db.execute(sql, ('http://a/1', 'h1', 'n', 'CCTV1', '', 'candidate', now, now))
        db.execute(sql, ('http://a/1', 'h1', 'n', 'CCTV1', '', 'candidate', now, now))  # 重复
        cnt = db.query_one('SELECT COUNT(*) AS c FROM sources')['c']
        self.assertEqual(cnt, 1)
        db.close()

    def test_cleanup_old_rows(self):
        db = self._db()
        now = utcnow()
        old = '2020-01-01T00:00:00Z'
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " score, first_seen, last_seen) VALUES ('http://a/1','h1','n','CCTV1','','active',10,?,?)",
            (now, now))
        sid = db.query_one("SELECT id FROM sources WHERE url_hash='h1'")['id']
        db.execute('INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)', (sid, old))
        db.execute('INSERT INTO health_events(source_id, ts, event) VALUES (?,?,?)',
                   (sid, old, 'offline'))
        db.execute('INSERT INTO verifications(source_id, ts, result) VALUES (?,?,?)',
                   (sid, old, 'fail'))
        db.cleanup(retention_days=90)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM health_checks')['c'], 0)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM health_events')['c'], 0)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM verifications')['c'], 0)
        # sources 本体不受清理影响
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM sources')['c'], 1)
        db.close()

    def test_cleanup_checks_retention_independent(self):
        """P1-I：health_checks 独立保留期（7 天），不再与 90 天历史保留期共用。"""
        import datetime

        def ago(days):
            return (datetime.datetime.now(datetime.timezone.utc)
                    - datetime.timedelta(days=days)).strftime('%Y-%m-%dT%H:%M:%SZ')

        db = self._db()
        now = utcnow()
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " score, first_seen, last_seen) VALUES ('http://a/1','h1','n','CCTV1','','active',10,?,?)",
            (now, now))
        sid = db.query_one("SELECT id FROM sources WHERE url_hash='h1'")['id']
        db.execute('INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                   (sid, ago(3)))
        db.execute('INSERT INTO health_checks(source_id, ts, alive) VALUES (?,?,1)',
                   (sid, ago(10)))
        db.execute('INSERT INTO verifications(source_id, ts, result) VALUES (?,?,?)',
                   (sid, ago(10), 'ok'))
        db.cleanup(retention_days=90, checks_retention_days=7)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM health_checks')['c'], 1)
        self.assertEqual(db.query_one('SELECT COUNT(*) AS c FROM verifications')['c'], 1)
        db.close()

    def test_cleanup_orphan_sources(self):
        """P1-J：channel_key 为空的孤儿源按 orphan_retention_days 回收。"""
        import datetime

        def ago(days):
            return (datetime.datetime.now(datetime.timezone.utc)
                    - datetime.timedelta(days=days)).strftime('%Y-%m-%dT%H:%M:%SZ')

        db = self._db()
        rows = [
            ('h1', '', 'candidate', ago(40)),     # 孤儿 + 陈旧 -> 删
            ('h2', '', 'blacklisted', ago(40)),   # 孤儿 + 陈旧 -> 删
            ('h3', '', 'candidate', ago(5)),      # 孤儿 + 近期 -> 保留
            ('h4', 'CCTV1', 'active', ago(40)),   # 非孤儿 -> 保留
        ]
        for h, key, st, ls in rows:
            db.execute(
                "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
                " score, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?)",
                ('http://a/' + h, h, 'n', key, '', st, 10, ls, ls))
        db.cleanup(retention_days=90, dead_retention_days=0, orphan_retention_days=30)
        remain = {r['url_hash'] for r in db.query('SELECT url_hash FROM sources')}
        self.assertEqual(remain, {'h3', 'h4'})
        db.close()

    def test_cleanup_hub_tables_retention(self):
        """ARCH P2-6：playback_reports / hub_notices 的 90 天裁剪（cleanup 的 c6/c7 分支）
        此前从未实跑过，本测试钉死：超期行删除、未超期行保留。"""
        import datetime

        def ago(days):
            return (datetime.datetime.now(datetime.timezone.utc)
                    - datetime.timedelta(days=days)).strftime('%Y-%m-%dT%H:%M:%SZ')

        db = self._db()
        db.execute('INSERT INTO playback_reports(reported_at, client) VALUES (?,?)',
                   (ago(100), 'kantv'))
        db.execute('INSERT INTO playback_reports(reported_at, client) VALUES (?,?)',
                   (ago(10), 'kantv'))
        db.execute('INSERT INTO hub_notices(reported_at, code) VALUES (?,?)',
                   (ago(100), 'schema_unsupported'))
        db.execute('INSERT INTO hub_notices(reported_at, code) VALUES (?,?)',
                   (ago(10), 'schema_unsupported'))
        db.cleanup(retention_days=90)
        self.assertEqual(
            db.query_one('SELECT COUNT(*) AS c FROM playback_reports')['c'], 1)
        self.assertEqual(
            db.query_one('SELECT COUNT(*) AS c FROM hub_notices')['c'], 1)
        db.close()

    def test_lineups_pk(self):
        db = self._db()
        now = utcnow()
        db.execute(
            "INSERT INTO sources(url, url_hash, channel_name, channel_key, origin, status,"
            " score, first_seen, last_seen) VALUES ('http://a/1','h1','n','CCTV1','','active',10,?,?)",
            (now, now))
        sid = db.query_one("SELECT id FROM sources WHERE url_hash='h1'")['id']
        db.execute('INSERT INTO lineups(channel_key, source_id, rank, updated_at) VALUES (?,?,0,?)',
                   ('CCTV1', sid, now))
        with self.assertRaises(Exception):
            db.execute('INSERT INTO lineups(channel_key, source_id, rank, updated_at) VALUES (?,?,1,?)',
                       ('CCTV1', sid, now))  # PK 冲突
        db.close()

    def test_commit_failure_rolls_back_active_transaction(self):
        """commit() 自身抛错时显式回滚，不能遗留 in_transaction=True 与未提交脏数据。"""
        db = self._db()
        real_conn = db.conn

        class FailingCommitConn:
            def __getattr__(self, name):
                return getattr(real_conn, name)

            def commit(self):
                raise sqlite3.OperationalError('synthetic commit failure')

        db.conn = FailingCommitConn()
        with self.assertRaises(sqlite3.OperationalError):
            with db.transaction() as conn:
                conn.execute("INSERT INTO meta(key, value) VALUES ('dirty_tx', '1')")
        self.assertFalse(real_conn.in_transaction)

        with self.assertRaises(sqlite3.OperationalError):
            db.execute("INSERT INTO meta(key, value) VALUES ('dirty_exec', '1')")
        self.assertFalse(real_conn.in_transaction)

        db.conn = real_conn
        self.assertIsNone(db.get_meta('dirty_tx'))
        self.assertIsNone(db.get_meta('dirty_exec'))
        self.assertIsNotNone(db.change_token())
        db.close()


if __name__ == '__main__':
    unittest.main()
