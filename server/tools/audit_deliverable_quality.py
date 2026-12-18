#!/usr/bin/env python3
"""Read-only, redacted audit of Media3 segments and continuous FLV streams."""
import argparse
import copy
import ipaddress
import json
import sqlite3
import subprocess
import sys
from contextlib import closing
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from app.config import DEFAULT_CHANNELS, DEFAULT_SETTINGS, _merge_domain, effective_quality_for_channel
from app.delivery import MEDIA3_DELIVERABLE_ROUTES, collect_deliverable_lines, media3_deliverable_route
from app.net import NetClient
from app.verifier import probe_dash, probe_flv, probe_m3u8


def _client(subscription=None):
    settings = copy.deepcopy(DEFAULT_SETTINGS)
    if subscription:
        parts = urlsplit(subscription)
        try:
            address = ipaddress.ip_address(parts.hostname)
        except ValueError:
            address = None
        # Only the explicitly requested subscription origin. Streams get a separate client.
        if address and address.is_private:
            port = parts.port or (443 if parts.scheme == 'https' else 80)
            settings['network']['private_source_origins'] = [f'{parts.scheme}://{address}:{port}']
    return NetClient(SimpleNamespace(settings=settings))


class _ReadOnly:
    def __init__(self, conn):
        self.conn = conn

    def query(self, sql, params=()):
        return [dict(row) for row in self.conn.execute(sql, params)]


def from_db(path):
    with closing(sqlite3.connect(Path(path).resolve().as_uri() + '?mode=ro', uri=True)) as conn:
        conn.row_factory = sqlite3.Row
        conn.execute('PRAGMA query_only=ON')
        conn.set_authorizer(lambda op, table, col, *_: sqlite3.SQLITE_IGNORE
                            if op == sqlite3.SQLITE_READ and col == 'drm_key' else sqlite3.SQLITE_OK)
        channels = [r[0] for r in conn.execute(
            "SELECT DISTINCT channel_key FROM sources WHERE channel_key!='' AND status='active'")]
        rows = collect_deliverable_lines(_ReadOnly(conn), channels,
                                         DEFAULT_SETTINGS['limits']['max_lines_per_channel'])
        return [(name, media3_deliverable_route(r['container'], r['encryption'], r['drm'], r['url']),
                 r['url']) for name, lines in rows.items() for r in lines]


def from_subscription(url):
    _, body, _ = _client(url).fetch_complete(url, limit=8 << 20)
    result = []
    for channel in json.loads(body)['channels']:
        for row in channel.get('routes', channel.get('lines', [])):
            route = row.get('route') or media3_deliverable_route(
                row.get('container'), row.get('encryption'), row.get('drm'), row.get('url'))
            if route in MEDIA3_DELIVERABLE_ROUTES:
                result.append((channel.get('channel_id') or channel.get('key'), route, row['url']))
    return result


def _frames(data, interval):
    """Only pass already downloaded media through stdin. No URL, file or network access."""
    common = ['-v', 'error', '-protocol_whitelist', 'pipe',
              '-format_whitelist', 'mpegts,mov,flv', '-i', 'pipe:0']
    options = dict(input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                   timeout=20, check=True)
    raw = subprocess.run(['ffprobe', *common, '-show_entries', 'stream=codec_type',
                          '-of', 'json'], **options).stdout
    if not any(s.get('codec_type') == 'video' for s in json.loads(raw)['streams']):
        return 'audio_only'
    frames = subprocess.run(['ffmpeg', *common, '-map', '0:v:0', '-an', '-frames:v', '2',
                             '-filter_threads', '1', '-vf',
                             rf'setpts=PTS-STARTPTS,select=eq(n\,0)+gte(t\,{interval}),scale=64:36,format=gray',
                             '-fps_mode', 'passthrough', '-f', 'rawvideo', 'pipe:1'], **options).stdout
    pixels = 64 * 36
    if len(frames) != pixels * 2:
        return 'insufficient_frames'
    first, last = frames[:pixels], frames[pixels:]
    if max(sum(first), sum(last)) / pixels < 8:
        return 'black'
    diff = sum(abs(a-b) for a, b in zip(first, last)) / pixels
    return 'static' if diff < 1 else 'motion'


