"""One bounded HTTP-FLV sample for verification and periodic throughput checks."""
import time
from urllib.parse import urlsplit

from app.bitstream import inspect_flv, quality_label_for

FLV_MAX_BYTES = 4 << 20
FLV_WINDOW_S = 5
FLV_MIN_DURATION_MS = 2000
FLV_MIN_BITRATE_KBPS = 450


def supported_codecs(row):
    return row.get('video_codec') == 'H.264' and row.get('audio_codec') in ('AAC', 'MP3')


def verified_hd(row):
    # Use the existing cropped 1080p height tolerance, never width alone (e.g. 1920×720).
    width = row.get('width')
    return (isinstance(width, int) and width > 0
            and quality_label_for(None, row.get('height')) in ('1080p', '4K'))


def sample_flv(net, url, ua, *, timeout, deadline=None, limit=FLV_MAX_BYTES, capture=None):
    """Time the body from first byte, excluding the initial connection and redirects."""
    timing = {}
    started = time.monotonic()
    # Connection and first-byte time must not consume the five-second sampling window.
    budget = timeout + FLV_WINDOW_S
    if deadline is not None:
        budget = min(budget, deadline - started)
    if timeout <= 0 or budget <= 0:
        raise TimeoutError
    status, data, _, final = net.fetch_ex(
        url, ua=ua, limit=min(limit, FLV_MAX_BYTES), timeout=timeout, budget_s=budget,
        timing=timing, stream_window_s=FLV_WINDOW_S)
    finished = time.monotonic()
    if status != 200:
        return dict(alive=False, code=status, why='HTTP %s' % status)
    info = inspect_flv(data)
    if not info:
        if data[:3] == b'FLV':
            return dict(alive=False, verdict_reason='incomplete_samples')
        return dict(alive=False, why='非FLV')
    if capture is not None:
        capture.append(data)
    info.update(alive=True, container='flv', av='video' if info['has_video'] else 'audio-only',
                note='FLV', host=urlsplit(final or url).netloc)
    first = timing.get('first_byte')
    stalled = False
    if first is not None:
        info['ttfb_ms'] = round((first - timing.get('request_start', started)) * 1000)
        info['stream_read_ms'] = round((finished - first) * 1000)
        # A large cached GOP followed by silence can appear realtime. When the whole
        # window elapsed, require arrivals spanning at least the minimum sample time.
        # A healthy stream can hit the byte cap before that, without any idle wait.
        stalled = (info['stream_read_ms'] >= FLV_WINDOW_S * 1000
                   and round((timing['last_byte'] - first) * 1000) < FLV_MIN_DURATION_MS)
    duration = info['media_duration_ms']
    if not info['has_video']:
        info['verdict_reason'] = 'audio_only'
    elif not info['has_audio']:
        info['verdict_reason'] = 'no_audio'
    elif not supported_codecs(info):
        info['verdict_reason'] = 'unsupported_codec'
    elif (stalled or timing.get('eof') or not info['has_audio_frame'] or not info['video_progress']
          or (duration or 0) < FLV_MIN_DURATION_MS or info.get('stream_read_ms', 0) <= 0):
        info['verdict_reason'] = 'incomplete_samples'
    else:
        info['ratio'] = info['stream_read_ms'] / duration
    return info
