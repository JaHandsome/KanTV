"""Offline tests for time-of-day selection, bounded Range measurements and delivery."""
import http.client
import io
import json
import socket
import threading
import time
from pathlib import Path
from unittest.mock import Mock, patch
from urllib.error import HTTPError

from app.builder import OutputBuilder
from app.delivery import active_routes, collect_deliverable_lines, landing_key
from app.health import HealthMonitor
from app.hub import Hub
from app.net import NetClient, _PinnedRedirectHandler
from app.range_probe import plain_playlist, range_validator
from app.status import StatusProvider
from app.throughput import peak_start
from app.verifier import Verifier, probe, probe_m3u8
from docker_private_sources_fixture import make_ts_video
from offline_fixtures import OutputCase, QUALIFIED_FLV, insert_source


NOW = '2026-12-19T13:00:00Z'
HD = dict(width=1920, height=1080, has_audio=1, bitrate_kbps=4200,
          quality_tier='qualified', media_verified_at='2026-12-10T00:00:00Z')


class TestPeak(OutputCase):
    def setUp(self):
        super().setUp()
        self.set_channels('A')
        self.monitor = HealthMonitor(self.cfg, self.db, None)
        self.enterContext(patch('app.health.utcnow', return_value=NOW))
        self.enterContext(patch('app.delivery.utcnow', return_value=NOW))

    def check(self, sid, ratio, ts=NOW, *, ttfb=None, playlist=None, dual=None):
        self.db.execute("""INSERT INTO throughput_checks(source_id, ts, ratio, ok, ttfb_ms,
                           playlist_ms, dual_ratio) VALUES (?,?,?,?,?,?,?)""",
                        (sid, ts, ratio, ratio is not None, ttfb, playlist, dual))

    def save(self, sid):
        self.monitor.apply_throughput_scores()
        self.monitor.rebuild_lineups()
        return self.db.query_one("SELECT score,quality_tier FROM sources WHERE id=?", (sid,))

    def test_hot_reload_validates_hours_and_keeps_last_good_domain(self):
        path = Path(self.tmp, 'config', 'settings.json')
        self.assertEqual(self.cfg.settings['health']['peak_hours_cst'], [20, 23])
        for hours in ([7, 11], [9, 9], [20, 3], [-1, 23], [10, 25], [False, 4],
                      [12, 20.5], [20], '20,23', None):
            with self.subTest(hours=hours):
                path.write_text(json.dumps({'health': {'peak_hours_cst': hours}}))
                self.cfg.reload()
                self.assertEqual(self.cfg.settings['health']['peak_hours_cst'], [7, 11])
        self.assertEqual(peak_start('2026-12-19T01:00:00Z', [7, 11]), '2026-12-18T23:00:00Z')

    def test_priority_by_site_day_then_recent_evenings_then_regular_and_verification_floor(self):
        sid = self._add('https://one.invalid/t.m3u8', 'A', **HD)

        def ratios(now=NOW):
            return next(active_routes(self.db, ['A'], 3, now=now))['ratios']

        self.check(sid, 1.9, '2026-12-11T12:10:00Z')
        for hour in ('02', '03', '04'):
            self.check(sid, .3, f'2026-12-19T{hour}:00:00Z')
        self.assertEqual(ratios(), [.3] * 3)
        self.check(sid, 1.6, '2026-12-18T14:59:59Z')
        self.check(sid, .2, '2026-12-18T15:00:00Z')
        self.assertEqual(ratios(), [1.6])
        self.assertEqual(ratios('2026-12-19T11:59:59Z'), [.3] * 3)
        self.check(sid, 1.84, '2026-12-19T12:00:00Z')
        self.assertEqual(ratios('2026-12-19T12:00:00Z'), [1.84])
        self.assertEqual(ratios('2026-12-19T15:00:00Z'), [1.84, .3, .3])
        self.assertEqual(Verifier(self.cfg, self.db, None)._clean_line_counts(['A']), {'A': 0})
        channel, = StatusProvider(self.cfg, self.db)._coverage()['channels']
        self.assertEqual(channel['ratio'], 1.84)
        self.db.execute('UPDATE sources SET media_verified_at=NULL, last_verified=?', (NOW,))
        self.assertEqual(ratios(), [])
        self.check(sid, .12)
        self.assertEqual(ratios(), [.12])
        self.assertEqual(self.db.query_one('SELECT COUNT(*) AS n FROM throughput_checks')['n'], 8)

    def test_flv_first_evening_collapse_loses_to_healthy_flv_then_two_good_checks_recover(self):
        bad = self._add('https://bad.invalid/live.flv', 'A', score=950, **QUALIFIED_FLV)
        good = self._add('https://good.invalid/live.flv', 'A', score=400, **QUALIFIED_FLV)
        self.check(good, 1.)
        self.check(bad, .30, '2026-12-19T03:00:00Z')
        self.check(bad, 1.30, '2026-12-19T11:00:00Z')
        self.check(bad, 1.84)
        self.assertEqual(self.save(bad), dict(score=48, quality_tier='qualified'))
        self.assertEqual(self.db.query_one('SELECT source_id FROM lineups')['source_id'], good)
        self.check(bad, 1.50)
        self.assertEqual(self.save(bad)['quality_tier'], 'slow')
        for ratio, tier in ((.3, 'slow'), (1.6, 'slow'), (.3, 'slow'), (1.35, 'qualified')):
            self.check(bad, ratio)
            self.assertEqual(self.save(bad)['quality_tier'], tier)
        self.assertEqual(self.db.query_one('SELECT source_id FROM lineups')['source_id'], bad)

    def test_spikes_and_fast_transfer_with_queued_request_cannot_win(self):
        bad = self._add('https://bad.invalid/a.m3u8', 'A', score=950, **HD)
        good = self._add('https://good.invalid/a.m3u8', 'A', score=250, **HD)
        self.check(good, .12)
        for ratio, ttfb, playlist in ((.1, 6000, 30), (.1, 30, 8000), (1.15, 30, 30), (None, None, None)):
            with self.subTest(ratio=ratio, ttfb=ttfb, playlist=playlist):
                self.check(bad, .1)
                self.check(bad, .1)
                self.assertEqual(self.save(bad)['score'], 950)
                self.check(bad, ratio, ttfb=ttfb, playlist=playlist)
                self.assertLess(self.save(bad)['score'], 100)
                self.assertEqual(self.db.query_one('SELECT source_id FROM lineups WHERE rank=0')['source_id'], good)
                self.check(bad, .1)
                self.assertLess(self.save(bad)['score'], 100)

    def test_timeout_cannot_beat_a_second_healthy_line_on_the_same_landing(self):
        bad = self._add('https://bad.invalid/live.m3u8', 'A', score=1000, **HD)
        good = [self._add(f'https://edge{i}.good.invalid/live.m3u8', 'A', score=25, **HD)
                for i in range(2)]
        for sid in [bad, *good]:
            self.check(sid, .1)
        self.db.execute("""INSERT INTO health_checks(source_id,ts,alive,latency_ms,reason)
                           VALUES (?,?,0,8000,'TimeoutError')""", (bad, NOW))
        self.assertEqual(self.save(bad)['score'], 40)
        self.assertEqual([r['source_id'] for r in self.db.query('SELECT * FROM lineups ORDER BY rank')],
                         [*good, bad])

    def test_primary_then_diverse_dual_then_one_flv_in_snapshot_fallback_static_and_hub(self):
        primary = self._add('https://one.invalid/primary.m3u8', 'A', score=10, **HD)
        first = self._add('https://one.invalid/dual.m3u8', 'A', score=990, **HD)
        other = self._add('https://two.invalid/dual.m3u8', 'A', score=880, **HD)
        flv = self._add('https://three.invalid/live.flv', 'A', score=999, **QUALIFIED_FLV)
        self.check(primary, .5)
        for sid in (first, other):
            self.check(sid, 1.50, ttfb=90, dual=.80)
        self.save(first)
        self.assertEqual([r['source_id'] for r in self.db.query('SELECT * FROM lineups ORDER BY rank')],
                         [primary, other, first])
        for n in range(1, 5):
            self.assertEqual([r['id'] for r in collect_deliverable_lines(self.db, ['A'], n)['A']],
                             [primary, other, first, flv][:n])
        self.cfg.settings['limits']['max_lines_per_channel'] = 4
        builder = OutputBuilder(self.cfg, self.db)
        routes = Hub(self.cfg, self.db).build_subscription('hls-ts,flv')['channels'][0]['routes']
        urls = [r['url'] for r in routes]
        self.assertEqual(urls, [r['url'] for r in builder._collect_media3_items()[0]['lines']])
        self.assertEqual(builder._collect_items()[0]['urls'], urls[:3])
        self.assertTrue(all(a['score'] > b['score'] for a,b in zip(routes, routes[1:])))
        # New single-connection primary displaces a ranked backup before the next rebuild.
        recovered = self._add('https://four.invalid/live.m3u8', 'A', score=1, **HD)
        self.assertEqual([r['id'] for r in collect_deliverable_lines(self.db, ['A'], 2)['A']],
                         [primary, recovered])
        self.db.execute('DELETE FROM lineups')
        self.assertEqual([r['id'] for r in collect_deliverable_lines(self.db, ['A'], 3)['A']],
                         [primary, recovered, other])
        self.check(other, 1.5, ttfb=90, dual=.81)
        self.assertEqual(self.save(other)['quality_tier'], 'slow')
        self.check(first, .3)
        self.assertEqual(self.save(first)['quality_tier'], 'slow')
        self.check(first, .3)
        self.assertEqual(self.save(first)['quality_tier'], 'qualified')

    def test_shared_landing_serializes_whole_probes_without_blocking_other_sites(self):
        for i in range(4):
            sid = self._add(f'https://entry{i}.invalid/video.m3u8', 'A', **HD)
            self.db.set_meta('landing:' + str(sid), landing_key(f'edge{i}.site{i%2}.invalid'))
        barrier = threading.Barrier(2, timeout=3)
        lock = threading.Lock()
        active = set()
        overlap = []

        def measure(row):
            site = row['landing']
            with lock:
                if site in active:
                    overlap.append(site)
                active.add(site)
            barrier.wait()
            time.sleep(.005)
            with lock:
                active.remove(site)
            return 1, .2, 1000, 200, ''

        with patch.object(self.monitor, 'probe_throughput', side_effect=measure):
            self.assertEqual(self.monitor._run_throughput_round(1), dict(probed=4, ok=4, fail=0))
        self.assertEqual(overlap, [])

    def test_dual_keyformat_disqualifies_spare_for_frequent_checks_and_feedback(self):
        key = 'a' * 40
        sid = self._add('https://media.invalid/live.m3u8', 'A', url_key=key,
                        **dict(HD, quality_tier='dual'))
        hub = Hub(self.cfg, self.db)
        hub.record_feedback({'results': [dict(channel_id='A', url_key=key, outcome='ok')]})
        for keyformat, ids, probe in (('', [sid], 'ok'), ('identity', [], 'fail')):
            with self.subTest(keyformat=keyformat):
                self.db.execute('UPDATE sources SET keyformat=? WHERE id=?', (keyformat, sid))
                targets = self.monitor._probe_targets(['active'], sid + 1)
                self.assertEqual([row['id'] for row in targets], ids)
                self.assertEqual(hub.feedback_summary()['channels'][0]['routes'][0]['probe'], probe)


