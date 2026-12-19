# -*- coding: utf-8 -*-
"""投递路由叶子模块（无副作用；不 import hub/builder，杜绝横向依赖）。

路由映射与行级准入分开。明文 FLV 还必须通过实测编解码和质量门禁。
排线与候选取数共用 select_lines，单连接主线、双连接 HLS 备线、最多一条 FLV 依次补位。

`builder._collect_media3_items`（静态 `live.media3.json` 候选全集）与
`hub._line_rows`（按请求 caps 取子集的基础候选集）**必须调用同一函数**，
避免各自再维护 FLV / 异族 DRM 判断，导致两处路由集合漂移。

候选集**取数**（lineups JOIN + sources 兜底、status/av/profile 过滤、route 过滤、
过滤后才截断 max_lines）同样只允许 `collect_deliverable_lines` 一份实现，
builder/hub 各自只做输出投影；`parse_clearkey` / `deliverable_container`
是两端投影共用的容错叶子，也不许多份。
"""
import hashlib
import ipaddress
import json
from urllib.parse import urlsplit

from app.config import DEFAULT_SETTINGS
from app.db import DELIVERABLE_PROFILES, infer_container_from_url, query_in_batches, utcnow
from app.flv import FLV_MIN_BITRATE_KBPS, supported_codecs, verified_hd
from app.parser import clearkey_kid
from app.throughput import THROUGHPUT_FAIL_RATIO, dual_media, peak_start, severe_sample

# route 枚举与 caps 枚举 v1 为**同一封闭集合**（契约 §3.1 / §5.1 逐字一致）。
# 任何新增必须两端同步（视为破坏性变更，记 HUB_CONTRACT_CHANGELOG）。
CAPS_ENUM = ('hls-ts', 'hls-aes128', 'flv', 'dash-clearkey', 'web-embed')
ROUTE_ENUM = CAPS_ENUM

# 契约 §3.1：v1 明确**不在**集合内 -> 服务端不得投递。
ROUTE_EXCLUDED = ('hls-sample-aes', 'dash-mpegts')

# DASH + ClearKey 的可投递加密取值（契约 §3.1 的 route 表 + T3 映射表）
_DASH_CLEARKEY_ENC = ('clearkey', 'cenc')
# 已知的**非** ClearKey DRM：解不了（客户端无 Widevine/PlayReady 能力）=> fail-closed 不投递。
# （这是对 T3 映射表的加固：仅凭 encryption='cenc' 无法区分 ClearKey 与 Widevine。）
_FOREIGN_DRM = ('widevine', 'playready', 'cenc-unknown')
_PLAINTEXT_ENC = ('',)

# ★ 集合契约：主力 media3 客户端当前可投递的 route 子集。
# 静态 `live.media3.json` = 基于本集合的**候选全集**（不含请求 caps 过滤）；
# Hub 以同一候选集为基础，再按客户端声明 caps 取子集。
MEDIA3_DELIVERABLE_ROUTES = ('hls-ts', 'hls-aes128', 'dash-clearkey', 'flv')
REVERIFY_AFTER_META_PREFIX = 'reverify_after:'


def landing_key(location):
    """Group by IPv4 /24 or parent domain without DNS. Store only the digest."""
    try:
        parts = urlsplit(location if '://' in location else '//' + location)
        name = (parts.hostname or '').lower().rstrip('.')
    except ValueError:
        name = location.lower()
    try:
        address = ipaddress.ip_address(name)
    except ValueError:
        labels = name.split('.')
        # Common two-part country suffixes (com.cn, com.hk, co.uk, ...).
        two_part = (len(labels) >= 3 and len(labels[-1]) == 2
                    and labels[-2] in ('com', 'net', 'org', 'edu', 'gov', 'co', 'ac'))
        count = 3 if two_part else 2
        group = '.'.join(labels[-count:])
    else:
        group = str(ipaddress.ip_network((address, 24), strict=False)) if address.version == 4 else str(address)
    return hashlib.sha256(group.encode()).hexdigest()


