# -*- coding: utf-8 -*-
"""Public offline fixtures. Never read local settings, tokens, or runtime data."""
import base64
import copy
import json
import os
import shutil
import tempfile
import threading
import unittest
from types import SimpleNamespace

from app.db import Database, utcnow
from app.config import Config, DEFAULT_SETTINGS

SERVER_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PUBLIC_CONFIG_FILES = ('channels.json', 'repos.json', 'rules.json', 'url_lists.json')

# Deliberately synthetic 16-byte vectors, unrelated to any service or subscription.
KID_HEX = '00112233445566778899aabbccddeeff'
KEY_HEX = 'ffeeddccbbaa99887766554433221100'
KID_UUID = '00112233-4455-6677-8899-aabbccddeeff'
KID_B64 = base64.urlsafe_b64encode(bytes.fromhex(KID_HEX)).decode().rstrip('=')
KEY_B64 = base64.urlsafe_b64encode(bytes.fromhex(KEY_HEX)).decode().rstrip('=')
LICENSE = json.dumps({'keys': [{'kty': 'oct', 'k': KEY_B64, 'kid': KID_B64}],
                      'type': 'temporary'})
DRM_PLAYLIST = ('#EXTM3U\n#EXTINF:-1 tvb-id="J",翡翠台\n'
                '#KODIPROP:inputstream.adaptive.manifest_type=mpd\n'
                '#KODIPROP:inputstream.adaptive.license_type=clearkey\n'
                '#KODIPROP:inputstream.adaptive.license_key=' + LICENSE + '\n'
                'https://drm.example.invalid/live.mpd\n')


def write_test_config(root, **overrides):
    """Copy only public metadata; generate explicit test settings from defaults."""
    config_dir = os.path.join(root, 'config')
    os.makedirs(config_dir, exist_ok=True)
    for name in PUBLIC_CONFIG_FILES:
        shutil.copyfile(os.path.join(SERVER_ROOT, 'config', name),
                        os.path.join(config_dir, name))
    settings = copy.deepcopy(DEFAULT_SETTINGS)
    settings['client_caps'] = {'version': 'offline-test', 'caps': {'dash_clearkey': True}}
    settings['signed_url_params_by_host'] = {
        'edgeware.tvb.com': ['sig', 'ts', 'c', 'ext_start_limit', 'int_start_limit'],
    }
    settings.update(overrides)
    with open(os.path.join(config_dir, 'settings.json'), 'w', encoding='utf-8') as handle:
        json.dump(settings, handle)


def make_config():
    """Own a temporary root for tests that need configuration but no disk fixture."""
    temporary_root = tempfile.TemporaryDirectory(prefix='iptv-offline-')
    write_test_config(temporary_root.name)
    config = Config(temporary_root.name)
    config._offline_temporary_root = temporary_root
    return config


# A measured success for tests isolating DRM, transaction or retry semantics.
HD_MEDIA = dict(width=1920, height=1080, bitrate_kbps=3200, has_audio=True, has_video=True,
                video_codec='H.264', audio_codec='AAC', fps=25, ratio=0.2)
QUALIFIED_FLV = dict(container='flv', video_codec='H.264', audio_codec='AAC', has_audio=1,
                     quality_tier='qualified', media_verified_at='2026-01-01T00:00:00Z',
                     width=1920, height=1080, quality_label='1080p', bitrate_kbps=800)


class FlvNet:
    """Bounded response and a synthetic monotonic clock, independent of the scheduler."""
    ua = 'offline'

    def __init__(self, body, elapsed=4, eof=False, idle=0):
        self.body, self.elapsed, self.eof = body, elapsed, eof
        self.idle = idle
        self.now = 0.0
        self.calls = []

    def monotonic(self):
        return self.now

    def fetch_ex(self, url, *, ua, limit, timeout, budget_s, timing, stream_window_s):
        self.calls.append((url, limit, timeout, budget_s, stream_window_s))
        if isinstance(self.body, Exception):
            raise self.body
        self.now += .25
        timing.update(first_byte=self.now, eof=self.eof)
        self.now += self.elapsed
        timing['last_byte'] = self.now - self.idle
        return 200, self.body[:limit], 'video/x-flv', 'https://edge.example.org/result'


def make_root(**settings):
    """Caller owns cleanup, including tests that replace the config before startup."""
    root = tempfile.mkdtemp(prefix='iptv-offline-')
    write_test_config(root, **settings)
    return root


def migrated_db(path, settings=None):
    db = Database(path)
    try:
        db.migrate(settings)
    except BaseException:
        db.close()
        raise
    return db


