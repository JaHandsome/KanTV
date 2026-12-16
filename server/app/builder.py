# -*- coding: utf-8 -*-
"""OutputBuilder：输出构建（P0-5）。

输出产物（已退役旧 TVBox 的 live.txt 与 tvbox_lives_snippet.json）：
- live.m3u：#EXTM3U + x-tvg-url(EPG 模板) + tvg-logo(台标) + group-title，
  TVB 翡翠/明珠经 epg_names 映射为 tvg-id（仅 profile='direct'，零 DRM 源）；
- live.media3.json：全部可投递线路与元数据（Media3 契约 v2）。

数据源从 JSON 文件换成 sqlite（lineups 为主，冷启动无 lineups 时回退直查 sources）。
全部文件经内容比对（忽略 live.media3.json 的 generated_at）后再决定是否 atomic_write
（.tmp + os.replace），内容未变时跳过写盘与 seq 递增以保持 ETag/304 稳定。
"""
import json
import os
import time

from app.db import DELIVERABLE_PROFILES, utcnow
from app.delivery import (collect_deliverable_lines, deliverable_container,
                          lineup_slot_counts, media3_deliverable_route, migration_waiting, parse_clearkey)
from app.hub import Hub
from app.logutil import get_logger
from app.parser import clearkey_kid

log = get_logger('builder')

# live.media3.json 契约版本（PRD 附件 A：字段语义不兼容变更时递增）
# v1 -> v2（HK MPD 路线）：首次真正产出 drm='clearkey' + 内联 clearkey 对象，
# key_present 由恒 null 变为有取值；旧客户端拿到 drm='clearkey' 却不知 clearkey 字段
# 会播不了 —— 属语义变更，按附件 A 卫生要求递增。
MEDIA3_SCHEMA_VERSION = 2


