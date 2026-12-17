"""Bound concurrency and slow request headers on the release server."""
import contextlib
import http.client
import socket
import threading
import time
import unittest
from unittest import mock

import receiver


@contextlib.contextmanager
def running_server():
    with mock.patch('http.server.socket.getfqdn', return_value='localhost'):
        config = receiver.ReceiverConfig()
        server = receiver.create_server('127.0.0.1', 0, config)
        server.request_timeout = .18
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            server.server_close()
            thread.join(2)


class TestRequestLimits(unittest.TestCase):
    def test_accepted_request_cap_precedes_thread_creation_and_start_failure_releases(self):
        with running_server() as server:
            slots = server._request_slots
            for _ in range(server.max_requests):
                self.assertTrue(slots.acquire(False))
            request = mock.Mock()
            with mock.patch('socketserver.ThreadingMixIn.process_request') as start:
                server.process_request(request, ('synthetic', 1))
                start.assert_not_called()
                request.shutdown.assert_called_once()
                request.close.assert_called_once()
                slots.release()
                start.side_effect = RuntimeError('synthetic start failure')
                with self.assertRaises(RuntimeError):
                    server.process_request(request, ('synthetic', 1))
                self.assertTrue(slots.acquire(False))
            for _ in range(server.max_requests):
                slots.release()

    def test_header_drips_end_and_slot_is_reusable(self):
        with running_server() as server:
            for prefix in (b'GET /health HTTP/1.0\r\nX-Slow: ',
                           b'GET /v1/releases/latest HTTP/1.0\r\nX-Slow: '):
                with socket.create_connection(server.server_address, timeout=1) as sock:
                    sock.sendall(prefix)
                    started = time.monotonic()
                    for _ in range(30):
                        try:
                            sock.sendall(b'x')
                        except OSError:
                            break
                        time.sleep(.03)
                    self.assertLess(time.monotonic() - started, .5)
                conn = http.client.HTTPConnection(*server.server_address, timeout=1)
                conn.request('GET', '/health')
                response = conn.getresponse()
                self.assertEqual(response.status, 200)
                self.assertEqual(response.read(), b'ok\n')
                conn.close()


if __name__ == '__main__':
    unittest.main()