def insert_source(db, url, key='CCTV1', *, status='candidate', av=None, score=10,
                  first_seen=None, last_seen=None, **fields):
    """Use the URL as the fixture hash unless the case supplies a real digest.

    Leave optional columns absent unless specified, so SQL defaults and explicit
    NULLs remain distinguishable in migration and profile tests.
    """
    now = first_seen or utcnow()
    row = dict(url=url, url_hash=url, channel_name=key, channel_key=key, origin='test',
               status=status, av=av, score=score, first_seen=now, last_seen=last_seen or now)
    row.update(fields)
    columns = ','.join(row)
    marks = ','.join('?' * len(row))
    return db.execute(f'INSERT INTO sources({columns}) VALUES({marks})', tuple(row.values())).lastrowid


class DatabasePathCase(unittest.TestCase):
    """Migration cases own the initial schema and connection lifecycle."""

    def setUp(self):
        self.tmp = self.enterContext(tempfile.TemporaryDirectory(prefix='iptv-db-'))
        self.path = os.path.join(self.tmp, 't.db')


class ConfigCase(unittest.TestCase):
    def setUp(self):
        self.cfg = make_config()
        root = self.cfg._offline_temporary_root
        self.addCleanup(root.cleanup)
        self.tmp = root.name


class ServerCase(ConfigCase):
    """Fresh public configuration and real migrated DB for every test."""

    def setUp(self):
        super().setUp()
        self.db = migrated_db(self.cfg.db_path)
        self.addCleanup(self.db.close)


class OutputCase(ConfigCase):
    """Isolated output directory, real schema and synthetic channel metadata."""

    def setUp(self):
        super().setUp()
        self.cfg.settings['paths'].update(output_dir=os.path.join(self.tmp, 'output'),
                                          db=os.path.join(self.tmp, 'test.db'))
        self.cfg.settings['limits']['max_lines_per_channel'] = 3
        self.db = migrated_db(self.cfg.db_path)
        self.addCleanup(self.db.close)

    def set_channels(self, *names, groups=None):
        self.cfg.channels.update(channels=list(names), channel_groups=groups or {},
                                 order=[], group_index={})

    def _add(self, url, key, profile='direct', status='active', av='video(TS:H.264视频)',
             container='hls', encryption='', drm='', score=10, **fields):
        return insert_source(self.db, url, key, status=status, av=av, score=score,
                             profile=profile, container=container, encryption=encryption,
                             drm=drm, **fields)

    def _lineup(self, key, sid, rank):
        self.db.execute('INSERT INTO lineups(channel_key, source_id, rank, updated_at) VALUES (?,?,?,?)',
                        (key, sid, rank, utcnow()))

    def _read(self, name):
        with open(os.path.join(self.cfg.output_dir, name), encoding='utf-8') as handle:
            return handle.read()


def response(body, content_type='', status=200):
    return status, body, content_type


class FakeNet:
    """离线假网络：url -> (status, body, content_type)；未登记的 url 抛 KeyError。"""

    def __init__(self, responses):
        self.responses = responses

    @staticmethod
    def enc(url):
        return url

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        st, body, ct = self.responses[url]
        return response(body[:limit], ct, st)


class ProbeNet(FakeNet):
    """离线假网络：登记响应；记录每次 fetch 的 (url, limit) 供断言。"""

    ua = 'test-ua'

    def __init__(self, responses=None):
        super().__init__(responses or {})
        self.fetched = []
        self.lock = threading.Lock()

    def fetch(self, url, ua=None, limit=393216, timeout=None, budget_s=None):
        with self.lock:
            self.fetched.append((url, limit))
        if url not in self.responses:
            raise OSError('no route: %s' % url)
        return super().fetch(url, ua, limit, timeout)


class RecordingNet(FakeNet):
    """记录请求 URL 与参数的假网络。"""

    ua = 'qa'

    def __init__(self, responses=None, final_map=None, fail=None):
        super().__init__(responses or {})
        self.final_map = final_map or {}
        self.fail = fail or set()
        self.requested = []

    def fetch_ex(self, url, ua=None, limit=None, timeout=None):
        self.requested.append(url)
        if url in self.fail:
            raise OSError('simulated transient failure')
        limit = 393216 if limit is None else limit
        return (*super().fetch(url, ua, limit, timeout), self.final_map.get(url, url))

    def fetch(self, url, ua=None, limit=393216, timeout=None):
        st, body, ct, _ = self.fetch_ex(url, ua, limit, timeout)
        return st, body, ct

    def fetch_retry(self, url, ua=None, limit=393216, timeout=None, retries=None, backoff=None):
        return self.fetch(url, ua, limit, timeout)[1]


def minimal_config():
    return SimpleNamespace(settings=copy.deepcopy(DEFAULT_SETTINGS), rules={},
                           channels={'channels': ['CCTV1', '翡翠台'],
                                     'aliases': {'翡翠': '翡翠台'},
                                     't2s_map': {'臺': '台'}})
