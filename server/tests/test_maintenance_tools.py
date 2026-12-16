"""运维工具只在合成临时目录上运行，不读本机配置或样本。"""
import base64
from contextlib import redirect_stdout, redirect_stderr
import io
import json
from pathlib import Path
import runpy
import sqlite3
import ssl
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.config import Config
from app.db import Database
from app.net import NetClient
from tools import make_hk_test_subscription as hk
from tools import nas_probe_real as nas
from offline_fixtures import write_test_config
from tools import export_urlkey_vectors as vectors
from tools import probe_mpd_segments as mpd
from tools import renormalize_channels as channels


class TestMaintenanceTools(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        write_test_config(str(self.root))
        self.cfg = Config(str(self.root))
        self.output = io.StringIO()

    def _seed(self):
        db = Database(self.cfg.db_path)
        self.addCleanup(db.close)
        db.migrate()
        db.execute("INSERT INTO sources(url,url_hash,channel_name,channel_key,origin,status,"
                   "container,first_seen,last_seen) VALUES (?,?,?,'','','active','hls','','')",
                   ('https://synthetic.invalid/private-marker?x=fixture', 'sample', 'CCTV1'))
        return db

    def _files(self):
        # 活库读者通过已有 -shm 协调读锁。核对它未新建或删除，其余文件逐字节核对。
        return {p.relative_to(self.root): None if p.name.endswith('-shm') else
                (p.stat().st_mtime_ns, p.read_bytes() if p.is_file() else None)
                for p in self.root.rglob('*')}

    def _dry(self, expected):
        before = self._files()
        self.output = io.StringIO()
        with (patch.object(channels, 'ROOT', str(self.root)), redirect_stdout(self.output),
              patch.object(channels, 'setup_logging') as logging,
              patch.object(channels, 'Database') as database,
              patch.object(sqlite3, 'connect', wraps=sqlite3.connect) as connect):
            self.assertEqual(channels.main(['--dry-run']), expected)
            logging.assert_not_called()
            database.assert_not_called()
            if not expected:
                self.assertIn('mode=ro', connect.call_args.args[0])
                self.assertTrue(connect.call_args.kwargs['uri'])
                self.assertIn('扫描 1 条未匹配源, 可认领 1 条', self.output.getvalue())
        self.assertTrue(before == self._files(), 'dry-run 改变了实例目录')

    def test_dry_run_missing_closed_and_live_wal(self):
        self._dry(1)
        db = self._seed()
        self._dry(0)
        db.close()
        self._dry(0)

    def test_import_does_not_construct_config_or_database(self):
        for name in ('manual_verify', 'relayout'):
            path = Path(channels.__file__).with_name(name + '.py')
            original = list(sys.path)
            with (patch('app.config.Config') as cfg, patch('app.db.Database') as db,
                  redirect_stdout(self.output)):
                module = runpy.run_path(str(path))
                self.assertTrue(callable(module['main']))
                self.assertEqual(sys.path, original)
                cfg.assert_not_called()
                db.assert_not_called()
        self.assertFalse(self.output.getvalue())

    def test_export_only_prints_statistics(self):
        self._seed()
        out = self.root / 'vectors.json'
        with (patch.object(vectors, 'ROOT', str(self.root)),
              patch.object(vectors, '_tvb_mpd_vectors', return_value=[]),
              redirect_stdout(self.output), redirect_stderr(self.output)):
            result = vectors.main(['--out', str(out), '--db', self.cfg.db_path])
        self.assertEqual(result, 0)
        self.assertTrue(any('private-marker' in v['url'] for v in json.loads(out.read_text())))
        self.assertFalse('://' in self.output.getvalue() or 'private-marker' in self.output.getvalue())

    def test_redirect_trace_uses_bounded_pinned_fetch(self):
        net = NetClient(self.cfg)
        url = 'https://fixture.invalid/start'
        with (patch('urllib.request.build_opener') as raw,
              patch.object(net, 'fetch_ex', return_value=(200, b'x', '', url)) as fetch):
            trace = nas.trace_redirects(net, url)
        raw.assert_not_called()
        self.assertEqual(trace['final_status'], 200)
        self.assertEqual(fetch.call_args.kwargs['limit'], 1)
        self.assertEqual(fetch.call_args.kwargs['budget_s'], 12)
        self.assertIs(fetch.call_args.kwargs['redirect_hops'], trace['hops'])

    def test_timeline_caps_total_repeats(self):
        xml = '<SegmentTimeline><S t="4" d="2" r="10000"/><S d="4" r="10000"/></SegmentTimeline>'
        for times in (mpd.expand_timeline(xml), nas.expand_timeline(nas.ET.fromstring(xml))):
            self.assertEqual(times[:3], [4, 6, 8])
            self.assertLessEqual(len(times), 4096)

    def test_list_fetch_verifies_tls_and_rejects_overflow_before_writing(self):
        target = self.root / 'list.m3u'
        target.write_bytes(b'previous')
        with patch.object(hk.urllib.request, 'urlopen') as get:
            response = get.return_value.__enter__.return_value
            response.read.return_value = b'x' * ((2 << 20) + 1)
            with self.assertRaises(ValueError):
                hk.fetch_list(target)
            response.read.assert_called_once_with((2 << 20) + 1)
            ctx = get.call_args.kwargs['context']
            self.assertTrue(ctx.check_hostname)
            self.assertEqual(ctx.verify_mode, ssl.CERT_REQUIRED)
        self.assertEqual(target.read_bytes(), b'previous')

    def test_probe_never_echoes_credentials_or_response_fields(self):
        kid, key = bytes(range(16)), bytes(range(16, 32))
        url = 'https://synthetic.invalid/private-marker'
        data = {'keys': [{'kid': base64.urlsafe_b64encode(kid).decode(),
                          'k': base64.urlsafe_b64encode(key).decode()}]}
        entry = {'name': 'demo', 'url': url, 'kodiprop': {
            'inputstream.adaptive.license_key': json.dumps(data)}}
        xml = (f'<ContentProtection cenc:default_KID="{kid.hex()}"/>'
               f'<BaseURL>{url}</BaseURL><AdaptationSet><Representation id="v1"/>'
               f'<SegmentTemplate initialization="{url}"/></AdaptationSet>').encode()
        headers = {'Location': url, 'Content-Type': url}
        with (patch.object(sys, 'argv', ['probe', '--list', 'fixture', '--name', 'demo']),
              patch.object(mpd, 'parse_entries', return_value=[entry]),
              patch.object(mpd, 'get', return_value=(200, headers, xml, url)) as get,
              redirect_stdout(self.output), redirect_stderr(self.output)):
            self.assertEqual(mpd.main(), 0)
            get.return_value = (403, headers, url.encode(), url)
            self.assertEqual(mpd.main(), 1)
        report = self.output.getvalue()
        self.assertIn('KID 一致', report)
        self.assertFalse(any(value in report for value in ('private-marker', kid.hex(), key.hex())))
