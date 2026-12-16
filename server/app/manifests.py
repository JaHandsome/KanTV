"""Shared HLS variant selection and bounded live DASH addressing."""
import re
from datetime import datetime, timezone
from urllib.parse import urljoin

_ATTR = re.compile(r'([A-Z0-9-]+)=("[^"]*"|[^,]*)', re.I)
_VIDEO = ('avc1', 'avc3', 'hev1', 'hvc1')
_AUDIO = ('mp4a', 'ac-3', 'ec-3', 'opus', 'flac', 'alac')


def number(value):
    try:
        n = float(value)
        return n if 0 < n < 1e12 else 0
    except (ValueError, TypeError, OverflowError):
        return 0


def best_variant(text):
    best = pending = rank = None
    audio = {}
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith('#EXT-X-MEDIA:'):
            attrs = {k.upper(): v.strip('"') for k, v in _ATTR.findall(line)}
            group = attrs.get('GROUP-ID')
            if group and attrs.get('TYPE') == 'AUDIO' and (
                    group not in audio or attrs.get('DEFAULT') == 'YES'):
                audio[group] = attrs.get('URI')
        elif line.startswith('#EXT-X-STREAM-INF:'):
            pending = {k.upper(): v.strip('"') for k, v in _ATTR.findall(line)}
        elif pending is not None and line and not line.startswith('#'):
            attrs, pending = pending, None
            codecs = attrs.get('CODECS', '')
            kinds = [c.strip().lower() for c in codecs.split(',') if c.strip()]
            if kinds and all(c.startswith(_AUDIO) for c in kinds):
                continue
            w, _, h = attrs.get('RESOLUTION', '').lower().partition('x')
            w, h = int(number(w)), int(number(h))
            bw = int(number(attrs.get('BANDWIDTH')))
            supported = not kinds or any(c.startswith(_VIDEO) for c in kinds)
            priority = supported, w * h, bw
            if rank is None or priority > rank:
                rank = priority
                best = dict(uri=line, codecs=codecs, width=w or None, height=h or None,
                            bandwidth=bw, fps=number(attrs.get('FRAME-RATE')) or None,
                            audio_group=attrs.get('AUDIO'))
    if best:
        best['audio_uri'] = audio.get(best.pop('audio_group'))
    return best


def _child(node, tag):
    return next((c for c in node if c.tag.split('}')[-1] == tag), None)


def direct_baseurl(node):
    base = _child(node, 'BaseURL') if node is not None else None
    return base.text.strip() if base is not None and base.text else None


_PERIOD_DURATION = re.compile(
    r'P(?:0Y)?(?:0M)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?')


def _period_seconds(value):
    match = _PERIOD_DURATION.fullmatch(value)
    if not match or not any(match.groups()):
        raise ValueError('invalid DASH period start')
    return sum(float(n or 0) * unit for n, unit in zip(match.groups(), (86400, 3600, 60, 1)))


