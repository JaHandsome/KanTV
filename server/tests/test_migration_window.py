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
from app.health import HealthMonitor
from app.hub import Hub
from app.scheduler import Scheduler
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
        products = [folder / name for name in ('live.txt', 'live.m3u', 'live.media3.json',
                                               'tvbox_lives_snippet.json')]
        for path in products:
            path.write_bytes(b'previous')
            os.utime(path, (1234567890, 1234567890))
        self.addCleanup(setattr, threading, 'excepthook', threading.excepthook)
        ran = []

        def first_tick(scheduler):
            self.addCleanup(scheduler.db.close)
            self.assertEqual(self.db.get_meta('schema_version'), '11')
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
            self.assertEqual(len(json.loads(products[2].read_bytes())['channels']), 3)

        with (patch.object(main, 'ROOT', self.cfg.root), patch.object(main, 'setup_logging'),
              patch.object(main, 'HttpServer'), patch.object(main.signal, 'signal'),
              patch.object(Scheduler, 'start', first_tick), patch.object(Scheduler, 'join')):
            self.assertEqual(main.main([]), 0)
        self.assertEqual(ran, ['verify', 'probe', 'discovery', 'rebuild'])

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

    def test_empty_cold_start_still_serves_200(self):
        self.db.execute("UPDATE sources SET status='candidate'")
        self.db.migrate()
        self.assertEqual(Hub(self.cfg, self.db).subscription_response('hls-ts')[0], 200)

    def test_unranked_sources_also_rotate_by_channel(self):
        self.db.migrate()
        self.db.execute("UPDATE sources SET quality_tier='qualified'")
        self.db.execute('DELETE FROM lineups')
        self.cfg.settings['active_reverify_per_round'] = 3
        picked = Verifier(self.cfg, self.db, None)._active_reverify()
        self.assertEqual({r['channel_key'] for r in picked}, set(self.keys))
