# -*- coding: utf-8 -*-
"""HttpServer：订阅 HTTP 服务（P0-5 + P1-E/G + 枢纽 Hub）。

- ThreadingHTTPServer（请求线程**非 daemon** + block_on_close），只读
  data/output/ 下的原子替换产物。停机时 server_close() 会 join 已进入的
  handler，保证主库在在途请求结束前不被关闭；
- 静态路由：GET /live.m3u /live.media3.json（支持 ETag/If-None-Match 304 与可选 gzip），
  状态端点 /healthz /api/status /status，未知 404（已退役旧 TVBox /live.txt 与 /tvbox_lives_snippet.json）；
- 枢纽四路由（HUB_CONTRACT_V1 v1.1，见 docs/HUB_CONTRACT_V1.md）：
    GET  /api/hub/v1/subscription      只读投递（无鉴权，支持 If-None-Match -> 304 与可选 gzip）
    POST /api/hub/v1/feedback          回流落库（Bearer hub_token，401/202）
    GET  /api/hub/v1/feedback/summary  只读聚合 + 冲突清单 + notices 汇总
    GET  /api/hub/v1/urlkey-vectors    url_key 权威测试向量（无鉴权，不参与 seq；§2.5）
  枢纽逻辑全部在 `app/hub.py`（独立服务层），本文件只做路由与鉴权转发；
- 契约 §4.2：**除 POST /feedback 外所有端点不需鉴权**，故 8420 仍只监听局域网；
- 唯一的写端点 = POST /feedback（其余无写操作接口）；单请求异常全捕获，绝不杀服务。
"""
import gzip
import hashlib
import io
import json
import os
import threading
import time
import traceback
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from app import __version__
from app.net import _DeadlineReader, _TIMEOUT_EXCS
from app.logutil import get_logger, redact_access_message, redact_request_target, redact_text

log = get_logger('http')

ROUTES = {
    '/live.m3u': ('live.m3u', 'audio/x-mpegurl'),
    # P0 R5-b：Media3 静态产物经 HTTP 下载（支持 ETag/304）
    '/live.media3.json': ('live.media3.json', 'application/json; charset=utf-8'),
}

# 枢纽端点路径（集中常量，避免散落字符串）
HUB_SUBSCRIPTION = '/api/hub/v1/subscription'
HUB_FEEDBACK = '/api/hub/v1/feedback'
HUB_SUMMARY = '/api/hub/v1/feedback/summary'
HUB_VECTORS = '/api/hub/v1/urlkey-vectors'


def _etag_of(body):
    return '"%s"' % hashlib.sha1(body).hexdigest()


def _etag_matches(header_value, etag):
    """If-None-Match 判定：容忍 W/ 弱前缀、引号、逗号列表与 *。"""
    if not header_value:
        return False
    want = etag.strip().strip('"')
    for part in str(header_value).split(','):
        p = part.strip()
        if p == '*':
            return True
        if p.startswith('W/'):
            p = p[2:]
        if p.strip().strip('"') == want:
            return True
    return False


def _accepts_gzip(header_value):
    """客户端显式声明 Accept-Encoding: gzip（且 q > 0）时返回 True。"""
    if not header_value:
        return False
    for part in str(header_value).split(','):
        item = part.strip().lower()
        if not item:
            continue
        pieces = [p.strip() for p in item.split(';')]
        if pieces[0] != 'gzip':
            continue
        q = 1.0
        for param in pieces[1:]:
            if param.startswith('q='):
                try:
                    q = float(param[2:])
                except ValueError:
                    q = 0.0
        if q > 0:
            return True
    return False


class _BoundedHTTPServer(ThreadingHTTPServer):
    """接受请求先取槽再建线程；超额连接立即关闭，不产生等待线程。"""

    max_requests = 32
    request_timeout = 15.0

    def __init__(self, *args, **kwargs):
        self._request_slots = threading.BoundedSemaphore(self.max_requests)
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        if not self._request_slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._request_slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._request_slots.release()


