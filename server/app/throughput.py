# -*- coding: utf-8 -*-
"""吞吐折算与传输层熔断谓词 —— health 与 verifier 共用的唯一叶子。

历史上这些常量/函数定义在 health.py，verifier 直接 import 其私有名（verifier.py
顶部 import app.health._*），打破了「业务模块互不依赖」的红线；2026-09-25 重构
抽为本叶子模块并改为公开名（原私有名随本次重构一并改名，无兼容出口）。
"""
import statistics
from datetime import datetime, timedelta, timezone

# 传输层异常名白名单（probe_alive 无 .code 时 reason = type(e).__name__）。
#
# 仅"整轮网络不可达"型原因允许触发熔断；HTTP 状态、HTML 错误页、空响应等
# 源端内容/协议失败（'HTTP ...' / 'HTML错误页' / 'HTTP n/空响应'）不在列，
# 保持逐源状态机语义。未知异常名同样不在列（保守：不熔断）。
# 注意：通用 NetPolicyError（URL 语法/重定向/handler 策略拒绝）不在列——它是
# 永久性单源拒绝，不代表整轮网络不可达；只有其子类 NetResolveError（DNS 解析
# 结果不可用）属于传输故障。
TRANSPORT_REASON_NAMES = frozenset((
    'OSError',               # socket.error 别名（Python 3）
    'IOError',
    'URLError',              # urllib.error.URLError（DNS/连接被拒等）
    'TimeoutError',          # 内建超时（Python 3.10+ socket.timeout 别名）
    'timeout',               # socket.timeout（旧版本 __name__）
    'gaierror',              # socket.gaierror（DNS 解析失败）
    'herror',                # socket.herror
    'NetResolveError',       # app.net：解析不可用/非公网/空地址（NetPolicyError 子类）
    'SSLError',              # ssl.SSLError（TLS 握手/读体）
    'SSLEOFError',           # ssl.SSLEOFError（TLS 读体提前 EOF）
    'ConnectionError',
    'ConnectionResetError',
    'ConnectionRefusedError',
    'ConnectionAbortedError',
    'BrokenPipeError',
))


def is_transport_reason(reason):
    """reason 是否属于传输层异常（整轮网络故障）——熔断触发的必要谓词。"""
    return bool(reason) and reason in TRANSPORT_REASON_NAMES


THROUGHPUT_REALTIME_RATIO = 0.95
FLV_REALTIME_RATIO = 1.35
THROUGHPUT_CLEAN_RATIO = 0.35  # 复验预算按原门槛区分质量弱频道，独立于最快评分档。
THROUGHPUT_FACTORS = (
    (0.15, 1.0),
    (THROUGHPUT_CLEAN_RATIO, 0.94),
    (0.55, 0.84),
    (0.75, 0.68),
    (0.85, 0.50),
    (THROUGHPUT_REALTIME_RATIO, 0.32),
    (float('inf'), 0.05),
)
THROUGHPUT_FAIL_RATIO = 2.0


def throughput_factor(ratio, container=None):
    """连续流按源端节奏推送，达标时无需预留分片下载余量。"""
    if ratio is None:
        return 1.0
    if container == 'flv':
        return THROUGHPUT_FACTORS[-1][1] if is_slow_ratio(ratio, container=container) else 1.0
    for ceiling, factor in THROUGHPUT_FACTORS:
        if ratio < ceiling:
            return factor
    return THROUGHPUT_FACTORS[-1][1]


def effective_window_ratio(ratios):
    """最近几次检查的中位数，空窗口没有测速证据。"""
    return statistics.median(ratios) if ratios else None


def is_slow_ratio(ratio, realtime_ratio=THROUGHPUT_REALTIME_RATIO, container=None):
    if container == 'flv':
        return ratio is not None and ratio > FLV_REALTIME_RATIO
    return ratio is not None and ratio >= min(float(realtime_ratio), THROUGHPUT_REALTIME_RATIO)


def is_slow_window(ratios, realtime_ratio=THROUGHPUT_REALTIME_RATIO, container=None):
    return is_slow_ratio(effective_window_ratio(ratios), realtime_ratio, container)


def throughput_window_factor(ratios, realtime_ratio=THROUGHPUT_REALTIME_RATIO, container=None):
    ratio = effective_window_ratio(ratios)
    if ratio is None:
        return 1.0
    if is_slow_ratio(ratio, realtime_ratio, container):
        return THROUGHPUT_FACTORS[-1][1]
    return throughput_factor(ratio, container)


def peak_start(now, hours):
    """UTC 起点。一天内的北京时间窗口可跨 UTC 日期。"""
    instant = datetime.fromisoformat(now)
    local = instant.astimezone(timezone(timedelta(hours=8)))
    if hours[0] <= local.hour < hours[1]:
        start = local.replace(hour=hours[0], minute=0, second=0, microsecond=0)
        return start.astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
    return None


def queue_factor(latency_ms):
    if latency_ms >= 4500:
        return .04
    if latency_ms >= 2500:
        return .20
    return 1.


def severe_sample(row):
    threshold = 1.50 if row['container'] == 'flv' else 1.15
    return any(value >= threshold for value in row.get('recent_ratios', ()))


def score_factor(row, realtime):
    """窗口决定基准，近两次内的严重排队或超实时优先降权，避免一次好转即抢回主线。"""
    ratios, container = row['ratios'], row['container']
    factor = throughput_window_factor(ratios, realtime, container)
    if severe_sample(row):
        factor = min(factor, .10)
    return factor * queue_factor(row['queue_ms'])


def dual_media(row):
    """双连接补位不沿用个别频道放宽的分辨率门槛。"""
    return (row.get('container') in ('hls', 'm3u8') and not row.get('encryption')
            and not row.get('drm') and not row.get('keyformat')
            and (row.get('height') or 0) >= 1080 and (row.get('width') or 0) > 0
            and row.get('has_audio') == 1 and (row.get('bitrate_kbps') or 0) >= 450)


def dual_candidate(row):
    return (dual_media(row) and .95 <= (row.get('ratio') or 0) <= 2.2
            and row.get('ttfb_ms') is not None and 0 <= row['ttfb_ms'] < 1500
            and (row.get('playlist_ms') or 0) < 1500)


def dual_qualified(row):
    return (row.get('dual_ratio') is not None and 0 < row['dual_ratio'] <= .80
            and row.get('latest_ok', 1) and dual_candidate(row))


def assessed_tier(row, limit):
    """单次异动先扣分。已撤线或双连接备线须连续两次单连接达标才能回主线。"""
    tier = row['quality_tier']
    ratios = row['ratios']
    if tier in ('pending', 'rejected'):
        return tier
    if not ratios:
        return 'slow' if tier == 'dual' else tier
    if dual_qualified(row):
        return 'dual'
    container = row['container']
    slow = is_slow_window(ratios, limit, container)
    recent = row['recent_ratios']
    if tier in ('slow', 'dual'):
        if (slow or row['queue_ms'] >= 2500
                or any(is_slow_ratio(v, limit, container) for v in recent)
                or (len(recent) < 2 and not row['verified_sample'])):
            return 'slow'
        return 'qualified'
    confirmed = len(recent) == 2 and all(is_slow_ratio(v, limit, container) for v in recent)
    if slow and (row['verified_sample'] or confirmed):
        return 'slow'
    return tier