class Response:
    """Feed NetClient._read_body without any socket connection or listening port."""
    def __init__(self, url, status, headers, data, first, finish):
        self.url = url
        self.status = status
        self.headers = headers
        self.length = int(headers['Content-Length'])
        self.body = io.BytesIO(data)
        self.fp = Mock(spec=socket.socket)
        self.first, self.finish = first, finish

    def geturl(self):
        return self.url

    def read1(self, size):
        if self.body.tell() == 0:
            self.first()
        chunk = self.body.read(size)
        self.length -= len(chunk)
        if not self.length:
            self.finish()
        return chunk

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.body.close()


class TestRange(OutputCase):
    def setUp(self):
        super().setUp()
        self.set_channels('A')
        self.net = NetClient(self.cfg)
        self.monitor = HealthMonitor(self.cfg, self.db, self.net)
        self.now = 1.
        self.net._opener.open = self.open
        for module in ('net', 'verifier', 'health', 'range_probe'):
            self.enterContext(patch('app.' + module + '.time', self))
        self.url = 'https://entry.invalid/live.m3u8'
        self.edge = 'https://a.cdn.invalid/'
        self.segments = {name: make_ts_video(marker=i, padding=5600) for i, name in enumerate('ab')}
        self.playlist = b'#EXTM3U\n#EXTINF:2,\na\n#EXTINF:2,\nb\n'
        self.wait = .2
        self.elapsed = 2.8
        self.headers = {'Accept-Ranges': 'bytes', 'ETag': '"stable"'}
        self.requests = []
        self.ranges = []
        self.error = None
        self.barrier = threading.Barrier(2, timeout=2)

    def monotonic(self):
        return self.now

    def time(self):
        return 0

    def open(self, request, timeout):
        url = request.full_url
        self.requests.append(url)
        if url == self.url:
            self.now += .12
            return Response(url, 200, {'Content-Length': str(len(self.playlist))}, self.playlist,
                            lambda: None, lambda: None)
        name = url.rsplit('/', 1)[-1]
        body = self.segments[name]
        headers = dict(self.headers, **{'Content-Length': str(len(body))})
        if not request.has_header('Range'):
            start = self.now
            return Response(self.edge + name, 200, headers, body,
                            lambda: setattr(self, 'now', start + self.wait),
                            lambda: setattr(self, 'now', start + self.elapsed))

        self.ranges.append((url, request.get_header('Range'), request.get_header('If-range')))
        self.assertEqual(request.get_header('Accept-encoding'), 'identity')
        start = self.now
        self.barrier.wait()
        if self.error in (403, 429):
            raise HTTPError(url, self.error, '', {'Retry-After': '7200'}, None)
        if self.error == 'connect':
            raise ConnectionResetError
        lo, hi = map(int, request.get_header('Range')[6:].split('-'))
        headers['Content-Range'] = f'bytes {lo}-{hi}/{len(body)}'
        data = body[lo:hi+1]
        headers['Content-Length'] = str(len(data))
        if self.error == 'short':
            data = data[:-1]
        if self.error == 'corrupt':
            data = bytes(len(data))
        if isinstance(self.error, dict):
            headers.update(self.error)
        return Response(url, 200 if self.error == 200 else 206, headers, data, lambda: None,
                        lambda: setattr(self, 'now', start + 1.02))

    def measure(self, **overrides):
        row = dict(HD, url=self.url, container='hls')
        row.update(overrides)
        check = self.monitor.probe_throughput(row)
        self.assertEqual(check[0], 1)
        return row

    def test_single_and_dual_are_separate_and_exactly_two_matching_parts(self):
        sid = self._add(self.url, 'A', **HD)
        self.assertEqual(self.monitor._run_throughput_round(1), dict(probed=1, ok=1, fail=0))
        check = self.db.query_one('SELECT * FROM throughput_checks')
        self.assertEqual((check['ratio'], check['download_ms'], check['ttfb_ms'], check['transfer_ms'],
                          check['playlist_ms']), (1.4, 5600, 200, 5200, 120))
        self.assertAlmostEqual(check['dual_ratio'], .51)
        n = len(self.segments['b'])
        self.assertCountEqual(self.ranges, [(self.edge+'b', value, '"stable"')
                                           for value in (f'bytes=0-{n//2-1}', f'bytes={n//2}-{n-1}')])
        self.assertEqual(len(self.requests), 5)
        self.assertEqual(self.db.get_meta(f'landing:{sid}'), landing_key(self.edge))
        self.assertEqual(self.db.query_one('SELECT quality_tier FROM sources')['quality_tier'], 'dual')

    def test_rejected_single_candidate_can_enter_only_as_measured_backup(self):
        insert_source(self.db, self.url, 'A', container='hls')
        stats = Verifier(self.cfg, self.db, self.net).run()
        self.assertEqual(stats['ok'], 1)
        self.assertEqual(len(self.ranges), 2)
        row = self.db.query_one('SELECT * FROM sources')
        self.assertEqual((row['status'], row['height'], row['quality_tier']), ('active', 1080, 'dual'))
        check = self.db.query_one('SELECT * FROM throughput_checks')
        self.assertAlmostEqual(check['ratio'], 1.4)
        self.assertAlmostEqual(check['dual_ratio'], .51)
        self.monitor.rebuild_lineups()
        self.assertEqual(collect_deliverable_lines(self.db, ['A'], 1)['A'][0]['id'], row['id'])

    def test_range_uses_configured_quality_unless_explicitly_overridden(self):
        self.edge = 'https://entry.invalid/'
        self.cfg.settings['quality']['min_deliverable_height'] = 2160
        result = probe_m3u8(self.net, self.url, None, allow_range=True)
        self.assertEqual(result['verdict_reason'], 'below_min_resolution')
        self.assertFalse(self.net.range_probe._busy)
        self.assertFalse(self.ranges)
        result = probe_m3u8(self.net, self.url, None, allow_range=True, quality={'min_deliverable_height': 1080})
        self.assertAlmostEqual(result['dual_ratio'], .51)
        self.assertEqual(len(self.ranges), 2)

    def test_hls_and_dash_keep_first_attempt_timing_and_exclude_gate_init_and_key_from_playlist(self):
        from test_verifier_dash import _dash_net

        dash = _dash_net()
        hls = dict(self.segments, c=make_ts_video(marker=2, padding=5600), init=b'init', key=bytes(16))
        hls['live.m3u8'] = (b'#EXTM3U\n#EXT-X-MAP:URI="init"\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n'
                            b'#EXTINF:2,\na\n#EXTINF:2,\nb\n#EXTINF:2,\nc\n')
        acquire = self.net.gate.acquire

        def queued(timeout):
            self.now += .75
            return acquire(timeout=timeout)

        def respond(request, timeout):
            url = request.full_url
            name = url.rsplit('/', 1)[-1]
            body = dash.fetch_ex(url)[1] if url.startswith('http://x/') else hls[name]
            first = name in ('a', 'seg-1.cmfv')
            if first and failure == 'timeout':
                self.now += 2.8
                raise TimeoutError
            short = first and failure == 'short'
            headers = {'Content-Length': str(len(body) + int(short))}
            if name.endswith(('.mpd', '.m3u8')) or name in ('init', 'init.cmfv', 'key'):
                self.now += .1 if name.endswith(('.mpd', '.m3u8')) else .25
                return Response(url, 200, headers, body, lambda: None, lambda: None)
            start = self.now
            return Response(url, 200, headers, body,
                            lambda: setattr(self, 'now', start + (.05 if first else .2)),
                            lambda: setattr(self, 'now', start + (2.8 if short else .4)))

        self.net.gate.acquire = queued
        self.net._opener.open = respond
        for url, startup in ((self.url, 650), ('http://x/v.mpd', 400)):
            for failure in (None, 'timeout', 'short'):
                with (self.subTest(url=url, failure=failure),
                      patch('app.verifier._aes_cbc_decrypt', side_effect=lambda data, *a, **kw: data)):
                    result = probe(self.net, url)
                    self.assertEqual(result['sample_count'], 2 if failure else 3)
                    self.assertEqual(result['playlist_ms'], 100)
                    self.assertEqual(result['startup_ms'], None if failure == 'timeout' else startup)
                    self.assertEqual(result['ttfb_ms'], 200)
                    self.assertEqual(result['download_ms'], 800 if failure else 1200)
                    self.assertFalse(self.net.range_probe._busy)

    def test_cooldowns_log_only_digest_reason_and_bounded_seconds_and_expire(self):
        probe = self.net.range_probe
        site = landing_key(self.edge)
        headers = {'Retry-After': '999999', 'Authorization': 'private'}
        with self.assertLogs('range_probe', 'WARNING') as logs:
            probe.cooldown(site, None, 'mismatch')
            probe.cooldown(site, headers, 'http_429')
            probe.cooldown(site, None, 'timeout')  # No extension.
            probe.cooldown(self.url, None, self.edge)
        self.assertEqual(logs.output, [
            f'WARNING:range_probe:site={site[:12]} reason=mismatch cooldown_s=3600',
            f'WARNING:range_probe:site={site[:12]} reason=http_429 cooldown_s=86400',
            'WARNING:range_probe:site=unknown reason=unknown cooldown_s=3600',
        ])
        self.assertEqual(probe.active_cooldown_count(), 2)
        self.now += 3600
        self.assertEqual(probe.active_cooldown_count(), 1)
        self.assertEqual(set(probe._until), {site})
        self.now += 82800
        self.assertEqual(probe.active_cooldown_count(), 0)
        self.assertFalse(probe._until)

    def test_range_failure_codes_do_not_include_request_details(self):
        for error, reason in ((403, 'http_403'), (429, 'http_429'), ('corrupt', 'mismatch')):
            self.error = error
            self.now += 86401
            with self.assertLogs('range_probe', 'WARNING') as logs:
                self.assertIsNone(self.measure()['dual_ratio'])
            for line in logs.output:
                self.assertRegex(line, rf'^WARNING:range_probe:site=[0-9a-f]{{12}} reason={reason} cooldown_s=\d+$')

    def test_retry_after_is_bounded_for_seconds_dates_and_invalid_values(self):
        probe = self.net.range_probe
        for i, (value, seconds) in enumerate((
                ('', 3600), ('-9', 3600), ('0', 3600), ('3599', 3600), ('3601', 3601),
                ('NaN', 3600), ('inf', 3600), ('-inf', 3600), ('1e300', 3600),
                (float('nan'), 3600), (float('inf'), 3600), (None, 3600),
                ('86400', 86400), ('86401', 86400), ('9' * 10000, 86400),
                ('0' * 10000 + '7200', 7200), ('Thu, 01 Jan 1970 02:00:00 GMT', 7200),
                ('Fri, 31 Dec 9999 23:59:59 GMT', 86400))):
            with self.subTest(case=i):
                probe.cooldown(i, {'Retry-After': value})
                self.assertEqual(probe._until[i] - self.now, seconds)
                probe.cooldown(i, None)
                self.assertEqual(probe._until[i] - self.now, seconds)

    def test_concurrent_reverification_excludes_site_wait_and_keeps_last_site_through_range(self):
        # Real worker threads, site lock and two global permits, with virtual response times.
        self.cfg.settings['limits'].update(net_concurrency=2, media_concurrency=2)
        net = NetClient(self.cfg)
        slow = 'https://other.invalid/live.m3u8'
        self._add(slow, 'A', **HD)
        dual = self._add(self.url, 'A', **dict(HD, quality_tier='dual'))
        self.playlist = self.playlist.replace(b',\n', b',\n' + self.edge.encode())
        source = threading.local()
        slow_started, dual_waiting = threading.Event(), threading.Event()
        dual_last, slow_waiting = threading.Event(), threading.Event()
        acquire, release = net.range_probe.acquire, net.range_probe.release
        waits, released_after = [], []

        def respond(request, timeout):
            if request.full_url in (slow, self.url):
                source.slow = request.full_url == slow
                source.index = 0
                if source.slow:
                    body = self.playlist.replace(b'EXTINF:2', b'EXTINF:6')
                    return Response(slow, 200, {'Content-Length': str(len(body))}, body,
                                    lambda: None, lambda: None)
            return self.open(request, timeout)

        def take(site, timeout):
            source.index += 1
            if source.slow and source.index == 1:
                acquire(site, timeout)
                slow_started.set()
                self.assertTrue(dual_waiting.wait(3))
            elif not source.slow and source.index == 1:
                self.assertTrue(slow_started.wait(3))
                before = self.now
                dual_waiting.set()
                acquire(site, timeout)
                waits.append(self.now - before)
            elif source.slow:
                self.assertTrue(dual_last.wait(3))
                slow_waiting.set()
                acquire(site, timeout)
            else:
                acquire(site, timeout)
                dual_last.set()
                self.assertTrue(slow_waiting.wait(3))

        def give_back(site):
            if not source.slow and source.index == 2:
                released_after.append(len(self.ranges))
            release(site)

        net._opener.open = respond
        net.range_probe.acquire = take
        net.range_probe.release = give_back
        stats = Verifier(self.cfg, self.db, net).run_active_reverify()
        self.assertEqual((stats['batch'], stats['ok'], stats['abnormal']), (2, 2, 0))
        self.assertGreaterEqual(waits[0], 2.5)
        self.assertEqual(released_after, [2])
        row = self.db.query_one('''SELECT s.quality_tier,s.startup_ms,s.base_score,s.score,
                                  t.playlist_ms,t.ttfb_ms,t.dual_ratio FROM sources s
                                  JOIN throughput_checks t ON t.source_id=s.id WHERE s.id=?''', (dual,))
        self.assertEqual((row['playlist_ms'], row['startup_ms'], row['ttfb_ms']), (120, 320, 200))
        self.assertGreaterEqual(row['base_score'], 600)
        self.assertEqual(row['score'], round(row['base_score'] * .05))
        self.assertEqual(row['quality_tier'], 'dual')
        self.assertAlmostEqual(row['dual_ratio'], .51)
        self.assertFalse(net.range_probe._busy)

    def test_redirect_retains_only_the_final_site_and_releases_on_rejection_and_cooldown(self):
        handler = _PinnedRedirectHandler(self.net)
        handler.parent = Mock()
        handler.parent.open.side_effect = self.open
        site = landing_key(self.edge)
        acquire = self.net.range_probe.acquire

        def queued(target, timeout):
            if target == site:
                self.now += 2.6
            acquire(target, timeout)

        def redirect(request, timeout):
            if request.full_url == self.url or request.has_header('Range'):
                return self.open(request, timeout)
            self.now += .04
            request.timeout = timeout
            headers = http.client.HTTPMessage()
            headers['Location'] = self.edge + request.full_url.rsplit('/', 1)[-1]
            return handler.http_error_302(request, io.BytesIO(), 302, 'Found', headers)

        self.net._opener.open = redirect
        self.net.range_probe.acquire = queued
        self.error = 429
        result = probe_m3u8(self.net, self.url, None, allow_range=True)
        self.assertEqual((result['playlist_ms'], result['startup_ms'], result['ttfb_ms']), (120, 360, 240))
        self.assertEqual(result['verdict_reason'], 'slow')
        self.assertEqual(len(self.ranges), 2)
        self.assertEqual(set(self.net.range_probe._until), {site})
        self.assertFalse(self.net.range_probe._busy)
        self.error = None
        self.assertIsNone(self.measure()['dual_ratio'])
        self.assertEqual(len(self.ranges), 2)
        self.assertFalse(self.net.range_probe._busy)
        self.now += 7201
        self.assertAlmostEqual(self.measure()['dual_ratio'], .51)
        self.assertFalse(self.net.range_probe._busy)

    def test_feedback_preserves_backup_but_failed_range_reverification_revokes_it(self):
        insert_source(self.db, self.url, 'A', container='hls', url_key='a' * 40)
        verifier = Verifier(self.cfg, self.db, self.net)
        self.assertEqual(verifier.run()['ok'], 1)
        self.monitor.rebuild_lineups()
        hub = Hub(self.cfg, self.db)
        snapshot = hub.build_subscription('hls-ts')['channels']
        before = self.db.query_one('SELECT status,quality_tier,score FROM sources')
        route, = snapshot[0]['routes']
        hub.record_feedback({'results': [dict(outcome='fail', url_key=route['url_key'])]})
        self.assertEqual(self.db.query_one('SELECT status,quality_tier,score FROM sources'), before)
        self.assertIsNotNone(route['media']['verified_at'])
        route['media']['verified_at'] = None  # 回流只清空复验时间
        self.assertEqual(hub.build_subscription('hls-ts')['channels'], snapshot)
        self.error = 429
        self.assertEqual(verifier.run_active_reverify()['abnormal'], 1)
        self.monitor.rebuild_lineups()
        self.assertFalse(collect_deliverable_lines(self.db, ['A'], 1))
        self.assertEqual(self.db.query_one('SELECT status,quality_tier FROM sources'),
                         dict(status='active', quality_tier='slow'))
        old, new = self.db.query('SELECT * FROM throughput_checks ORDER BY id')
        self.assertAlmostEqual(old['dual_ratio'], .51)
        self.assertIsNone(new['dual_ratio'])
        self.assertAlmostEqual(new['ratio'], 1.4)

    def test_gate_rejects_missing_or_unsafe_evidence(self):
        for attrs in (dict(encryption='aes128'), dict(drm='widevine'), dict(container='ts'),
                      dict(height=720), dict(has_audio=0), dict(width=None), dict(bitrate_kbps=449),
                      dict(quality_tier='pending')):
            with self.subTest(attrs=attrs):
                self.assertIsNone(self.measure(**attrs)['dual_ratio'])
        original = self.playlist
        for tag in (b'KEY', b'MAP', b'BYTERANGE', b'PART', b'PART-INF', b'PRELOAD-HINT', b'SERVER-CONTROL',
                    b'RENDITION-REPORT', b'SKIP', b'SESSION-KEY'):
            self.playlist = original + b'#EXT-X-' + tag + b':x\n'
            self.assertFalse(plain_playlist(self.playlist))
            self.assertIsNone(self.measure()['dual_ratio'])
        self.playlist = original
        for self.elapsed, self.wait in ((1.89, .1), (4.41, .1), (2.8, 1.5), (8.1, 8)):
            self.assertIsNone(self.measure()['dual_ratio'])
        self.assertFalse(self.ranges)
        self.elapsed, self.wait = 2.8, .1
        self.net.concurrency = 1
        self.assertIsNone(self.measure()['dual_ratio'])
        self.assertFalse(self.ranges)

    def test_header_gate_is_strict_about_framing_size_and_validator(self):
        n = 1 << 20
        for overrides in ({'Accept-Ranges': 'none'}, {'ETag': 'W/"x"'}, {'ETag': 'unquoted'},
                          {'ETag': '', 'Last-Modified': 'bad'}, {'Transfer-Encoding': 'chunked'},
                          {'Content-Range': 'x'}, {'Content-Length': '42'}, {'Content-Encoding': 'gzip'}):
            headers = {**self.headers, 'Content-Length': str(n), **overrides}
            self.assertIsNone(range_validator(200, headers, n))
        for length in (n-1, 16*n+1):
            self.assertIsNone(range_validator(200, {**self.headers, 'Content-Length': str(length)}, length))
        self.assertIsNone(range_validator(206, {**self.headers, 'Content-Length': str(n)}, n))
        duplicate = http.client.HTTPMessage()
        for key, value in self.headers.items():
            duplicate[key] = value
        for _ in range(2):
            duplicate['Content-Length'] = str(n)
        self.assertIsNone(range_validator(200, duplicate, n))
        self.headers = {'Accept-Ranges': 'bytes', 'Last-Modified': 'Wed, 21 Oct 2015 07:28:00 GMT'}
        self.assertAlmostEqual(self.measure()['dual_ratio'], .51)
        self.assertEqual([r[2] for r in self.ranges], [self.headers['Last-Modified']] * 2)

    def test_refusal_or_invalid_partial_response_cools_the_whole_landing_without_retry(self):
        for i, self.error in enumerate((403, 429, 200, 'connect', 'short', 'corrupt',
                                        {'Content-Range': 'bytes 0-99/100'},
                                        {'Content-Length': '42'}, {'ETag': '"changed"'},
                                        {'Transfer-Encoding': 'chunked'}, {'Content-Encoding': 'gzip'})):
            with self.subTest(error=self.error):
                self.edge = f'https://a.site{i}.invalid/'
                before = len(self.ranges)
                self.assertIsNone(self.measure()['dual_ratio'])
                self.assertEqual(len(self.ranges), before+2)
                self.edge = f'https://b.site{i}.invalid/'
                if self.error in (403, 429):
                    self.now += 4000  # Still inside Retry-After, beyond the default cooldown.
                self.assertIsNone(self.measure()['dual_ratio'])
                self.assertEqual(len(self.ranges), before+2)
        self.error = None
        self.now += 7201
        self.assertAlmostEqual(self.measure()['dual_ratio'], .51)

    def test_long_ttfb_is_not_hidden_by_fast_body(self):
        self.elapsed, self.wait = 6.1, 6
        self.playlist = self.playlist.replace(b'EXTINF:2,', b'EXTINF:12,')
        self._add(self.url, 'A', score=900, **HD)
        self.monitor._run_throughput_round(2)
        row = self.db.query_one('SELECT * FROM throughput_checks')
        self.assertEqual((row['ttfb_ms'], row['transfer_ms'], row['download_ms']), (6000, 200, 12200))
        self.assertIsNone(row['dual_ratio'])
        self.assertLess(self.db.query_one('SELECT score FROM sources')['score'], 40)
        self.assertFalse(self.ranges)

    def test_guard_moves_to_redirect_target_and_releases_after_error(self):
        handler = _PinnedRedirectHandler(self.net)
        handler.parent = Mock()

        def redirected(request, timeout):
            site = landing_key(request.full_url)
            with self.assertRaises(TimeoutError):
                self.net.range_probe.acquire(site, 0)
            raise HTTPError(request.full_url, 429, '', {'Retry-After': 'Thu, 01 Jan 1970 02:00:00 GMT'}, None)

        def redirect(request, timeout):
            request.timeout = timeout
            headers = http.client.HTTPMessage()
            headers['Location'] = self.edge + 'b'
            return handler.http_error_302(request, io.BytesIO(), 302, 'Found', headers)

        handler.parent.open.side_effect = redirected
        with self.assertLogs('range_probe', 'WARNING') as logs:
            with patch.object(self.net._opener, 'open', side_effect=redirect), self.assertRaises(HTTPError):
                self.net.fetch_ex(self.url, timing={}, require_complete=True)
        self.assertEqual(logs.output, [
            f'WARNING:range_probe:site={landing_key(self.edge)[:12]} reason=http_429 cooldown_s=7200',
        ])
        for url in (self.url, self.edge):
            site = landing_key(url)
            self.net.range_probe.acquire(site, 0)
            self.net.range_probe.release(site)
        self.now += 4000
        self.assertIsNone(self.measure()['dual_ratio'])
        self.assertFalse(self.ranges)
        self.now += 4000
        self.assertAlmostEqual(self.measure()['dual_ratio'], .51)

    def test_range_redirect_is_not_followed(self):
        handler = _PinnedRedirectHandler(self.net)
        handler.parent = Mock()
        original = self.open

        def redirect(request, timeout):
            if not request.has_header('Range'):
                return original(request, timeout)
            headers = http.client.HTTPMessage()
            headers['Location'] = 'https://another.invalid/elsewhere'
            return handler.http_error_302(request, io.BytesIO(), 302, 'Found', headers)

        with patch.object(self.net._opener, 'open', side_effect=redirect):
            self.assertIsNone(self.measure()['dual_ratio'])
        handler.parent.open.assert_not_called()
        self.assertIsNone(self.measure()['dual_ratio'])
        self.assertFalse(self.ranges)
