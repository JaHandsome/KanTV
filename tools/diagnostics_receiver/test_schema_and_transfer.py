"""Receiver regressions without binding a listening socket."""
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import receiver


class TestReleaseConfig(unittest.TestCase):
    def test_release_directory_requires_its_own_token(self):
        with tempfile.TemporaryDirectory() as root, patch.object(receiver, '_BoundedHTTPServer') as factory:
            directory = Path(root)
            with self.assertRaises(ValueError):
                receiver.create_server('', 0, receiver.ReceiverConfig(release_dir=directory))
            factory.assert_not_called()
            token_file = directory / 'token'
            token_file.write_text('synthetic\n')
            token = receiver.load_release_token({'UPDATE_RECEIVER_TOKEN_FILE': str(token_file)})
            self.assertEqual('synthetic', token)
            receiver.create_server('', 0, receiver.ReceiverConfig(release_dir=directory, release_token=token))
            factory.assert_called_once()
            self.assertEqual([token_file], list(directory.iterdir()))

    def test_neither_mount_manifest_nor_apk_may_be_a_symlink(self):
        with tempfile.TemporaryDirectory() as root:
            directory = Path(root)
            mount = directory / 'releases'
            mount.mkdir()
            config = receiver.ReceiverConfig(release_dir=mount, release_token='synthetic')
            alias = directory / 'alias'
            alias.symlink_to(mount, target_is_directory=True)
            with self.assertRaises(ValueError):
                receiver._prepare_release_dir(alias)
            manifest = json.loads(Path(__file__).with_name('release-manifest.example.json').read_text())
            manifest['size'] = 1
            (directory / 'manifest').write_text(json.dumps(manifest))
            latest = mount / 'latest.json'
            latest.symlink_to(directory / 'manifest')
            with self.assertRaisesRegex(receiver.ReleaseError, 'manifest file'):
                receiver._load_release(config)
            latest.rename(mount / 'linked.json')
            latest.write_text(json.dumps(manifest))
            (directory / 'other.apk').write_bytes(b'x')
            (mount / manifest['apkPath']).symlink_to(directory / 'other.apk')
            with self.assertRaisesRegex(receiver.ReleaseError, 'apk file'):
                receiver._load_release(config)


class TestApkTransfer(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        config = receiver.ReceiverConfig(release_dir=Path(temp.name), release_token='synthetic')
        with patch.object(receiver, '_BoundedHTTPServer') as factory:
            receiver.create_server('', 0, config)
            handler_type = factory.call_args.args[1]
        self.handler = object.__new__(handler_type)
        self.handler.server = Mock(apk_transfer_timeout=10, apk_write_timeout=3)
        self.handler.connection = Mock()
        self.handler.headers = {}
        self.handler.wfile = io.BytesIO()
        self.handler.send_response = Mock()
        self.handler.send_header = Mock()
        self.handler.end_headers = Mock()
        self.handler.close_connection = False
        apk = Path(temp.name) / 'fixture.apk'
        apk.write_bytes(bytes(2 * 65536 + 5))
        manifest = dict(apkPath=apk.name, size=apk.stat().st_size)
        self.enterContext(patch.object(receiver, '_load_release', return_value=(manifest, apk)))

    def send(self):
        self.handler._send_apk('fixture.apk', receiver.LEGACY_ABI)

    def test_range_is_bounded_ascii_and_allows_open_end(self):
        for value in ('9' * 5000 + '-', '1-' + '9' * 11, '４-5'):
            self.handler.headers['Range'] = 'bytes=' + value
            self.send()
            self.handler.send_response.assert_called_with(416)
        self.handler.headers['Range'] = 'bytes=0000131072-'
        self.send()
        self.handler.send_response.assert_called_with(206)
        self.assertEqual(5, self.handler.wfile.tell())

    def test_slow_progress_does_not_renew_total_budget(self):
        with patch.object(receiver.time, 'monotonic', side_effect=[0, 0, 1, 3, 9, 10]):
            self.send()
        self.assertTrue(self.handler.close_connection)
        self.assertEqual(2 * 65536, self.handler.wfile.tell())
        timeouts = [c.args[0] for c in self.handler.connection.settimeout.call_args_list]
        self.assertEqual([3, 3, 3, 1], timeouts)

    def test_header_or_write_timeout_closes_without_second_response(self):
        for target in ('headers', 'chunk'):
            with self.subTest(target=target):
                self.handler.send_response.reset_mock()
                self.handler.close_connection = False
                self.handler.end_headers.side_effect = TimeoutError if target == 'headers' else None
                self.handler.wfile = Mock()
                self.handler.wfile.write.side_effect = TimeoutError
                self.send()
                self.assertTrue(self.handler.close_connection)
                self.handler.send_response.assert_called_once_with(200)