def _points(timeline, attrs, root, count, period_start='PT0S'):
    """Tail of SegmentTimeline without expanding untrusted repeat counts."""
    scale = int(attrs.get('timescale', 1))
    number0 = int(attrs.get('startNumber', 1))
    if scale <= 0 or count <= 0:
        return []
    offset = int(attrs.get('presentationTimeOffset', 0))

    def completed(t, duration):
        stamp = root.get('availabilityStartTime')
        if not stamp:
            return count
        start = datetime.fromisoformat(stamp)
        if start.tzinfo is None:
            start = start.replace(tzinfo=timezone.utc)
        elapsed = (datetime.now(timezone.utc) - start).total_seconds() - _period_seconds(period_start)
        return max(0, int((elapsed * scale + offset - t) // duration))

    points = []
    if timeline is not None:
        t = 0
        for i, element in enumerate(timeline):
            d = int(element.get('d', attrs.get('duration', 0)))
            if d <= 0:
                return []
            t = int(element.get('t', t))
            repeat = int(element.get('r', 0)) + 1
            if repeat <= 0:
                if i + 1 < len(timeline) and 't' in timeline[i+1].attrib:
                    repeat = max(1, (int(timeline[i+1].get('t')) - t) // d)
                else:
                    repeat = completed(t, d)
            for j in range(max(0, repeat - count), repeat):
                points.append((number0 + j, t + d * j, d))
            points = points[-count:]
            number0 += repeat
            t += d * repeat
    elif attrs.get('duration'):
        d = int(attrs['duration'])
        if d <= 0:
            return []
        end = completed(offset, d)
        points = [(number0 + i, offset + i * d, d) for i in range(max(0, end-count), end)]
    return [(n, t, round(d * 1000 / scale)) for n, t, d in points]


def dash_track(root, final, kind='video', count=3):
    """Select the current period and highest resolution representation."""
    periods = root.findall('{*}Period')
    if not periods or root.get('type') != 'dynamic':
        return None
    period = periods[-1]
    reps = []
    for adapt in period.findall('{*}AdaptationSet'):
        for rep in adapt.findall('{*}Representation'):
            fields = {**adapt.attrib, **rep.attrib}
            if fields.get('contentType') == kind or fields.get('mimeType', '').startswith(kind + '/'):
                reps.append((adapt, rep, fields))
    if not reps:
        return None
    adapt, rep, fields = max(reps, key=lambda r: (number(r[2].get('height')),
                                                  number(r[2].get('bandwidth'))))
    attrs = {}
    timeline = None
    for node in (root, period, adapt, rep):
        base = direct_baseurl(node)
        if base:
            final = urljoin(final, base)
        template = _child(node, 'SegmentTemplate')
        if template is not None:
            attrs.update(template.attrib)
            child = _child(template, 'SegmentTimeline')
            if child is not None:
                timeline = child

    def fill(path, n=1, t=0):
        path = path.replace('$RepresentationID$', rep.get('id', ''))
        path = path.replace('$Bandwidth$', fields.get('bandwidth', ''))
        def replace(match):
            value = n if match[1] == 'Number' else t
            return str(value).zfill(int(match[2] or 0))
        return urljoin(final, re.sub(r'\$(Number|Time)(?:%0(\d{1,2})d)?\$', replace, path))

    segments = []
    if attrs.get('media'):
        for n, t, ms in _points(timeline, attrs, root, count, period.get('start', 'PT0S')):
            if ms > 0:
                segments.append((fill(attrs['media'], n, t), ms))
    rate, _, denominator = fields.get('frameRate', '').partition('/')
    return dict(adapt=adapt, rep=rep, segments=segments,
                init=fill(attrs['initialization']) if attrs.get('initialization') else None,
                width=int(number(fields.get('width'))) or None,
                height=int(number(fields.get('height'))) or None,
                fps=round(number(rate) / (number(denominator) or 1), 3) or None,
                codecs=fields.get('codecs'))


def parse_media_playlist(text):
    """解析媒体清单：返回 (extinf_ms 列表, target_ms, 分片 URI 列表)。

    仅取 #EXTINF 与其后第一条非注释行（分片 URI）；EXTINF 缺失的分片
    对应位置为 None（由调用方用 TARGETDURATION 兜底）。解析写法参考
    verifier.probe_m3u8（相对 URI 用 urljoin 于调用方解析），但本函数只
    解析不计时不判分 —— 吞吐判定是 health 域自己的语义。
    """
    extinf_ms = []
    target_ms = None
    uris = []
    pending = None          # 已读到 EXTINF、待挂到下一个 URI
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith('#EXT-X-TARGETDURATION'):
            try:
                target_ms = int(round(float(line.split(':', 1)[1]) * 1000))
            except (IndexError, ValueError, OverflowError):
                target_ms = None
        elif line.startswith('#EXTINF'):
            try:
                pending = int(round(float(line.split(':', 1)[1].split(',', 1)[0]) * 1000))
            except (IndexError, ValueError, OverflowError):
                pending = None
        elif line.startswith('#'):
            continue
        else:
            uris.append(line)
            extinf_ms.append(pending)
            pending = None
    return extinf_ms, target_ms, uris