class OutputBuilder(object):
    """从 lineups/sources 构建 M3U 与 Media3 订阅产物。"""

    def __init__(self, cfg, db):
        self.cfg = cfg
        self.db = db

    # ---------- 数据收集 ----------
    def _collect_items(self, profiles=('direct',)):
        """收集每频道线路 -> 排序后的 [{name, cat, urls}]（P0 R5 投递隔离）。

        lineups 为主数据源。冷启动没有 lineups，或快照行数已到 max_lines 但 direct
        不足（其它 profile、死线占着名额）时，按分数补 sources；已经入选的直链保持
        rank。快照没排满时不补，避免打乱既有次序。两处均按同一口径过滤：
        status='active' AND av LIKE 'video%'（lineups 只是重排快照，源被判 dead/flaky
        或改判音频后、下一轮 rebuild_lineups 之前的窗口期内不得投递，见 delivery.py）；
        NULL 视为不匹配（profile 迁移已回填，回填缺失时由 status._data_invariant 告警；av NULL 正常流程不会以 active 态出现，见 186fa0e reviewer 复核记录）。
        render_txt/render_m3u 调用方默认只传 ('direct',) —— DRM 源物理隔离在 live.txt 外。
        """
        max_lines = int(self.cfg.settings['limits']['max_lines_per_channel'])
        channels = [key for key in (self.cfg.channels.get('channels') or []) if key]
        groups = self.cfg.channels.get('channel_groups') or {}
        if max_lines <= 0:
            return []
        marks = ','.join('?' * len(profiles))

        urls_by_key = {}
        slot_count = lineup_slot_counts(self.db, channels)
        allowed = set(profiles)

        def direct_route(row):
            return media3_deliverable_route(row['container'], row['encryption'], row['drm'],
                                            row['url']) in ('hls-ts', 'hls-aes128')

        # 先看全部 profile 的 lineups，才能分辨「名额被其它画像占满」和「本来就没排满」。
        rows = self.db.query(
            'SELECT l.channel_key AS k, s.url, s.profile, s.container, s.encryption, s.drm '
            'FROM lineups l JOIN sources s ON s.id = l.source_id AND s.channel_key = l.channel_key '
            "WHERE s.status='active' AND s.av LIKE 'video%%' AND COALESCE(s.quality_tier,'') NOT IN ('pending','slow','rejected') "
            'ORDER BY l.channel_key, l.rank')
        for r in rows:
            if r['profile'] in allowed and direct_route(r):
                urls_by_key.setdefault(r['k'], []).append(r['url'])

        # 回退补 sources：没有 lineups，或快照已满但 direct 被滤短。
        # 已入选直链保持 rank，只追加还没出现的 URL。没排满的频道不补。
        # 名额按 lineups 表行数计，死线也占名额。
        short = []
        seen_short = set()
        for key in channels:
            if key in seen_short:
                continue
            have = urls_by_key.get(key) or []
            if len(have) >= max_lines:
                continue
            if have and slot_count.get(key, 0) < max_lines:
                continue
            seen_short.add(key)
            short.append(key)
        if short:
            key_marks = ','.join('?' * len(short))
            rows = self.db.query(
                'SELECT channel_key, url, container, encryption, drm FROM sources WHERE channel_key IN (%s) '
                "AND status='active' AND av LIKE 'video%%' AND COALESCE(quality_tier,'') NOT IN ('pending','slow','rejected') AND profile IN (%s) "
                'ORDER BY channel_key, score DESC, id ASC' % (key_marks, marks),
                tuple(short) + tuple(profiles))
            grouped = {}
            for r in rows:
                if direct_route(r):
                    grouped.setdefault(r['channel_key'], []).append(r['url'])
            for key in short:
                have = list(urls_by_key.get(key) or [])
                seen_urls = set(have)
                for url in grouped.get(key, ()):
                    if url in seen_urls:
                        continue
                    have.append(url)
                    seen_urls.add(url)
                    if len(have) >= max_lines:
                        break
                if have:
                    urls_by_key[key] = have

        order = {v: i for i, v in enumerate(self.cfg.channels.get('order') or [])}
        gidx = self.cfg.channels.get('group_index') or {}
        items = []
        for key in channels:
            urls = urls_by_key.get(key) or []
            if not urls:
                continue
            items.append({'name': key, 'cat': groups.get(key) or '卫视',
                          'urls': urls[:max_lines]})
        items.sort(key=lambda x: (gidx.get(x['cat'], 9), order.get(x['name'], 99), x['name']))
        return items

    def _collect_media3_items(self, profiles=None):
        """收集**全部可投递**线路（含非 direct）-> live.media3.json 的 channels[]（P0 R5-b）。

        profiles 默认 DELIVERABLE_PROFILES（direct/m3u-kodiprop/media3-json）；
        need-key/unsupported-drm 为不可投递态，不进入本文件（与前三件套"零 DRM 源"一致）。

        候选集取数唯一实现为共享叶子 `delivery.collect_deliverable_lines`
        （与 hub 同源：lineups 优先、sources 兜底、profile 过滤、
        `media3_deliverable_route` 过滤、过滤后才截断 max_lines，见其 docstring）；
        本方法只做 PRD 附件 A line 投影与 (group_index, order, name) 频道排序。
        """
        if profiles is None:
            profiles = DELIVERABLE_PROFILES
        max_lines = int(self.cfg.settings['limits']['max_lines_per_channel'])
        ch = self.cfg.channels
        channels = ch.get('channels') or []
        groups = ch.get('channel_groups') or {}
        epg_names = ch.get('epg_names') or {}
        logo_tpl = ch.get('logo_template') or ''
        lines_by_key = collect_deliverable_lines(self.db, channels, max_lines, profiles)

        order = {v: i for i, v in enumerate(ch.get('order') or [])}
        gidx = ch.get('group_index') or {}
        out = []
        for key in channels:
            lines = lines_by_key.get(key) or []
            if not lines:
                continue
            en = epg_names.get(key, key)
            out.append({
                'key': key,
                'name': key,
                'group': groups.get(key) or '卫视',
                'epg_id': en,
                'logo': logo_tpl.format(name=en) if logo_tpl else '',
                'lines': [self._media3_line(r, i) for i, r in enumerate(lines[:max_lines])],
            })
        out.sort(key=lambda x: (gidx.get(x['group'], 9), order.get(x['name'], 99), x['name']))
        return out

    @staticmethod
    def _media3_line(row, rank):
        """单条线路 -> 附件 A 契约 dict（必填 url/container，其余可 null）。

        HK MPD 路线（§6.1）：
        - ``clearkey``：``drm_key`` 列（清单内联密钥 JSON）经 ``json.loads`` 后的**对象**，
          base64url **原样保留**（服务端不改写；客户端直接 ``LocalMediaDrmCallback``）。
          ``drm_key`` 为 NULL / 非 JSON 字符串 -> ``clearkey`` 输出 ``None``（**均不抛异常**）。
        - ``key_present``：仅当 ``drm=='clearkey'`` 且内联 k、kid 通过 128 位校验时为 True。
        - ``key_uri`` / ``license_uri``：源侧无 license URL，**恒 None**。

        防御（缺陷修复）：container 为 NULL/空时用共享叶子 `delivery.deliverable_container`
        按 URL 后缀兜底，绝不把空 container 写进契约（否则客户端无法区分 HLS/DASH）。
        clearkey 容错同理只此一份（与 hub 契约 §3 投影同源）。
        """
        def g(name):
            return row.get(name) if isinstance(row, dict) else None
        container = deliverable_container(g('container'), g('url'))
        drm = g('drm') or ''
        drm_key = g('drm_key')
        clearkey = parse_clearkey(drm_key)
        return {
            'url': g('url'),
            'container': container,
            'encryption': g('encryption') or '',
            'drm': drm,
            'keyformat': g('keyformat') or '',
            'kid': g('kid') or '',
            'key_present': bool(drm == 'clearkey' and clearkey_kid(clearkey)),
            'key_uri': None,
            'license_uri': None,
            'clearkey': clearkey,
            'profile': g('profile') or 'direct',
            'rank': rank + 1,
        }

    # ---------- 渲染 ----------
    def render_m3u(self, items):
        ch = self.cfg.channels
        groups = ch.get('groups') or {}
        logo_tpl = ch.get('logo_template') or ''
        epg_names = ch.get('epg_names') or {}
        # m3u 面向 Media3/ExoPlayer 系播放器：x-tvg-url 用 XMLTV（e.xml 的 display-name
        # 与 tvg-name 同为频道键风格，可直接匹配）。
        epg = ch.get('epg_xmltv') or ch.get('epg_template', '')
        m3u = ['#EXTM3U', '#EXTM3U x-tvg-url="%s"' % epg]
        if int(self.cfg.settings['limits']['max_lines_per_channel']) <= 0:
            return '\n'.join(m3u) + '\n'
        for it in items:
            if not it['urls']:
                continue
            en = epg_names.get(it['name'], it['name'])
            g = groups.get(it['cat'], it['cat'])
            m3u.append('#EXTINF:-1 tvg-id="%s" tvg-name="%s" tvg-logo="%s" group-title="%s",%s'
                       % (en, en, logo_tpl.format(name=en), g, it['name']))
            m3u.append(it['urls'][0])
        return '\n'.join(m3u) + '\n'

    def render_media3_json(self, items):
        """渲染 live.media3.json（PRD 附件 A 契约，自研客户端投递）。

        含 schema_version / generated_at / client_caps_version / channels[]；
        channel 含 key/name/group/epg_id/logo/lines[]；line 必填 url/container，其余可 null。
        """
        caps = self.cfg.settings.get('client_caps')
        version = caps.get('version') if isinstance(caps, dict) else None
        obj = {
            'schema_version': MEDIA3_SCHEMA_VERSION,
            'generated_at': utcnow(),
            'client_caps_version': version or '',
            'channels': items,
        }
        return json.dumps(obj, ensure_ascii=False, indent=1) + '\n'

    # ---------- 原子写 ----------
    @staticmethod
    def atomic_write(path, content):
        """写 *.tmp 后 os.replace 原子替换（ARCHITECTURE §7.6 红线）。

        Windows 平台目标文件被并发读取（如 httpserver/编辑器占用）时
        os.replace 会抛 PermissionError（Linux NAS 无此问题）：
        做 3 次 × 50ms 延迟重试；仍失败则抛出，
        由调度器捕获并在下一轮 rebuild 重建兜底（旧文件始终保持完整）。
        """
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        tmp = path + '.tmp'
        with open(tmp, 'w', encoding='utf-8', newline='') as f:
            f.write(content)
        last_err = None
        for attempt in range(3):
            try:
                os.replace(tmp, path)
                return
            except PermissionError as e:
                last_err = e
                if attempt < 2:
                    time.sleep(0.05)
        log.error('原子替换失败(重试 3 次): %s (%s)', path, last_err)
        raise last_err

    @staticmethod
    def _read_existing(path):
        try:
            with open(path, 'r', encoding='utf-8') as f:
                return f.read()
        except (OSError, UnicodeDecodeError):
            return None

    @staticmethod
    def _media3_unchanged(existing_text, rendered_text):
        """比较 live.media3.json 可投递内容（忽略 generated_at 时间戳）。"""
        if existing_text is None:
            return False
        try:
            old_obj = json.loads(existing_text)
            new_obj = json.loads(rendered_text)
        except (ValueError, TypeError):
            return False
        if not isinstance(old_obj, dict) or not isinstance(new_obj, dict):
            return False
        old_obj.pop('generated_at', None)
        new_obj.pop('generated_at', None)
        return old_obj == new_obj

    def _current_seq(self, paths):
        seq = 0
        for p in paths:
            try:
                seq = max(seq, int(os.path.getmtime(p)))
            except OSError:
                continue
        try:
            floor = int(self.db.get_meta('hub_seq') or 0)
        except (TypeError, ValueError):
            floor = 0
        return max(seq, floor)

    # ---------- 主流程 ----------
    def build(self):
        """构建输出文件（live.m3u / live.media3.json），返回 {channels, files, written, changed, built_at}。

        内容比对（忽略 live.media3.json 的 generated_at）：内容未变化时跳过 atomic_write()
        且不推进 seq/mtime，保护客户端 ETag / 304 Not Modified 命中率。
        """
        # Hub derives seq from artifact mtimes. Even an empty first write advances it.
        if migration_waiting(self.db, self.cfg.channels.get('channels') or []):
            log.info('迁移复验中，保留原有订阅产物')
            return {'channels': 0, 'files': [], 'written': [], 'changed': False, 'built_at': None}
        items = self._collect_items()
        media3_items = self._collect_media3_items()
        out_dir = self.cfg.output_dir
        m3u_path = os.path.join(out_dir, 'live.m3u')
        media3_path = os.path.join(out_dir, 'live.media3.json')
        files = [m3u_path, media3_path]

        # 先全部渲染，再比对写盘：渲染中途抛异常时不破坏任何既有文件。
        m3u_text = self.render_m3u(items)
        media3_text = self.render_media3_json(media3_items)

        old_seq = self._current_seq(files)
        to_write = []
        if self._read_existing(m3u_path) != m3u_text:
            to_write.append((m3u_path, m3u_text))
        if not self._media3_unchanged(self._read_existing(media3_path), media3_text):
            to_write.append((media3_path, media3_text))

        written = []
        for path, text in to_write:
            self.atomic_write(path, text)
            written.append(path)

        # 别名、签名规则、score 及验证时间仅出现在 Hub，静态文件不一定改变。
        mtime = max((int(os.path.getmtime(p)) for p in written), default=None)
        with self.cfg.lock:
            snapshot = self.cfg.settings, self.cfg.channels
        with self.db.transaction() as conn:
            if not Hub.publish(conn, snapshot, old_seq, mtime):
                return {'channels': len(items), 'files': files, 'written': [],
                        'changed': False, 'built_at': None}

        result = {'channels': len(items), 'files': files, 'written': written,
                  'changed': True, 'built_at': utcnow()}
        log.info('构建完成: %d 频道 (media3 %d 频道) -> %s',
                 len(items), len(media3_items),
                 '/'.join(os.path.basename(p) for p in written))
        return result