def _make_handler(output_dir, status_provider=None, hub_provider=None):
    class Handler(BaseHTTPRequestHandler):
        """只读静态文件 + 状态端点 + 枢纽三端点 handler。"""

        _status = status_provider
        _hub = hub_provider

        def setup(self):
            super().setup()
            # headers + body 共用一次总期限；在每次底层 recv 前检查，抗滴送。
            deadline = time.monotonic() + self.server.request_timeout
            self.rfile.close()
            self.rfile = io.BufferedReader(_DeadlineReader(
                self.connection.makefile('rb', 0), self.connection,
                deadline, self.server.request_timeout))

        def do_HEAD(self):
            """HEAD 复用 GET 的路由与响应头（不写 body）。

            新增于 2026-09-11（枢纽验收需要以 HEAD 读 ETag/X-Hub-Seq）。
            现状说明：BaseHTTPRequestHandler 默认对 HEAD 返回 501，此前**所有**端点
            都不支持 HEAD；本方法把既有 GET 端点一并升级为 200+响应头（**只补能力、
            不改任何 GET 的响应体**）。HEAD 仍不发 body，但按 RFC 保留 Content-Length。
            """
            self._head_only = True
            self.do_GET()

        # ---------- 路由 ----------
        def do_GET(self):
            try:
                parsed = urlparse(self.path or '/')
                path = parsed.path or '/'
                if self._hub is not None and path in (HUB_SUBSCRIPTION, HUB_SUMMARY,
                                                      HUB_VECTORS):
                    if not self._hub.enabled():
                        self._send(404, 'text/plain; charset=utf-8', b'not found')
                        return
                    q = parse_qs(parsed.query, keep_blank_values=True)
                    if path == HUB_SUBSCRIPTION:
                        code, headers, body = self._hub.subscription_response(
                            caps=(q.get('caps') or [None])[0],
                            client=(q.get('client') or [''])[0],
                            schema=(q.get('schema') or [None])[0],
                            app=(q.get('app') or [''])[0],
                            device=(q.get('device') or [''])[0],
                            if_none_match=self.headers.get('If-None-Match'))
                    elif path == HUB_VECTORS:
                        code, headers, body = self._hub.vectors_response(
                            if_none_match=self.headers.get('If-None-Match'))
                    else:
                        code, headers, body = self._hub.summary_response()
                    self._send(code, None, body, extra=headers)
                    return
                if path == '/healthz':
                    self._handle_healthz()
                    return
                if path == '/api/status':
                    self._handle_api_status()
                    return
                if path == '/status':
                    self._handle_status_page()
                    return
                route = ROUTES.get(path)
                if route is None:
                    self._send(404, 'text/plain; charset=utf-8', b'not found')
                    return
                filename, ctype = route
                fpath = os.path.join(output_dir, filename)
                try:
                    with open(fpath, 'rb') as f:
                        body = f.read()
                except _TIMEOUT_EXCS:
                    raise
                except OSError:
                    self._send(404, 'text/plain; charset=utf-8', b'not ready')
                    return
                etag = _etag_of(body)
                extra = {'ETag': etag}
                if _etag_matches(self.headers.get('If-None-Match'), etag):
                    self._send(304, None, b'', extra=extra)
                    return
                self._send(200, ctype, body, extra=extra)
            except _TIMEOUT_EXCS:
                self._request_timeout()
            except Exception:  # noqa: BLE001 - 单请求异常不杀服务
                log.error('HTTP 处理异常 %s\n%s',
                          redact_request_target(self.path or ''),
                          redact_text(traceback.format_exc()))
                try:
                    self._send(500, 'text/plain; charset=utf-8', b'internal error')
                except Exception:  # noqa: BLE001
                    pass

        def do_POST(self):
            """唯一的写端点：枢纽回流（契约 §4）。其余路径 404（不引入新写面）。"""
            try:
                parsed = urlparse(self.path or '/')
                path = parsed.path or '/'
                if self._hub is None or path != HUB_FEEDBACK:
                    self._send(404, 'text/plain; charset=utf-8', b'not found')
                    return
                if not self._hub.enabled():
                    self._send(404, 'text/plain; charset=utf-8', b'not found')
                    return
                auth_header = self.headers.get('Authorization')
                if not self._hub.feedback_authorized(auth_header):
                    self.close_connection = True
                    self._send(401, 'application/json; charset=utf-8',
                               b'{"error":"unauthorized"}')
                    return
                body = self._read_body()
                if body is None:
                    return
                code, headers, out = self._hub.feedback_response(
                    auth_header, body)
                self._send(code, None, out, extra=headers)
            except _TIMEOUT_EXCS:
                self._request_timeout()
            except Exception:  # noqa: BLE001
                log.error('HTTP POST 处理异常 %s\n%s',
                          redact_request_target(self.path or ''),
                          redact_text(traceback.format_exc()))
                try:
                    self._send(500, 'text/plain; charset=utf-8', b'internal error')
                except Exception:  # noqa: BLE001
                    pass

        def _request_timeout(self):
            self.close_connection = True
            try:
                self._send(408, 'application/json; charset=utf-8',
                           b'{"error":"request timeout"}')
            except OSError:
                pass

        def _read_body(self):
            """按 Content-Length 读取。错误时直接响应并返回 None。

            超限时仍把请求体**分块读掉并丢弃**（内存不保留，故不违背上限的初衷）：
            若留下未读数据就关闭连接，内核会发 RST，客户端反而收不到 413。
            超出硬上限（MAX_DRAIN_BYTES）则标记关闭连接、不再读。
            """
            from app.hub import MAX_DRAIN_BYTES, MAX_FEEDBACK_BYTES
            raw = self.headers.get('Content-Length')
            if raw is None:
                self.close_connection = True
                self._send(411, 'application/json; charset=utf-8', b'{"error":"length required"}')
                return None
            raw = raw.strip()
            try:
                if (not raw.isascii() or not raw.isdecimal()
                        or self.headers.get('Transfer-Encoding') is not None
                        or len(self.headers.get_all('Content-Length')) != 1):
                    raise ValueError
                length = int(raw)
            except ValueError:
                self.close_connection = True
                self._send(400, 'application/json; charset=utf-8', b'{"error":"invalid length"}')
                return None
            if length > MAX_FEEDBACK_BYTES:
                if length <= MAX_DRAIN_BYTES:
                    remaining = length
                    while remaining > 0:
                        chunk = self.rfile.read(min(65536, remaining))
                        if not chunk:
                            break
                        remaining -= len(chunk)
                else:
                    self.close_connection = True
                self._send(413, 'application/json; charset=utf-8',
                           b'{"error":"payload too large"}')
                return None
            data = self.rfile.read(length)
            if len(data) != length:
                self.close_connection = True
                self._send(400, 'application/json; charset=utf-8', b'{"error":"incomplete body"}')
                return None
            return data

        # ---------- 既有端点（行为不变） ----------
        def _handle_healthz(self):
            """P1-E：JSON 健康检查；心跳超龄 -> 503（healthcheck 升级的判定依据）。"""
            if self._status is not None:
                code, data = self._status.healthz()
                body = json.dumps(data, ensure_ascii=False,
                                  separators=(',', ':')).encode('utf-8')
                self._send(code, 'application/json; charset=utf-8', body)
                return
            # 无 StatusProvider（向后兼容）：降级为旧版文本
            body = ('ok %s/%s' % ('iptv-nas', __version__)).encode('utf-8')
            self._send(200, 'text/plain; charset=utf-8', body)

        def _handle_api_status(self):
            if self._status is None:
                self._send(404, 'text/plain; charset=utf-8', b'not found')
                return
            body = json.dumps(self._status.api_status(),
                              ensure_ascii=False).encode('utf-8')
            self._send(200, 'application/json; charset=utf-8', body)

        def _handle_status_page(self):
            if self._status is None:
                self._send(404, 'text/plain; charset=utf-8', b'not found')
                return
            body = self._status.render_html().encode('utf-8')
            self._send(200, 'text/html; charset=utf-8', body)

        def _send(self, code, ctype, body, extra=None):
            """统一响应。ctype 为 None 时由 extra 里的 Content-Type 提供（枢纽用）。"""
            extra_headers = dict(extra or {})
            use_gzip = (code == 200 and bool(body)
                        and _accepts_gzip(self.headers.get('Accept-Encoding')))
            if use_gzip:
                body = gzip.compress(body, compresslevel=6)
            self.send_response(code)
            if ctype is not None:
                self.send_header('Content-Type', ctype)
            for k, v in extra_headers.items():
                self.send_header(k, v)
            if use_gzip:
                self.send_header('Content-Encoding', 'gzip')
                self.send_header('Vary', 'Accept-Encoding')
            if not any(k.lower() == 'cache-control' for k in extra_headers):
                self.send_header('Cache-Control', 'no-cache')
            if code != 304:
                # 304 不得带 body（部分客户端会把带 body 的 304 当 200 处理）
                self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            if code != 304 and body and not getattr(self, '_head_only', False):
                self.wfile.write(body)

        def log_request(self, code='-', size='-'):
            if isinstance(code, HTTPStatus):
                self._log_status = code.value
            elif isinstance(code, int):
                self._log_status = code
            elif isinstance(code, str) and code.isdigit():
                self._log_status = int(code)
            else:
                self._log_status = None
            super().log_request(code, size)

        def log_message(self, fmt, *args):
            msg = redact_access_message(fmt % args)
            path = urlparse(getattr(self, 'path', '') or '/').path
            if path == '/healthz' and getattr(self, '_log_status', None) == 200:
                log.debug('%s - %s', self.address_string(), msg)
            else:
                log.info('%s - %s', self.address_string(), msg)

    return Handler