# lineups JOIN 与 sources 直查两条路径共用的取列清单（(表达式, 别名)）。
# 必须用同一个清单生成 SQL：两条路径字段漂移会让"枢纽能投的 ≠ 构建器能投的"。
# 取列 = builder（media3.json 投影）与 hub（契约 §3 投影）两端所需字段的并集：
# hub 消费 url/url_key/score/verified_at，builder 消费 profile/rank 次序，
# clearkey/container 兜底两端都要；多出的键对另一端无副作用（投影只读取各自字段）。
_LINE_COLS = (('id', 'id'), ('url', 'url'), ('url_key', 'url_key'), ('container', 'container'),
              ('encryption', 'encryption'), ('drm', 'drm'),
              ('keyformat', 'keyformat'), ('kid', 'kid'), ('drm_key', 'drm_key'),
              ('score', 'score'), ('last_verified', 'verified_at'),
              ('profile', 'profile'), ('width', 'width'), ('height', 'height'),
              ('fps', 'fps'), ('bitrate_kbps', 'bitrate_kbps'), ('video_codec', 'video_codec'),
              ('audio_codec', 'audio_codec'), ('quality_tier', 'quality_tier'),
              ('has_audio', 'has_audio'), ('quality_label', 'quality_label'),
              ('media_verified_at', 'media_verified_at'))


def _fields(prefix=''):
    """生成取列子句；prefix 用于 JOIN 别名（''=直查 sources，'s.'=JOIN 路径）。"""
    return ', '.join('%s%s AS %s' % (prefix, expr, alias) for expr, alias in _LINE_COLS)


def route_of(container, encryption, drm, url=''):
    """线路 -> route 枚举（**纯函数**，契约 §3.1；不可投递返回 None）。

    映射表（T3）+ fail-closed 边界：

    ==============================  =========================  ===============
    container                       encryption / drm            route
    ==============================  =========================  ===============
    hls / ts / m3u8                 明文（enc 空、drm 空）      hls-ts
    hls / ts / m3u8                 enc=aes128、drm 空          hls-aes128
    flv                             明文                        flv
    dash                            enc ∈ {clearkey,cenc}       dash-clearkey
                                    且 drm ∉ {widevine,...}
    其余（含 sample-aes/cbcs、       —                          不投递（fail-closed）
    dash+MPEG-TS、未知容器）
    ==============================  =========================  ===============

    ★ 为什么 `dash` 分支还要看 `drm`：`sources.encryption='cenc'` 同时覆盖
    ClearKey 与 Widevine/PlayReady（license 类型只在 `drm` 列区分）。只看 encryption
    会把 Widevine 源投成 `dash-clearkey` ⇒ 客户端 `drm_error` 黑屏。故显式排除
    已知异族 DRM（fail-closed）。契约 §3.1 的 `hls-sample-aes` / `dash-mpegts`
    不在 v1 内，此处同样落回 None。
    """
    c = deliverable_container(container, url)
    enc = (encryption or '').strip().lower()
    d = (drm or '').strip().lower()

    if c in ('hls', 'ts', 'm3u8'):
        if d:
            return None                       # HLS 带任何 DRM -> v1 不可投递
        if enc in _PLAINTEXT_ENC:
            return 'hls-ts'
        if enc == 'aes128':
            return 'hls-aes128'
        return None                           # sample-aes 等（契约 §3.1 明确排除）
    if c == 'flv':
        if d or enc not in _PLAINTEXT_ENC:
            return None
        return 'flv'
    if c == 'dash':
        if enc in _DASH_CLEARKEY_ENC and d not in _FOREIGN_DRM:
            return 'dash-clearkey'
        return None                           # dash+MPEG-TS / 无密钥 DRM -> 不投递
    return None


def media3_deliverable_route(container, encryption, drm, url=''):
    """容器与加密方式到 Media3 路由的映射。具体线路还要经过 line_route。"""
    route = route_of(container, encryption, drm, url)
    return route if route in MEDIA3_DELIVERABLE_ROUTES else None


# ================= 候选集取数（builder 与 hub 的唯一共享实现） =================

