"""Bounded elementary stream and container inspection. No I/O or decoder dependencies."""
import re

VIDEO = {1: 'MPEG1', 2: 'MPEG2', 0x1b: 'H.264', 0x24: 'H.265', 0xdb: 'H.264'}
AUDIO = {3: 'MP2', 4: 'MP2', 15: 'AAC', 17: 'AAC(LATM)', 0x81: 'AC3', 0x87: 'EAC3', 0xcf: 'AAC'}
FULL_HD_MIN_HEIGHT = 1060  # Allow cropped 1080p video.
_TS_LIMIT = 32 << 20
_ES_LIMIT = 4 << 20
_SPS_WINDOW = 65536 + 4  # Keep a split Annex B prefix and the longest SPS we decode.
_NAL_START = re.compile(b'\0\0\1(?=[\x07\x27\x47\x67\x42\x43])')
_KEY_NAL = {
    'H.264': re.compile(b'\0\0\1[\x05\x25\x45\x65]'),  # nal_unit_type 5
    'H.265': re.compile(b'\0\0\1[\x20-\x2f]'),          # IRAP 16..23
}
_MPEG_RATES = (None, 23.976, 24, 25, 29.97, 30, 50, 59.94, 60)
_ERRORS = (ValueError, TypeError, IndexError, OverflowError, ZeroDivisionError, BufferError)


def quality_label_for(width, height):
    if any(n is not None and not isinstance(n, (float, int)) for n in (width, height)):
        return None
    w, h = width or 0, height or 0
    if w >= 3840 or h >= 2160:
        return '4K'
    if w >= 1900 or h >= FULL_HD_MIN_HEIGHT:
        return '1080p'
    if w >= 1280 or h >= 720:
        return '720p'
    return 'SD' if w > 0 or h > 0 else None


