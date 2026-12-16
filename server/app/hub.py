# -*- coding: utf-8 -*-
"""Hub：枢纽服务层（HUB CONTRACT v1.1 的**服务端一半**）。

契约是唯一权威文本：`docs/HUB_CONTRACT_V1.md`（冻结，逐字复制自对端共用文本）。
本模块只做契约规定的三件事，**不侵入四模块**（discovery/verifier/health/builder）：

  ① 投递   build_subscription()  -> GET  /api/hub/v1/subscription
  ② 回流   record_feedback()     -> POST /api/hub/v1/feedback      （Bearer 鉴权）
           feedback_summary()    -> GET  /api/hub/v1/feedback/summary
  ③ 协商   caps / hub_schema（见 CAPS_ENUM / HUB_SCHEMA）

设计纪律（与既有代码一致，勿"优化"掉）：
- **只读优先**：投递与聚合全部只读；唯一的写路径是 `record_feedback()`。
- **fail-closed**：投递路由（`app.delivery`）与 caps 过滤遇不确定一律"不投递"，
  与 `discovery.derive_profile` 同一纪律；绝不用"可能是明文"的乐观默认。
- **回流仅记录并安排复验**（契约 §4.1）：`playback_reports` 不参与任何自动删除/降级/拉黑。
- **集合契约（精确）**：静态 `live.media3.json` = 当前服务端认定的主力 media3
  **可投递候选全集**（lineups 优先、sources 兜底、`profile ∈ DELIVERABLE_PROFILES`，
  再经共享 `delivery.media3_deliverable_route` 过滤，**不含请求 caps 过滤**）；
  Hub 的 `_line_rows` 基于**同一候选集**，再按客户端声明 caps 取子集。
  ⇒ `caps` 全开时 Hub 基础候选（URL 集合）与 Builder 相同；FLV / 异族 DRM 等
  永不进入。避免再声称"无条件完全相等"。

本模块的"已知契约偏差"清单见 `docs/HUB_CONTRACT_CHANGELOG.md`（D1–D9）。
"""
from collections import Counter, OrderedDict
import datetime
import hashlib
import hmac
import json
import math
import os
import re
import sys
import threading
import time

from app import __version__, delivery, urlkey
from app.db import (DELIVERABLE_PROFILES, FREEZE_FIELDS,
                    FREEZE_REPORT_THRESHOLD_SECONDS, FREEZE_THRESHOLD_SECONDS,
                    utcnow)
from app.delivery import (collect_deliverable_lines, deliverable_container,
                          media3_deliverable_route, migration_waiting, parse_clearkey)
from app.logutil import get_logger

log = get_logger('hub')

# ---------- 契约常量（HUB_CONTRACT_V1 §3.1 / §5.1）----------
# hub_schema=2 对应 v1.1 语义（CHANGELOG 2026-09-26 条目；schema 1 = v1 语义）
HUB_SCHEMA = 2

# 回流请求体上限（防单请求打满内存；超限 413，不解析）
MAX_FEEDBACK_BYTES = 1024 * 1024
MAX_FEEDBACK_RESULTS = 5000
# 超限但未超过本值时，服务端仍把请求体**读掉丢弃**（不保留）再回 413。
# 必要性：连接上残留未读数据时，服务端关闭连接会被内核换成 RST，
# 客户端会**丢掉这个 413 响应**（表现为 connection reset），比 413 本身更糟。
MAX_DRAIN_BYTES = 8 * 1024 * 1024
# ARCH P2-7：回流请求 hub_schema 的只计数 meta 键（JSON dict，键 = str(hub_schema)，
# 缺省或格式异常统一计入 'invalid'）。只计数，不拒绝旧客户端回流。
HUB_SCHEMA_COUNTS_META = 'feedback_hub_schema_counts'
# notices（§4 的协议级事件）单请求上限
MAX_FEEDBACK_NOTICES = 100
# notices[].code 封闭集合（v1.1 §4）。未知 code **必须接受并计数**，不得 4xx。
NOTICE_CODES = ('schema_unsupported', 'caps_unknown', 'other')

# ---- F5：`routes[].drm_uuid` 本轮**不投递**（已核实，不是猜）----
# v1.1 §3：`drm_uuid` 仅在"服务端**已核实**该 MPD 的 ContentProtection@schemeIdUri"时提供，
# 否则省略、客户端回落 Media3 的 `C.CLEARKEY_UUID`。
# 2026-09-11 实测 4 条真实 TVB MPD（`tools/probe_drm_uuid.py`，NAS 上跑，HTTP 200 跟随 302）：
#   每条都只声明三类 schemeIdUri ——
#     urn:mpeg:dash:mp4protection:2011 (value=cenc) / urn:uuid:edef8ba9-…(Widevine)
#     / urn:uuid:9a04f079-…(PlayReady, value=MSPR 2.0)
#   **没有任何一条声明 ClearKey 的 schemeIdUri**，因此无法"从 MPD 原样透传"该值
#   ⇒ 按契约省略该字段（把 Widevine/PlayReady 的 uuid 当 drm_uuid 发出去会直接误导客户端）。
#   ⚠️ 注意 `sources.keyformat` 里的 `urn:uuid:e2719d58-…` 是**我们自己的** KODIPROP 映射常量
#   （`discovery.CLEARKEY_KEYFORMAT`），不是 MPD 声明值 —— 因此不得当作"MPD 实际 schemeIdUri"投递。
DRM_UUID_UNVERIFIED = True

_TZ8 = datetime.timezone(datetime.timedelta(hours=8))

# 投递时读取的构建产物（seq 的 mtime 来源，契约 §6「seq 未变时可返回 304」）
_SEQ_ARTIFACTS = ('live.media3.json', 'live.m3u')

# lineups JOIN 与 sources 直查的取列清单与候选集取数已收敛到
# `app.delivery._LINE_COLS` / `collect_deliverable_lines`（builder/hub 单份实现）。


def _invalid_constant(_value):
    raise ValueError('non-finite JSON number')


def _utc_timestamp(value):
    if not isinstance(value, str):
        return None
    try:
        parsed = datetime.datetime.fromisoformat(value.strip())
        if parsed.tzinfo is not None:
            return parsed.astimezone(datetime.timezone.utc)
    except (ValueError, OverflowError):
        pass
    return None


class _PublicationRows:
    """复用当前写事务读取候选，不能再次获取 Database 的连接锁。"""

    def __init__(self, conn):
        self.conn = conn

    def query(self, sql, params=()):
        return [dict(row) for row in self.conn.execute(sql, params)]


def parse_caps(raw, *, schema=None):
    """`caps` 查询参数 -> 已声明能力集合。

    - 逗号分隔，可重复、可含空白；大小写不敏感（契约写的是小写枚举）。
    - **未知 caps 必须忽略**（契约 §5.1 向前兼容），不得报错。
    - 缺省 / 空 -> 空集合（⇒ 任何 route 都不被覆盖 ⇒ `unsupported_for_client`）。
      ★ 这是**刻意 fail-closed**：客户端未声明能力时投递等于"猜"，而猜错的表现是
      设备端黑屏（最难远程诊断的故障）。契约 §5.1 未定义缺省语义，本实现取保守侧，
      已记入 HUB_CONTRACT_CHANGELOG（D7）待两端冻结。
    """
    out, unknown = set(), set()
    parts = raw if isinstance(raw, (set, frozenset)) else str(raw or '').split(',')
    for part in parts:
        p = str(part).strip().lower()
        if p in delivery.CAPS_ENUM:
            out.add(p)
        elif p and len(unknown) < 8:
            # 仅用有限前缀去重；即使已满，也必须继续识别后面的合法能力。
            unknown.add(p[:32])
    try:
        mismatch = schema is not None and int(schema) != HUB_SCHEMA
    except (TypeError, ValueError):
        mismatch = False
    if unknown or mismatch:
        # 未鉴权的自由文本可能本身就是令牌，只记录计数与协议差异。
        log.info('hub: unknown_caps=%s schema_mismatch=%s', '8+' if len(unknown) == 8 else len(unknown),
                 mismatch)
    return out


