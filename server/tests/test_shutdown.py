# -*- coding: utf-8 -*-
"""停机竞态单测（全部离线、确定性，不触真实 data/iptv.db 与 NAS）。

覆盖：
- `HttpServer.shutdown()` 会等待已进入的 handler 结束：handler 被事件阻塞时
  shutdown 不得返回；释放后 shutdown 才完成（证明在途请求被 drain）；
- `shutdown()` 幂等：重复 / 并发调用只收尾一次且均正常返回；
- 入口收尾顺序：`finalize_resources()` 先停调度、再等 HTTP 在途请求，
  最后才关闭主库（helper 直接可测，不运行真正 main）。
"""
import io
import os
import shutil
import socket
import sys
import tempfile
import threading
import time
import unittest
import urllib.request
from functools import partial
from unittest.mock import Mock, patch

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import main as main_module          # noqa: E402
from app.httpserver import HttpServer, _BoundedHTTPServer, _make_handler  # noqa: E402

# 负向断言宽限：必须大于 serve_forever 默认 poll_interval(0.5s)，让退化行为
# （daemon 线程未被 join）有机会过早返回而被捕获。
DRAIN_GRACE_S = 2.0


class _Cfg(object):
    """HttpServer 所需最小配置面（不读真实 config/）。"""

    def __init__(self, output_dir):
        self.lock = threading.Lock()
        self.output_dir = output_dir
        self.settings = {'http': {'host': '127.0.0.1', 'port': 0}}

    def http_base(self):
        return 'http://127.0.0.1:0'


class _BlockingStatus(object):
    """`/healthz` 用的假 StatusProvider：进入即置位，等 release 才返回。"""

    def __init__(self, entered, release):
        self.entered = entered
        self.release = release
        self.done = threading.Event()

    def healthz(self):
        self.entered.set()
        self.release.wait(10)
        self.done.set()
        return 200, {'status': 'ok'}


class TestResponseDeadline(unittest.TestCase):
    def request(self, send, method=b'GET'):
        raw = method + b' /api/hub/v1/subscription HTTP/1.0\r\n\r\n'
        sock = Mock()
        sock.makefile.side_effect = lambda *args: io.BytesIO(raw)
        sock.sendall.side_effect = send
        server = Mock(request_timeout=15.0, response_timeout=1.0)
        hub = Mock()
        hub.subscription_response.return_value = (200, {}, b'x' * (512 * 1024))
        _make_handler(_Cfg(''), hub_provider=hub)(sock, ('local', 1), server)
        return sock

    def test_headers_and_chunks_share_one_nonrenewable_deadline(self):
        now = 0.0

        def slow_send(data):
            nonlocal now
            now += .4

        with patch('app.httpserver.time.monotonic', side_effect=lambda: now):
            sock = self.request(slow_send)
        writes = [bytes(c.args[0]) for c in sock.sendall.call_args_list]
        self.assertTrue(writes[0].startswith(b'HTTP/1.0 200'))
        self.assertEqual(len(writes), 3)
        self.assertTrue(all(0 < len(b) <= 65536 and b == b'x' * len(b) for b in writes[1:]))
        for timeout, expected in zip(sock.settimeout.call_args_list[-3:], (1.0, .6, .2), strict=True):
            self.assertAlmostEqual(timeout.args[0], expected)

    def test_partial_response_never_retries_with_408_or_500(self):
        for error in (TimeoutError(), BrokenPipeError(), ConnectionResetError()):
            with self.subTest(error=error), patch('app.httpserver.log.error') as logged:
                sock = self.request([None, error, None, None])
                self.assertEqual(sock.sendall.call_count, 2)
                logged.assert_not_called()
        # 标准库 send_error 的响应头也通过相同写入器。
        self.assertEqual(self.request(BrokenPipeError(), b'UNKNOWN').sendall.call_count, 1)


class TestSocketPairDrain(unittest.TestCase):
    """不绑定或监听端口。用连通的 Unix 套接字让实际 sendall 阻塞。"""

    def setUp(self):
        self.hub = Mock()
        self.hub.subscription_response.return_value = (200, {}, b'x' * (2 * 1024 * 1024))
        with (patch.object(_BoundedHTTPServer, 'max_requests', 1),
              patch('app.httpserver._BoundedHTTPServer', partial(_BoundedHTTPServer, bind_and_activate=False))):
            self.server = HttpServer(_Cfg(''), hub_provider=self.hub)
        self.httpd = self.server.httpd
        self.addCleanup(self.httpd.server_close)
        self.peer, self.client = socket.socketpair()
        self.addCleanup(self.peer.close)
        self.addCleanup(self.client.close)
        self.peer.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4096)
        self.client.settimeout(2)

    def start_response(self):
        self.client.sendall(b'GET /api/hub/v1/subscription HTTP/1.0\r\n\r\n')
        self.httpd.process_request(self.peer, ('local', 1))
        self.assertTrue(self.client.recv(256).startswith(b'HTTP/1.0 200'))
        self.assertFalse(self.httpd._request_slots.acquire(False))

    def test_slow_reader_releases_only_request_slot(self):
        self.httpd.response_timeout = .15
        self.start_response()
        self.assertTrue(self.httpd._request_slots.acquire(timeout=2))
        self.httpd._request_slots.release()
        self.assertEqual(self.peer.fileno(), -1)

    def test_shutdown_timeout_on_stuck_provider_keeps_db_open(self):
        entered, release = threading.Event(), threading.Event()

        def enabled():
            entered.set()
            return release.wait(5)

        self.hub.enabled.side_effect = enabled
        self.httpd.drain_timeout = self.httpd.abort_timeout = .05
        self.client.sendall(b'GET /api/hub/v1/subscription HTTP/1.0\r\n\r\n')
        self.httpd.process_request(self.peer, ('local', 1))
        db = Mock()
        try:
            self.assertTrue(entered.wait(2))
            with self.assertRaises(TimeoutError):
                main_module.finalize_resources(Mock(), self.server, db)
            db.close.assert_not_called()
            with self.assertRaises(TimeoutError):
                self.server.shutdown()
        finally:
            release.set()
            self.assertTrue(self.httpd._request_slots.acquire(timeout=2))
            self.httpd._request_slots.release()

    def test_shutdown_interrupts_blocked_write_before_scheduler_join_and_db_close(self):
        self.httpd.response_timeout = 30
        self.httpd.drain_timeout = .1
        self.start_response()
        scheduler, db = Mock(), Mock()
        db.close.side_effect = lambda: self.assertEqual(self.peer.fileno(), -1)
        start = time.monotonic()
        main_module.finalize_resources(scheduler, self.server, db)
        self.assertLess(time.monotonic() - start, 2)
        self.assertFalse(self.httpd._active_requests)
        scheduler.join.assert_called_once()
        self.assertLess(scheduler.join.call_args.kwargs['timeout'], main_module.EXIT_JOIN_TIMEOUT)
        db.close.assert_called_once()
        self.server.shutdown()