def line_route(row, *, allow_slow=False):
    """仅测速和恢复路径可读取曾通过媒体验证、当前被降速的 FLV。"""
    route = media3_deliverable_route(row.get('container'), row.get('encryption'),
                                     row.get('drm'), row.get('url'))
    if row.get('quality_tier') == 'dual' and not dual_media(row):
        return None
    if route == 'flv':
        tier = row.get('quality_tier')
        if tier != 'qualified' and not (allow_slow and tier == 'slow'):
            return None
        bitrate = row.get('bitrate_kbps')
        if not (supported_codecs(row) and row.get('has_audio') == 1
                and (row.get('media_verified_at') or '').strip()
                and (row.get('url') or '').lower().startswith(('http://', 'https://'))
                and verified_hd(row) and isinstance(bitrate, int) and bitrate >= FLV_MIN_BITRATE_KBPS):
            return None
    return route


def _has_clearkey(row):
    return bool(clearkey_kid(parse_clearkey(row.get('drm_key'))))


def _deliverable_line(row, direct_only):
    route = line_route(row)
    if direct_only:
        return route in ('hls-ts', 'hls-aes128')
    return route is not None and (route != 'dash-clearkey' or _has_clearkey(row))


def lineup_slot_counts(db, channels):
    """每个频道在 lineups 表里的行数，含已死、音频和不可投递路由。

    这些行在下一轮重排前仍占着名额。只数过滤后还看得见的行，会把满快照看成没排满。
    """
    unique = list(dict.fromkeys(channels))
    if not unique:
        return {}
    marks = ','.join('?' * len(unique))
    return {
        row['k']: row['n']
        for row in db.query(
            'SELECT channel_key AS k, COUNT(*) AS n FROM lineups '
            'WHERE channel_key IN (%s) GROUP BY channel_key' % marks,
            tuple(unique))
    }


def _is_flv(row):
    return deliverable_container(row['container'], row['url']) == 'flv'


def _backup(row):
    return _is_flv(row) or row.get('quality_tier') == 'dual'


def available_lines(rows, max_lines, *, diversify=False):
    """统计保留全部主线。双连接只填空位，最后最多补一条 FLV。"""
    primary, delayed, dual, flv, delayed_flv = [], [], [], [], []
    for row in rows:
        congested = diversify and (row.get('queue_ms', 0) >= 2500 or severe_sample(row))
        if _is_flv(row):
            (delayed_flv if congested else flv).append(row)
        elif row.get('quality_tier') == 'dual':
            dual.append(row)
        else:
            (delayed if congested else primary).append(row)
    seen = set()

    def spread(group):
        distinct, duplicates = [], []
        for row in group:
            landing = row.get('landing') or landing_key(row['url'])
            if landing in seen and (diversify or _backup(row)):
                duplicates.append(row)
            else:
                distinct.append(row)
            seen.add(landing)
        return distinct + duplicates

    # 分散站点不能把已排队的线路提到同站健康备线前面。
    picked = spread(primary) + spread(delayed)
    if len(picked) < max_lines:
        picked.extend(spread(dual)[:max_lines - len(picked)])
    if len(picked) < max_lines:
        picked.extend(spread(flv or delayed_flv)[:1])
    return picked


def select_lines(rows, max_lines, *, diversify=True):
    """排线和投递均在应用 FLV 补位规则后截断。已排序快照保留原有主线路排名。"""
    return available_lines(rows, max_lines, diversify=diversify)[:max(0, max_lines)]