class HttpServer(object):
    """订阅服务封装：serve_forever 阻塞调用线程。"""

    def __init__(self, cfg, status_provider=None, hub_provider=None):
        self.cfg = cfg
        http = cfg.settings['http']
        self.httpd = _BoundedHTTPServer(
            (http['host'], int(http['port'])),
            _make_handler(cfg.output_dir, status_provider, hub_provider))
        # 关键（停机竞态）：daemon 请求线程不会被 server_close() join，主库可能
        # 在在途 handler 仍访问它时被关闭。改为非 daemon + block_on_close，交给
        # stdlib 正常生命周期：server_close() 关闭监听后 join 全部在途 handler。
        self.httpd.daemon_threads = False
        self.httpd.block_on_close = True
        # 幂等收尾：只允许一个调用者执行 shutdown/server_close，其余等待同一次完成。
        self._shutdown_lock = threading.Lock()
        self._shutdown_started = False
        self._shutdown_complete = threading.Event()
        self._shutdown_error = None

    def serve_forever(self):
        log.info('HTTP 订阅服务启动: %s (输出目录 %s, 状态页 /status, 枢纽 /api/hub/v1/*)',
                 self.cfg.http_base(), self.cfg.output_dir)
        self.httpd.serve_forever()

    def shutdown(self):
        """优雅停机（须从非 serve_forever 线程调用）。

        顺序：httpd.shutdown() 停止接收并等 serve_forever 退出 ->
        httpd.server_close() 关闭监听 socket 并 join 已进入的 handler。
        daemon_threads=False + block_on_close=True 是 stdlib 语义，故本方法
        返回即代表在途请求已结束。

        幂等：并发/重复调用只真正收尾一次，其余调用阻塞至同一次收尾完成。
        """
        with self._shutdown_lock:
            starter = not self._shutdown_started
            if starter:
                self._shutdown_started = True
        if not starter:
            self._shutdown_complete.wait()
            if self._shutdown_error is not None:
                raise self._shutdown_error
            return
        error = None
        try:
            self.httpd.shutdown()
        except Exception as e:  # noqa: BLE001 - 记录并传播，禁止未排空时关闭主库
            error = e
            log.error('HTTP shutdown 异常', exc_info=True)
        finally:
            try:
                self.httpd.server_close()
            except Exception as e:  # noqa: BLE001
                if error is None:
                    error = e
                log.error('HTTP server_close 异常', exc_info=True)
            self._shutdown_error = error
            self._shutdown_complete.set()
        if error is not None:
            raise error
