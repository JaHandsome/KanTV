"""Receiver regressions without binding a listening socket."""
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import receiver
import test_receiver as fixtures
from schema import SchemaError, _reject_forbidden_keys, validate_report


class TestReportValidation(unittest.TestCase):
    def test_each_supported_sample_checks_web_and_watchdog_enums(self):
        for version in range(10, 23):
            report = getattr(fixtures, f'report_v{version}')()
            validate_report(json.dumps(report).encode())
            sample = report['samples'][0]
            for key in ('webState', 'webRecoveryStage', 'watchdogReason'):
                if key == 'watchdogReason' and version == 10:
                    continue
                with self.subTest(version=version, field=key):
                    original = sample[key]
                    sample[key] = 'INVALID'
                    with self.assertRaisesRegex(SchemaError, key):
                        validate_report(json.dumps(report).encode())
                    sample[key] = original

    def test_depth_limit_and_decoder_recursion_are_schema_errors(self):
        nested = {}
        for _ in range(1200):
            nested = [nested]
        with self.assertRaisesRegex(SchemaError, '嵌套'):
            _reject_forbidden_keys(nested)
        with self.assertRaises(SchemaError):
            validate_report(b'{"samples":' + b'[' * 1200 + b']' * 1200 + b'}')
        with self.assertRaisesRegex(SchemaError, r'report.items\[0\].token'):
            _reject_forbidden_keys({'items': [{'token': 'fixture'}]})


class TestApkTransfer(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        config = receiver.ReceiverConfig(token='synthetic', storage_dir=Path(temp.name))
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