class Hub(object):
    """枢纽服务层：读 SQLite 组装投递；接收并落库回流。"""

    def __init__(self, cfg, db, on_reverify=None):
        self.cfg = cfg
        self.db = db
        self._on_reverify = on_reverify
        self._t2s_cache = None
        self._subscriptions = OrderedDict()
        self._subscription_config = (None, None, None)
        self._sub_lock = threading.Lock()
        self._local = threading.local()
        self._cached_raw_token = None
        self._cached_deliv_sig = None
        self._deliverable_rev = 0

    def _cfg_snapshot(self):
        """在 subscription_response 快照期内复用已锁取的配置字典，避免在 DB/JSON 期间持有 cfg.lock。"""
        snap = getattr(self._local, 'snapshot', None)
        if snap is not None:
            return snap
        with self.cfg.lock:
            return self.cfg.settings, self.cfg.channels

    # ================= ③ 能力与身份协商 =================
    def section(self):
        """settings.json 的 `hub` 段（热重载：每请求现读，不缓存）。"""
        with self.cfg.lock:
            sec = self.cfg.settings.get('hub')
            return sec if isinstance(sec, dict) else {}

    def enabled(self):
        return bool(self.section().get('enabled'))

    def token(self):
        """回流专用 hub_token（契约 §4.2）。空串表示未配置 -> 一律 401。"""
        raw = self.section().get('feedback_token')
        return raw if isinstance(raw, str) else ''

    # ---------- 频道身份（契约 §1）----------
    def _t2s(self, text, channels=None):
        """繁体->简体字符级预转换（与 parser 同一张 `t2s_map`，按对象身份缓存）。"""
        if channels is None:
            _, channels = self._cfg_snapshot()
        mapping = channels.get('t2s_map') or {}
        cache = self._t2s_cache
        if cache is not None and cache[0] is mapping:
            return text.translate(cache[1])
        table = str.maketrans(mapping) if mapping else {}
        self._t2s_cache = (mapping, table)
        return text.translate(table) if table else text

    def channel_ids(self):
        """服务端权威 channel_id 集合（= channels.json 的 channels 目标键，简体）。"""
        _st, ch = self._cfg_snapshot()
        return [str(k) for k in (ch.get('channels') or []) if k]

    def alias_table(self):
        """别名表 name -> channel_id（契约 §1.1 的 1/2/3 步**预展开**）。

        契约 §1.1 的匹配链是「别名精确 -> display/channel_id 精确 -> t2s 后重复」。
        服务端把第 3 步的结果一并下发，客户端即可退化为**一次字典查表**（这正是
        「客户端不得本地维护第二份」的落地方式）。展开顺序保证语义不变：
        真实别名优先于自动生成的 t2s 变体。
        """
        _st, ch = self._cfg_snapshot()
        aliases = ch.get('aliases') or {}
        ids = dict.fromkeys(str(k) for k in (ch.get('channels') or []) if k)
        table = {}
        for name, key in aliases.items():             # 1) 别名精确（优先级最高）
            if name and key in ids:
                table[str(name)] = str(key)
        for key in ids:                               # 2) channel_id 自身精确
            table.setdefault(key, key)
        epg_names = ch.get('epg_names') or {}
        displays = {key: str(epg_names[key]) for key in ids if epg_names.get(key)}
        counts = Counter(displays.values())
        for key, display in displays.items():
            if counts[display] == 1:
                table.setdefault(display, key)
        for name, key in list(table.items()):         # 3) t2s 变体（不覆盖已有键）
            conv = self._t2s(name)
            if conv and conv != name and conv not in table:
                table[conv] = key
        return table

    def aliases(self):
        """契约 §3 响应体的 `aliases` 数组（按 name 排序，保证响应字节稳定）。"""
        table = self.alias_table()
        return [{'name': n, 'channel_id': table[n]} for n in sorted(table)]

    def resolve_channel_id(self, name):
        """任意频道名 -> channel_id；无法归因返回 None（契约 §1 第 4 步）。"""
        if not name:
            return None
        table = self.alias_table()
        n = str(name).strip()
        return table.get(n) or table.get(self._t2s(n))

    # ================= ① 投递 =================
    def _line_rows(self):
        """{channel_key: [line_row]} —— 与 `builder._collect_media3_items` 同源候选集。

        取数唯一实现为共享叶子 `delivery.collect_deliverable_lines`
        （lineups 优先、sources 兜底、profile 过滤、`media3_deliverable_route`
        过滤、过滤后才截断 max_lines，见其 docstring）；本方法只做参数装配。
        """
        st, ch = self._cfg_snapshot()
        max_lines = int(st['limits']['max_lines_per_channel'])
        channels = [str(k) for k in (ch.get('channels') or []) if k]
        return collect_deliverable_lines(self.db, channels, max_lines)

    def _route_entry(self, row):
        """line row -> 契约 §3 的 route dict；不可投递/无 URL 返回 None。

        ★ 投递路由统一走共享叶子 `media3_deliverable_route`（不再保留单独的
        FLV 策略分支）：它已拒掉 FLV / 异族 DRM / sample-aes / 未知容器。
        `_line_rows` 已按同一函数过滤，此处复用同一判据（可重复调用）。

        ★ v1.1 §3 / §2.5：**`url_key` 必填且非空**。`sources.url_key` 可能为 NULL
        （url_key 碰撞消解的落败行刻意置 NULL，见 `schema.COLLISION_ORPHAN_STATUS`），
        故此处**现场补算**（与服务端权威实现同一函数，绝不另写一套算法）。
        客户端因此永远不会进入"本地兜底计算 url_key"的分支 —— 那条分支才是
        两端 url_key 分歧的来源（v1 的实际教训）。
        行内 `url` 为空 -> **不投递**（无法播放，也无从补算）。装配期间不逐行写日志。
        """
        url = (row.get('url') or '').strip()
        if not url:
            return None
        route = media3_deliverable_route(row.get('container'), row.get('encryption'),
                                         row.get('drm'), url)
        if route is None:
            return None
        url_key = (row.get('url_key') or '').strip().lower()
        if len(url_key) != 40:
            # 缺列值 / 长度异常 -> 现场补算（v1.1 §3 的强保证）
            st, _ch = self._cfg_snapshot()
            params = urlkey.resolve_signed_params(url, st)
            url_key = urlkey.url_key(url, params)
        entry = {
            'route': route,
            'url': url,
            'url_key': url_key,
            'container': deliverable_container(row.get('container'), url),
            'encryption': row.get('encryption') or '',
            'kid': row.get('kid') or '',
            # 契约 §3 保留 quality=null，实测结果放可选 media。
            'quality': None,
            'score': max(0, min(1000, round(row.get('score') or 0))),
            'verified_at': row.get('verified_at'),
        }
        media = {k: row.get(k) for k in ('width', 'height', 'fps', 'bitrate_kbps', 'video_codec')}
        audio = row.get('has_audio')
        media.update(has_audio=None if audio is None else bool(audio),
                     label=row.get('quality_label'), verified_at=row.get('media_verified_at'))
        if any(v is not None for v in media.values()):
            entry['media'] = media
        if route == 'dash-clearkey':
            entry['clearkey'] = parse_clearkey(row.get('drm_key'))
            # 不投递 `drm_uuid`：见模块顶部 DRM_UUID_UNVERIFIED 的实测证据
        return entry

    def signed_params(self):
        """契约 §2.2 的 `signed_params`（两级名单）—— 由 settings 同源导出（不另建副本）。

        值一律**小写**（§2.2「合并结果去重后的小写参数名集合」），层级与键名固定。
        `fingerprint`（v1.1 加法字段，P0-2 方案 C）：生效名单的稳定指纹（sha1 前 12 位，
        与 schema.ensure_url_keys_fresh 的 meta 锚点同算法同源）——名单变更即指纹变更，
        客户端据此可知服务端 url_key 语义已切换（陈旧 key 全表重算后投递）。
        """
        st, _ch = self._cfg_snapshot()
        out = []
        raw_global = st.get('signed_url_params')
        if isinstance(raw_global, (list, tuple)):
            for p in raw_global:
                lp = str(p).strip().lower()
                if lp and lp not in out:
                    out.append(lp)
        by_host = {}
        raw_host = st.get('signed_url_params_by_host')
        if isinstance(raw_host, dict):
            for key, vals in raw_host.items():
                k = str(key or '').strip().lower()
                if not k or not isinstance(vals, (list, tuple)):
                    continue
                acc = []
                for p in vals:
                    lp = str(p).strip().lower()
                    if lp and lp not in acc:
                        acc.append(lp)
                if acc:
                    by_host[k] = acc
        return {'global': out, 'by_host': by_host,
                'fingerprint': urlkey.signed_params_fingerprint(st)}

    def _seq_and_generated_at(self, output_dir=None):
        """(seq, generated_at)：由构建产物 mtime 派生的**单调不减**整数（契约 §6）。

        - mtime 只会前进 ⇒ seq 单调；`meta.hub_seq` 作为**下限**兜底
          （供人工置值/产物被清空时不回退）。
        - `generated_at` **与 seq 同源**（同一时刻的 +08:00 ISO 8601）而不是"当前时间"：
          否则响应体每次请求都变 ⇒ ETag 永不命中 ⇒ 304 分支形同虚设（契约 §6 要求
          "seq 未变时可返回 304"）。
        - 无任何产物（冷启动）-> seq=0 / epoch，保持确定性。
        """
        if output_dir is None:
            with self.cfg.lock:
                output_dir = self.cfg.output_dir
        seq = 0
        for name in _SEQ_ARTIFACTS:
            try:
                seq = max(seq, int(os.path.getmtime(
                    os.path.join(output_dir, name))))
            except OSError:
                continue
        try:
            floor = int(self.db.get_meta('hub_seq') or 0)
        except (TypeError, ValueError):
            floor = 0
        seq = max(seq, floor)
        return seq, datetime.datetime.fromtimestamp(seq, _TZ8).isoformat()

    def _groups(self):
        """契约 §3 的 `groups`（id 用 config 的分组键，服务端权威；见 CHANGELOG D5）。"""
        _st, ch = self._cfg_snapshot()
        groups = ch.get('groups') or {}
        gidx = ch.get('group_index') or {}
        used = set()
        for key in self.channel_ids():
            used.add((ch.get('channel_groups') or {}).get(key) or '卫视')
        return [{'id': g, 'title': groups.get(g, g), 'order': gidx.get(g, 99)}
                for g in sorted(used, key=lambda g: (gidx.get(g, 99), g))]

    def build_subscription(self, caps=None, client='', schema=None, app='', device=''):
        """组装 hub v1 订阅响应体（契约 §3）。**只读**。

        caps：已声明的客户端能力（str 或 set）。未声明的 route 一律不投递；
        全部被过滤掉 -> `coverage='unsupported_for_client'`。
        schema：客户端声明的 hub_schema。服务端承诺同 schema 内只做加法，
        故对"客户端声明更高 schema"只记日志、仍返回自身 v1 载荷（契约 §5.2 的
        拒绝应用动作在客户端侧）。
        """
        caps_set = frozenset(parse_caps(caps, schema=schema))
        with self.cfg.lock:
            return self._build_subscription(caps_set, *self._seq_and_generated_at())

    @classmethod
    def publish(cls, conn, snapshot, old_seq, mtime=None):
        """静态构建与回流共用发布水位。GET 只读，能力协商不影响序号。"""
        # 使用调用方在事务前捕获的配置，避免在持有连接锁时再取配置锁。
        view = cls(None, _PublicationRows(conn))
        view._local.snapshot = snapshot
        payload = view._build_subscription(delivery.CAPS_ENUM, 0, '')
        digest = hashlib.sha256(view.encode(payload)).hexdigest()
        previous = conn.execute("SELECT value FROM meta WHERE key='hub_digest'").fetchone()
        if previous and previous[0] == digest and mtime is None:
            return False
        conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES ('hub_digest',?)", (digest,))
        # 重读发布下限，防止并发构建/回流覆盖更高的序号。
        timestamp = int(time.time()) if mtime is None else mtime
        conn.execute("""INSERT INTO meta(key,value) VALUES ('hub_seq',?)
                        ON CONFLICT(key) DO UPDATE SET value =
                        MAX(CAST(meta.value AS INTEGER) + 1, CAST(excluded.value AS INTEGER))""",
                     (max(timestamp, old_seq + 1),))
        return True

    def _build_subscription(self, caps_set, seq, generated_at):
        """使用同一代配置快照组装订阅载荷。"""
        _st, ch = self._cfg_snapshot()
        groups_map = ch.get('channel_groups') or {}
        epg_names = ch.get('epg_names') or {}
        logo_tpl = ch.get('logo_template', '')
        lines_by_key = self._line_rows()

        channels = []
        for key in self.channel_ids():
            rows = lines_by_key.get(key) or []
            routes = []
            for row in rows:
                e = self._route_entry(row)
                if e is not None and e['route'] in caps_set:
                    routes.append(e)
            # rank 已体现跨主机次序。仅投影分数，给后续每条线路预留一个正整数。
            # 契约 §3 的分值上限为 1000，严格递减时最多能表示 1000 条。
            routes = routes[:1000]
            previous = 1001
            for i, route in enumerate(routes):
                previous = max(len(routes) - i, min(route['score'], previous - 1))
                route['score'] = previous
            if not rows:
                coverage = 'missing'
            elif routes:
                coverage = 'ok' if len(routes) >= 2 else 'partial'
            else:
                coverage = 'unsupported_for_client'
            en = epg_names.get(key, key)
            channels.append({
                'channel_id': key,
                'display': en,
                'group_id': groups_map.get(key) or '卫视',
                'logo': logo_tpl.format(name=en) if logo_tpl else '',
                'epg_id': en,
                'coverage': coverage,
                'routes': routes,
                # `fallback`（契约 §3）：服务端仅在已知官网地址时下发。
                # 本次不做 web_routes 配置化（P1），故**一律省略**该键
                # （契约 §3「否则省略」；见 HUB_CONTRACT_CHANGELOG D6）。
            })
        return {
            'hub_schema': HUB_SCHEMA,
            'seq': seq,
            'generated_at': generated_at,
            'server': {'app': __version__, 'caps_supported': list(delivery.CAPS_ENUM)},
            'groups': self._groups(),
            # v1.1 §3 加法字段：供客户端实现**非枢纽来源**（如第三方 M3U）的本地 url_key。
            # 枢纽链路上客户端仍必须使用服务端下发的 routes[].url_key（§2.5）。
            'signed_params': self.signed_params(),
            'channels': channels,
            'aliases': self.aliases(),
        }

    # ---------- 响应封装（供 httpserver 直接吐字节）----------
    @staticmethod
    def encode(payload):
        """响应体字节（紧凑分隔符 + 键序确定 => ETag 稳定）。"""
        return json.dumps(payload, ensure_ascii=False, allow_nan=False,
                          separators=(',', ':')).encode('utf-8')

    @staticmethod
    def etag_of(body):
        return '"%s"' % hashlib.sha1(body).hexdigest()

    @staticmethod
    def etag_matches(header_value, etag):
        """If-None-Match 判定：容忍 `W/` 弱前缀、引号、逗号列表与 `*`。"""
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

    def _subscription_snapshot(self, caps_set, seq, generated):
        if migration_waiting(self.db, self.channel_ids()):
            return None
        return self.encode(self._build_subscription(caps_set, seq, generated))

    @staticmethod
    def _migration_response():
        return (503, {'Content-Type': 'application/json; charset=utf-8',
                      'Retry-After': '60', 'Cache-Control': 'no-store'},
                Hub.encode({'error': 'media_reverification_pending',
                            'message': '频道画质复验中，请保留当前订阅并稍后重试'}))

    def _deliverable_signature(self):
        """仅反映可投递状态（lineups + 活跃视频源 + hub_seq）的稳定指纹。

        与 playback_reports / health_checks / throughput_checks 写入完全解耦；
        仅在 deliverable_token 变化时调用（稳态 304 与 POST /feedback 零查询）。
        """
        h = hashlib.sha1()
        hub_seq = self.db.get_meta('hub_seq') or ''
        h.update(('seq:' + str(hub_seq) + '\n').encode('utf-8'))
        for r in self.db.query(
                'SELECT channel_key, source_id, rank FROM lineups '
                'ORDER BY channel_key, rank, source_id'):
            h.update(('L:%s|%s|%s\n' % (r['channel_key'], r['source_id'], r['rank'])).encode('utf-8'))
        for r in self.db.query(
                'SELECT id, channel_key, url_hash, url_key, container, encryption, drm, '
                'keyformat, kid, drm_key, score, last_verified, profile, width, height, fps, '
                'bitrate_kbps, video_codec, has_audio, quality_label, quality_tier, '
                'media_verified_at '
                "FROM sources WHERE status='active' AND av LIKE 'video%' ORDER BY id"):
            h.update((
                'S:%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s|%s\n' % (
                    r['id'], r['channel_key'], r['url_hash'], r['url_key'],
                    r['container'], r['encryption'], r['drm'], r['keyformat'],
                    r['kid'], r['drm_key'], r['score'], r['last_verified'],
                    r['profile'], r['width'], r['height'], r['fps'],
                    r['bitrate_kbps'], r['video_codec'], r['has_audio'],
                    r['quality_label'], r['quality_tier'], r['media_verified_at'])
            ).encode('utf-8'))
        return h.hexdigest()

    def _deliverable_token(self):
        fn = getattr(self.db, 'deliverable_token', None)
        return fn() if callable(fn) else self.db.change_token()

    def _cfg_generation(self):
        return getattr(self.cfg, 'generation', 0)

    def subscription_response(self, caps=None, client='', schema=None, app='',
                              device='', if_none_match=None):
        """-> (http_code, headers, body_bytes)。304 时 body 为空（契约 §6）。

        先在 cfg.lock 下原子快照 (settings, channels, output_dir, generation)，随后立即释放
        cfg.lock，全部 DB 查询、JSON 编码与 ETag 计算均在锁外执行；返回或写入缓存前复核
        config generation 未变更（防并发 reload + rebuild_url_keys 导致旧 signed_params
        配对新 routes[].url_key），若中途变更则有限重试；缓存键按可投递修订指纹隔离，
        不受 playback_reports / health_checks / req_schema 抖动影响。
        """
        caps_set = frozenset(parse_caps(caps, schema=schema))
        max_retries = 3
        prev_snap = getattr(self._local, 'snapshot', None)
        body = etag = seq = None
        try:
            for attempt in range(max_retries + 1):
                with self.cfg.lock:
                    # 保留当前配置的强引用，防止热加载后旧对象释放、id 被复用。
                    settings, channels = self.cfg.settings, self.cfg.channels
                    output_dir = self.cfg.output_dir
                    snap_gen = self._cfg_generation()

                self._local.snapshot = (settings, channels)
                raw_token = self._deliverable_token()
                cache_entry = None
                if raw_token is None:
                    # 存在未提交事务：直出实时结果，不读不写缓存（防回滚污染）。
                    seq, generated = self._seq_and_generated_at(output_dir=output_dir)
                    body = self._subscription_snapshot(caps_set, seq, generated)
                    etag = None if body is None else self.etag_of(body)
                else:
                    with self._sub_lock:
                        previous = self._subscription_config
                        if (settings is not previous[0] or channels is not previous[1]
                                or snap_gen != previous[2]):
                            self._subscriptions.clear()
                            self._subscription_config = (settings, channels, snap_gen)
                        if (self._cached_raw_token == raw_token
                                and self._cached_deliv_sig is not None):
                            deliv_sig = self._cached_deliv_sig
                            deliv_rev = self._deliverable_rev
                        else:
                            deliv_sig = None
                            deliv_rev = None

                    if deliv_sig is None:
                        deliv_sig = self._deliverable_signature()
                        with self._sub_lock:
                            if self._deliverable_token() == raw_token:
                                if deliv_sig != self._cached_deliv_sig:
                                    self._deliverable_rev += 1
                                    self._subscriptions.clear()
                                    self._cached_deliv_sig = deliv_sig
                                self._cached_raw_token = raw_token
                                deliv_rev = self._deliverable_rev

                    seq, generated = self._seq_and_generated_at(output_dir=output_dir)
                    if deliv_rev is None:
                        # 计算指纹期间发生并发提交：直出最新结果，不读写缓存。
                        body = self._subscription_snapshot(caps_set, seq, generated)
                        etag = None if body is None else self.etag_of(body)
                    else:
                        key = (seq, snap_gen, id(settings), id(channels), caps_set, deliv_rev)
                        with self._sub_lock:
                            cached = self._subscriptions.get(key)
                            if cached is not None:
                                self._subscriptions.move_to_end(key)

                        if cached is not None:
                            body, etag = cached
                        else:
                            body = self._subscription_snapshot(caps_set, seq, generated)
                            etag = None if body is None else self.etag_of(body)
                            if body is not None:
                                after_token = self._deliverable_token()
                                stale = False
                                if after_token != raw_token:
                                    if (after_token is None
                                            or self._deliverable_signature() != deliv_sig):
                                        stale = True
                                if stale:
                                    # 组装期间可投递状态发生提交，丢弃旧结果并按最新状态直出，不污染缓存。
                                    seq, generated = self._seq_and_generated_at(
                                        output_dir=output_dir)
                                    body = self._subscription_snapshot(caps_set, seq, generated)
                                    etag = None if body is None else self.etag_of(body)
                                else:
                                    cache_entry = (key, deliv_rev, after_token, body, etag)

                with self.cfg.lock:
                    cfg_stable = (self._cfg_generation() == snap_gen
                                  and self.cfg.settings is settings
                                  and self.cfg.channels is channels)
                if not cfg_stable:
                    if attempt < max_retries:
                        continue
                    # 有限重试仍遇持续热重载：在 cfg.lock 下原子装配一次（不写缓存），保证语义一致。
                    with self.cfg.lock:
                        settings, channels = self.cfg.settings, self.cfg.channels
                        output_dir = self.cfg.output_dir
                        self._local.snapshot = (settings, channels)
                        seq, generated = self._seq_and_generated_at(output_dir=output_dir)
                        body = self._subscription_snapshot(caps_set, seq, generated)
                        if body is None:
                            return self._migration_response()
                        etag = self.etag_of(body)
                    break

                if body is None:
                    return self._migration_response()

                if cache_entry is not None:
                    c_key, c_rev, c_after, c_body, c_etag = cache_entry
                    with self._sub_lock:
                        cur_cfg = self._subscription_config
                        if (settings is cur_cfg[0] and channels is cur_cfg[1]
                                and snap_gen == cur_cfg[2]
                                and self._deliverable_rev == c_rev
                                and self._deliverable_token() == c_after):
                            self._cached_raw_token = c_after
                            self._subscriptions[c_key] = (c_body, c_etag)
                            self._subscriptions.move_to_end(c_key)
                            if len(self._subscriptions) > 16:
                                self._subscriptions.popitem(last=False)
                break
        finally:
            self._local.snapshot = prev_snap

        headers = {
            'Content-Type': 'application/json; charset=utf-8',
            'ETag': etag,
            'X-Hub-Seq': str(seq),
        }
        if self.etag_matches(if_none_match, etag):
            return 304, headers, b''
        return 200, headers, body

    # ================= ② 回流 =================
    def _known_url_keys(self, incoming):
        """仅按本批非空键查索引，历史 dead 源仍是已知键。"""
        keys = list({key for key in incoming if key})
        known = set()
        for start in range(0, len(keys), 500):
            batch = keys[start:start + 500]
            marks = ','.join('?' * len(batch))
            rows = self.db.query(f'SELECT url_key FROM sources WHERE url_key IN ({marks})', batch)
            known.update(row['url_key'] for row in rows)
        return known

    @staticmethod
    def _as_int(v):
        if isinstance(v, bool):
            return None
        try:
            number = int(v)
        except (TypeError, ValueError, OverflowError):
            return None
        return number if -(1 << 63) <= number < (1 << 63) else None

    @staticmethod
    def _as_float(v):
        if isinstance(v, int) or (isinstance(v, str) and v.strip().lstrip('+-').isdecimal()):
            value = Hub._as_int(v)
            return float(value) if value is not None else None
        try:
            number = float(v)
        except (TypeError, ValueError, OverflowError):
            return None
        return number if math.isfinite(number) else None

    @staticmethod
    def _freeze_contract(item):
        """解析并校验回流「画面冻结」字段组（两端冻结规格，见 HUB_CONTRACT_CHANGELOG 2026-09-18）。

        规格要点（与客户端冻结的原文一致）：
          - 五个字段 `FREEZE_FIELDS` **整组给齐或整组不给**；缺任一 => 整组视为未上报
            （`reported=False, partial=True`），**不做部分采信**；
          - 不变式：`0 ≤ freeze_seconds ≤ active_seconds`、
            `0 ≤ freeze_longest_seconds ≤ freeze_seconds`、
            `freeze_segments == 0 ⟺ freeze_longest_seconds == 0`、
            `freeze_segments ≥ 1 ⟹ freeze_longest_seconds ≥ FREEZE_THRESHOLD_SECONDS`；
          - 违反不变式**只计数并落 `freeze_contract_ok=0`，绝不 4xx**（客户端是电视上的
            单体程序，一条脏数据不该让整批上报作废 —— 与 notices 的宽松原则同源）；
          - `freeze_long_segments`（≥45 s 报表口径）可选、独立，不参与整组判定与不变式。

        返回 dict：
          reported        本次附着是否整组上报了冻结字段
          partial         有字段但没给齐（按未上报处理，另计数）
          ok              True/False（仅在 reported=True 时有意义），None 表示未上报
          reason          不变式不通过的原因（可读，用于日志与 summary）
          values          六列取值（未上报时全 None）
        """
        raw = {n: item.get(n) for n in FREEZE_FIELDS}
        present = [n for n in FREEZE_FIELDS if raw[n] is not None]
        # `freeze_long_segments` 是**独立可选**字段（不属于上面那组五个），不参与整组判定，
        # 也不参与任何不变式。契约允许两种"本次取不到"的表示，**二者等价、都落 NULL**：
        #   ① 键缺席（推荐、规范形式）；② 客户端以 **-1** 作哨兵值（对端 2026-09-18 的实现选择）。
        # ⚠️ 这里把负值一律归为 NULL 是**有意为之**，不是顺手容错：对端用 -1 表达"45 s 口径
        #   取不到"，若把它当成不变式违反或原样落库，都会污染"确实没有 ≥45 s 段"（=0）的语义。
        #   改动此处前请先改契约（见 HUB_CONTRACT_CHANGELOG 2026-09-18 条目第三轮 E）。
        long_segments = Hub._as_int(item.get('freeze_long_segments'))
        if long_segments is not None and long_segments < 0:
            long_segments = None
        blank = {'active_seconds': None, 'freeze_seconds': None,
                 'freeze_segments': None, 'freeze_longest_seconds': None,
                 'picture_progress_events': None, 'freeze_long_segments': long_segments}
        if not present:
            return {'reported': False, 'partial': False, 'ok': None, 'reason': '',
                    'values': blank}
        if len(present) < len(FREEZE_FIELDS):
            missing = [n for n in FREEZE_FIELDS if raw[n] is None]
            return {'reported': False, 'partial': True, 'ok': None,
                    'reason': '缺项: %s' % ','.join(missing), 'values': blank}

        active = Hub._as_float(raw['active_seconds'])
        freeze = Hub._as_float(raw['freeze_seconds'])
        segments = Hub._as_int(raw['freeze_segments'])
        longest = Hub._as_float(raw['freeze_longest_seconds'])
        events = Hub._as_int(raw['picture_progress_events'])
        values = {'active_seconds': active, 'freeze_seconds': freeze,
                  'freeze_segments': segments, 'freeze_longest_seconds': longest,
                  'picture_progress_events': events,
                  'freeze_long_segments': long_segments}

        bad = []
        nums = (active, freeze, segments, longest, events)
        if any(v is None for v in nums):
            bad.append('存在非数值字段')
        else:
            eps = 1e-6
            if min(nums) < 0:
                bad.append('存在负值')
            if freeze > active + eps:
                bad.append('freeze_seconds > active_seconds')
            if longest > freeze + eps:
                bad.append('freeze_longest_seconds > freeze_seconds')
            if (segments == 0) != (longest == 0):
                bad.append('freeze_segments 与 freeze_longest_seconds 不同步')
            if segments >= 1 and longest < FREEZE_THRESHOLD_SECONDS - eps:
                bad.append('freeze_segments>0 但 longest < %ds' % FREEZE_THRESHOLD_SECONDS)
        return {'reported': True, 'partial': False, 'ok': not bad,
                'reason': '；'.join(bad), 'values': values}

    def record_feedback(self, payload, now=None):
        """接收回流并落库（契约 §4）。返回计数 dict；**任何未知 id / code 都不报错**。

        结构不合法（非对象 / `results` 非数组）由调用方转 400；单条结果不合法
        （非对象）计入 `rejected` 但不影响其余条目 —— 客户端是家里电视上的单体
        程序，一条脏数据不该让它整批上报作废。

        v1.1 §4 新增 `notices[]`（协议级事件，如 `schema_unsupported`）：
        与播放结果**分开落表** `hub_notices`（见 DDL_V8 的选择说明），
        未知 `code` 只计数不 4xx（§4 明文要求）。
        """
        if not isinstance(payload, dict):
            raise ValueError('payload 必须是 JSON 对象')
        results = payload.get('results')
        if results is None:
            results = []
        if not isinstance(results, list):
            raise ValueError('results 必须是数组')
        truncated = 0
        results_truncated = 0
        notices_truncated = 0
        if len(results) > MAX_FEEDBACK_RESULTS:
            results_truncated = len(results) - MAX_FEEDBACK_RESULTS
            truncated = results_truncated
            results = results[:MAX_FEEDBACK_RESULTS]
            log.warning('hub: feedback results 超限，截断 %d 条', truncated)

        device = payload.get('device') if isinstance(payload.get('device'), dict) else {}
        client = payload.get('client')
        app = payload.get('app')
        session = payload.get('session')
        reported_at = now or utcnow()
        incoming = []
        reverify = {}
        with self.cfg.lock:
            snapshot = self._cfg_snapshot()
            known_ids = set(self.channel_ids())
            aliases = self.alias_table()

        rows = []
        accepted = unknown_channel = rejected = 0
        # v9：冻结字段组的落库质量计数（违反不变式/缺项都只计数，绝不 4xx）
        freeze_ok = freeze_bad = freeze_partial = 0
        for item in results:
            if not isinstance(item, dict):
                rejected += 1
                continue
            raw_cid = item.get('channel_id')
            cid = None
            if raw_cid is not None and str(raw_cid).strip():
                # 客户端若误用显示名/繁体名，按契约 §1.1 归一后再判未知
                name = str(raw_cid).strip()
                cid = aliases.get(name) or aliases.get(self._t2s(name, snapshot[1])) or name
            # 契约 §1：无法归因的频道仍可播放、可上报，只是 channel_id 记为 null
            stored_cid = cid or None
            if cid is None or cid not in known_ids:
                unknown_channel += 1
            uk = item.get('url_key')
            uk = str(uk).strip().lower() if uk is not None and str(uk).strip() else None
            incoming.append(uk)
            frz = self._freeze_contract(item)
            fv = frz['values']
            if uk and (item.get('outcome') in ('fail', 'partial')
                       or (self._as_float(item.get('freeze_seconds')) or 0) > 0):
                # 同一批可含多条同源事件。缺时间仍可触发，否则按最新观测判定。
                observed = _utc_timestamp(item.get('observed_at'))
                if uk not in reverify or observed is None:
                    reverify[uk] = observed
                elif reverify[uk] is not None:
                    reverify[uk] = max(reverify[uk], observed)
            if frz['reported']:
                if frz['ok']:
                    freeze_ok += 1
                else:
                    freeze_bad += 1
                    log.warning('hub: 冻结字段违反不变式 url_key=%s 原因=%s client=%s',
                                _log_field(uk), frz['reason'], _log_field(client))
            elif frz['partial']:
                freeze_partial += 1
                log.warning('hub: 冻结字段缺项，整组按未上报处理 url_key=%s 原因=%s client=%s',
                            _log_field(uk), frz['reason'], _log_field(client))
            rows.append((
                reported_at,
                _s(client), _s(app),
                _s(device.get('model')), self._as_int(device.get('android_api')),
                _s(session),
                stored_cid, uk,
                _s(item.get('route')), _s(item.get('outcome')) or 'unknown',
                _s(item.get('engine')), self._as_int(item.get('first_frame_ms')),
                self._as_int(item.get('stalls')), self._as_float(item.get('stall_seconds')),
                self._as_float(item.get('play_seconds')),
                _s(item.get('fail_reason')), _s(item.get('observed_at')),
                # v9：画面冻结字段组（未上报全为 NULL —— 与"上报了 0"严格区分）
                fv['active_seconds'], fv['freeze_seconds'], fv['freeze_segments'],
                fv['freeze_longest_seconds'], fv['picture_progress_events'],
                fv['freeze_long_segments'],
                # 服务端派生：None=未上报 / 1=整组且合规 / 0=整组但违反不变式
                (None if not frz['reported'] else (1 if frz['ok'] else 0)),
                _s(json.dumps(item, ensure_ascii=False)[:4000]),
            ))
            accepted += 1

        # ---- v1.1 §4：notices[]（协议级事件）----
        notices = payload.get('notices')
        if notices is None:
            notices = []
        if not isinstance(notices, list):
            raise ValueError('notices 必须是数组')
        if len(notices) > MAX_FEEDBACK_NOTICES:
            notices_truncated = len(notices) - MAX_FEEDBACK_NOTICES
            truncated += notices_truncated
            notices = notices[:MAX_FEEDBACK_NOTICES]
        notice_rows = []
        notice_accepted = unknown_notice_code = notice_rejected = 0
        for n in notices:
            if not isinstance(n, dict):
                notice_rejected += 1
                continue
            code = _s(n.get('code')) or 'other'
            if code not in NOTICE_CODES:
                unknown_notice_code += 1        # §4：未知 code 必须接受并计数，不得 4xx
            notice_rows.append((
                reported_at, _s(client), _s(app), _s(session),
                code, _s(n.get('detail')),
                _s(json.dumps(n, ensure_ascii=False)[:4000]),
            ))
            notice_accepted += 1

        known = self._known_url_keys(incoming)
        unknown_url_key = sum(key not in known for key in incoming)
        flagged = list(reverify.keys() & known)
        old_seq = self._seq_and_generated_at()[0] if flagged else 0
        should_wake = False
        deliverable_changed = False
        with self.db.transaction() as conn:
            if rows:
                conn.executemany(
                    'INSERT INTO playback_reports(reported_at, client, app,'
                    ' device_model, android_api, session, channel_id, url_key, route,'
                    ' outcome, engine, first_frame_ms, stalls, stall_seconds,'
                    ' play_seconds, fail_reason, observed_at,'
                    ' active_seconds, freeze_seconds, freeze_segments,'
                    ' freeze_longest_seconds, picture_progress_events,'
                    ' freeze_long_segments, freeze_contract_ok, raw_json) '
                    'VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)', rows)
                if flagged:
                    clear = []
                    for start in range(0, len(flagged), 500):
                        batch = flagged[start:start + 500]
                        marks = ','.join('?' * len(batch))
                        for uk, verified in conn.execute(
                                "SELECT url_key, media_verified_at FROM sources "
                                f"WHERE status='active' AND url_key IN ({marks})", batch):
                            observed = reverify[uk]
                            last = _utc_timestamp(verified)
                            if observed and last and observed < last:
                                continue
                            should_wake = True
                            if verified is not None:
                                clear.append((uk,))
                    if clear:
                        conn.executemany(
                            'UPDATE sources SET media_verified_at=NULL '
                            "WHERE status='active' AND url_key=?", clear)
                        self.publish(conn, snapshot, old_seq)
                        deliverable_changed = True
            if notice_rows:
                conn.executemany(
                    'INSERT INTO hub_notices(reported_at, client, app, session,'
                    ' code, detail, raw_json) VALUES(?,?,?,?,?,?,?)', notice_rows)
            if not rows and not notice_rows:
                # BEGIN 是延迟事务。空批次也先取得写锁，避免并发读后升级写锁失败。
                conn.execute("INSERT OR IGNORE INTO meta(key, value) VALUES (?, '{}')",
                             (HUB_SCHEMA_COUNTS_META,))
            self._count_feedback_hub_schema(conn, payload)
            if not deliverable_changed:
                self.db.mark_non_deliverable()
        if should_wake and self._on_reverify is not None:
            try:
                self._on_reverify()
            except Exception as e:  # noqa: BLE001 - 调度唤醒异常不阻断 202 响应
                log.warning('hub: 触发复验唤醒异常: %s', e)
        log.info('hub: 回流落库 accepted=%d unknown_channel=%d unknown_url_key=%d '
                 'rejected=%d notices=%d unknown_notice_code=%d notice_rejected=%d '
                 'truncated=%d freeze_ok=%d freeze_violation=%d freeze_partial=%d client=%s',
                 accepted, unknown_channel, unknown_url_key, rejected,
                 notice_accepted, unknown_notice_code, notice_rejected,
                 truncated, freeze_ok, freeze_bad, freeze_partial, _log_field(client))
        return {'accepted': accepted, 'unknown_channel': unknown_channel,
                'unknown_url_key': unknown_url_key, 'rejected': rejected,
                'notices': notice_accepted,
                'unknown_notice_code': unknown_notice_code,
                'notice_rejected': notice_rejected,
                # v1.1 加法字段（QA P2-2）：results / notices 的截断数分别计数；
                # `truncated` 保持旧语义（两者之和），旧客户端兼容。
                'truncated': truncated,
                'results_truncated': results_truncated,
                'notices_truncated': notices_truncated,
                # v9 加法字段：冻结字段组的落库质量（客户端可据此自检，旧客户端忽略即可）
                'freeze_ok': freeze_ok,
                'freeze_violation': freeze_bad,
                'freeze_partial': freeze_partial}

    @staticmethod
    def _count_feedback_hub_schema(conn, payload):
        """每个请求计一次，含空结果和纯 notices。与回流写入共享事务和连接锁。"""
        raw = payload.get('hub_schema')
        key = str(raw) if type(raw) in (int, str) else ''
        if not re.fullmatch(r'-?[0-9]{1,6}', key):
            key = 'invalid'
        row = conn.execute('SELECT value FROM meta WHERE key=?', (HUB_SCHEMA_COUNTS_META,)).fetchone()
        try:
            counts = json.loads(row[0]) if row else {}
        except ValueError:
            counts = {}
        if not isinstance(counts, dict):
            counts = {}
        value = counts.get(key)
        counts[key] = (value if type(value) is int else 0) + 1
        conn.execute('INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)',
                     (HUB_SCHEMA_COUNTS_META, json.dumps(counts, sort_keys=True)))

    def feedback_authorized(self, auth_header):
        """读体前与服务层独立防御共用；每次读取当前热加载 token。"""
        token = self.token()
        return bool(token) and _bearer_ok(auth_header, token)

    def feedback_response(self, auth_header, body):
        """POST 响应：(code, headers, body_bytes)。鉴权失败 401，成功 202（契约 §4）。"""
        if not self.feedback_authorized(auth_header):
            return (401, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"unauthorized"}')
        if len(body or b'') > MAX_FEEDBACK_BYTES:
            return (413, {'Content-Type': 'application/json; charset=utf-8'},
                    json.dumps({'error': 'payload too large',
                                'limit': MAX_FEEDBACK_BYTES}).encode('utf-8'))
        try:
            payload = json.loads((body or b'').decode('utf-8'), parse_constant=_invalid_constant)
        except (ValueError, RecursionError) as e:
            log.warning('hub: feedback 解析失败: %s', e)
            return (400, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"invalid json"}')
        try:
            counts = self.record_feedback(payload)
        except ValueError as e:
            return (400, {'Content-Type': 'application/json; charset=utf-8'},
                    json.dumps({'error': str(e)}, ensure_ascii=False).encode('utf-8'))
        return (202, {'Content-Type': 'application/json; charset=utf-8'},
                json.dumps(counts, ensure_ascii=False).encode('utf-8'))

    # ---------- 聚合（只读，契约 §4.1）----------
    def feedback_summary(self):
        """「探测判定 vs 真机结果」只读聚合 + **冲突清单**（契约 §4.1）。

        冲突两类（供人工复核，**不触发任何自动动作**）：
        - `probe_ok_device_fail`  ：服务端判可用、真机全失败 -> 疑似**假阳性**
        - `probe_fail_device_ok`  ：服务端判不可用/未知、真机成功 -> 疑似**假阴性**
        """
        deliverables = set(DELIVERABLE_PROFILES)
        agg = self.db.query(
            "SELECT channel_id, url_key, COUNT(*) AS n, "
            "SUM(CASE WHEN outcome='ok' THEN 1 ELSE 0 END) AS ok, "
            "SUM(CASE WHEN outcome='partial' THEN 1 ELSE 0 END) AS partial, "
            "SUM(CASE WHEN outcome='fail' THEN 1 ELSE 0 END) AS fail, "
            "MIN(reported_at) AS first_at, MAX(reported_at) AS last_at, "
            "MAX(app) AS app, "
            # v9：冻结字段组（NULL ≠ 0：未上报的记录一律不进这组，故用 IS NOT NULL 显式计数）
            "SUM(CASE WHEN freeze_contract_ok IS NOT NULL THEN 1 ELSE 0 END) AS frz_reported, "
            "SUM(CASE WHEN freeze_contract_ok = 1 THEN 1 ELSE 0 END) AS frz_ok, "
            "SUM(CASE WHEN freeze_contract_ok = 0 THEN 1 ELSE 0 END) AS frz_bad, "
            # 先剔除旧库中的无穷值，避免单行污染同一路线的全部正常样本。
            "TOTAL(active_seconds) FILTER (WHERE active_seconds BETWEEN -:max AND :max) AS frz_active, "
            "TOTAL(freeze_seconds) FILTER (WHERE freeze_seconds BETWEEN -:max AND :max) AS frz_seconds, "
            "TOTAL(freeze_segments) FILTER (WHERE freeze_segments BETWEEN -:max AND :max) AS frz_segments, "
            "MAX(freeze_longest_seconds) FILTER (WHERE freeze_longest_seconds BETWEEN -:max AND :max) AS frz_longest, "
            "TOTAL(freeze_long_segments) FILTER (WHERE freeze_long_segments BETWEEN -:max AND :max) AS frz_long_segments "
            'FROM playback_reports GROUP BY channel_id, url_key ORDER BY channel_id',
            {'max': sys.float_info.max})
        probe = {}
        report_keys = list({r['url_key'] for r in agg if r['url_key']})
        for start in range(0, len(report_keys), 500):
            batch = report_keys[start:start + 500]
            marks = ','.join('?' * len(batch))
            for r in self.db.query(
                    'SELECT channel_key, url_key, status, av, profile, last_verified, '
                    'quality_tier, container, encryption, drm, url '
                    f'FROM sources WHERE url_key IN ({marks})', batch):
                probe[r['url_key']] = r

        with self.cfg.lock:
            ch = self.cfg.channels
        ids = {str(key) for key in ch.get('channels') or []}
        epg_names = ch.get('epg_names') or {}
        by_channel = {}
        unknown_channels = {}
        totals = {'reports': 0, 'ok': 0, 'partial': 0, 'fail': 0,
                  'conflicts': 0, 'channels': 0, 'url_keys': 0,
                  # v9：冻结字段组的全局口径（同样区分"未上报"与"零冻结"）
                  'freeze_reported': 0, 'freeze_contract_violation': 0,
                  'freeze_seconds': 0.0, 'freeze_active_seconds': 0.0}
        for r in agg:
            cid = r['channel_id']
            if cid not in ids:
                key = cid if cid else '<null>'
                unknown_channels[key] = unknown_channels.get(key, 0) + int(r['n'] or 0)
                continue
            uk = r['url_key']
            src = probe.get(uk)
            probe_ok = bool(src and src['channel_key'] == cid and src['status'] == 'active'
                            and (src['av'] or '').lower().startswith('video')
                            and src['quality_tier'] not in ('pending', 'slow', 'rejected')
                            and src['profile'] in deliverables
                            and media3_deliverable_route(src['container'], src['encryption'],
                                                         src['drm'], src['url']))
            n = int(r['n'] or 0)
            n_ok = int(r['ok'] or 0)
            n_fail = int(r['fail'] or 0)
            # v9：冻结率 = freeze_seconds / active_seconds（仅在**上报了**的记录内计算；
            # 未上报的记录不进分子也不进分母 —— 否则"没数据"会被读成"没有冻结"）。
            frz_active = self._as_float(r['frz_active']) or 0.0
            frz_seconds = self._as_float(r['frz_seconds']) or 0.0
            freeze = {
                'reported': int(r['frz_reported'] or 0),
                'contract_ok': int(r['frz_ok'] or 0),
                'contract_violation': int(r['frz_bad'] or 0),
                'active_seconds': round(frz_active, 1),
                'freeze_seconds': round(frz_seconds, 1),
                'freeze_ratio': self._as_float(round(frz_seconds / frz_active, 4)) if frz_active > 0 else None,
                'segments': self._as_int(r['frz_segments']) or 0,
                'longest_seconds': self._as_float(r['frz_longest']),
                'long_segments': self._as_int(r['frz_long_segments']) or 0,
                'threshold_seconds': FREEZE_THRESHOLD_SECONDS,
                'long_threshold_seconds': FREEZE_REPORT_THRESHOLD_SECONDS,
            }
            conflict = None
            if probe_ok and n and n_ok == 0:
                conflict = 'probe_ok_device_fail'
            elif (not probe_ok) and n_ok > 0:
                conflict = 'probe_fail_device_ok'
            item = {
                'url_key': uk,
                'probe': 'ok' if probe_ok else ('fail' if src else 'unknown'),
                'probe_status': src.get('status') if src else None,
                'probe_profile': src.get('profile') if src else None,
                'probe_verified_at': src.get('last_verified') if src else None,
                'device': {'reports': n, 'ok': n_ok,
                           'partial': int(r['partial'] or 0), 'fail': n_fail,
                           'ok_rate': round(float(n_ok) / n, 4) if n else 0.0,
                           'first_at': r['first_at'], 'last_at': r['last_at'],
                           'app': r['app']},
                'freeze': freeze,
                'conflict': conflict,
            }
            bucket = by_channel.setdefault(cid, {'channel_id': cid,
                                                 'display': epg_names.get(cid, cid),
                                                 'routes': []})
            bucket['routes'].append(item)
            totals['reports'] += n
            totals['ok'] += n_ok
            totals['partial'] += int(r['partial'] or 0)
            totals['fail'] += n_fail
            totals['url_keys'] += 1
            totals['freeze_reported'] += freeze['reported']
            totals['freeze_contract_violation'] += freeze['contract_violation']
            totals['freeze_seconds'] = round(totals['freeze_seconds'] + frz_seconds, 1)
            totals['freeze_active_seconds'] = round(
                totals['freeze_active_seconds'] + frz_active, 1)
            if conflict:
                totals['conflicts'] += 1

        conflicts = []
        channels = []
        for cid in sorted(by_channel):
            bucket = by_channel[cid]
            bucket['routes'].sort(key=lambda x: -x['device']['reports'])
            bucket['conflicts'] = [x['url_key'] for x in bucket['routes']
                                   if x['conflict']]
            channels.append(bucket)
            for x in bucket['routes']:
                if x['conflict']:
                    conflicts.append({'channel_id': cid, 'reason': x['conflict'],
                                      'url_key': x['url_key'],
                                      'probe': x['probe'],
                                      'device': x['device']})
        totals['channels'] = len(channels)
        for key in ('freeze_seconds', 'freeze_active_seconds'):
            totals[key] = self._as_float(totals[key]) or 0.0
        _seq, generated_at = self._seq_and_generated_at()
        return {
            'hub_schema': HUB_SCHEMA,
            'generated_at': generated_at,
            'note': ('v1：回流仅用于记录与只读聚合，不作为删除/降级/拉黑任何源的依据'
                     '（HUB_CONTRACT_V1 §4.1）'),
            'totals': totals,
            'conflicts': conflicts,
            'unknown_channel_ids': unknown_channels,
            # v1.1 §4：协议级事件（notices）也要看得见 —— `schema_unsupported` 意味着
            # 客户端正在拒绝应用订阅，属需要人工介入的信号，不能只躺在日志里。
            'notices': self.notice_summary(),
            'channels': channels,
        }

    def notice_summary(self):
        """按 `code` 聚合协议级事件（只读；契约 §4 / §5.2）。"""
        rows = self.db.query(
            'SELECT code, COUNT(*) AS n, MIN(reported_at) AS first_at, '
            'MAX(reported_at) AS last_at, MAX(client) AS client, MAX(app) AS app, '
            'MAX(detail) AS detail '
            'FROM hub_notices GROUP BY code ORDER BY n DESC, code')
        by_code = []
        unknown = []
        for r in rows:
            item = {'code': r['code'], 'count': int(r['n'] or 0),
                    'first_at': r['first_at'], 'last_at': r['last_at'],
                    'client': r['client'], 'app': r['app'],
                    'sample_detail': r['detail']}
            if r['code'] in NOTICE_CODES:
                by_code.append(item)
            else:
                unknown.append(item)
        return {'by_code': by_code, 'unknown_code': unknown,
                'total': sum(x['count'] for x in by_code + unknown)}

    # ---------- url_key 测试向量（契约 §2.5，只读，不参与 seq）----------
    def vectors_path(self):
        primary = os.path.join(self.cfg.root, 'docs', 'urlkey_vectors.json')
        if os.path.isfile(primary):
            return primary
        with self.cfg.lock:
            db_path = self.cfg.db_path
        secondary = os.path.join(os.path.dirname(db_path), 'urlkey_vectors.json')
        if os.path.isfile(secondary):
            return secondary
        data_fallback = os.path.join(self.cfg.root, 'data', 'urlkey_vectors.json')
        if data_fallback != secondary and os.path.isfile(data_fallback):
            return data_fallback
        return primary

    def vectors_response(self, if_none_match=None):
        """`GET /api/hub/v1/urlkey-vectors` -> (code, headers, body)。

        内容 = `docs/urlkey_vectors.json`（由 `tools/export_urlkey_vectors.py` 用
        服务端权威实现生成）。**只读、无鉴权、不参与 seq**（契约 §2.5 / §3）。
        文件缺失或损坏 -> 404/500 并记日志（绝不返回半截数据：客户端要拿它当
        "禁止上线"的门禁，不能给它一个看起来合法但缺项的数组）。
        """
        path = self.vectors_path()
        try:
            with open(path, 'rb') as f:
                raw = f.read()
        except OSError as e:
            log.error('hub: 向量文件不可读 %s (%s)', path, e)
            return (404, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"vectors not available"}')
        try:
            parsed = json.loads(raw.decode('utf-8'))
        except (ValueError, UnicodeDecodeError) as e:
            log.error('hub: 向量文件损坏 %s (%s)', path, e)
            return (500, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"vectors file corrupted"}')
        if not isinstance(parsed, list) or not parsed:
            log.error('hub: 向量文件格式非法（应为非空数组）%s', path)
            return (500, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"vectors file malformed"}')
        if not all(isinstance(e, dict) for e in parsed):
            log.error('hub: 向量文件格式非法（元素应为对象）%s', path)
            return (500, {'Content-Type': 'application/json; charset=utf-8'},
                    b'{"error":"vectors file malformed"}')
        body = self.encode(parsed)
        etag = self.etag_of(body)
        headers = {'Content-Type': 'application/json; charset=utf-8',
                   'ETag': etag, 'X-Hub-Vectors': str(len(parsed))}
        if self.etag_matches(if_none_match, etag):
            return 304, headers, b''
        return 200, headers, body

    def summary_response(self):
        body = self.encode(self.feedback_summary())
        return (200, {'Content-Type': 'application/json; charset=utf-8'}, body)


def _log_field(value, limit=80):
    """请求里的自由文本进日志前压成一行。

    订阅查询参数没有鉴权。回流字段虽然要 Bearer，但仍由对端给出。
    换行留在 ``%s`` 里会在审计日志中另起一条，看起来像服务端自己的记录。
    """
    if value is None:
        return ''
    text = ''.join(' ' if ord(ch) < 32 or ord(ch) == 127 else ch for ch in str(value))
    text = ' '.join(text.split())
    if len(text) > limit:
        text = text[:limit] + '...'
    return text


def _s(v):
    """任意值 -> 去空白字符串或 None（落库前的宽松归一，不抛异常）。"""
    if v is None:
        return None
    s = str(v).strip()
    return s or None


def _bearer_ok(auth_header, token):
    """`Authorization: Bearer <token>` 常量时间比对。"""
    if not auth_header:
        return False
    parts = str(auth_header).strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != 'bearer':
        return False
    return hmac.compare_digest(parts[1].strip().encode('utf-8'),
                               str(token).encode('utf-8'))
