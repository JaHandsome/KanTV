"""Tiered liveness probes and throughput-aware Media3 lineup selection."""
import re
import threading
import xml.etree.ElementTree as ET
import time
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urljoin

from app.config import DEFAULT_SETTINGS, throughput_max_bytes
from app.db import DELIVERABLE_PROFILES, utcnow, iso_plus_hours, infer_container_from_url
from app.delivery import (active_routes, channel_scope, deliverable_container, landing_key, line_route,
                          pending_channels, select_lines)
from app.flv import sample_flv
from app.manifests import best_variant, dash_track, parse_media_playlist
from app.logutil import get_logger, redact_exc
from app.net import NetBodyLimitError, NetClient, completed_probes, stopping
from app.range_probe import RangeSample, plain_playlist
from app.throughput import (THROUGHPUT_REALTIME_RATIO, assessed_tier, is_transport_reason, score_factor)

log = get_logger('health')

# HLS/DASH 首次探活读取上限（64 KiB），避免 512B 截断后对同一 HLS 发起二次 TCP+TLS 握手。
_HLS_PROBE_INITIAL_LIMIT = 65536
_MPD_DYNAMIC_RE = re.compile(rb'\btype\s*=\s*["\']dynamic["\']', re.IGNORECASE)


def _fetch_playlist(net, url, ua, limit=393216, *, metrics=None):
    """沿用 NetClient 最终 URL；兼容仅实现 fetch 的离线桩。"""
    fetch_ex = getattr(net, 'fetch_ex', None)
    if fetch_ex is not None:
        timing = {}
        kwargs = {'timing': timing} if metrics is not None else {}
        status, body, ct, final = fetch_ex(url, ua=ua, limit=limit, **kwargs)
        if 'request_start' in timing:
            elapsed = round((time.monotonic() - timing['request_start']) * 1000)
            metrics['playlist_ms'] = (metrics.get('playlist_ms') or 0) + elapsed
        return status, body, ct, final or url
    status, body, ct = net.fetch(url, ua=ua, limit=limit)
    return status, body, ct, url


