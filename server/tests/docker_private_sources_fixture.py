#!/usr/bin/env python3
"""Synthetic HTTP/HLS fixture for the isolated Docker acceptance runner."""
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading
from urllib.parse import parse_qs, urlsplit


def packet(pid, payload, start=True):
    head = bytes([0x47, (pid >> 8) | (64 if start else 0), pid & 255, 16])
    return head + payload.ljust(184, b'\xff')


def ue(value):
    code = bin(value + 1)[2:]
    return '0' * (len(code) - 1) + code


def rbsp(bits):
    bits += '1'
    bits += '0' * (-len(bits) % 8)
    out = bytearray()
    for i in range(0, len(bits), 8):
        value = int(bits[i:i+8], 2)
        if value < 4 and out.endswith(b'\0\0'):
            out.append(3)
        out.append(value)
    return bytes(out)


def avc(width=1920, height=1080):
    bits = '1111' + ue(1) + '0' + ue(width // 16 - 1) + ue((height + 15) // 16 - 1)
    crop = (-height % 16) // 2
    bits += '11' + ('1111' + ue(crop) if crop else '0')
    bits += '100001' + f'{1:032b}{100:032b}' + '10000'
    return b'\x67\x42\x00\x2a' + rbsp(bits)


def make_ts_video(width=1920, height=1080, *, audio=True, video=True, marker=0, padding=2,
                  descriptor=b'', hevc=None):
    # CRC placeholders are ignored by the sampler. Nonzero pointer and program descriptor.
    pat = packet(0, bytes.fromhex('02 ff ff 00 b0 0d 00 01 c1 00 00 00 01 e0 50 00 00 00 00'))
    types = bytes([36 if hevc else 27]) + bytes.fromhex('e1 00 f0 00') if video else b''
    if audio:
        types += bytes([6 if descriptor else 15, 225, 1, 240, len(descriptor)]) + descriptor
    pmt = packet(80, bytes([0, 2, 176, 15 + len(types)]) +
                 bytes.fromhex('00 01 c1 00 00 e1 00 f0 02 52 00') + types + bytes(4))
    pes = b'\0\0\1'
    data = pat + pmt
    if video:
        data += packet(256, pes + b'\xe0\0\0\x80\0\0' + pes + (hevc or avc(width, height)))
    if audio:
        data += packet(257, pes + b'\xc0\0\x16\x80\0\0\xff\xf1' + pes + b'\xe0' + bytes([marker]))
    return data + packet(8191, bytes([marker]), False) * padding


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    counts = Counter()
    lock = threading.Lock()
    redirect_target = None

    def log_message(self, *_):
        pass

    def do_GET(self):
        route = urlsplit(self.path)
        path = route.path
        if path == '/stats':
            with self.lock:
                return self.send(json.dumps(dict(self.counts)).encode(), 'application/json')
        if path == '/control/redirect':
            type(self).redirect_target = parse_qs(route.query)['target'][0]
            return self.send(b'ok')
        with self.lock:
            self.counts['%d %s' % (self.server.server_port, path)] += 1
        if path == '/playlist.m3u':
            body = ('#EXTM3U\n#EXTINF:-1,CCTV-1\nhttp://%s/master.m3u8\n'
                    % self.headers['Host']).encode()
            return self.send(body, 'application/vnd.apple.mpegurl')
        if path == '/master.m3u8':
            return self.send(b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nmedia.m3u8\n',
                             'application/vnd.apple.mpegurl')
        if path == '/media.m3u8':
            return self.send(b'#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nsegment.ts\n'
                             b'#EXTINF:6,\nsegment.ts?n=2\n', 'application/vnd.apple.mpegurl')
        if path == '/segment.ts':
            return self.send(make_ts_video(marker=int(bool(route.query)), padding=2000), 'video/mp2t')
        if path == '/same_redirect':
            return self.redirect('/master.m3u8')
        if path == '/cross_redirect' and self.redirect_target:
            return self.redirect(self.redirect_target)
        return self.send(b'not found', status=404)

    def send(self, body, content_type='text/plain', status=200):
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def redirect(self, target):
        self.send_response(302)
        self.send_header('Location', target)
        self.send_header('Content-Length', '0')
        self.end_headers()


def main():
    servers = []
    for port in map(int, os.environ.get('FIXTURE_PORTS', '8080').split(',')):
        server = ThreadingHTTPServer(('0.0.0.0', port), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        servers.append(server)
    threading.Event().wait()


if __name__ == '__main__':
    main()
