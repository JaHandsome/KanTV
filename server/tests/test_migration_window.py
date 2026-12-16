"""Real v10 schema and startup pipeline, without threads, network or an HTTP listener."""
import json
import os
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

from app import main, schema, urlkey
from app.builder import OutputBuilder
from app.db import Database, utcnow
from app.delivery import active_routes, collect_deliverable_lines, migration_waiting, pending_channels
from app.health import HealthMonitor
from app.hub import Hub
from app.scheduler import Scheduler
from app.status import StatusProvider
from app.verifier import Verifier
from offline_fixtures import HD_MEDIA, make_config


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
              patch.object(main, 'HttpServer'), patch.object(main.signal, 'signal'),
              patch.object(Scheduler, 'start', first_tick), patch.object(Scheduler, 'join')):
            self.assertEqual(main.main([]), 0)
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
        self.assertEqual(status._coverage()['total'], 70)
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