def collect_deliverable_lines(db, channels, max_lines, profiles=DELIVERABLE_PROFILES, *, direct_only=False):
    """Hub、静态 Media3 和直链 M3U 共用。快照按 rank，空快照或满额后失效时按分数重选。
    未排满的健康快照保留原排名。涉及双连接或 FLV 补位时另查可用主线路，避免旧快照
    遮挡刚恢复的 HLS/DASH。两条路径都在路由和媒体过滤之后才截断。
    """
    channels = tuple(dict.fromkeys(k for k in channels if k))
    if not channels or max_lines <= 0:
        return {}
    channel_marks = ','.join('?' * len(channels))
    marks = ','.join('?' * len(profiles))
    lines_by_key = {}
    slot_count = lineup_slot_counts(db, channels)
    for r in db.query(
            'SELECT l.channel_key AS k, l.rank AS rank, ' + _fields('s.') +
            ", (SELECT value FROM meta WHERE key='landing:' || s.id) AS landing "
            ' FROM lineups l JOIN sources s ON s.id = l.source_id AND s.channel_key = l.channel_key '
            "WHERE s.status='active' AND s.av LIKE 'video%%' AND COALESCE(s.quality_tier,'') NOT IN ('pending','slow','rejected') "
            'AND l.channel_key IN (%s) AND s.profile IN (%s) ORDER BY l.channel_key, l.rank' % (channel_marks, marks),
            channels + tuple(profiles)):
        if _deliverable_line(r, direct_only):
            lines_by_key.setdefault(r['k'], []).append(r)
    short = []
    for key in channels:
        have = lines_by_key.get(key, [])
        if have:
            have = lines_by_key[key] = select_lines(have, max_lines, diversify=False)
        if direct_only and have and not _backup(have[-1]) and slot_count.get(key, 0) < max_lines:
            continue
        if len(have) < max_lines or _backup(have[-1]):
            short.append(key)
    if short:
        key_marks = ','.join('?' * len(short))
        cands = db.query(
            'SELECT channel_key AS k, ' + _fields('') +
            ", (SELECT value FROM meta WHERE key='landing:' || sources.id) AS landing "
            'FROM sources WHERE channel_key IN (%s) AND '
            "status='active' AND av LIKE 'video%%' AND COALESCE(quality_tier,'') NOT IN ('pending','slow','rejected') AND profile IN (%s) "
            'ORDER BY channel_key, score DESC, id ASC' % (key_marks, marks),
            tuple(short) + tuple(profiles))
        by_key = {}
        for row in cands:
            if _deliverable_line(row, direct_only):
                by_key.setdefault(row['k'], []).append(row)
        for key, rows in by_key.items():
            have = lines_by_key.get(key)
            if have and (direct_only or slot_count.get(key, 0) < max_lines or len(have) == max_lines):
                if not direct_only and not any(_backup(r) for r in rows):
                    continue
                ranked = {r['id']: i for i, r in enumerate(have)}
                rows.sort(key=lambda r: ranked.get(r['id'], len(ranked)))
                lines_by_key[key] = select_lines(rows, max_lines, diversify=False)
            else:
                lines_by_key[key] = select_lines(rows, max_lines)
    return lines_by_key


def parse_clearkey(drm_key):
    """`drm_key`（清单内联密钥原文）-> clearkey 对象；坏 JSON/非对象/空 -> None。

    刻意**不改写** base64url 原文（builder 的 media3.json 投影与 hub 的契约 §3
    投影同规则）：密钥保真优先于格式统一。任何解析容错只许在这一份实现里。
    """
    if not drm_key:
        return None
    try:
        parsed = json.loads(drm_key)
    except (ValueError, TypeError, RecursionError):
        return None
    return parsed if isinstance(parsed, dict) else None


def deliverable_container(container, url):
    """container 为 NULL/空时按 URL 后缀兜底推断（两端投影共用，绝不留空 container）。"""
    return (container or '').strip().lower() or infer_container_from_url(url)


def channel_scope(channels):
    """None covers all named channels. An explicit empty target set covers none."""
    scope = "channel_key IS NOT NULL AND channel_key != ''"
    if channels is None:
        return scope, ()
    params = tuple(dict.fromkeys(k for k in channels if k))
    if not params:
        return '0', ()
    return scope + ' AND channel_key IN (' + ','.join('?' * len(params)) + ')', params


def pending_channels(db, channels=None):
    """Only migrated active sources in the reverify scope can block publication."""
    scope, params = channel_scope(channels)
    return {r['channel_key'] for r in db.query(
        "SELECT DISTINCT channel_key FROM sources WHERE status='active' AND av LIKE 'video%' "
        "AND quality_tier='pending' AND "
        + scope, params)}


def migration_waiting(db, channels):
    """Do not publish a new snapshot until at least one usable route passes v11."""
    return bool(pending_channels(db, channels)) and not any(
        r['quality_tier'] in ('qualified', 'dual') for r in active_routes(db, channels))