class HealthMonitor(object):
    """探活 + 状态机 + 线路重排。"""

    def __init__(self, cfg, db, net):
        self.cfg = cfg
        self.db = db
        self.net = net
        self._throughput_round = 0

    # ---------- 探活 ----------
    def probe_alive(self, url, ua=None):
        """首字节轻探：返回 (alive, latency_ms, reason)。

        单次请求读取（HLS/DASH 默认 64 KiB，FLV 仍按 probe_read_limit=512B）：
        绝大多数 HLS 清单一次 TCP+TLS 握手即可完成判定；仅在清单触顶 64 KiB 时补拉全文。
        非 #EXTM3U/FLV 的 200 响应会校检 HTML 错误页、DASH 动态 MPD（<MPD + dynamic），
        并拒绝 HTTP 200 JSON / 纯文本 / XML 错误体，防止假阳性存活。
        """
        h = self.cfg.settings['health']
        base_limit = int(h.get('probe_read_limit', 512))
        url = url.partition('#')[0]
        container = infer_container_from_url(url)
        limit = base_limit if container == 'flv' else max(base_limit, _HLS_PROBE_INITIAL_LIMIT)
        t0 = time.monotonic()
        try:
            st, data, ct, cur = _fetch_playlist(self.net, url, ua, limit)
            if data.removeprefix(b'\xef\xbb\xbf').startswith(b'#EXTM3U'):
                for depth in range(4):
                    if len(data) >= limit and limit < 393216:
                        st, data, ct, cur = _fetch_playlist(self.net, cur, ua)
                        limit = 393216
                    text = data.decode('utf-8-sig', 'ignore')
                    if not text.startswith('#EXTM3U') or '#EXT-X-ENDLIST' in text:
                        return False, int((time.monotonic() - t0) * 1000), '非直播'
                    if '#EXT-X-STREAM-INF' not in text:
                        valid = bool(parse_media_playlist(text)[2])
                        return valid, int((time.monotonic() - t0) * 1000), '' if valid else '无分片'
                    selected = best_variant(text)
                    if not selected or depth == 3:
                        return False, int((time.monotonic() - t0) * 1000), '无可用变体'
                    limit = 393216
                    variant = NetClient.enc(urljoin(cur, selected['uri']))
                    st, data, ct, cur = _fetch_playlist(self.net, variant, ua)
            latency = int((time.monotonic() - t0) * 1000)
            if data[:3] == b'FLV':
                return True, latency, ''
            if st == 200 and len(data) > 0:
                ct_low = (ct or '').lower()
                head_raw = data[:4096]
                stripped = head_raw.lstrip(b'\xef\xbb\xbf \t\r\n')
                head_low = stripped[:1024].lower()
                if (b'<html' in head_low or head_low.startswith(b'<!doctype')
                        or 'text/html' in ct_low):
                    return False, latency, 'HTML错误页'
                if container == 'dash' or 'dash+xml' in ct_low or b'<mpd' in head_low:
                    if b'<mpd' not in head_low:
                        return False, latency, '非MPD'
                    if not _MPD_DYNAMIC_RE.search(head_raw):
                        return False, latency, '非直播MPD'
                    return True, latency, ''
                if ('application/json' in ct_low or 'text/json' in ct_low
                        or stripped.startswith((b'{', b'['))):
                    return False, latency, 'JSON错误响应'
                if 'text/plain' in ct_low:
                    return False, latency, '文本错误响应'
                if ('application/xml' in ct_low or 'text/xml' in ct_low
                        or b'<error' in head_low or head_low.startswith(b'<?xml')):
                    return False, latency, 'XML错误响应'
                return True, latency, ''
            return False, latency, 'HTTP %d/空响应' % st
        except Exception as e:  # noqa: BLE001 - 探活异常=不存活, 带原因入历史表
            latency = int((time.monotonic() - t0) * 1000)
            reason = getattr(e, 'code', None)
            return False, latency, ('HTTP %s' % reason) if reason else type(e).__name__

    # ---------- 状态机 ----------
    def on_check(self, source, alive, latency_ms, reason):
        """单源探活结果处理：health_checks 记录 + streak 更新 + 状态跃迁 + health_events。

        直接调用时自成一个事务。run() 把整轮放进同一个事务，并用 SAVEPOINT
        把单源失败隔离开，避免一条坏写回滚其他源。
        """
        with self.db.transaction() as conn:
            self._apply_check(conn, source, alive, latency_ms, reason)

    def _apply_check(self, conn, source, alive, latency_ms, reason):
        """在调用方事务内复核手动下线标记，streak 取探活快照。"""
        now = utcnow()
        sid = source['id']
        if conn.execute("SELECT 1 FROM sources WHERE id=? AND status='blacklisted' "
                        "AND verdict_reason LIKE 'manual-offline:%'", (sid,)).fetchone():
            return False
        h = self.cfg.settings['health']
        flaky_at = int(h.get('flaky_fail_streak', 2))
        dead_at = int(h.get('dead_fail_streak', 3))
        recover_at = int(h.get('recover_ok_streak', 2))
        status = source['status']
        fail_streak = int(source['fail_streak'] or 0)
        ok_streak = int(source['ok_streak'] or 0)

        conn.execute(
            'INSERT INTO health_checks(source_id, ts, alive, latency_ms, reason) '
            'VALUES (?,?,?,?,?)', (sid, now, 1 if alive else 0, latency_ms, reason))

        if alive:
            ok_streak += 1
            fail_streak = 0
            if status in ('flaky', 'dead') and ok_streak >= recover_at:
                conn.execute(
                    "UPDATE sources SET status='active', dead_since=NULL, dead_backoff_until=NULL, "
                    "media_verified_at=CASE WHEN status='dead' THEN NULL ELSE media_verified_at END, "
                    "ok_streak=?, fail_streak=0 WHERE id=?",
                    (ok_streak, sid))
                conn.execute(
                    'INSERT INTO health_events(source_id, ts, event, reason) VALUES (?,?,?,?)',
                    (sid, now, 'online', '连续%d次探活恢复' % ok_streak))
                log.info('源 #%s %s -> active', sid, status)
                return True
            else:
                conn.execute(
                    'UPDATE sources SET ok_streak=?, fail_streak=0, dead_backoff_until=NULL WHERE id=?', (ok_streak, sid))
                return False
        else:
            fail_streak += 1
            ok_streak = 0
            if status == 'active' and fail_streak == flaky_at and flaky_at < dead_at:
                conn.execute(
                    "UPDATE sources SET status='flaky', fail_streak=?, ok_streak=0 WHERE id=?",
                    (fail_streak, sid))
                conn.execute(
                    'INSERT INTO health_events(source_id, ts, event, reason) VALUES (?,?,?,?)',
                    (sid, now, 'flaky', '连续%d次探活失败' % fail_streak))
                log.info('源 #%s active -> flaky', sid)
                return True
            elif status == 'dead':
                hours = 24 if fail_streak <= dead_at + 1 else 72
                conn.execute('UPDATE sources SET fail_streak=?, ok_streak=0, '
                             'dead_since=COALESCE(dead_since,?), dead_backoff_until=? WHERE id=?',
                             (fail_streak, now, iso_plus_hours(hours), sid))
                return False
            elif fail_streak >= dead_at:
                conn.execute(
                    "UPDATE sources SET status='dead', fail_streak=?, ok_streak=0, "
                    "dead_since=?, dead_backoff_until=? WHERE id=?",
                    (fail_streak, now, iso_plus_hours(6), sid))
                conn.execute(
                    'INSERT INTO health_events(source_id, ts, event, reason) VALUES (?,?,?,?)',
                    (sid, now, 'offline', '连续%d次探活失败' % fail_streak))
                log.info('源 #%s %s -> dead, 下线', sid, status)
                return True
            else:
                conn.execute(
                    'UPDATE sources SET fail_streak=?, ok_streak=0 WHERE id=?', (fail_streak, sid))
                return False

    def _guarded(self, conn, fn, *args):
        """一轮事务内隔离单次写入。失败只回滚该 SAVEPOINT，已写入的其他源保留。"""
        conn.execute('SAVEPOINT probe_one')
        try:
            res = fn(*args)
        except Exception:
            conn.execute('ROLLBACK TO probe_one')
            conn.execute('RELEASE probe_one')
            raise
        conn.execute('RELEASE probe_one')
        return res

    # ---------- 整轮熔断 ----------
    @staticmethod
    def _should_circuit_open(results):
        """整轮熔断判定（保守）：可处理结果 >=3、全部失败、且失败原因均为传输层异常。

        results 为 (row, alive, latency, reason) 列表，只含 future 正常返回的探测结果
        （future 异常在收集阶段已剔除，不进入分母）。HTTP 状态 / HTML 错误页 / 空响应
        等源端内容或协议失败只要出现一条即拒绝熔断；任一源存活即拒绝熔断。
        """
        if len(results) < 3:
            return False
        for _row, alive, _latency, reason in results:
            if alive or not is_transport_reason(reason):
                return False
        return True

    def _record_check(self, sid, alive, latency_ms, reason):
        """熔断轮单条写入。run() 把整轮 health_checks 放进同一个事务。"""
        with self.db.transaction() as conn:
            self._insert_check(conn, sid, alive, latency_ms, reason)

    def _insert_check(self, conn, sid, alive, latency_ms, reason):
        """仅追加 health_checks，不动状态机/事件/线路。"""
        conn.execute(
            'INSERT INTO health_checks(source_id, ts, alive, latency_ms, reason) '
            'VALUES (?,?,?,?,?)',
            (sid, utcnow(), 1 if alive else 0, latency_ms, reason))

    # ---------- 分片吞吐探测（v10） ----------
    def probe_throughput(self, row):
        """测量完整分片下载比或 FLV 连续流推进比，成功时带回最终落点摘要。"""
        with RangeSample() as sample:
            return self._probe_throughput(row, sample)

    def _probe_throughput(self, row, sample):
        h = self.cfg.settings['health']
        n_segs = max(1, int(h.get('throughput_segments', 2)))
        seg_timeout = float(h.get('throughput_seg_timeout_s', 15))
        max_bytes = throughput_max_bytes(self.cfg.settings)
        ua = self.net.ua

        url = row['url']
        container = deliverable_container(row.get('container'), url)
        row.update(ttfb_ms=None, transfer_ms=None, playlist_ms=None, dual_ratio=None)
        target_ms = None
        plain = False
        try:
            if container == 'flv':
                timeout = float(self.cfg.settings['limits']['timeout_s'])
                info = sample_flv(self.net, url, ua, timeout=timeout, limit=max_bytes)
                elapsed = info.get('stream_read_ms')
                row.update(ttfb_ms=info.get('ttfb_ms'), transfer_ms=elapsed)
                if 'ratio' not in info:
                    return 0, None, None, elapsed, info.get('why') or info['verdict_reason']
                row['sampled_landing'] = landing_key(info['host'])
                return 1, info['ratio'], info['media_duration_ms'], elapsed, ''
            if container == 'dash':
                _, pl, _, cur = _fetch_playlist(self.net, url, ua, 4 << 20, metrics=row)
                track = dash_track(ET.fromstring(pl), cur, count=n_segs)
                picked = track['segments'] if track else []
            elif container in ('hls', 'm3u8', 'ts'):
                _, pl, _, cur = _fetch_playlist(self.net, url, ua, metrics=row)
                plain = plain_playlist(pl) and len(pl) < 393216
                for _ in range(3):
                    if b'#EXT-X-STREAM-INF' not in pl:
                        break
                    selected = best_variant(pl.decode('utf-8', 'ignore'))
                    if not selected:
                        return 0, None, None, None, 'master无变体'
                    variant = NetClient.enc(urljoin(cur, selected['uri']))
                    _, pl, _, cur = _fetch_playlist(self.net, variant, ua, metrics=row)
                    plain = plain and plain_playlist(pl) and len(pl) < 393216
                pl = pl.removeprefix(b'\xef\xbb\xbf')
                if not pl.startswith(b'#EXTM3U') or b'#EXT-X-ENDLIST' in pl or b'#EXT-X-STREAM-INF' in pl:
                    return 0, None, None, None, '非直播'
                extinf_ms, target_ms, uris = parse_media_playlist(pl.decode('utf-8', 'ignore'))
                picked = list(zip(uris, extinf_ms))[-n_segs:]
            else:
                return 0, None, None, None, 'skip-non-hls'
        except Exception as exc:
            return 0, None, None, None, type(exc).__name__
        if not picked:
            return 0, None, None, None, '媒体列表无分片'
        duration_total = download_total = transfer_total = 0
        for index, (uri, dur_ms) in enumerate(picked):
            seg_url = NetClient.enc(urljoin(cur, uri))
            if dur_ms is None:
                dur_ms = target_ms
            timing = {}
            t0 = time.monotonic()
            try:
                fetch_ex = getattr(self.net, 'fetch_ex', None)
                if fetch_ex is not None:
                    status, data, _, landed = fetch_ex(
                        seg_url, ua=ua, limit=max_bytes, timeout=seg_timeout, require_complete=True,
                        timing=timing, range_sample=sample if plain and index == len(picked) - 1 else None)
                else:
                    landed = seg_url
                    status, data, _ = self.net.fetch(
                        seg_url, ua=ua, limit=max_bytes, timeout=seg_timeout)
                    if len(data) >= max_bytes:
                        raise NetBodyLimitError('segment reached byte limit')
            except Exception as exc:
                # 任一片失败已无法得出完整下载比，尤其遇到限流时不能继续抢下一片。
                download_total += round((time.monotonic() - t0) * 1000)
                return 0, None, None, download_total, type(exc).__name__
            finished = time.monotonic()
            started = timing.get('request_start', t0)
            download_total += round((finished - started) * 1000)
            first = timing.get('first_byte')
            if first is None:
                plain = False
                transfer_total = None
            else:
                wait = round((first - started) * 1000)
                row['ttfb_ms'] = max(row['ttfb_ms'] or 0, wait)
                if transfer_total is not None:
                    transfer_total += round((finished - first) * 1000)
            if not data or not dur_ms or dur_ms <= 0:
                return 0, None, None, download_total, '不完整分片'
            plain = plain and status == 200
            duration_total += dur_ms
        final = landed or seg_url
        ratio = download_total / duration_total
        row.update(sampled_landing=landing_key(final), transfer_ms=transfer_total)
        if (plain and timing.get('range_validator')
                and row.get('quality_tier') in ('qualified', 'slow', 'dual')):
            sample.segment = (final, data, dur_ms, timing['range_validator'])
            row['dual_ratio'] = self.net.range_probe.measure(
                self.net, dict(row, ratio=ratio, container=container), sample.segment, ua, seg_timeout,
                lease=sample.lease)
        return 1, ratio, duration_total, download_total, ''

    def _throughput_targets(self):
        """Keep the lineup, rotating spare slots so penalized routes can recover."""
        h = self.cfg.settings['health']
        extra = int(h.get('throughput_extra_candidates', 2))
        max_lines = int(self.cfg.settings['limits']['max_lines_per_channel'])
        limit = max_lines + extra
        channels = [k for k in (self.cfg.channels.get('channels') or []) if k]
        if not channels or limit <= 0:
            return []
        grouped = {}
        for row in active_routes(self.db, channels):
            grouped.setdefault(row['channel_key'], []).append(row)
        targets = []
        for key in dict.fromkeys(channels):
            rows = grouped.get(key, [])
            main = [r for r in rows if r['rank'] is not None]
            alternates = [r for r in rows if r['rank'] is None]
            slots = max(0, limit - len(main))
            if len(alternates) > slots:
                start = (self._throughput_round * slots) % len(alternates)
                alternates = alternates[start:] + alternates[:start]
            targets.extend(main[:limit])
            targets.extend(alternates[:slots])
        self._throughput_round += 1
        return targets

    def _run_throughput_round(self, rnd):
        """一轮吞吐探测：选目标 -> 并发计时 -> 落 throughput_checks -> 折算 score。

        默认每 2 探活轮一次，每频道 5 源，每源 2 片。符合条件才追加一次末片双连接校验。
        """
        targets = self._throughput_targets()
        if not targets:
            return {'probed': 0}
        # 完整分片默认只并发 3 路，轻量探活仍使用网络并发上限。
        settings = self.cfg.settings
        requested = settings['health'].get('throughput_concurrency',
                                           DEFAULT_SETTINGS['health']['throughput_concurrency'])
        concurrency = max(1, min(int(requested), int(settings['limits']['net_concurrency'])))
        ok_count = 0
        fail_count = 0
        results = []
        # 同一已知落点的整次探测串行（含清单、所有片及可选的双连接校验）。
        sites = {}

        def work(row, lock):
            with lock:
                if stopping(self.net):
                    return None
                return self.probe_throughput(row), utcnow()

        ex = ThreadPoolExecutor(max_workers=concurrency)
        try:
            futs = {}
            for row in targets:
                if stopping(self.net):
                    break
                site = row.get('landing') or landing_key(row['url'])
                futs[ex.submit(work, row, sites.setdefault(site, threading.Lock()))] = row
            for f in completed_probes(self.net, futs):
                row = futs[f]
                try:
                    result = f.result()
                    if result is None:
                        continue
                    (ok, ratio, seg_ms, dl_ms, reason), ts = result
                except Exception as e:  # noqa: BLE001 - 单源异常不杀整轮
                    log.error('吞吐探测任务异常 source=%s: %s', row['id'], redact_exc(e))
                    fail_count += 1
                    continue
                results.append((row['id'], ts, seg_ms, dl_ms, ratio, ok, reason,
                                row.get('ttfb_ms'), row.get('playlist_ms'),
                                row.get('transfer_ms'), row.get('dual_ratio')))
        finally:
            ex.shutdown(wait=not stopping(self.net), cancel_futures=True)
        if stopping(self.net):
            return {'probed': 0}
        if results:
            insert = """INSERT INTO throughput_checks(source_id,ts,seg_duration_ms,download_ms,
                        ratio,ok,reason,ttfb_ms,playlist_ms,transfer_ms,dual_ratio)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)"""
            landings = [(r['sampled_landing'], r['id'], r['url']) for r in targets
                        if r.get('sampled_landing') and r['sampled_landing'] != r.get('landing')]
            with self.db.transaction() as conn:
                self.db.mark_non_deliverable()
                try:
                    self._guarded(conn, conn.executemany, insert, results)
                    ok_count = sum(record[5] for record in results)
                    fail_count += len(results) - ok_count
                except Exception:  # 批量回滚至 SAVEPOINT，再逐条隔离写入
                    for record in results:
                        try:
                            self._guarded(conn, conn.execute, insert, record)
                        except Exception as e:
                            log.error('吞吐结果写入异常 source=%s: %s', record[0], redact_exc(e))
                            continue
                        if record[5]:
                            ok_count += 1
                        else:
                            fail_count += 1
                # 探测期间若源被移除或替换，不把旧落点挂到新源上。
                if landings:
                    conn.executemany("""INSERT OR REPLACE INTO meta(key,value)
                        SELECT 'landing:' || id, ? FROM sources WHERE id=? AND url=?""", landings)
        updated = self.apply_throughput_scores()
        summary = {'probed': len(results), 'ok': ok_count, 'fail': fail_count}
        self._last_throughput_updated = updated
        log.info('吞吐探测轮 %d: %s', rnd, summary)
        return summary

    def _scored_routes(self, channels=None, now=None):
        h = self.cfg.settings['health']
        return active_routes(self.db, channels, max(1, int(h.get('throughput_window', 3))),
                             recent_checks=True, now=now or utcnow(),
                             peak_hours_cst=h.get('peak_hours_cst'))

    def apply_throughput_scores(self):
        """由验证基线重新折算，不让上次降权复利累积。"""
        h = self.cfg.settings['health']
        realtime = float(h.get('throughput_realtime_ratio', THROUGHPUT_REALTIME_RATIO))
        updates = []
        for r in self._scored_routes():
            ratios = r['ratios']
            if not ratios and r['latency_ms'] is None and not r['queue_ms']:
                continue
            factor = score_factor(r, realtime)
            base = r['base_score']
            if base is None:
                base = r['score']
            new_score = max(0, min(1000, round(float(base) * factor)))
            tier = assessed_tier(r, self._ratio_limit())
            if (new_score == r['score'] and tier == r['quality_tier']
                    and (r['base_score'] is not None or not ratios)):
                continue
            updates.append((new_score, base, tier, r['id']))
        if updates:
            self.db.executemany('UPDATE sources SET score=?, base_score=?, quality_tier=? WHERE id=?',
                                updates)
            log.info('吞吐折算完成: %d 源 score 更新', len(updates))
        return len(updates)

    # ---------- 线路重排 ----------
    def _ratio_limit(self):
        return self.cfg.settings.get('quality', {}).get('max_deliverable_ratio', THROUGHPUT_REALTIME_RATIO)

    def rebuild_lineups(self):
        """Prefer one eligible route per landing group before filling remaining slots."""
        now = utcnow()
        max_lines = int(self.cfg.settings['limits']['max_lines_per_channel'])
        channels = [k for k in (self.cfg.channels.get('channels') or []) if k]
        grouped, tiers = {}, []
        preserve = pending_channels(self.db, channels)
        for row in self._scored_routes(channels, now):
            tier = assessed_tier(row, self._ratio_limit())
            if tier != row['quality_tier']:
                tiers.append((tier, row['id']))
                row['quality_tier'] = tier
            if tier in ('rejected', 'pending', 'slow'):
                continue
            key = row['channel_key']
            if tier in ('qualified', 'dual'):
                preserve.discard(key)
            grouped.setdefault(key, []).append(row)
        for key, rows in grouped.items():
            grouped[key] = select_lines(rows, max_lines)
        if not channels:
            return False
        # 比对既有 lineups，仅在顺序/成员或 slow 集合实际变化时写库，避免无意义写放大与缓存失效。
        unique_channels = tuple(dict.fromkeys(channels))
        editable = [key for key in unique_channels if key not in preserve]
        existing = {}
        if editable:
            marks = ','.join('?' * len(editable))
            for r in self.db.query(
                    f'SELECT channel_key, source_id, rank FROM lineups '
                    f'WHERE channel_key IN ({marks}) ORDER BY channel_key, rank',
                    tuple(editable)):
                existing.setdefault(r['channel_key'], []).append((r['source_id'], r['rank']))
        desired = {
            key: [(c['id'], i) for i, c in enumerate(grouped.get(key) or [])]
            for key in editable
        }
        changed_keys = [key for key in editable if existing.get(key, []) != desired[key]]
        if not tiers and not changed_keys:
            return False
        # 候选已在事务外读完。全部频道的 DELETE/INSERT 共用一次提交，
        # 失败则整表重排回滚，已提交的探活结果不受影响。
        with self.db.transaction() as conn:
            # Keep the sources fallback from re-inserting a slow last route.
            if tiers:
                conn.executemany("UPDATE sources SET quality_tier=? WHERE id=?", tiers)
            for key in changed_keys:
                cands = grouped.get(key) or []
                conn.execute('DELETE FROM lineups WHERE channel_key=?', (key,))
                if cands:
                    conn.executemany(
                        'INSERT INTO lineups(channel_key, source_id, rank, updated_at) '
                        'VALUES (?,?,?,?)',
                        [(key, c['id'], i, now) for i, c in enumerate(cands)])
        return True

    # 探活只读这些列。整行里的 drm_key / 媒体快照不参与存活判定，
    # 每轮带上只会把内联密钥放进并发任务。
    def _probe_targets(self, statuses, rnd):
        scope, params = channel_scope(self.cfg.channels.get('channels') or [])
        marks = ','.join('?' * len(statuses))
        rows = self.db.query(f"""
            SELECT id,url,status,fail_streak,ok_streak,channel_key,dead_backoff_until,
                   container,encryption,drm,keyformat,av,profile,video_codec,audio_codec,has_audio,
                   quality_tier,media_verified_at,width,height,bitrate_kbps,
                   EXISTS(SELECT 1 FROM lineups WHERE channel_key=s.channel_key
                          AND source_id=s.id) AS main
            FROM sources s WHERE status IN ({marks}) AND {scope}
            ORDER BY channel_key,score DESC,id ASC""", tuple(statuses) + params)
        now = utcnow()
        counts, targets = {}, []
        for row in rows:
            if row['status'] == 'dead' and (row['dead_backoff_until'] or '') > now:
                continue
            if row['status'] == 'active' and not row['main']:
                key = row['channel_key']
                eligible = ((row['av'] or '').startswith('video') and
                            row['profile'] in DELIVERABLE_PROFILES and
                            line_route(row))
                if eligible:
                    counts[key] = counts.get(key, 0) + 1
                if (not eligible or counts[key] > 5) and row['id'] % 4 != rnd % 4:
                    continue
            targets.append(row)
        return targets

    # ---------- 主流程 ----------
    def run(self):
        """一轮探活：主备每轮、尾源轮转 + dead 低频复探 -> 状态机 -> 线路重排。"""
        h = self.cfg.settings['health']
        every = max(1, int(h.get('dead_probe_every_rounds', 4)))
        rnd = int(self.db.get_meta('probe_round', '0') or 0) + 1
        self.db.set_meta('probe_round', rnd, affects_deliverables=False)
        include_dead = (rnd % every == 0)

        if include_dead:
            targets = self._probe_targets(('active', 'flaky', 'dead'), rnd)
        else:
            targets = self._probe_targets(('active', 'flaky'), rnd)
        if not targets:
            log.info('探活轮 %d: 无目标源', rnd)
            lineups_changed = bool(self.rebuild_lineups())
            return {'round': rnd, 'probed': 0, 'alive': 0, 'dead': 0,
                    'circuit_open': False, 'changed': lineups_changed}

        concurrency = int(self.cfg.settings['limits']['net_concurrency'])
        ua = self.net.ua
        stats = {'round': rnd, 'probed': len(targets), 'alive': 0, 'dead': 0}

        def work(row):
            alive, latency, reason = self.probe_alive(row['url'], ua)
            return row, alive, latency, reason

        # 先收集整轮结果再做熔断判定。future 异常记日志并跳过（旧行为），
        # 不进 results —— 未知异常不参与熔断分母。
        results = []
        ex = ThreadPoolExecutor(max_workers=concurrency)
        try:
            futs = [ex.submit(work, row) for row in targets if not stopping(self.net)]
            for f in completed_probes(self.net, futs):
                try:
                    results.append(f.result())
                except Exception as e:  # noqa: BLE001 - 单源异常不杀整轮
                    log.error('探活任务异常: %s', redact_exc(e))
                    continue
        finally:
            ex.shutdown(wait=not stopping(self.net), cancel_futures=True)
        if stopping(self.net):
            return stats
        if self._should_circuit_open(results):
            # 整轮网络不可达：只落 health_checks，冻结状态机/事件/线路，避免把
            # "本次整体断网"误判成每个源各自退化为 dead。
            # 网络探测已结束，写库不再占着连接等 IO。整轮一次提交。
            log.warning('探活轮 %d: 整轮传输层失败(%d 源), 触发熔断', rnd, len(results))
            with self.db.transaction() as conn:
                self.db.mark_non_deliverable()
                for row, alive, latency, reason in results:
                    try:
                        self._guarded(
                            conn, self._insert_check, conn, row['id'], alive, latency, reason)
                    except Exception as e:  # noqa: BLE001
                        log.error('熔断结果写入异常 source=%s: %s', row['id'], redact_exc(e))
                        continue
                    if alive:
                        stats['alive'] += 1
                    else:
                        stats['dead'] += 1
            stats['circuit_open'] = True
            stats['changed'] = False
            log.info('探活轮 %d 完成(熔断): %s', rnd, stats)
            return stats

        # 同上：探测结束后一次性提交。单源 SAVEPOINT 失败不影响其他源，
        # 也不把线路重排卷进同一事务（重排失败时探活结果仍已落库）。
        transitions = 0
        if results:
            with self.db.transaction() as conn:
                for row, alive, latency, reason in results:
                    try:
                        if self._guarded(
                                conn, self._apply_check, conn, row, alive, latency, reason):
                            transitions += 1
                    except Exception as e:  # noqa: BLE001
                        log.error('探活结果处理异常 source=%s: %s', row['id'], redact_exc(e))
                        continue
                    if alive:
                        stats['alive'] += 1
                    else:
                        stats['dead'] += 1
                if transitions == 0:
                    self.db.mark_non_deliverable()
        # v10 吞吐探测：熔断轮不跑（网络整体不可达时测出来的吞吐无意义）；
        # 正常轮按 every_rounds 节流，在 rebuild_lineups 之前完成 score 折算
        h = self.cfg.settings['health']
        tp_every = max(1, int(h.get('throughput_every_rounds', 2)))
        tp_updated = 0
        if stopping(self.net):
            return stats
        if h.get('throughput_enabled'):
            try:
                if rnd % tp_every == 0:
                    self._last_throughput_updated = 0
                    self._run_throughput_round(rnd)
                    tp_updated = self._last_throughput_updated
                else:
                    tp_updated = self.apply_throughput_scores()
            except Exception as e:  # noqa: BLE001 - 吞吐失败不影响本轮线路重排
                log.error('吞吐探测轮 %d 异常: %s', rnd, redact_exc(e))
        if stopping(self.net):
            return stats
        lineups_changed = bool(self.rebuild_lineups())
        stats['circuit_open'] = False
        stats['changed'] = bool(transitions or tp_updated or lineups_changed)
        log.info('探活轮 %d 完成: %s', rnd, stats)
        return stats