class _Bits:
    def __init__(self, data):
        self.data = re.sub(b'\0\0\x03(?=[\x00-\x03])', b'\0\0', data[:65536])
        self.pos = 0

    def read(self, n=1):
        start = self.pos
        self.pos += n
        if self.pos > len(self.data) * 8:
            raise ValueError('short SPS')
        value = int.from_bytes(self.data[start // 8:(self.pos + 7) // 8], 'big')
        return (value >> (-self.pos % 8)) & ((1 << n) - 1)

    def ue(self, maximum=2**31 - 1):
        zeros = 0
        while not self.read():
            zeros += 1
            if zeros > 31:
                raise ValueError('invalid Exp-Golomb')
        value = (1 << zeros) - 1 + self.read(zeros)
        if value > maximum:
            raise ValueError('SPS field exceeds limit')
        return value

    def se(self):
        value = self.ue()
        return (value + 1) // 2 if value % 2 else -value // 2


def _vui(b, hevc=False):
    if not b.read():
        return None
    if b.read() and b.read(8) == 255:
        b.read(32)
    if b.read():
        b.read()
    if b.read():
        b.read(4)
        if b.read():
            b.read(24)
    if b.read():
        b.ue()
        b.ue()
    if hevc:
        b.read(3)
        if b.read():
            for _ in range(4):
                b.ue()
    if b.read():
        units, scale = b.read(32), b.read(32)
        ticks = (1 + b.ue() if b.read() else 1) if hevc else 2
        fps = scale / (units * ticks) if units else 0
        if 0 < fps <= 240:
            return round(fps, 3)
    return None


def _dimensions(width, height, fps=None):
    if 0 < width <= 32768 and 0 < height <= 32768:
        return {'width': width, 'height': height, 'fps': fps}
    return None


def parse_h264_sps(nal):
    """NAL including the one-byte header, without Annex B prefix."""
    try:
        if not isinstance(nal, (bytes, bytearray, memoryview)) or nal[0] & 0x9f != 7:
            return None
        b = _Bits(nal[1:65537])
        profile = b.read(8)
        b.read(16)
        b.ue(31)
        chroma = 1
        if profile in (100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135, 144):
            chroma = b.ue(3)
            separate = chroma == 3 and b.read()
            b.ue(6)
            b.ue(6)
            b.read()
            if b.read():
                for i in range(12 if chroma == 3 else 8):
                    if b.read():
                        last = next_scale = 8
                        for _ in range(16 if i < 6 else 64):
                            if next_scale:
                                next_scale = (last + b.se()) % 256
                            last = next_scale or last
            if separate:
                chroma = 0
        b.ue(12)
        order = b.ue(2)
        if order == 0:
            b.ue(12)
        elif order == 1:
            b.read()
            b.se()
            b.se()
            for _ in range(b.ue(255)):
                b.se()
        b.ue()
        b.read()
        w, h = (b.ue(2047) + 1) * 16, (b.ue(2047) + 1) * 16
        frame = b.read()
        if not frame:
            b.read()
        b.read()
        if b.read():
            w -= (b.ue() + b.ue()) * (2 if chroma in (1, 2) else 1)
            h -= (b.ue() + b.ue()) * (2 if chroma == 1 else 1)
        dims = _dimensions(w, h * (2 - frame), _vui(b))
        if dims:
            dims['interlaced'] = 1 - frame
        return dims
    except _ERRORS:
        return None


def _hevc_reference_sets(b):
    count = 0
    for index in range(b.ue(64)):
        if index and b.read():
            b.read()
            b.ue()
            count = sum(bool(b.read() or b.read()) for _ in range(count + 1))
        else:
            count = b.ue(32) + b.ue(32)
            for _ in range(count):
                b.ue()
                b.read()


def parse_h265_sps(nal):
    """HEVC SPS NAL, including its two-byte header."""
    try:
        if not isinstance(nal, (bytes, bytearray, memoryview)) or nal[0] >> 1 != 33 or not nal[1] & 7:
            return None
        b = _Bits(nal[2:65538])
        b.read(4)
        layers = b.read(3)
        b.read(97)  # temporal nesting + general profile_tier_level
        flags = [(b.read(), b.read()) for _ in range(layers)]
        if layers:
            b.read(2 * (8 - layers))
        for profile, level in flags:
            b.read(88 * profile + 8 * level)
        b.ue(15)
        chroma = b.ue(3)
        if chroma == 3 and b.read():
            chroma = 0
        w, h = b.ue(32768), b.ue(32768)
        if b.read():
            w -= (b.ue() + b.ue()) * (2 if chroma in (1, 2) else 1)
            h -= (b.ue() + b.ue()) * (2 if chroma == 1 else 1)
        b.ue(8)
        b.ue(8)
        poc = b.ue(12) + 4
        for _ in range(layers + 1 if b.read() else 1):
            b.ue()
            b.ue()
            b.ue()
        for _ in range(6):
            b.ue()
        if b.read() and b.read():
            for size in range(4):
                for _ in range(2 if size == 3 else 6):
                    if not b.read():
                        b.ue()
                    else:
                        if size > 1:
                            b.se()
                        for _ in range(16 if not size else 64):
                            b.se()
        b.read(2)
        if b.read():
            b.read(8)
            b.ue()
            b.ue()
            b.read()
        _hevc_reference_sets(b)
        if b.read():
            for _ in range(b.ue(32)):
                b.read(poc + 1)
        b.read(2)
        return _dimensions(w, h, _vui(b, True))
    except _ERRORS:
        return None


def _info(video=None, audio=None, dims=None):
    result = dict(video_codec=video, audio_codec=audio, has_video=bool(video),
                  has_audio=bool(audio), width=None, height=None, fps=None, interlaced=None)
    result.update(dims or {})
    return result


def _uint(data, pos, n=2):
    if pos + n > len(data):
        raise ValueError('short field')
    return int.from_bytes(data[pos:pos + n], 'big')


def _sections(buffers, pid, start, payload):
    pending = buffers.pop(pid, b'')
    if start:
        offset = payload[0] + 1
        if offset > len(payload):
            return
        if pending:
            tail = pending + payload[1:offset]
            if len(tail) >= 3 and len(tail) >= (size := 3 + (_uint(tail, 1) & 4095)):
                yield tail[:size]
        pending = payload[offset:]
    elif pending:
        pending += payload
    while pending and pending[0] != 255:
        if len(pending) < 3 or len(pending) < (size := 3 + (_uint(pending, 1) & 4095)):
            buffers[pid] = pending
            break
        yield pending[:size]
        pending = pending[size:]


def _private_audio(desc):
    while len(desc) >= 2 and len(desc) >= desc[1] + 2:
        tag, size = desc[:2]
        reg = desc[2:2 + size] if tag == 5 else b''
        if tag == 0x6a or reg == b'AC-3':
            return 'AC3'
        if tag == 0x7a or reg == b'EAC3':
            return 'EAC3'
        desc = desc[2 + size:]


def _streams(sec):
    i, end = 12 + (_uint(sec, 10) & 4095), len(sec) - 4
    streams = {}
    while i + 5 <= end:
        kind, pid = sec[i], _uint(sec, i + 1) & 8191
        j = i + 5 + (_uint(sec, i + 3) & 4095)
        if j > end:
            return {}
        codec = _private_audio(sec[i + 5:j]) if kind == 6 else AUDIO.get(kind)
        streams[pid] = (VIDEO.get(kind), codec, kind in (0xdb, 0xcf))
        i = j
    return streams if i == end else {}


def parse_mpeg2_seq(es):
    """MPEG-1/2 sequence_header_code, two 12-bit dimensions and frame_rate_code."""
    if not isinstance(es, (bytes, bytearray)):
        return None
    start = es.find(b'\0\0\1\xb3')
    if start < 0 or start + 8 > len(es):
        return None
    size = _uint(es, start + 4, 3)
    code = es[start + 7] & 15
    if 0 < code < len(_MPEG_RATES):
        return _dimensions(size >> 12, size & 4095, _MPEG_RATES[code])


def _es_dimensions(es, video):
    if video in ('MPEG1', 'MPEG2', None):
        dims = parse_mpeg2_seq(es)
        if video or dims:
            return video or 'MPEG2', dims
    for match in _NAL_START.finditer(es):
        pos = match.end()
        hevc = es[pos] >> 1 == 33
        codec = 'H.265' if hevc else 'H.264'
        if video and video != codec:
            continue
        end = es.find(b'\0\0\1', pos, pos + 65536)
        nal = es[pos:end if end >= 0 else pos + 65536]
        dims = (parse_h265_sps if hevc else parse_h264_sps)(nal)
        if dims:
            return codec, dims
    return video, None


def _pes_pts(pes):
    """90 kHz, 33 bits. Reject missing timestamps and malformed marker bits."""
    flags = pes[7] >> 6
    if flags < 2 or pes[8] < 5 or pes[6] >> 6 != 2:
        return None
    a, b, c, d, e = pes[9:14]
    if a >> 4 != flags or not (a & c & e & 1):
        return None
    return ((a & 14) << 29) | (b << 22) | ((c & 254) << 14) | (d << 7) | (e >> 1)


def _pts_delta(current, previous):
    return ((current - previous + (1 << 32)) % (1 << 33)) - (1 << 32)


def audio_pts_jump(current, previous):
    # Compare in ticks before rounding, including at a segment boundary.
    return not -50 * 90 <= _pts_delta(current, previous) <= 180 * 90


def _mpeg_audio_layer(data):
    for i in range(len(data) - 3):
        if data[i] != 255 or data[i + 1] & 224 != 224:
            continue
        version, layer = (data[i + 1] >> 3) & 3, (data[i + 1] >> 1) & 3
        if version != 1 and layer and data[i + 2] >> 4 != 15 and data[i + 2] & 12 != 12:
            return ('MP3', 'MP2', 'MP1')[layer - 1]


def inspect_ts(data):
    """One bounded TS pass. Measure the first video and audio PIDs independently."""
    if not isinstance(data, (bytes, bytearray)) or len(data) < 188:
        return None
    pmts, streams, buffers = set(), {}, {}
    video = audio = None
    vids = auds = 0
    es = bytearray()
    dims = None
    es_bytes = 0
    next_scan = _SPS_WINDOW
    video_pid = audio_pid = None
    headers = {}
    audio_prefix = None
    audio_prefix_from_tail = False
    first_video = first_audio = first_valid_audio = last_audio = None
    video_pts = jumps = idr_ms = None
    key_pattern = None
    key_seen = False
    nal_tail = b''
    start = next((i for i in range(min(188, len(data) - 187)) if data[i] == 71
                  and (i + 376 > len(data) or data[i + 188] == 71)), None)
    if start is None:
        return None
    for i in range(start, min(len(data), _TS_LIMIT) - 187, 188):
        if (dims and (first_video is None or key_seen) and audio_prefix is None
                and (audio_pid is None or audio is not None)
                and not buffers and not headers and not data[i + 1] & 64):
            continue  # Keep counting PES starts, without copying more video payload.
        p = data[i:i + 188]
        if p[0] != 71 or p[1] & 128 or p[3] & 192 or not p[3] & 16:
            continue
        pid, pusi = _uint(p, 1) & 8191, bool(p[1] & 64)
        payload = p[5 + p[4] if p[3] & 32 else 4:]
        if not payload or pid == 8191:
            continue
        if pid == 0 or pid in pmts:
            for sec in _sections(buffers, pid, pusi, payload):
                if len(sec) < 16:
                    continue
                if pid == 0 and sec[0] == 0:
                    pmts.update(_uint(sec, j + 2) & 8191
                                for j in range(8, len(sec) - 7, 4) if _uint(sec, j))
                elif pid in pmts and sec[0] == 2:
                    streams.update(_streams(sec))
            continue
        vc, ac, _ = streams.get(pid, (None, None, False))
        if pusi:
            headers.pop(pid, None)
        elif pid in headers:
            payload = headers.pop(pid) + payload
            pusi = True
        if pusi:
            if len(payload) >= 3 and payload[:3] != b'\0\0\1':
                continue
            if len(payload) < 9 or len(payload) < 9 + payload[8]:
                headers[pid] = payload  # At most 9 + 255 bytes per incomplete PES header.
                continue
            sid = payload[3]
            if 0xe0 <= sid <= 0xef and (vc or not streams):
                vids += 1
                pts = _pes_pts(payload)
                if video_pid is None:
                    video_pid = pid
                    first_video = pts
                if pid == video_pid:
                    video_pts = pts
                    nal_tail = b''
            elif (0xc0 <= sid <= 0xdf or (sid == 0xbd and ac)) and (ac or not streams):
                auds += 1
                pts = _pes_pts(payload)
                if audio_pid is None:
                    audio_pid = pid
                    first_audio = pts
                elif pid == audio_pid and audio_prefix is not None:
                    # A late PMT may expose only a PES tail. Try one complete PES
                    # from scratch, never stitching frame bytes across the boundary.
                    audio_prefix = b'' if audio_prefix_from_tail else None
                    audio_prefix_from_tail = False
                if pid == audio_pid and pts is not None:
                    if last_audio is not None:
                        jumps = (jumps or 0) + audio_pts_jump(pts, last_audio)
                    else:
                        first_valid_audio = pts
                    last_audio = pts
            payload = payload[9 + payload[8]:]
        # PES can precede PAT/PMT. Bind codecs on the first identified payload
        # (including continuations), keeping the original PIDs and timestamps.
        if pid == video_pid and vc and not key_seen and key_pattern is None:
            video = vc
            key_pattern = _KEY_NAL.get(vc)
        if pid == audio_pid and ac and audio is None:
            audio = ac
            if ac == 'MP2':
                audio_prefix = b''
                audio_prefix_from_tail = not pusi
        if pid == audio_pid and audio_prefix is not None:
            audio_prefix += payload[:512 - len(audio_prefix)]
            layer = _mpeg_audio_layer(audio_prefix)
            if layer or len(audio_prefix) >= 512:
                audio = layer or audio
                audio_prefix = None
        if pid == video_pid and first_video is not None and not key_seen and key_pattern:
            chunk = nal_tail + payload
            if key_pattern.search(chunk):
                key_seen = True
                if video_pts is not None:
                    idr_ms = round(_pts_delta(video_pts, first_video) / 90)
            nal_tail = chunk[-3:]
        if pid == video_pid and not dims and es_bytes < _ES_LIMIT:
            payload = payload[:_ES_LIMIT - es_bytes]
            es.extend(payload)
            es_bytes += len(payload)
            if es_bytes >= next_scan:
                video, dims = _es_dimensions(es, video)
                if dims:
                    es.clear()
                else:
                    del es[:-_SPS_WINDOW]
                    next_scan += _SPS_WINDOW
    if not (vids or auds or streams):
        return None
    if es and not dims:
        video, dims = _es_dimensions(es, video)
    result = _info(video, audio, dims)
    if audio_pid in streams and streams[audio_pid][1] == 'MP2':
        streams[audio_pid] = (None, audio, False)
    if not key_seen and first_video is not None and key_pattern and len(data) <= _TS_LIMIT:
        idr_ms = -1
    skew = (round(_pts_delta(first_audio, first_video) / 90)
            if first_audio is not None and first_video is not None else None)
    result.update(first_idr_ms=idr_ms, av_pts_skew_ms=skew, audio_pts_jumps=jumps,
                  first_audio_pts=first_valid_audio, last_audio_pts=last_audio if len(data) <= _TS_LIMIT else None)
    types = [v + '视频' if v else a for v, a, _ in streams.values() if v or a]
    if any(protected for _, _, protected in streams.values()):
        result['sample_aes'] = True
    result.update(types=types, video_pes=vids, audio_pes=auds,
                  has_video=bool(vids), has_audio=bool(auds))
    return result


def parse_ts(data):
    info = inspect_ts(data)
    if info:
        return info['types'], info['video_pes'], info['audio_pes']


def _config(data, hevc):
    if not data or data[0] != 1:
        return None
    pos = 23 if hevc else 6
    for _ in range(data[22] if hevc else 1):
        if hevc:
            kind, count = data[pos] & 63, _uint(data, pos + 1)
            pos += 3
        else:
            kind, count = 7, data[5] & 31
        for _ in range(count):
            size = _uint(data, pos)
            pos += 2
            if pos + size > len(data):
                return None
            if kind == (33 if hevc else 7):
                return (parse_h265_sps if hevc else parse_h264_sps)(data[pos:pos + size])
            pos += size


def _boxes(data, depth=0):
    pos = 0
    while pos + 8 <= len(data) and depth < 12:
        size, kind = _uint(data, pos, 4), bytes(data[pos + 4:pos + 8])
        header = 8
        if size == 1:
            size, header = _uint(data, pos + 8, 8), 16
        elif not size:
            size = len(data) - pos
        if size < header or pos + size > len(data):
            return
        body = data[pos + header:pos + size]
        yield kind, body
        if kind in (b'moov', b'trak', b'mdia', b'minf', b'stbl', b'sinf', b'moof', b'traf'):
            yield from _boxes(body, depth + 1)
        elif kind == b'enca':
            yield from _boxes(body[28:], depth + 1)
        elif kind == b'stsd':
            yield from _boxes(body[8:], depth + 1)
        elif kind in (b'avc1', b'avc3', b'hvc1', b'hev1', b'encv'):
            yield from _boxes(body[78:], depth + 1)
        pos += size


def inspect_mp4(data):
    if not isinstance(data, (bytes, bytearray)):
        return None
    video = audio = dims = track = None
    try:
        for kind, body in _boxes(memoryview(data)):
            if kind in (b'avcC', b'hvcC'):
                hevc = kind == b'hvcC'
                dims = _config(body, hevc) or dims
                video = 'H.265' if hevc else 'H.264'
            elif kind in (b'avc1', b'avc3', b'hev1', b'hvc1'):
                video = 'H.264' if kind.startswith(b'avc') else 'H.265'
            elif kind in (b'mp4a', b'ac-3', b'ec-3', b'Opus'):
                audio = {b'mp4a': 'AAC', b'ac-3': 'AC3', b'ec-3': 'EAC3', b'Opus': 'Opus'}[kind]
            elif kind == b'tkhd' and len(body) >= 84:
                track = _dimensions(_uint(body, len(body)-8), _uint(body, len(body)-4)) or track
            elif kind == b'frma' and body[:4] == b'mp4a':
                audio = 'AAC'
            elif kind == b'hdlr' and body[8:12] == b'soun':
                audio = audio or 'unknown'
    except _ERRORS:
        return None
    if video or audio or track:
        result = _info(video, audio, dims or track)
        result['has_video'] = bool(video or track)
        return result


def inspect_flv(data):
    if not isinstance(data, (bytes, bytearray)) or data[:4] != b'FLV\x01':
        return None
    video = audio = dims = None
    first_ms = last_ms = None
    timestamps = {}
    monotonic = True
    has_keyframe = has_audio_frame = aac_config = video_progress = False
    payload_bytes = last_bytes = 0
    try:
        pos = _uint(data, 5, 4) + 4
        if pos < 13:
            return None
        while pos + 11 <= len(data):
            kind, size = data[pos], _uint(data, pos + 1, 3)
            if pos + 11 + size > len(data):
                break
            payload = data[pos + 11:pos + 11 + size]
            media = False
            if payload and kind == 9:
                code = payload[0] & 15
                codec = {7: 'H.264', 12: 'H.265'}.get(code, 'unknown')
                video = codec if video in (None, codec) else 'unknown'
                # 关键帧标记也出现在 sequence header 上，只认可带数据的 NALU 包。
                media = (code in (7, 12) and len(payload) > 5 and payload[1] == 1
                         and payload[0] >> 4 in (1, 2))
                if media and payload[0] >> 4 == 1:
                    has_keyframe = True
                if code in (7, 12) and payload[1:2] == b'\x00':
                    dims = _config(payload[5:], code == 12) or dims
            elif payload and kind == 8:
                codec = {10: 'AAC', 2: 'MP3'}.get(payload[0] >> 4, 'unknown')
                audio = codec if audio in (None, codec) else 'unknown'
                if codec == 'AAC':
                    if len(payload) >= 4 and payload[1] == 0:
                        aac_config = True
                    media = len(payload) > 2 and payload[1] == 1
                    has_audio_frame |= media and aac_config
                elif codec == 'MP3':
                    media = _mpeg_audio_layer(payload[1:5]) == 'MP3'
                    has_audio_frame |= media
            if media:
                # FLV DTS is in milliseconds, with the high byte after the low 24 bits.
                # Count only [first, last) since the last frame's duration is unknown.
                ms = _uint(data, pos + 4, 3) | (data[pos + 7] << 24)
                # 音视频可交叉到达，单轨 DTS 回退则不能用最大最小值虚构推进。
                previous = timestamps.get(kind)
                if previous is not None:
                    monotonic &= ms >= previous
                    video_progress |= kind == 9 and ms > previous
                timestamps[kind] = ms
                if first_ms is None or ms < first_ms:
                    first_ms = ms
                if last_ms is None or ms > last_ms:
                    last_ms, last_bytes = ms, 0
                if ms == last_ms:
                    last_bytes += size
                payload_bytes += size
            pos += 15 + size
    except _ERRORS:
        return None
    if audio or video:
        result = _info(video, audio, dims)
        duration = last_ms - first_ms if monotonic and first_ms is not None else None
        result.update(media_duration_ms=duration, has_keyframe=has_keyframe,
                      has_audio_frame=has_audio_frame, video_progress=video_progress)
        if duration:
            result['bitrate_kbps'] = (payload_bytes - last_bytes) * 8 // duration
        return result


def fragment_info(data, init):
    """Require media payload and bind fragment track IDs to init tracks."""
    if not isinstance(init, (bytes, bytearray)) or not isinstance(data, (bytes, bytearray)):
        return None
    try:
        ids = set()
        media = False
        for kind, body in _boxes(memoryview(data)):
            if kind == b'tfhd':
                ids.add(_uint(body, 4, 4))
            if kind == b'mdat' and body:
                media = True
        if not media or not ids:
            return None
        selected = []
        for kind, body in _boxes(memoryview(init)):
            if kind != b'trak':
                continue
            for tag, header in _boxes(body):
                if tag == b'tkhd' and _uint(header, 20 if header[0] else 12, 4) in ids:
                    selected.append(bytes(body))
        return inspect_mp4(b''.join(selected))
    except _ERRORS:
        return None