def _sample_sql(window, now, hours):
    # 每个子查询均在验证下界内按时间倒序取数。COALESCE 短路，绝不跨时段凑满窗口。
    since = "COALESCE(s.media_verified_at, s.last_verified, '')"

    def samples(condition):
        return f"""NULLIF((SELECT json_group_array(json_array(ok, ratio, ttfb_ms, playlist_ms,
                           dual_ratio, reason='verify')) FROM (
            SELECT ok, ratio, ttfb_ms, playlist_ms, dual_ratio, reason
            FROM throughput_checks t WHERE t.source_id=s.id AND t.ts >= {since} {condition}
            ORDER BY ts DESC, id DESC LIMIT {max(2, int(window))})), '[]')"""

    start = peak_start(now, hours)
    regular = samples('AND t.ts <= ?')
    if not start:
        return regular, (now,)
    tonight = samples('AND t.ts >= ? AND t.ts <= ?')
    previous = samples("""AND t.ts >= strftime('%Y-%m-%dT%H:%M:%SZ', ?, '-7 days') AND t.ts < ?
                        AND CAST(strftime('%H', t.ts, '+8 hours') AS INTEGER) BETWEEN ? AND ?""")
    return (f'COALESCE({tonight}, {previous}, {regular})',
            (start, now, start, start, hours[0], hours[1] - 1, now))


def active_routes(db, channels=None, window=0, *, recent_checks=False, now=None, peak_hours_cst=None):
    """Narrow rows for ranking. Filter routes before any per-channel limit."""
    scope, params = channel_scope(channels)
    samples = ''
    args = ()
    if window or recent_checks:
        now = now or utcnow()
    if window:
        expression, args = _sample_sql(window, now, peak_hours_cst or DEFAULT_SETTINGS['health']['peak_hours_cst'])
        samples = f', {expression} AS samples'
    if recent_checks:
        # 回流可能清空 media_verified_at，不能重新计入上次验证前的故障。
        samples += """, (SELECT json_group_array(json_array(alive, latency_ms)) FROM (
            SELECT alive, latency_ms
              FROM health_checks h WHERE h.source_id=s.id AND h.ts <= ?
              AND (h.alive=1 OR h.reason IN ('TimeoutError','timeout'))
              AND h.ts >= COALESCE(s.media_verified_at, s.last_verified, '')
              ORDER BY ts DESC, id DESC LIMIT 2)) AS latencies"""
        args += (now,)
    params = args + params
    rows = db.query("""
        SELECT id, channel_key, url, container, encryption, drm, keyformat, profile, score, base_score,
               width, height, fps, bitrate_kbps, video_codec, audio_codec, has_audio,
               quality_label, quality_tier, media_verified_at,
               (SELECT rank FROM lineups l WHERE l.source_id=s.id AND l.channel_key=s.channel_key) AS rank,
               (SELECT value FROM meta WHERE key='landing:' || s.id) AS landing
        """ + samples + """
        FROM sources s WHERE status='active' AND av LIKE 'video%' AND
        """ + scope + ' ORDER BY channel_key, score DESC, id ASC', params)
    candidates = []
    dash_ids = []
    for row in rows:
        if row['profile'] not in DELIVERABLE_PROFILES:
            continue
        route = line_route(row, allow_slow=True)
        if route is None:
            continue
        if route == 'dash-clearkey':
            dash_ids.append(row['id'])
        if route == 'flv':
            row['container'] = route
        candidates.append((row, route))

    # 只为 DASH 候选批量读取密钥，避免把密钥传给吞吐探测和重排任务。
    keys = query_in_batches(db.query, 'SELECT id, drm_key FROM sources WHERE id IN ({marks})', dash_ids)
    valid_dash = {key['id'] for key in keys if _has_clearkey(key)}
    for row, route in candidates:
        if route == 'dash-clearkey' and row['id'] not in valid_dash:
            continue
        checks = json.loads(row.pop('samples', None) or '[]')
        ratios = [ratio if ok else THROUGHPUT_FAIL_RATIO for ok, ratio, *_ in checks
                  if not ok or ratio is not None]
        row['ratios'] = ratios[:window]
        row['recent_ratios'] = ratios[:2]
        latencies = json.loads(row.pop('latencies', None) or '[]')
        row['latency_ms'] = next((ms for alive, ms in latencies if alive), None)
        row['queue_ms'] = max([(ms or 0) if alive else 4500 for alive, ms in latencies] +
                              [ms or 0 for check in checks[:2] for ms in check[2:4]], default=0)
        if checks:
            (row['latest_ok'], row['ratio'], row['ttfb_ms'], row['playlist_ms'],
             row['dual_ratio'], row['verified_sample']) = checks[0]
        yield row