class TestShutdownDrainsInflight(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(prefix='iptv-shutdown-')
        self.cfg = _Cfg(self.root)
        self.entered = threading.Event()
        self.release = threading.Event()
        self.status = _BlockingStatus(self.entered, self.release)
        self.server = HttpServer(self.cfg, status_provider=self.status)
        self.port = self.server.httpd.server_address[1]
        self.serve_thread = threading.Thread(target=self.server.serve_forever,
                                             daemon=True)
        self.serve_thread.start()

    def tearDown(self):
        self.release.set()
        self.server.shutdown()
        self.serve_thread.join(timeout=5)
        shutil.rmtree(self.root, ignore_errors=True)

    def test_shutdown不早于在途handler结束(self):
        """handler 阻塞期间 shutdown 不得返回；释放后请求正常完成。"""
        result = {}

        def _client():
            try:
                with urllib.request.urlopen(
                        'http://127.0.0.1:%d/healthz' % self.port, timeout=10) as r:
                    result['status'] = r.status
                    result['body'] = r.read()
            except Exception as e:  # noqa: BLE001 - 失败信息由断言暴露
                result['error'] = e

        client = threading.Thread(target=_client, daemon=True)
        client.start()
        self.assertTrue(self.entered.wait(5), 'handler 未进入 /healthz')

        called = threading.Event()
        returned = threading.Event()

        def _stop():
            called.set()
            self.server.shutdown()
            returned.set()

        stopper = threading.Thread(target=_stop, daemon=True)
        stopper.start()
        self.assertTrue(called.wait(2), 'shutdown 线程未启动')

        # handler 仍被阻塞：server_close() 必须 join 它，shutdown 不得返回
        self.assertFalse(returned.wait(DRAIN_GRACE_S),
                         'shutdown 在在途 handler 释放前返回（请求线程未被 drain）')

        self.release.set()
        client.join(timeout=10)
        stopper.join(timeout=10)
        self.assertTrue(returned.is_set(), 'shutdown 未完成')
        self.assertTrue(self.status.done.is_set(), 'handler 未正常结束')
        self.assertIsNone(result.get('error'), result.get('error'))
        self.assertEqual(result.get('status'), 200)
        self.assertIn(b'ok', result.get('body') or b'')

    def test_shutdown幂等且可并发(self):
        """无在途请求时并发多次 shutdown 只收尾一次，均正常返回。"""
        threads = [threading.Thread(target=self.server.shutdown, daemon=True)
                   for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=10)
        self.assertFalse(any(t.is_alive() for t in threads))
        self.server.shutdown()   # 收尾后再调用仍幂等


class TestFinalizeResourcesOrder(unittest.TestCase):
    def test_收尾顺序_先停HTTP再关主库(self):
        """`finalize_resources` 必须在关闭主库前完成 HTTP（在途请求）收尾。"""
        log = []

        class _Scheduler(object):
            def stop(self):
                log.append('scheduler.stop')

            def join(self, timeout=None):
                log.append('scheduler.join')

        class _Http(object):
            def shutdown(self):
                log.append('http.shutdown')

        class _Db(object):
            def close(self):
                log.append('db.close')

        main_module.finalize_resources(_Scheduler(), _Http(), _Db())

        self.assertEqual(log, ['scheduler.stop', 'http.shutdown',
                               'scheduler.join', 'db.close'])
        self.assertLess(log.index('http.shutdown'), log.index('db.close'))

    def test_HTTP收尾失败时不关闭主库(self):
        """未能证明 handler 已排空时，主库必须保持打开。"""
        log = []

        class _Scheduler(object):
            def stop(self):
                log.append('scheduler.stop')

            def join(self, timeout=None):
                log.append('scheduler.join')

        class _Http(object):
            def shutdown(self):
                log.append('http.shutdown')
                raise RuntimeError('drain failed')

        class _Db(object):
            def close(self):
                log.append('db.close')

        with self.assertRaisesRegex(RuntimeError, 'drain failed'):
            main_module.finalize_resources(_Scheduler(), _Http(), _Db())

        self.assertEqual(log, ['scheduler.stop', 'http.shutdown'])


if __name__ == '__main__':
    unittest.main()