def audit(rows, net, ffmpeg=False):
    cfg = getattr(net, 'cfg', None)
    config = getattr(cfg, 'channels', None)
    if not config:
        config = _merge_domain(DEFAULT_CHANNELS, json.loads((ROOT / 'config/channels.json').read_text()))
    names = set(config['channels'])
    settings = getattr(cfg, 'settings', DEFAULT_SETTINGS)
    channels = {}
    for key, route, url in rows:
        if route not in MEDIA3_DELIVERABLE_ROUTES:
            continue
        channel = channels.setdefault(key, {'channel': key if key in names else f'#{len(channels)+1}',
                                            'routes': []})
        entry = {'route': route, 'qualified': False}
        channel['routes'].append(entry)
        capture = [] if ffmpeg else None
        quality = effective_quality_for_channel(settings, config, key)
        try:
            if route == 'dash-clearkey':
                media = probe_dash(net, url, net.ua, expect_drm='clearkey', capture=capture, quality=quality)
            elif route == 'flv':
                media = probe_flv(net, url, net.ua, capture=capture, quality=quality)
                for field in ('media_duration_ms', 'stream_read_ms', 'video_codec', 'audio_codec', 'has_keyframe'):
                    entry[field] = media.get(field)
            else:
                media = probe_m3u8(net, url, net.ua, capture=capture, quality=quality)
            for field in ('sample_count', 'width', 'height', 'fps', 'has_video', 'has_audio',
                          'bitrate_kbps', 'ttfb_ms', 'ratio', 'quality_label'):
                entry[field] = media.get(field)
            reason = media.get('verdict_reason')
            if not media.get('alive'):
                reason = 'unavailable'
            elif route != 'flv' and media.get('sample_count') != 3 and reason != 'static_loop':
                reason = 'incomplete_samples'
            if ffmpeg and capture:
                try:
                    entry['frames'] = _frames(b''.join(capture), 1 if route == 'flv' else 5)
                except (OSError, ValueError, KeyError, subprocess.SubprocessError):
                    entry['frames'] = 'inconclusive'
                if entry['frames'] != 'motion':
                    reason = reason or entry['frames']
            entry['result'] = reason or 'ok'
            entry['qualified'] = not reason
        except Exception:
            # Neither parser exceptions nor network error strings belong in the report.
            entry['result'] = 'probe_error'
    for channel in channels.values():
        channel['qualified'] = any(r['qualified'] for r in channel['routes'])
    return {'total': len(channels), 'qualified': sum(c['qualified'] for c in channels.values()),
            'channels': list(channels.values())}


def markdown(report):
    lines = [f"# 合格频道 {report['qualified']} / {report['total']}", '',
             '|频道|线路|分片数 / FLV 时长（ms）|分辨率|fps|音频|视频|kbps|下载比 / 推进比|双帧|结论|',
             '|---|---|---|---|---|---|---|---|---|---|---|']
    for channel in report['channels']:
        for row in channel['routes']:
            values = [channel['channel'], row['route'], row.get('media_duration_ms', row.get('sample_count')),
                      f"{row.get('width') or '?'}×{row.get('height') or '?'}"]
            values.extend(row.get(k) for k in ('fps', 'has_audio', 'has_video', 'bitrate_kbps',
                                                'ratio', 'frames', 'result'))
            lines.append('|' + '|'.join('—' if v is None else str(v) for v in values) + '|')
    return '\n'.join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--db')
    group.add_argument('--subscription-url')
    parser.add_argument('--ffmpeg-check', action='store_true')
    parser.add_argument('--format', choices=('json', 'markdown'), default='json')
    args = parser.parse_args(argv)
    try:
        rows = from_db(args.db) if args.db else from_subscription(args.subscription_url)
        report = audit(rows, _client(), args.ffmpeg_check)
        print(markdown(report) if args.format == 'markdown' else
              json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
        return 0
    except Exception:
        print('无法读取或审计输入', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
