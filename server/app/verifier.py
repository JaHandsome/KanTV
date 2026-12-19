"""Candidate and in-service media verification with bounded sampling."""
import datetime
import hashlib
import http.client
import json
import re
import threading
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from urllib.parse import urljoin, urlparse, urlsplit

from app import bitstream, urlkey
from app.bitstream import parse_ts, quality_label_for
from app.flv import FLV_MAX_BYTES, FLV_MIN_BITRATE_KBPS, sample_flv, supported_codecs, verified_hd
from app.manifests import best_variant, dash_track, parse_media_playlist
from app.delivery import (REVERIFY_AFTER_META_PREFIX, active_routes, available_lines, channel_scope,
                          landing_key, parse_clearkey, pending_channels, select_lines)

from app.config import DEFAULT_RULES, DEFAULT_SETTINGS, effective_quality_for_channel, throughput_max_bytes
from app.db import delivery_profile, iso_plus_hours, iso_plus_seconds, query_in_batches, utcnow
from app.throughput import (THROUGHPUT_CLEAN_RATIO, THROUGHPUT_REALTIME_RATIO, is_slow_ratio,
                            dual_qualified, is_slow_window, is_transport_reason, queue_factor, throughput_factor)
from app.range_probe import RangeSample, plain_playlist
from app.logutil import get_logger, redact_exc
from app.net import (NetClient, NetBodyLimitError, completed_probes, ipv6_disabled,
                     retryable_status, stopping)
from app.parser import ChannelParser, clearkey_kid

log = get_logger('verifier')

# P1-C：失败候选退避 —— 连续 fail >=2 次进入指数冷却（3 天 -> 7 天 -> 30 天）；
# 致命 HTTP 状态码（403 拒绝/404 下线）直接长冷却，短期无恢复意义。
BACKOFF_DAYS = [3, 7, 30]
COOLDOWN_CODES = (403, 404)
COOLDOWN_DAYS = 30
MEDIA_PROBE_SECONDS = 45
MEDIA_PLAYLIST_REFRESH_WAIT_SECONDS = 2.0
RETRYABLE_MEDIA_REASONS = ('slow', 'incomplete_samples')
_DERIVED_QUALITY_REASONS = frozenset({
    'below_min_resolution', 'low_bitrate', 'slow', 'no_audio', 'audio_only',
    'unverified_resolution', 'unsupported_codec',
})
# Only these floors accept width-based labels. SD and 720p labels do not prove height.
RESOLUTION_LABELS = {1080: ('1080p', '4K'), 2160: ('4K',)}
# 在役源连续三次暂时性失败才降级，每次确认都受按源冷却保护。
DEFAULT_REVERIFY_CONFIRM_S = 600.0
RECOVERY_BATCH_LIMIT = 20
UNCOVERED_RETRY_SECONDS = 15 * 60


def _now_utc():
    return datetime.datetime.now(datetime.timezone.utc)


def _utc_iso(dt=None):
    if dt is None:
        dt = _now_utc()
    return dt.strftime('%Y-%m-%dT%H:%M:%SZ')


def _utc_iso_after(seconds):
    dt = _now_utc() + datetime.timedelta(seconds=seconds)
    # 向上取整到整秒，避免截断微秒导致唤醒时刻早于 reverify_after:<sid>
    if dt.microsecond:
        dt = dt.replace(microsecond=0) + datetime.timedelta(seconds=1)
    return dt.strftime('%Y-%m-%dT%H:%M:%SZ')


def _parse_utc_iso(value):
    try:
        return datetime.datetime.strptime(str(value), '%Y-%m-%dT%H:%M:%SZ').replace(
            tzinfo=datetime.timezone.utc)
    except (TypeError, ValueError):
        return None

# 探测结果 type -> container（record() 在探针未显式给 container 时的兜底推断）
_CONTAINER_BY_TYPE = {'HLS': 'hls', 'FLV': 'flv', 'DASH': 'dash', 'unsupported': ''}

# --- DASH / ClearKey（HK MPD 路线，HK_MPD_ROUTE_DESIGN §5） ---
# ClearKey 的标准 keyformat UUID（media3 ClearKey 配置用；与 discovery 清单落库同一常量值）
CLEARKEY_KEYFORMAT = 'urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e'
# ContentProtection@schemeIdUri：cenc 通用保护标识（携带 cenc:default_KID）
_MP4PROTECTION = 'urn:mpeg:dash:mp4protection:2011'
# 其他 DRM scheme 识别（schemeIdUri 含 system id 或名字即认；仅用于"裸 MPD"回退分类）
_WIDEVINE_ID = 'edef8ba9-79d6-4ace-a3c8-27dcd51d21ed'
_PLAYREADY_ID = '9a04f079-9840-4286-ab92-e65be0885f95'
_CLEARKEY_ID = 'e2719d58-a985-b3c9-781a-b030af78d30e'
# 实测（2026-09-10）：TVB TVB Plus 的 MPD（SegmentTimeline 密集）约 975KB > 设计稿的 512KB，
# 按 512KB 抓取会被截断致 XML 解析失败。MPD 抓取下限抬到 4MB（正文仍很小，仅防截断）。
_MPD_FETCH_LIMIT = 4 * 1024 * 1024


def _fail_result(exc, why_prefix=''):
    """探测异常 -> 失败结果 dict；HTTPError 携带状态码供退避判定（P1-C）。"""
    out = {'alive': False, 'why': why_prefix + type(exc).__name__}
    code = getattr(exc, 'code', None)
    if code is not None:
        out['code'] = int(code)
    return out


def _fetch_ex(net, url, ua, limit, **kwargs):
    """取 (status, body, content_type, final_url)。

    优先用 ``NetClient.fetch_ex``（暴露 302 后的最终 URL —— DASH 分片/init 与 HLS 变体
    的 base 必须用最终落点，否则 302 源全部 403，见 HK_MPD_ROUTE_DESIGN §5 / H1 实测）；
    离线测试桩只实现 ``fetch`` 时退化为 final_url=请求 URL（既有单测行为逐字不变）。
    """
    fx = getattr(net, 'fetch_ex', None)
    if fx is not None:
        st, body, ct, final = fx(url, ua=ua, limit=limit, **kwargs)
        return st, body, ct, (final or url)
    st, body, ct = net.fetch(url, ua=ua, limit=limit, **kwargs)
    return st, body, ct, url


class _RoundNet:
    """每次请求都按本轮剩余时间收紧预算，不延长 NetClient 的单次默认预算。"""

    def __init__(self, net, deadline, timeout, media_semaphore=None):
        self.net = net
        self.cfg = getattr(net, 'cfg', None)
        self.deadline = deadline
        self.timeout = timeout
        self.media_semaphore = media_semaphore
        self.request_budget = NetClient._default_budget(timeout)

    def enc(self, url):
        return self.net.enc(url)

    def _budget(self):
        remaining = self.deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError('验证预算已耗尽')
        return min(remaining, self.request_budget)

    def fetch_ex(self, url, ua, limit, **kwargs):
        return _fetch_ex(self.net, url, ua, limit, budget_s=self._budget(), **kwargs)

    def fetch(self, url, ua, limit):
        return self.net.fetch(url, ua=ua, limit=limit, budget_s=self._budget())


def _tag_local(tag):
    """ElementTree tag -> 去命名空间前缀的本地名（'{ns}MPD' -> 'MPD'）。"""
    return tag.split('}', 1)[1] if '}' in tag else tag


def _iter_local(root, name):
    """迭代本地名 == name 的全部元素（忽略命名空间前缀）。"""
    for e in root.iter():
        if _tag_local(e.tag) == name:
            yield e


def _attr_local(elem, name):
    """取元素属性（忽略命名空间前缀：``cenc:default_KID`` 与 ``default_KID`` 等价）。"""
    if elem is None:
        return None
    if name in elem.attrib:
        return elem.attrib[name]
    for k, v in elem.attrib.items():
        if k.split('}', 1)[-1] == name:
            return v
    return None


# =====================================================================================
# P0 收口 R1：纯 Python AES-128-CBC（标准库无 AES，D5 禁新增第三方依赖）
# 参考：FIPS-197（AES 分组密码）、RFC 8216 §4.3.2.4/§5.2（HLS 加密与 IV 推导）
# =====================================================================================
_AES_SBOX_HEX = (
    '637c777bf26b6fc53001672bfed7ab76'
    'ca82c97dfa5947f0add4a2af9ca472c0'
    'b7fd9326363ff7cc34a5e5f171d83115'
    '04c723c31896059a071280e2eb27b275'
    '09832c1a1b6e5aa0523bd6b329e32f84'
    '53d100ed20fcb15b6acbbe394a4c58cf'
    'd0efaafb434d338545f9027f503c9fa8'
    '51a3408f929d38f5bcb6da2110fff3d2'
    'cd0c13ec5f974417c4a77e3d645d1973'
    '60814fdc222a908846eeb814de5e0bdb'
    'e0323a0a4906245cc2d3ac629195e479'
    'e7c8376d8dd54ea96c56f4ea657aae08'
    'ba78252e1ca6b4c6e8dd741f4bbd8b8a'
    '703eb5664803f60e613557b986c11d9e'
    'e1f8981169d98e949b1e87e9ce5528df'
    '8ca1890dbfe6426841992d0fb054bb16')
_AES_SBOX = bytes.fromhex(_AES_SBOX_HEX)
# 逆 S-box 由正 S-box 反查生成（避免手抄出错）
_inv = bytearray(256)
for _i, _v in enumerate(_AES_SBOX):
    _inv[_v] = _i
_AES_INV_SBOX = bytes(_inv)
del _inv, _i, _v
_AES_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)


def _gf_mul(a, b):
    """GF(2^8) 乘法（模不可约多项式 0x11b，供 InvMixColumns 使用）。"""
    p = 0
    for _ in range(8):
        if b & 1:
            p ^= a
        hi = a & 0x80
        a = (a << 1) & 0xFF
        if hi:
            a ^= 0x1B
        b >>= 1
    return p


def _expand_key(key):
    """AES-128 key expansion：返回 11 个 16 字节轮密钥（11 轮，FIPS-197 §5.2）。

    key 必须 16 字节（否则抛 ValueError）。轮密钥字节序与状态列序对齐，
    故第 r 轮密钥 = w[4r..4r+3] 依次拼接。
    """
    if len(key) != 16:
        raise ValueError('AES-128 key 必须为 16 字节 (got %d)' % len(key))
    nk, nr = 4, 10
    w = [list(key[4 * i:4 * i + 4]) for i in range(nk)]
    for i in range(nk, 4 * (nr + 1)):
        temp = list(w[i - 1])
        if i % nk == 0:
            temp = temp[1:] + temp[:1]                 # RotWord
            temp = [_AES_SBOX[b] for b in temp]        # SubWord
            temp[0] ^= _AES_RCON[i // nk - 1]
        w.append([w[i - nk][j] ^ temp[j] for j in range(4)])
    rk = []
    for r in range(nr + 1):
        blk = bytearray()
        for c in range(4):
            blk += bytes(w[4 * r + c])
        rk.append(bytes(blk))
    return rk


def _add_round_key(state, rk):
    """就地 AddRoundKey：state 与轮密钥逐字节异或。"""
    for i in range(16):
        state[i] ^= rk[i]


def _inv_shift_rows(state):
    """InvShiftRows：第 r 行循环右移 r 字节（列主序扁平下标 = r + 4*c）。"""
    out = list(state)
    for r in range(4):
        for c in range(4):
            out[r + 4 * c] = state[r + 4 * ((c - r) % 4)]
    return out


def _inv_mix_columns(state):
    """InvMixColumns：每列左乘固定多项式 {0e,0b,0d,09}（就地）。"""
    for c in range(4):
        a0, a1, a2, a3 = state[4 * c], state[4 * c + 1], state[4 * c + 2], state[4 * c + 3]
        state[4 * c] = _gf_mul(a0, 14) ^ _gf_mul(a1, 11) ^ _gf_mul(a2, 13) ^ _gf_mul(a3, 9)
        state[4 * c + 1] = _gf_mul(a0, 9) ^ _gf_mul(a1, 14) ^ _gf_mul(a2, 11) ^ _gf_mul(a3, 13)
        state[4 * c + 2] = _gf_mul(a0, 13) ^ _gf_mul(a1, 9) ^ _gf_mul(a2, 14) ^ _gf_mul(a3, 11)
        state[4 * c + 3] = _gf_mul(a0, 11) ^ _gf_mul(a1, 13) ^ _gf_mul(a2, 9) ^ _gf_mul(a3, 14)


def _aes_decrypt_block(block, round_keys):
    """单块 AES-128 解密（FIPS-197 InvCipher）。

    AddRoundKey(rk10) -> 9×(InvShiftRows/InvSubBytes/AddRoundKey/InvMixColumns)
    -> InvShiftRows/InvSubBytes/AddRoundKey(rk0)。
    """
    if len(block) != 16:
        raise ValueError('AES 分组必须为 16 字节 (got %d)' % len(block))
    s = list(block)
    _add_round_key(s, round_keys[10])
    for rnd in range(9, 0, -1):
        s = _inv_shift_rows(s)
        s = [_AES_INV_SBOX[b] for b in s]
        _add_round_key(s, round_keys[rnd])
        _inv_mix_columns(s)
    s = _inv_shift_rows(s)
    s = [_AES_INV_SBOX[b] for b in s]
    _add_round_key(s, round_keys[0])
    return bytes(s)


def _pkcs7_unpad(data):
    """去除 PKCS7 填充（仅整段解密时使用；前缀解密不得去填充，见 §6.3）。"""
    if not data:
        return data
    pad = data[-1]
    if 1 <= pad <= 16 and data[-pad:] == bytes([pad]) * pad:
        return data[:-pad]
    return data


def _aes_cbc_decrypt(ciphertext, key, iv, max_bytes=None):
    """纯 Python AES-128-CBC 解密（§6.3）。

    - key/iv 必须 16 字节、密文长度必须 16 字节对齐，否则抛 ValueError；
    - max_bytes 非 None 时**仅解密前 ceil(max_bytes/16) 个块**：CBC 链式要求从块 0
      顺序解密（无法只解第 k 块），且**不做 PKCS7 去填充**（分片真正的 padding 只在
      整段末尾，前缀去填充会破坏 TS/fMP4 结构）；
    - max_bytes 为 None 时解密全段并做 PKCS7 去填充。
    """
    if len(key) != 16:
        raise ValueError('AES-128 key 必须为 16 字节')
    if len(iv) != 16:
        raise ValueError('IV 必须为 16 字节')
    if len(ciphertext) % 16 != 0:
        raise ValueError('密文长度必须 16 字节对齐')
    rk = _expand_key(key)
    total = len(ciphertext) // 16
    if max_bytes is None:
        nblocks = total
    else:
        nblocks = min((int(max_bytes) + 15) // 16, total)
    out = bytearray()
    prev = iv
    for i in range(nblocks):
        blk = ciphertext[i * 16:(i + 1) * 16]
        dec = _aes_decrypt_block(blk, rk)
        out += bytes(a ^ b for a, b in zip(dec, prev))
        prev = blk
    if max_bytes is None:
        return _pkcs7_unpad(bytes(out))
    return bytes(out[:int(max_bytes)])


def _parse_hls_iv(iv_str):
    """HLS 显式 IV（`0x` + 32 位十六进制）-> 16 字节；缺失/非法返回 None。"""
    if not iv_str:
        return None
    s = iv_str.strip()
    if s[:2].lower() == '0x':
        s = s[2:]
    if len(s) != 32:
        return None
    try:
        return bytes.fromhex(s)
    except ValueError:
        return None


def _derive_hls_iv(media_sequence, seg_index, explicit_iv):
    """HLS IV 处理（RFC 8216 §5.2）：显式 IV 优先；缺省用
    (media_sequence + seg_index) 的 128-bit 大端表示（前导补零）。"""
    if explicit_iv is not None:
        return explicit_iv
    return (int(media_sequence) + int(seg_index)).to_bytes(16, 'big')


# ---------- #EXT-X-KEY 解析（P0 R1，纯函数、零依赖） ----------
_EXT_X_KEY_ATTR_RE = re.compile(r'([A-Za-z0-9-]+)=("[^"]*"|[^,]*)')


def parse_ext_x_key(playlist_text):
    """单次遍历媒体清单，返回【与分片下标对齐】的密钥视图（RFC 8216 §4.3.2.4）。

    修正 PRD FR-1 "以最后一个 KEY 为准" 的错误口径（设计 §8-⑧）：#EXT-X-KEY 只作用于
    其后所有分片，直到下一个 KEY；METHOD=NONE 之后的分片 keys[i]=None。逐行扫描，
    遇非注释行（分片 URI）即把"当前生效 KEY"追加进 keys，保证 keys 与 segs 同序同长。

    maps 与 segs 同序，每项记录初始化段 URI 及 MAP 声明时的 KEY，未声明时为 None。
    每个 KEY dict：{'method','uri','iv','keyformat','keyformatversions'}。
    """
    segs, keys, maps, all_keys = [], [], [], []
    discontinuities = set()
    current_map = None
    media_sequence = 0
    current = None
    for raw in (playlist_text or '').splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith(('#EXT-X-KEY:', '#EXT-X-MAP:')):
            body = line.split(':', 1)[1]
            attrs = {}
            for m in _EXT_X_KEY_ATTR_RE.finditer(body):
                name = m.group(1).upper()
                val = m.group(2)
                if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
                    val = val[1:-1]
                attrs[name] = val
            if line.startswith('#EXT-X-MAP:'):
                current_map = (attrs.get('URI', '').strip(), current)
                continue
            key = {
                'method': (attrs.get('METHOD') or '').strip(),
                'uri': (attrs.get('URI') or '').strip(),
                'iv': (attrs.get('IV') or '').strip(),
                'keyformat': (attrs.get('KEYFORMAT') or '').strip(),
                'keyformatversions': (attrs.get('KEYFORMATVERSIONS') or '').strip(),
            }
            all_keys.append(key)
            current = None if key['method'].upper() == 'NONE' else key
        elif line == '#EXT-X-DISCONTINUITY':
            discontinuities.add(len(segs))
        elif line.startswith('#EXT-X-MEDIA-SEQUENCE'):
            try:
                media_sequence = int(line.split(':', 1)[1].strip())
            except (IndexError, ValueError):
                media_sequence = 0
        elif not line.startswith('#'):
            segs.append(line)
            keys.append(current)
            maps.append(current_map)
    return {'keys': keys, 'segs': segs, 'maps': maps, 'media_sequence': media_sequence,
            'all': all_keys, 'discontinuities': discontinuities}


# DRM KEYFORMAT 识别：既有可读子串（widevine / playready），也有标准 UUID 形态
# （HLS KEYFORMAT 实际下发的是 urn:uuid:...，不含可读名）。
_WIDEVINE_HINTS = ('widevine', 'edef8ba9-79d6-4ace-a3c8-27dcd51d21ed')
_PLAYREADY_HINTS = ('playready', '9a04f079-9840-4286-ab92-e65be0885f95')


def classify_encryption(key):
    """把"作用于被测分片的那一条 KEY"归约为 (encryption, drm, keyformat)。

    key=None / METHOD=NONE           -> ('', '', '')
    AES-128                          -> ('aes128', '', kf)            # 密钥在清单内，非 DRM
    SAMPLE-AES + identity/缺省 kf    -> ('sample-aes', '', kf)        # D1：客户端暂不支持
    SAMPLE-AES(-CTR) + widevine urn  -> ('cenc'|'cbcs', 'widevine', kf)
    SAMPLE-AES(-CTR) + playready urn -> ('cenc'|'cbcs', 'playready', kf)
    约定：SAMPLE-AES -> cbcs（AES-CBC 模式），SAMPLE-AES-CTR -> cenc（AES-CTR）。
    """
    if not key:
        return ('', '', '')
    method = (key.get('method') or '').upper()
    kf = key.get('keyformat') or ''
    if method in ('', 'NONE'):
        return ('', '', '')
    if method == 'AES-128':
        return ('aes128', '', kf)
    if method in ('SAMPLE-AES', 'SAMPLE-AES-CTR'):
        kfl = kf.lower()
        if not kfl or 'identity' in kfl:
            return ('sample-aes', '', kf)
        enc = 'cenc' if method == 'SAMPLE-AES-CTR' else 'cbcs'
        if any(h in kfl for h in _WIDEVINE_HINTS):
            return (enc, 'widevine', kf)
        if any(h in kfl for h in _PLAYREADY_HINTS):
            return (enc, 'playready', kf)
        return (enc, 'cenc-unknown', kf)
    return ('', '', kf)


# ---------- 能力门禁（P0 R4，纯函数） ----------
def build_caps_required(container, encryption, drm):
    """源侧客观事实 -> 客户端能力需求（"播这个源需要客户端具备什么"）。

    ('hls','sample-aes','')     -> {'hls_sample_aes': True}
    ('hls','aes128','')         -> {}            # media3 原生即支持，无需求
    ('dash','cenc','clearkey')  -> {'dash_clearkey': True}
    ('hls','cenc','widevine')   -> {'hls_cenc': True, 'widevine': True}
    """
    req = {}
    enc = (encryption or '').lower()
    drm = (drm or '').lower()
    if enc == 'sample-aes':
        req['hls_sample_aes'] = True
    elif enc in ('cenc', 'cbcs'):
        if container == 'hls':
            req['hls_cenc'] = True
        if drm == 'clearkey':
            req['dash_cbcs_clearkey' if enc == 'cbcs' else 'dash_clearkey'] = True
        if drm == 'widevine':
            req['widevine'] = True
        if drm == 'playready':
            req['playready'] = True
    return req


def check_caps(caps_required, client_caps):
    """能力门禁：返回 (allowed, missing_key)。

    保守失败：client_caps 非 dict / 缺 'version' / 缺 'caps' -> (False,'caps_config_invalid')
    并记 ERROR；caps_required 为空（明文/AES-128）恒通过，明文源不受配置缺失影响。
    否则逐项检查 caps_required ⊆ client_caps['caps']，返回首个缺失（或 false）键。
    """
    if not caps_required:
        return (True, '')
    if (not isinstance(client_caps, dict) or 'version' not in client_caps
            or not isinstance(client_caps.get('caps'), dict)):
        log.error('客户端能力集缺失或非法(client_caps), 保守失败: 不判 ok, 加密源转 need_client_cap')
        return (False, 'caps_config_invalid')
    caps = client_caps['caps']
    for k in sorted(caps_required):
        if not caps.get(k):
            return (False, k)
    return (True, '')


def _settings_from_net(net):
    """从 NetClient 取 settings（离线 FakeNet 无 cfg 时返回空 dict）。"""
    cfg = getattr(net, 'cfg', None)
    s = getattr(cfg, 'settings', None)
    return s if isinstance(s, dict) else {}


def _rules_from_net(net):
    """从 NetClient 取 rules（离线 FakeNet 无 cfg 时返回空 dict）。"""
    cfg = getattr(net, 'cfg', None)
    r = getattr(cfg, 'rules', None)
    return r if isinstance(r, dict) else {}


def _is_signed_url(url, params):
    """URL query 参数名做【大小写不敏感 + 精确匹配】（禁子串，否则 sign 命中 design）。

    明确不含 key/authid（静态访问 key，非时效签名，见设计 §4.1）。
    """
    wanted = {str(p).lower() for p in (params or [])}
    if not wanted:
        return False
    query = urlparse(url or '').query
    names = {part.split('=', 1)[0].lower() for part in query.split('&') if part}
    return bool(names & wanted)


def _resolve_aes(net, base, ua, key, media_sequence, seg_index, probe_bytes, metrics):
    """保留密钥请求的异常类型和 HTTP 状态，缺失或长度错误不重试。"""
    if not key or not key.get('uri'):
        return None
    uri = key['uri']
    kurl = urljoin(base, net.enc(uri) if not uri.startswith('http') else uri)
    _, kdata, _, _ = metrics.fetch(net, kurl, ua, 64)
    if len(kdata) != 16:
        return None
    iv = _derive_hls_iv(media_sequence, seg_index, _parse_hls_iv(key.get('iv')))
    return {'key': bytes(kdata), 'iv': iv, 'max_bytes': int(probe_bytes)}


def ts_judge(data):
    """TS 分片判定：video(TS:...)/audio-only(TS:...)/TS未判定。"""
    if len(data) < 188:
        return '分片过小(%dB)' % len(data)
    types, vids, auds = parse_ts(data) or ([], 0, 0)
    v = [t for t in types if '视频' in t]
    a = [t for t in types if t not in v]
    if v and vids:
        return 'video(TS:%s)' % ','.join(sorted(set(v)))
    if a and not vids and auds:
        return 'audio-only(TS:%s)' % ','.join(sorted(set(a)))
    if vids >= 3:
        return 'video(TS:PES视频%d处)' % vids
    if auds >= 10 and vids < 3:
        return 'audio-only(TS:音频PES%d/视频%d)' % (auds, vids)
    if auds >= 3 and vids == 0:
        return 'audio-only(TS:PES音频%d处)' % auds
    return 'TS未判定(v%d/a%d)' % (vids, auds)


def mp4_judge(data):
    """Only inspect boxes, never codec-like strings in mdat."""
    box = data[4:8]
    tag = 'fMP4(%s)' % box.decode() if box in (b'ftyp', b'styp', b'moof') else 'mp4碎片'
    info = bitstream.inspect_mp4(data)
    if info and info['has_video']:
        return 'video(%s:%s)' % (tag, info['video_codec'] or 'unknown')
    if info and info['has_audio']:
        return 'audio-only(%s:%s)' % (tag, info['audio_codec'])
    return '%s:未知编码' % tag


def sniff_segment(net, url, ua, depth=0, limit=393216, aes=None):
    """分片内容嗅探：嵌套 m3u8 跟随 + TS/fMP4/ADTS 判定。

    P1-H：limit 从配置 probe_fetch_limit 传入（原硬编码 393216）。
    P0 R1：aes={'key':bytes,'iv':bytes,'max_bytes':int} 时先取密文，仅解密前
    ceil(max_bytes/16) 个块（不去填充）后交现有 ts_judge()/mp4_judge() 判编码；
    长度非对齐/解密失败 -> 返回 'aes-undecryptable:<原因>'（不抛异常）。
    """
    try:
        _st, data, ct = net.fetch(url, ua=ua, limit=limit)
    except Exception as e:  # noqa: BLE001
        return 'sniff-fail:' + type(e).__name__
    if aes:
        try:
            if len(data) < 16 or len(data) % 16 != 0:
                return 'aes-undecryptable:not-aligned'
            data = _aes_cbc_decrypt(data, aes['key'], aes['iv'],
                                    max_bytes=aes.get('max_bytes'))
        except (ValueError, KeyError, TypeError) as e:  # noqa: BLE001
            return 'aes-undecryptable:%s' % (e,)
    data = data.removeprefix(b'\xef\xbb\xbf')
    if len(data) < 1000:
        if data.startswith(b'#EXTM3U'):
            if depth >= 4:
                return '嵌套过深'
            lines = [l.strip() for l in data.decode('utf-8', 'ignore').splitlines() if l.strip()]
            uri = next((x for x in lines if not x.startswith('#')), None)
            if not uri:
                return '嵌套空列表'
            nu = urljoin(url, net.enc(uri) if not uri.startswith('http') else uri)
            r = sniff_segment(net, nu, ua, depth + 1, limit=limit)
            return r + '(嵌套%d)' % (depth + 1) if not r.endswith(')') else r + '|嵌套%d' % (depth + 1)
        if len(data) < 100:
            return '分片过小(%dB)' % len(data)
        if b'<!DOCTYPE' in data or b'<html' in data.lower():
            return 'html页'
        return '分片过小(%dB,%s)' % (len(data), ct[:18])
    if data[:3] == b'ID3' or (data[0] == 0xFF and (data[1] & 0xE0) == 0xE0):
        return 'audio-only(ADTS/MP3)'
    if data[:4] == b'\x1a\x45\xdf\xa3':
        return 'webm/mkv'
    if data[4:8] in (b'ftyp', b'styp', b'moof'):
        return mp4_judge(data)
    if data[0] == 71 and data[188] == 71:
        return ts_judge(data)
    return '未知内容(%dB,%s)' % (len(data), ct[:18])


class _ProbeTiming:
    """One source only. Network clocks start after the local site and network gates."""

    def __init__(self):
        self.playlist_ms = None
        self.startup_s = 0.0
        self.first = None

    def fetch(self, net, url, ua, limit, *, playlist=False):
        raw = net.net if isinstance(net, _RoundNet) else net
        if not isinstance(raw, NetClient):
            return _fetch_ex(net, url, ua, limit)
        timing = {}
        started = time.monotonic()
        response = _fetch_ex(net, url, ua, limit, timing=timing)
        elapsed = time.monotonic() - timing.get('request_start', started)
        if playlist:
            self.playlist_ms = (self.playlist_ms or 0) + round(elapsed * 1000)
        if self.first is None:
            self.startup_s += elapsed
        return response

    def segment(self):
        # A failed first request may have received a partial body or no bytes at all.
        # Later attempts must never fill in or overwrite its timestamps.
        timing = {}
        if self.first is None:
            self.first = timing
        return timing

    def refresh(self, round_deadline):
        # Refresh restarts startup timing but all playlist requests count toward playlist_ms.
        if time.monotonic() >= round_deadline:
            raise _RoundExpired
        self.startup_s = 0.0


def _playlist_net(net):
    """清单请求只受单次请求预算和整轮截止时间约束。"""
    started = time.monotonic()
    if isinstance(net, _RoundNet):
        return net, net.deadline, _ProbeTiming()
    deadline = started + MEDIA_PROBE_SECONDS
    if isinstance(net, NetClient):
        net = _RoundNet(net, deadline, net.cfg.settings['limits']['timeout_s'])
    return net, deadline, _ProbeTiming()


class _RoundExpired(TimeoutError):
    """媒体采样尚未开始就耗尽整轮预算，不能记为单源失败。"""


@contextmanager
def _media_phase(net, round_deadline):
    """每个源只排队一次，拿到名额后再为全部音视频请求计时。"""
    if not isinstance(net, _RoundNet):
        yield net, round_deadline, 0.0
        return
    gate = net.media_semaphore
    entered_at = time.monotonic()
    if gate is not None:
        remaining = round_deadline - entered_at
        if remaining <= 0 or not gate.acquire(timeout=remaining):
            raise _RoundExpired
    try:
        acquired_at = time.monotonic() if gate is not None else entered_at
        if acquired_at >= round_deadline:
            raise _RoundExpired
        deadline = min(acquired_at + MEDIA_PROBE_SECONDS, round_deadline)
        yield _RoundNet(net.net, deadline, net.timeout), deadline, acquired_at - entered_at
    finally:
        if gate is not None:
            gate.release()


def _sample(net, url, ua, size, deadline, timing=None, range_sample=None):
    """Time one complete segment within the source's existing media slot."""
    started = time.monotonic()
    if isinstance(net, _RoundNet):
        deadline = min(deadline, net.deadline)
    if started >= deadline:
        raise TimeoutError
    if timing is None:
        timing = {}
    raw = net.net if isinstance(net, _RoundNet) else net
    if isinstance(raw, NetClient):
        budget = min(deadline - started, net._budget() if isinstance(net, _RoundNet) else 15)
        _, body, _, final = raw.fetch_ex(url, ua=ua, limit=size, budget_s=budget,
                                         require_complete=True, timing=timing, range_sample=range_sample)
    else:
        _, body, _, final = _fetch_ex(net, url, ua, size)
        if len(body) >= size:
            raise NetBodyLimitError('partial sample')
    started = timing.setdefault('request_start', started)
    elapsed = time.monotonic() - started
    if not body:
        raise ValueError('empty segment')
    first = timing.get('first_byte')
    return body, elapsed * 1000, round((first - started) * 1000) if first is not None else None, final


def _inspect(data, init):
    # Multiple timestamp providers may prepend ID3 tags to a single audio frame.
    offset = 0
    for _ in range(8):
        if not data.startswith(b'ID3', offset):
            break
        header = data[offset:offset + 10]
        if len(header) != 10 or any(b & 128 for b in header[6:]):
            return None
        size = sum(b << shift for b, shift in zip(header[6:], (21, 14, 7, 0)))
        offset += 10 + size
        if header[3] == 4 and header[5] & 0x10:
            offset += 10
        if offset > len(data):
            return None
    if data.startswith(b'ID3', offset):
        return None
    data = data[offset:]
    if (len(data) > 1 and data[0] == 255 and data[1] & 224 == 224):
        return dict(has_video=False, has_audio=True, audio_codec='AAC')
    if data[4:8] in (b'styp', b'moof', b'ftyp', b'sidx', b'emsg', b'prft'):
        return bitstream.fragment_info(data, init or data)
    return bitstream.inspect_ts(data)


def _metrics(out, samples, expected, metrics):
    """Weight both download ratio and bitrate by playable duration."""
    measured = [s for s in samples if s['ms'] and s['ms'] > 0]
    out['sample_count'] = len(measured)
    out['playlist_ms'] = metrics.playlist_ms
    first = metrics.first or {}
    out['startup_ms'] = None
    if samples and first.get('first_byte') is not None and 'request_start' in first:
        ttfb = first['first_byte'] - first['request_start']
        out['startup_ms'] = round((metrics.startup_s + ttfb) * 1000)
    if measured:
        out['ttfb_ms'] = max((s['ttfb'] for s in measured if s['ttfb'] is not None), default=None)
        out['host'] = measured[-1]['host']
        duration = sum(s['ms'] for s in measured)
        elapsed = sum(s['elapsed'] for s in measured)
        out['ratio'] = elapsed / duration
        out['media_duration_ms'] = duration
        out['download_ms'] = round(elapsed)
        if all(s['ttfb'] is not None for s in measured):
            out['transfer_ms'] = max(0, round(elapsed - sum(s['ttfb'] for s in measured)))
        out['bitrate_kbps'] = int(sum(s['size'] for s in measured) * 8 / duration)
    for a, b in zip(samples, samples[1:]):
        if a['idx'] + 1 == b['idx'] and a['uri'] != b['uri'] and a['sha'] == b['sha']:
            out.update(verdict='abnormal', verdict_reason='static_loop')
            return
    if expected < 2 or len(measured) < 2:
        out.setdefault('verdict_reason', 'incomplete_samples')


def _measurement(idx, uri, data, ms, elapsed, first, final):
    return dict(idx=idx, uri=uri, sha=hashlib.sha1(data).digest(), size=len(data),
                ms=ms, elapsed=elapsed, ttfb=first, host=urlkey.host(final))


def probe_m3u8(net, url, ua, limit=393216, aes_probe_bytes=None, capture=None, quality=None,
               allow_range=False):
    """Select a video rendition, then inspect up to three complete adjacent segments."""
    net, round_deadline, metrics = _playlist_net(net)
    if quality is None:
        quality = _settings_from_net(net).get('quality')
    variant = {}
    audio_url = None
    req_url = net.enc(url) if re.search(r'[^\x00-\x7f]', url) else url
    try:
        _st, pl, _ct, final = metrics.fetch(net, req_url, ua, limit, playlist=True)
    except Exception as e:  # noqa: BLE001
        return _fail_result(e)
    pl = pl.removeprefix(b'\xef\xbb\xbf')
    if not pl.startswith(b'#EXTM3U'):
        return {'alive': False, 'why': '非m3u8'}
    # ★ base 必须用【最终 URL】（302 落点）：否则带会话/签名的重定向源分片全部 403。
    allow_range = allow_range and len(pl) < limit and plain_playlist(pl)
    cur, depth, codecs_all = (final or url), 0, []
    # 循环检测：请求 URL 与 _fetch_ex 的 final_url 都计入（自引用 / A->B->A）
    seen = {req_url, cur}
    while b'#EXT-X-STREAM-INF' in pl:
        if depth >= 3:
            # 3 次下行后正文仍是 master：fail-closed，绝不把嵌套 master 当媒体列表
            return {'alive': False, 'why': 'master嵌套过深'}
        selected = best_variant(pl.decode('utf-8', 'ignore'))
        if selected is None:
            return {'alive': False, 'why': 'master无变体', 'verdict_reason': 'audio_only'}
        variant.update({k: v for k, v in selected.items() if v})
        if selected['codecs']:
            codecs_all.append(selected['codecs'])
        if selected['audio_uri']:
            audio_url = urljoin(cur, net.enc(selected['audio_uri']))
        nxt = urljoin(cur, net.enc(selected['uri']))
        if nxt in seen:
            return {'alive': False, 'why': 'master循环'}
        seen.add(nxt)
        try:
            _st, pl, _ct, final = metrics.fetch(net, nxt, ua, limit, playlist=True)
        except Exception as e:  # noqa: BLE001
            return _fail_result(e, '变体:')
        pl = pl.removeprefix(b'\xef\xbb\xbf')
        if not pl.startswith(b'#EXTM3U'):
            return {'alive': False, 'why': '变体非m3u8'}
        allow_range = allow_range and len(pl) < limit and plain_playlist(pl)
        # 每级跟随都更新 base 到该级的最终 URL（多级 master 同样可能 302）
        cur = final or nxt
        if cur != nxt and cur in seen:
            return {'alive': False, 'why': 'master循环'}
        seen.add(cur)
        depth += 1
    if b'#EXT-X-ENDLIST' in pl:
        return {'alive': False, 'why': '点播(ENDLIST)'}
    with _media_phase(net, round_deadline) as (media, deadline, waited_s):
        if waited_s >= MEDIA_PLAYLIST_REFRESH_WAIT_SECONDS:
            metrics.refresh(round_deadline)
            try:
                _, pl, _, cur = metrics.fetch(media, cur, ua, limit, playlist=True)
            except Exception as exc:
                if time.monotonic() >= round_deadline:
                    raise _RoundExpired from exc
                return _fail_result(exc)
        eligible = allow_range and len(pl) < limit and plain_playlist(pl)
        with RangeSample() as sample:
            out = _hls_samples(media, cur, pl, ua, deadline, aes_probe_bytes, capture, metrics,
                               sample if eligible else None)
            if not out.get('alive'):
                return out
            out.update(codecs=codecs_all, declared_width=variant.get('width'),
                       declared_height=variant.get('height'))
            out['fps'] = out.get('fps') or variant.get('fps')
            if sample.segment and _quality_reason(out, quality) == 'slow':
                raw = media.net
                out['dual_ratio'] = raw.range_probe.measure(
                    raw, out, sample.segment, ua, media.timeout, deadline, lease=sample.lease)
        if audio_url and out.get('has_video') and not out.get('has_audio'):
            # Separate audio renditions must also contain live, downloadable media.
            try:
                _, audio_body, _, audio_base = metrics.fetch(media, audio_url, ua, limit, playlist=True)
                out['playlist_ms'] = metrics.playlist_ms
                audio = _hls_samples(media, audio_base, audio_body, ua, deadline, aes_probe_bytes,
                                     None, _ProbeTiming())
            except Exception as exc:
                if time.monotonic() >= round_deadline:
                    raise _RoundExpired from exc
                audio = _fail_result(exc)
            if audio.get('verdict_reason') in ('init_undetermined', 'key_unreachable'):
                # Keep the video route identity but use the actual audio fetch failure for retry.
                return dict(out, alive=False, verdict_reason=audio['verdict_reason'],
                            why=audio.get('why'), code=audio.get('code'))
            if (audio.get('has_audio') and not audio.get('verdict_reason')
                    and audio.get('encryption') in ('', out.get('encryption'))):
                out.update(has_audio=True, audio_codec=audio.get('audio_codec'),
                           audio_pts_jumps=audio.get('audio_pts_jumps'))
                out['sample_count'] = min(out['sample_count'], audio['sample_count'])
                for key in ('ratio', 'ttfb_ms'):
                    if audio.get(key) is not None:
                        out[key] = max(audio[key], out.get(key) or 0)
            elif not audio.get('alive') or (audio.get('has_audio') and audio.get('sample_count', 0) < 2):
                out.setdefault('verdict_reason', 'incomplete_samples')
                out['audio_incomplete'] = True
            if audio.get('sample_count'):
                # 独立音轨的保护也约束整条线路，即使配置允许无音轨视频。
                out.update(_strongest_hls_facts((out, audio)))
    if out.get('encryption') in ('sample-aes', 'cenc', 'cbcs'):
        # Admission for protected HLS must pass the key and capability gates first.
        out['quality_label'] = quality_label_for(out.get('width'), out.get('height'))
        if not out.get('has_video'):
            out.update(av='未判定', verdict_reason='encrypted_unverified')
        elif reason := _quality_reason(out, quality):
            out.setdefault('verdict_reason', reason)
    else:
        _mark_quality(out, quality)
    return out


def _hls_key_facts(key):
    enc, drm, kf = classify_encryption(key)
    return dict(encryption=enc, drm=drm, keyformat=kf,
                key_present=bool(enc == 'sample-aes' and key.get('uri')))


_HLS_PROTECTION = {'': 0, 'aes128': 1, 'sample-aes': 2, 'cenc': 3, 'cbcs': 3}


def _strongest_hls_facts(facts):
    """保护方式、DRM 和 KEYFORMAT 必须来自同一分片，弱保护的密钥不能替强保护放行。"""
    strongest = max(facts, key=lambda f: (_HLS_PROTECTION[f['encryption']], bool(f['keyformat'])))
    present = all(f['key_present'] for f in facts if f['encryption'] == strongest['encryption'])
    return dict(encryption=strongest['encryption'], drm=strongest['drm'],
                keyformat=strongest['keyformat'], key_present=present)


def _hls_init(net, base, ua, mapping, metrics):
    uri, key = mapping
    if not uri:
        raise ValueError('missing MAP URI')
    aes = None
    if classify_encryption(key)[0] == 'aes128':
        # RFC 8216 §4.3.2.5：初始化段没有可用于推导 IV 的分片序号。
        if _parse_hls_iv(key['iv']) is None:
            raise ValueError('encrypted MAP requires explicit IV')
        aes = _resolve_aes(net, base, ua, key, 0, 0, 524288, metrics)
        if not aes:
            raise ValueError('missing MAP key')
    _, data, _, _ = metrics.fetch(net, urljoin(base, net.enc(uri)), ua, 524288)
    return _aes_cbc_decrypt(data, aes['key'], aes['iv']) if aes else data


def _hls_samples(net, cur, pl, ua, deadline, aes_probe_bytes, capture, metrics, range_sample=None):
    settings = _settings_from_net(net)
    pl = pl.removeprefix(b'\xef\xbb\xbf')
    if not pl.startswith(b'#EXTM3U') or b'#EXT-X-STREAM-INF' in pl:
        return {'alive': False, 'why': '非媒体清单'}
    if b'#EXT-X-ENDLIST' in pl:
        return {'alive': False, 'why': '点播(ENDLIST)'}
    text = pl.decode('utf-8', 'ignore')
    kv = parse_ext_x_key(text)
    segs = kv['segs']
    if not segs:
        return {'alive': False, 'why': '媒体列表无分片'}
    window = []
    for key, mapping in zip(kv['keys'][-3:], kv['maps'][-3:]):
        facts = _hls_key_facts(key)
        # 媒体片可以在 MAP 后切回明文，但播放仍依赖初始化段密钥。
        if not facts['encryption'] and mapping and classify_encryption(mapping[1])[0] == 'aes128':
            facts = _hls_key_facts(mapping[1])
        window.append(facts)
    out = dict(alive=True, container='hls', kid='', **_strongest_hls_facts(window))
    durations, target_ms, _ = parse_media_playlist(text)
    size = throughput_max_bytes(settings)
    probe_bytes = aes_probe_bytes or settings.get('aes_probe_bytes', 65536)
    init = last_map = None
    samples = []
    infos = []
    previous_idx = last_audio = None
    jumps = []
    failure = None
    sampled_facts = []
    expected = len(window)
    for idx, facts in enumerate(window, start=len(segs)-expected):
        mapping = kv['maps'][idx]
        if mapping is not None and mapping is not last_map:
            try:
                init = _hls_init(net, cur, ua, mapping, metrics)
            except Exception as exc:
                return dict(out, **_fail_result(exc), verdict_reason='init_undetermined')
            last_map = mapping
            if capture is not None:
                capture.append(init)
        key = kv['keys'][idx]
        aes = None
        if classify_encryption(key)[0] == 'aes128':
            try:
                aes = _resolve_aes(net, cur, ua, key, kv['media_sequence'], idx, probe_bytes, metrics)
            except Exception as exc:
                return dict(out, **_fail_result(exc), verdict_reason='key_unreachable')
            if not aes:
                return dict(out, alive=False, why='key_unreachable', verdict_reason='key_unreachable')
        if facts['encryption'] == 'aes128':
            facts['key_present'] = True
        uri = urljoin(cur, net.enc(segs[idx]))
        try:
            timing = metrics.segment()
            last = range_sample if idx == len(segs) - 1 else None
            data, elapsed, first, final = _sample(net, uri, ua, size, deadline, timing, last)
            duration = durations[idx] if durations[idx] is not None else target_ms
            measurement = _measurement(idx, uri, data, duration, elapsed, first, final)
            if last is not None and timing.get('range_validator'):
                last.segment = (final, data, duration, timing['range_validator'])
            captured = data if capture is not None else None
            if aes:
                try:
                    if capture is not None:
                        captured = _aes_cbc_decrypt(data, aes['key'], aes['iv'])
                    data = _aes_cbc_decrypt(data, aes['key'], aes['iv'], max_bytes=aes['max_bytes'])
                except ValueError as exc:
                    failure = dict(_fail_result(exc), verdict_reason='aes_undecryptable')
                    continue
            if capture is not None:
                capture.append(captured)
            info = _inspect(data, init)
        except Exception as exc:
            failure = _fail_result(exc)
            continue
        sampled_facts.append(facts)
        samples.append(measurement)
        if not info:
            continue
        # 只解密了 AES 前缀时，无法断言整片无 IDR，也不知道片尾的音频时间戳。
        partial = len(data) < measurement['size']
        if partial and info.get('first_idr_ms') == -1:
            info['first_idr_ms'] = None
        if info.get('audio_pts_jumps') is not None:
            jumps.append(info['audio_pts_jumps'])
        first_audio = info.pop('first_audio_pts', None)
        if (first_audio is not None and last_audio is not None and previous_idx == idx - 1
                and idx not in kv['discontinuities']):
            jumps.append(bitstream.audio_pts_jump(first_audio, last_audio))
        last_audio = info.pop('last_audio_pts', None)
        if partial:
            last_audio = None
        previous_idx = idx
        infos.append(info)
    if not samples and failure:
        return dict(out, **failure)
    sampled = _strongest_hls_facts(sampled_facts)
    if _HLS_PROTECTION[sampled['encryption']] < _HLS_PROTECTION[out['encryption']]:
        # 仅弱保护片段取样成功，不能凭这些片段准入整条线路。
        out['verdict_reason'] = 'incomplete_samples'
    out.update(sampled)
    if not infos:
        reason = 'encrypted_unverified' if out['encryption'] == 'aes128' else 'audio_only'
        out.update(av='未判定', has_video=False, verdict_reason=reason)
    else:
        # Use actual tracks, including evidence of regression in any sampled segment.
        out.update(min(infos, key=lambda s: s.get('height') or 65536))
        out.update(first_idr_ms=infos[0].get('first_idr_ms'),
                   av_pts_skew_ms=infos[0].get('av_pts_skew_ms'),
                   interlaced=max((i['interlaced'] for i in infos if i.get('interlaced') is not None),
                                  default=None),
                   audio_pts_jumps=sum(jumps) if jumps else None)
        out['has_audio'] = all(i.get('has_audio') for i in infos)
        out['has_video'] = all(i.get('has_video') for i in infos)
        if out['encryption'] in ('', 'aes128') and any(i.get('sample_aes') for i in infos):
            out.update(encryption='sample-aes', keyformat='', key_present=False)
        out['av'] = 'video' if out['has_video'] else 'audio-only'
        out['note'] = out.get('video_codec') or out.get('audio_codec') or ''
        if len(infos) < len(samples):
            out['verdict_reason'] = 'incomplete_samples'
    _metrics(out, samples, expected, metrics)
    return out


def probe_dash(net, url, ua, limit=524288, expect_drm=None, expect_kid=None, capture=None, quality=None):
    """DASH/MPD 探测（最小子集，HK_MPD_ROUTE_DESIGN §5）。

    只接收动态 MPD。按最终落点、各层 BaseURL 和 SegmentTemplate 寻址，
    核实 init 与媒体片的 track ID，并在独立音频轨上额外取样。

    ★ DRM 分类"清单优先"（§5.3）：``expect_drm='clearkey'``（来自清单 license_type）时
    **以清单为准**，输出 ``drm='clearkey'`` / ``keyformat=CLEARKEY_KEYFORMAT`` /
    ``encryption='cenc'``，**不因 MPD 存在 Widevine/PlayReady 节点而降级**；前置条件是
    ``default_KID`` 存在且非全零，缺失 -> ``cenc-unknown`` -> abnormal（保守）。
    ``expect_drm=None``（未走清单的裸 MPD）时退回按 MPD 声明分类，且**不得**据
    mp4protection 直接判 clearkey。kid 一致性护栏（§5.4）：``expect_kid`` 非空须等于
    ``default_KID``（都归一成 32 位 hex），不等 -> abnormal('kid_mismatch')。

    返回 dict（键名与 HLS 路径对齐，供 record() 复用）。
    """
    net, round_deadline, metrics = _playlist_net(net)
    root, final, error = _fetch_dynamic_mpd(net, url, ua, limit, round_deadline, metrics)
    if error:
        return error
    _, _, out = _dash_tracks(root, final, expect_drm, expect_kid)
    if not out['alive']:
        return out
    with _media_phase(net, round_deadline) as (media, deadline, waited_s):
        if waited_s >= MEDIA_PLAYLIST_REFRESH_WAIT_SECONDS:
            metrics.refresh(round_deadline)
            root, final, error = _fetch_dynamic_mpd(media, final, ua, limit, round_deadline, metrics)
            if error:
                return error
        # Even a short wait can advance a wall-clock SegmentTemplate by one segment.
        video, audio, out = _dash_tracks(root, final, expect_drm, expect_kid)
        if not out['alive']:
            return out
        settings = _settings_from_net(net)
        if quality is not None:
            settings = dict(settings, quality=quality)
        return _dash_samples(media, video, audio, out, ua, deadline, capture, settings, metrics)


def _fetch_dynamic_mpd(net, url, ua, limit, round_deadline, metrics):
    def invalid(why, **extra):
        return None, None, dict(alive=False, why=why, container='dash', type='DASH', **extra)

    try:
        # MPD 抓取下限 4MB：TVB 某些 MPD（SegmentTimeline 密集）>512KB，按调用方 limit 会截断
        _st, body, _ct, final = metrics.fetch(
            net, net.enc(url) if re.search(r'[^\x00-\x7f]', url) else url, ua,
            max(limit, _MPD_FETCH_LIMIT), playlist=True)
    except Exception as exc:
        if time.monotonic() >= round_deadline:
            raise _RoundExpired from exc
        return None, None, dict(_fail_result(exc), container='dash', type='DASH')
    if b'<MPD' not in body:
        return invalid('非MPD')
    try:
        root = ET.fromstring(body)
    except (ET.ParseError, LookupError, ValueError):
        return invalid('MPD解析失败')

    mpd_type = (_attr_local(root, 'type') or '').lower()
    if mpd_type != 'dynamic':
        # static（点播）不上线；abnormal（不惩罚源，等同 HLS ENDLIST 拒绝）
        return invalid('点播(%s)' % (mpd_type or 'unknown'), verdict_reason='vod(static)')

    periods = list(_iter_local(root, 'Period'))
    if not periods:
        return invalid('无Period', verdict_reason='no_period')
    return root, final, None


def _dash_tracks(root, final, expect_drm, expect_kid):
    try:
        video = dash_track(root, final)
        audio = dash_track(root, final, 'audio')
    except (ValueError, TypeError, OverflowError):
        return None, None, dict(alive=False, verdict_reason='invalid_mpd')
    if not video:
        return None, None, dict(alive=False, verdict_reason='audio_only', container='dash', type='DASH')
    return video, audio, _dash_facts(video, expect_drm, expect_kid, audio)


def _dash_facts(video, expect_drm, expect_kid, audio=None):
    adapt = video['adapt']

    # Only the chosen representation and its adaptation set may supply DRM facts.
    default_kid_raw = None
    enc_value = 'cenc'
    declared = set()
    for cp in adapt.findall('{*}ContentProtection') + video['rep'].findall('{*}ContentProtection'):
        low = (_attr_local(cp, 'schemeIdUri') or '').lower()
        if 'mp4protection' in low:
            v = (_attr_local(cp, 'value') or 'cenc').lower()
            enc_value = v or 'cenc'
            dk = _attr_local(cp, 'default_KID')
            if dk:
                default_kid_raw = dk
        if _CLEARKEY_ID in low or 'clearkey' in low:
            declared.add('clearkey')
        if _WIDEVINE_ID in low or 'widevine' in low:
            declared.add('widevine')
        if _PLAYREADY_ID in low or 'playready' in low:
            declared.add('playready')

    kid = ChannelParser.kid_hex(default_kid_raw) if default_kid_raw else ''
    if kid and set(kid) == {'0'}:
        kid = ''                       # 全零 default_KID 视为缺失

    want = ''
    if expect_drm == 'clearkey':
        # 清单优先：先过 kid 一致性护栏，再据 default_KID 存在性分流
        want = ChannelParser.kid_hex(expect_kid) if expect_kid else ''
        if want and (not kid or kid != want):
            return {'alive': False, 'why': 'kid不一致', 'verdict_reason': 'kid_mismatch',
                    'container': 'dash', 'type': 'DASH', 'encryption': enc_value, 'kid': kid}
        if not kid:
            return {'alive': False, 'why': '无default_KID', 'verdict_reason': 'no_kid',
                    'container': 'dash', 'type': 'DASH', 'encryption': enc_value,
                    'drm': 'cenc-unknown', 'keyformat': '', 'kid': ''}
        drm, kf = 'clearkey', CLEARKEY_KEYFORMAT
    else:
        # 未走清单：按 MPD 声明分类（不得据 mp4protection 直接判 clearkey）
        if 'clearkey' in declared:
            drm, kf = 'clearkey', CLEARKEY_KEYFORMAT
        elif 'widevine' in declared:
            drm, kf = 'widevine', ''
        elif 'playready' in declared:
            drm, kf = 'playready', ''
        else:
            drm, kf = 'cenc-unknown', ''

    if audio:
        # 明文音轨无需密钥。受保护音轨也必须能用同一份内联密钥解密。
        protections = (audio['adapt'].findall('{*}ContentProtection')
                       + audio['rep'].findall('{*}ContentProtection'))
        if protections:
            audio_kids = {ChannelParser.kid_hex(raw) for cp in protections
                          if (raw := _attr_local(cp, 'default_KID'))}
            audio_enc = {(_attr_local(cp, 'value') or 'cenc').lower() for cp in protections
                         if 'mp4protection' in (_attr_local(cp, 'schemeIdUri') or '').lower()}
            if not audio_kids or not kid or audio_kids != {kid} or (audio_enc and audio_enc != {enc_value}):
                return dict(alive=False, container='dash', type='DASH', encryption=enc_value,
                            kid=kid, verdict_reason='kid_mismatch' if audio_kids else 'no_kid',
                            why='音轨保护信息与视频不一致')

    return dict(alive=True, container='dash', type='DASH', encryption=enc_value,
                drm=drm, keyformat=kf, kid=kid, key_present=bool(want and kid == want),
                declared_width=video['width'], declared_height=video['height'],
                av='未判定(init段未判定)', note='MPD:dynamic')


def _dash_samples(net, video, audio, out, ua, deadline, capture, settings, metrics):
    size = throughput_max_bytes(settings)
    for track, kind in ((video, 'video'), (audio, 'audio')):
        if not track or not track['init']:
            continue
        try:
            _, init, _, _ = metrics.fetch(net, track['init'], ua, 524288)
        except Exception as exc:
            # MPD 存活与初始化片可达性分开记录。
            out = {**out, **_fail_result(exc), 'verdict_reason': 'init_undetermined'}
            _mark_quality(out, settings.get('quality'))
            return out
        try:
            info = bitstream.inspect_mp4(init)
            if not info or not info['has_' + kind]:
                continue
            if kind == 'video':
                out.update(info)
                out['av'] = 'video'
                out['fps'] = info.get('fps') or track['fps']
                if capture is not None:
                    capture.append(init)
            samples = []
            segments = track['segments']
            for idx, (uri, ms) in enumerate(segments if kind == 'video' else segments[-1:]):
                try:
                    data, elapsed, first, landed = _sample(net, uri, ua, size, deadline, metrics.segment())
                except (OSError, ValueError, http.client.HTTPException):
                    if kind == 'audio':
                        raise
                    continue
                fragment = bitstream.fragment_info(data, init)
                if not fragment or not fragment['has_' + kind]:
                    raise ValueError('invalid fragment')
                if kind == 'video':
                    out['has_audio'] = out['has_audio'] and fragment['has_audio']
                    samples.append(_measurement(idx, uri, data, ms, elapsed, first, landed))
                    if capture is not None:
                        capture.append(data)
                else:
                    out.update(has_audio=True, audio_codec=info['audio_codec'])
            if kind == 'video':
                _metrics(out, samples, len(segments), metrics)
        except Exception:
            out.setdefault('verdict_reason', 'incomplete_samples')
            if kind == 'audio':
                out['audio_incomplete'] = True
    if not out.get('has_video'):
        out['verdict_reason'] = 'init_undetermined'
    elif not out.get('sample_count'):
        out['verdict_reason'] = 'incomplete_samples'
    _mark_quality(out, settings.get('quality'))
    return out


def probe_flv(net, url, ua, limit=FLV_MAX_BYTES, capture=None, quality=None):
    net, round_deadline, _ = _playlist_net(net)
    settings = _settings_from_net(net)
    with _media_phase(net, round_deadline) as (media, deadline, _):
        raw = media.net if isinstance(media, _RoundNet) else media
        timeout = media.timeout if isinstance(media, _RoundNet) else DEFAULT_SETTINGS['limits']['timeout_s']
        try:
            out = sample_flv(raw, url, ua, timeout=timeout, deadline=deadline,
                             limit=min(limit, throughput_max_bytes(settings)), capture=capture)
        except Exception as exc:
            return _fail_result(exc)
    if out['alive']:
        _mark_quality(out, settings.get('quality') if quality is None else quality)
    return out


def probe(net, url, ua=None, limit=393216, unsupported_schemes=None, aes_probe_bytes=None,
          expect_drm=None, expect_kid=None, container=None, quality=None, allow_range=False):
    """入口探测（P0 R2：第一道为 scheme 前置拦截）。

    1) scheme ∈ rules.unsupported_schemes -> {'unsupported':True,...}（不发起任何网络请求）；
    2) 已知 FLV 容器或 .flv -> probe_flv；.mpd -> probe_dash；其余 -> probe_m3u8（其内部按
       内容校验 #EXTM3U）。说明：设计 §2.1 的"无扩展名首字节内容分发"由 probe_m3u8 既有
       的 #EXTM3U 校验承担（判定算法保持不变）。
    expect_drm / expect_kid：可选，来自清单（source.drm / source.kid），仅对 .mpd 生效，
    供 probe_dash 做"清单优先"的 DRM 分类与 kid 一致性护栏；缺省 None 时既有语义不变。
    """
    url = url.partition('#')[0]
    if ipv6_disabled(url, _settings_from_net(net)):
        return dict(unsupported=True, alive=False, reason='ipv6_disabled',
                    verdict_reason='ipv6_disabled', type='unsupported')
    schemes = unsupported_schemes
    if schemes is None:
        schemes = _rules_from_net(net).get('unsupported_schemes')
    if schemes is None:
        schemes = DEFAULT_RULES.get('unsupported_schemes') or []
    scheme = url.split('://', 1)[0].lower() if '://' in url else ''
    if scheme and scheme in {str(s).lower() for s in schemes}:
        return {'alive': False, 'unsupported': True, 'reason': 'scheme:' + scheme,
                'why': 'scheme:' + scheme, 'type': 'unsupported', 'container': ''}
    low = url.lower()
    path = low.split('?', 1)[0]
    if (container or '').strip().lower() == 'flv' or '.flv' in path[-6:]:
        # 清单读取上限不足以覆盖连续流，FLV 使用独立的采样窗口。
        r = probe_flv(net, url, ua, quality=quality)
        r['type'] = 'FLV'
        r['container'] = 'flv'
        return r
    if path.endswith('.mpd'):
        r = probe_dash(net, url, ua, limit=limit,
                       expect_drm=expect_drm, expect_kid=expect_kid, quality=quality)
        r['type'] = 'DASH'
        r['container'] = r.get('container') or 'dash'
        return r
    r = probe_m3u8(net, url, ua, limit=limit, aes_probe_bytes=aes_probe_bytes, quality=quality,
                   allow_range=allow_range)
    r['type'] = 'HLS'
    r['container'] = r.get('container') or 'hls'
    return r


def _quality_reason(result, quality):
    q = {**DEFAULT_SETTINGS['quality'], **(quality or {})}
    container = result.get('container') or _CONTAINER_BY_TYPE.get(result.get('type'))
    if container == 'flv':
        q['require_audio'] = q['require_verified_resolution'] = True
        q['min_deliverable_height'] = max(1080, q['min_deliverable_height'])
        q['min_video_bitrate_kbps'] = max(FLV_MIN_BITRATE_KBPS, q['min_video_bitrate_kbps'])
    reason = result.get('verdict_reason')
    # The probe may have applied a different floor. Only measured facts survive a policy change.
    if reason in _DERIVED_QUALITY_REASONS:
        reason = None
    elif reason and reason != 'incomplete_samples':
        return reason
    if not result.get('has_video', (result.get('av') or '').startswith('video')):
        return 'audio_only'
    audio_unknown = reason == 'incomplete_samples' and (
        result.get('audio_incomplete') or result.get('has_audio') is None)
    if q['require_audio'] and not result.get('has_audio') and not audio_unknown:
        return 'no_audio'
    if container == 'flv':
        if not supported_codecs(result):
            return 'unsupported_codec'
        if not result.get('width') or not result.get('height'):
            return 'unverified_resolution'
        if not verified_hd(result):
            return 'below_min_resolution'
        if not result.get('has_keyframe') or result.get('ratio') is None:
            reason = 'incomplete_samples'
    minimum = q['min_deliverable_height']
    for prefix in ('declared_', ''):
        w, h = result.get(prefix + 'width'), result.get(prefix + 'height')
        if not (w or h):
            if not prefix and q['require_verified_resolution']:
                return reason or 'unverified_resolution'
            continue
        if minimum in RESOLUTION_LABELS:
            if quality_label_for(w, h) not in RESOLUTION_LABELS[minimum]:
                return 'below_min_resolution'
        elif (h or 0) < minimum:
            return 'below_min_resolution'
    if reason:
        return reason
    if (result.get('bitrate_kbps') or 0) < q['min_video_bitrate_kbps']:
        return 'low_bitrate'
    if is_slow_ratio(result.get('ratio'), q['max_deliverable_ratio'], container) and not dual_qualified(result):
        return 'slow'
    return ''


def _retry_resolution_sql(settings, channels):
    """Match measured height or the same cropped HD/UHD labels used by _quality_reason."""
    params = []

    def condition(key):
        minimum = effective_quality_for_channel(settings, channels, key)['min_deliverable_height']
        params.append(minimum)
        labels = RESOLUTION_LABELS.get(minimum)
        if not labels:
            return 'height >= ?'
        params.extend(labels)
        marks = ','.join('?' * len(labels))
        return f'(height >= ? OR quality_label IN ({marks}))'

    cases = []
    for key in channels.get('channel_min_height', {}):
        params.append(key)
        cases.append(f'WHEN ? THEN {condition(key)}')
    resolution = condition(None)
    if cases:
        resolution = f"CASE channel_key {' '.join(cases)} ELSE {resolution} END"
    params.append(bitstream.FULL_HD_MIN_HEIGHT)
    return (f"({resolution}) AND (COALESCE(container, '') != 'flv' "
            "OR (width > 0 AND height >= ? AND has_audio = 1))"), params


def _mark_quality(result, quality):
    result['quality_label'] = quality_label_for(result.get('width'), result.get('height'))
    reason = _quality_reason(result, quality)
    if reason:
        result['verdict'] = 'abnormal'
        # Video can be regraded at a lower floor, but incomplete samples still block it.
        if result.get('verdict_reason') != 'incomplete_samples' or reason == 'audio_only':
            result['verdict_reason'] = reason


def media_score(result, host):
    label = quality_label_for(result.get('width'), result.get('height'))
    base = {'4K': 600, '1080p': 450, '720p': 250, 'SD': 80}.get(label, 100)
    fps = result.get('fps') or 0
    base += 80 if fps >= 50 else 30 if fps >= 25 else 0
    base += min(20, max(0, int(result.get('bitrate_kbps') or 0) // 200))
    if result.get('has_audio') and result.get('has_video', True):
        base += 50
    ms = result.get('startup_ms')
    if ms is None:
        ms = result.get('ttfb_ms')
    if ms is not None:
        if ms < 800:
            base += 120 if ms < 400 else 80
        elif ms < 2500:
            base += 35 if ms < 1500 else -30
        else:
            base -= 110 if ms < 4000 else 150
    jumps = result.get('audio_pts_jumps')
    if jumps is not None:
        base -= 120 if jumps >= 10 else 35 if jumps >= 3 else 0
    skew = result.get('av_pts_skew_ms')
    if skew is not None:
        base -= 100 if abs(skew) >= 800 else 35 if abs(skew) >= 500 else 0
    idr = result.get('first_idr_ms')
    if idr is not None and (idr < 0 or idr >= 500):
        base -= 55
    if result.get('interlaced'):
        base -= 15
    if result.get('audio_codec') == 'MP2':
        base -= 15
    base += min(20, max(0, ChannelParser.host_score(host) // 5))
    base = max(1, min(1000, base))
    container = result.get('container') or _CONTAINER_BY_TYPE.get(result.get('type'))
    wait = max(result.get('ttfb_ms') or 0, result.get('playlist_ms') or 0)
    return base, round(base * throughput_factor(result.get('ratio'), container) * queue_factor(wait))


def _has_clearkey(raw, kid):
    inline_kid = clearkey_kid(parse_clearkey(raw))
    return bool(inline_kid and (not kid or inline_kid == ChannelParser.kid_hex(kid)))


def classify_verdict(result, client_caps, quality=None):
    """把"探测结果 + 客户端能力集"归约为 (verdict, profile, verdict_reason, caps_required)。

    纯函数（无副作用），record() 与统计口径共用，杜绝判定漂移。
    公开签名 ``(result, client_caps)`` 保持不变：record() 负责先把"有效事实"（探针明确值
    优先、库中现值回退）合入 result 再调用，故本函数只认传入的事实。
    ok 分支的 profile 走唯一叶子 ``db.delivery_profile(enc, drm)``（不再内联只看 enc）。
    """
    alive = bool(result.get('alive'))
    av = result.get('av') or ''
    container = result.get('container') or _CONTAINER_BY_TYPE.get(result.get('type'), '')
    enc = result.get('encryption') or ''
    drm = result.get('drm') or ''
    key_present = bool(result.get('key_present'))
    reason = result.get('verdict_reason') or ''
    caps_required = build_caps_required(container, enc, drm)
    profile = None
    if result.get('unsupported'):
        verdict = 'unsupported'
        reason = result.get('reason') or reason or 'unsupported'
    elif alive and (av.startswith('video') or
                    (container == 'hls' and enc in ('sample-aes', 'cenc', 'cbcs'))):
        if enc and not key_present:
            verdict, profile, reason = 'need_key', 'need-key', 'missing_key'
        else:
            allowed, missing = check_caps(caps_required, client_caps)
            if allowed and (failure := _quality_reason(result, quality)):
                verdict, reason = 'abnormal', failure
            elif allowed:
                verdict, reason = 'ok', ''
                profile = delivery_profile(enc, drm)
            else:
                verdict, profile = 'need_client_cap', 'unsupported-drm'
                reason = 'caps:' + missing
    elif alive:
        verdict = 'abnormal'
        reason = reason or 'audio_only'
    elif reason:
        verdict = 'abnormal'   # 密钥不可达等"不惩罚源"的失败
    else:
        verdict = 'fail'
    return verdict, profile, reason, caps_required


def _record_throughput(conn, sid, now, result):
    conn.execute("""INSERT INTO throughput_checks(source_id,ts,ratio,ok,reason,
                    seg_duration_ms,download_ms,ttfb_ms,playlist_ms,transfer_ms,dual_ratio)
                    VALUES (?,?,?,1,'verify',?,?,?,?,?,?)""",
                 (sid, now, result['ratio'], result.get('media_duration_ms'),
                  result.get('download_ms', result.get('stream_read_ms')),
                  result.get('ttfb_ms'), result.get('playlist_ms'),
                  result.get('transfer_ms', result.get('stream_read_ms')), result.get('dual_ratio')))


class Verifier(object):
    """候选源验证编排：批量取 candidate -> 并发 probe -> 收集整批 -> 判定熔断 -> 逐条落库。"""

    def __init__(self, cfg, db, net):
        self.cfg = cfg
        self.db = db
        self.net = net
        self._record_flags = None

    # ---------- 配置读取（零硬编码，全部外置） ----------
    def _client_caps(self):
        """客户端版本化能力集（缺失/写坏 -> None，交 check_caps 走保守失败）。"""
        return self.cfg.settings.get('client_caps')

    def _signed_params(self, url=''):
        """签名 URL query 参数名清单（全局 ∪ host 作用域，单一事实来源）。

        委托 `urlkey.resolve_signed_params`（与 discovery 共用同一函数，
        避免两处各写一套名单）。大小写不敏感 + 精确匹配，见 _is_signed_url。

        url 缺省 ''：此时仅返回全局名单（向后兼容无参调用）。
        """
        return urlkey.resolve_signed_params(url, self.cfg.settings)

    @staticmethod
    def _parse_caps_req(raw):
        """caps_required（JSON 字符串）-> dict；非法/空 -> {}。"""
        if not raw:
            return {}
        try:
            v = json.loads(raw)
        except (ValueError, TypeError):
            return {}
        return v if isinstance(v, dict) else {}

    def record(self, source, result, duration_ms):
        """单条验证结果落库。verifications 与 sources 更新同一次提交。

        run() 不走这里：整批共用一个事务，单条失败用 SAVEPOINT 隔开。
        """
        with self.db.transaction() as conn:
            return self._apply_record(conn, source, result, duration_ms)

    def _guarded_record(self, conn, source, result, duration_ms):
        """批事务内隔离单条落库。失败只回滚该条，已写入的其他源保留。"""
        conn.execute('SAVEPOINT verify_one')
        flags = {}
        prev_flags = self._record_flags
        self._record_flags = flags
        try:
            verdict = self._apply_record(conn, source, result, duration_ms)
        except Exception:
            conn.execute('ROLLBACK TO verify_one')
            conn.execute('RELEASE verify_one')
            self._last_guarded_flags = {}
            raise
        finally:
            self._record_flags = prev_flags
        conn.execute('RELEASE verify_one')
        self._last_guarded_flags = flags
        return verdict

    def _apply_record(self, conn, source, result, duration_ms):
        """在调用方事务内落库一条验证结果（P0 R3 六分类）。

        判定优先级（FR-3/FR-4）：
          1) scheme 不支持 -> unsupported（status='unsupported'，永久）；
          2) 密钥缺口优先：encryption!='' 且 key_present==False -> need_key（不论 caps）；
          3) 能力门禁不满足 -> need_client_cap（status='drm'）；
          4) 视频已验证且门禁满足 -> ok；仅音频/不稳/未判定 -> abnormal；
             网络异常/非媒体 -> fail。
        退避：fail 累积 streak(3/7/30 天)；403/404 长冷却；签名 URL 的 403 -> expired + 短退避；
        unsupported/need_key/need_client_cap 的 fail_streak 不变（不参与指数退避）。

        ★ DRM 身份保真：drm/kid 只在 ok 分支取探测结果；其余分支（unsupported/need_key/
        need_client_cap/abnormal/fail）以**库中清单值为准**（结果缺失或带错都不覆盖），
        否则瞬时失败 / static / 非MPD / kid_mismatch 会清空清单 provenance，导致下一轮
        expect_drm 漂移、源被永久踢出 media3-json 投递。drm_key 任何分支都不写。

        ★ 有效事实（effective facts）：判定前先把 container/encryption/drm 合成为
        "探针明确值优先、库中现值回退"，ClearKey 必须另验库内密钥，
        再交给 classify_verdict。这样存量 DRM 源遇到"未携带 DRM 事实"的探针结果时，
        profile 仍由 delivery_profile 派生（media3-json），不会漂移成 active/direct；
        能力门禁（caps_required）也基于同一份有效事实。失败探针不得清空 provenance。
        """
        # 探测期间可能已由 offline_lines 手工下线。写事务内复核，迟到结果不得覆盖。
        if conn.execute("SELECT 1 FROM sources WHERE id=? AND status='blacklisted' "
                        "AND verdict_reason LIKE 'manual-offline:%'", (source['id'],)).fetchone():
            return None
        now = result.get('_measured_at') or utcnow()
        alive = bool(result.get('alive'))
        av = result.get('av')
        note = (result.get('note') or result.get('why') or '')[:80]

        def _src(name):
            """取库中现值（source 可能是 dict 或 sqlite3.Row）。"""
            if isinstance(source, dict):
                return source.get(name)
            try:
                return source[name]
            except (KeyError, IndexError, TypeError):
                return None

        # 三列"物理事实"：探测结果优先，缺失回退库中现值（避免空串覆盖有值）。
        container = (result.get('container')
                     or _CONTAINER_BY_TYPE.get(result.get('type'), '')
                     or _src('container') or '')
        encryption = result.get('encryption') or _src('encryption') or ''
        keyformat = result.get('keyformat') or _src('keyformat') or ''

        # DRM 身份（drm/kid）：★ 清单 provenance 绝不能被非 ok 的探测结果清空（缺陷修复）。
        #   ok 分支：探测结果优先（走 expect_drm 路径时结果即权威），缺失回退库值；
        #   非 ok 分支：**库中现值优先**，缺失才用探测值 —— 瞬时失败 / static / 非MPD /
        #   kid_mismatch 等结果不带（或带错）drm/kid，若直接写入会让下一轮 expect_drm 漂移，
        #   源被永久踢出 media3-json 投递（QA 缺陷 B）。
        res_drm = result.get('drm') or ''
        res_kid = result.get('kid') or ''
        cur_drm = _src('drm') or ''
        cur_kid = _src('kid') or ''
        drm = res_drm or cur_drm          # ok 分支用（result 优先）
        kid = res_kid or cur_kid
        ns_drm = cur_drm or res_drm       # 非 ok 分支用（清单/库值优先）
        ns_kid = cur_kid or res_kid

        # 有效事实（effective facts）：探针明确值优先、库中现值回退，供 classify_verdict 使用。
        # MPD 只能确认 KID，不能证明本地有可用密钥。
        key_present = (_has_clearkey(_src('drm_key'), kid) if drm == 'clearkey'
                       else bool(result.get('key_present')))
        effective = dict(result)
        effective.update({'container': container, 'encryption': encryption,
                          'drm': drm, 'key_present': key_present})

        quality = effective_quality_for_channel(self.cfg.settings, self.cfg.channels, _src('channel_key'))
        verdict, profile, verdict_reason, caps_required = classify_verdict(
            effective, self._client_caps(), quality)
        caps_json = json.dumps(caps_required, sort_keys=True)
        if verdict == 'abnormal' and verdict_reason:
            note = 'slow_throughput' if verdict_reason == 'slow' else verdict_reason
            if verdict_reason == 'below_min_resolution':
                w, h = result.get('width'), result.get('height')
                if w and h:
                    note += f'({w}x{h})'

        conn.execute(
            'INSERT INTO verifications(source_id, ts, result, av, note, duration_ms) '
            'VALUES (?,?,?,?,?,?)',
            (source['id'], now, verdict, av, note, duration_ms))

        cols = ('container=?, encryption=?, drm=?, keyformat=?, kid=?, caps_required=?, '
                'verdict_reason=?')
        # ok：写探测值；其余分支：保留清单身份（ns_*）
        tail = (container, encryption, ns_drm, keyformat, ns_kid, caps_json, verdict_reason or None)
        ok_tail = (container, encryption, drm, keyformat, kid, caps_json, verdict_reason or None)

        sid = source['id']
        retry_key = f'verify_fail_streak:{sid}'
        retry_after_key = f'{REVERIFY_AFTER_META_PREFIX}{sid}'
        if verdict != 'ok' and _src('status') == 'active':
            why = (result.get('why') or '').rsplit(':', 1)[-1]
            fetch_failure = verdict == 'fail' or verdict_reason in ('init_undetermined', 'key_unreachable')
            code = result.get('code')
            transient = retryable_status(code) if code is not None else is_transport_reason(why)
            if verdict_reason in RETRYABLE_MEDIA_REASONS or (fetch_failure and transient):
                # Playlist liveness resets sources.fail_streak independently of media quality.
                saved = conn.execute('SELECT value FROM meta WHERE key=?', (retry_key,)).fetchone()
                streak = int(saved[0] if saved and saved[0] else 0) + 1
                if streak < 3:
                    if _src('quality_tier') == 'dual' and verdict_reason == 'slow':
                        # 仍给复验确认机会，但新实测不及格时不能继续用旧的双连接凭据。
                        _record_throughput(conn, sid, now, result)
                        conn.execute("UPDATE sources SET quality_tier='slow' WHERE id=?", (sid,))
                        if self._record_flags is not None:
                            self._record_flags['media_cleared'] = True
                    # FLV 的验证时间同时是投递凭据。确认期间保留它，单用复验时间排队。
                    if container != 'flv':
                        before_clear = conn.total_changes
                        conn.execute(
                            'UPDATE sources SET media_verified_at=NULL '
                            'WHERE id=? AND media_verified_at IS NOT NULL', (sid,))
                        if conn.total_changes > before_clear and self._record_flags is not None:
                            self._record_flags['media_cleared'] = True
                    conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES (?,?)',
                                 (retry_key, str(streak)))
                    confirm_s = self._reverify_confirm_seconds()
                    if confirm_s > 0 or container == 'flv':
                        not_before = _utc_iso_after(confirm_s) if confirm_s else _utc_iso()
                        conn.execute('INSERT OR REPLACE INTO meta(key,value) VALUES (?,?)',
                                     (retry_after_key, not_before))
                    else:
                        conn.execute('DELETE FROM meta WHERE key=?', (retry_after_key,))
                    if self._record_flags is not None:
                        self._record_flags['reverify_retry'] = True
                    return verdict
            conn.execute("UPDATE sources SET status='candidate' WHERE id=?", (sid,))
            conn.execute('DELETE FROM lineups WHERE source_id=?', (sid,))
            if self._record_flags is not None:
                self._record_flags['demoted'] = True
        conn.execute('DELETE FROM meta WHERE key IN (?, ?)', (retry_key, retry_after_key))
        if alive:
            label = quality_label_for(result.get('width'), result.get('height'))
            host = result.get('host') or urlkey.host(source['url'])
            base, score = media_score(effective, host)
            tier = 'qualified' if verdict == 'ok' else 'rejected'
            if verdict == 'ok' and dual_qualified(effective):
                tier = 'dual'
            if verdict == 'need_client_cap' and not _quality_reason(effective, quality):
                tier = 'qualified'
            conn.execute("""UPDATE sources SET width=?,height=?,fps=?,bitrate_kbps=?,
                video_codec=?,audio_codec=?,has_audio=?,ttfb_ms=?,
                startup_ms=?,interlaced=?,first_idr_ms=?,av_pts_skew_ms=?,audio_pts_jumps=?,
                quality_label=?,quality_tier=?,
                media_verified_at=?,base_score=?,score=? WHERE id=?""",
                tuple(result.get(k) for k in ('width', 'height', 'fps', 'bitrate_kbps',
                                               'video_codec', 'audio_codec', 'has_audio', 'ttfb_ms',
                                               'startup_ms', 'interlaced', 'first_idr_ms',
                                               'av_pts_skew_ms', 'audio_pts_jumps'))
                + (label, tier, now, base, score, sid))
            if result.get('ratio') is not None:
                _record_throughput(conn, sid, now, result)
            if result.get('host'):
                conn.execute("INSERT OR REPLACE INTO meta(key,value) VALUES (?,?)",
                             ('landing:' + str(sid), landing_key(host)))
        if verdict == 'ok':
            # 视频已验证 -> 上线；audio-only/不稳定/未判定保持 candidate（不占线路位）
            conn.execute(
                "UPDATE sources SET av=?, status='active', profile=?, last_verified=?, "
                'ok_streak=0, fail_streak=0, backoff_until=NULL, ' + cols + ' WHERE id=?',
                (av, profile, now) + ok_tail + (source['id'],))
            log.info('源 #%s 验证通过 -> active', source['id'])
        elif verdict == 'unsupported':
            conn.execute(
                "UPDATE sources SET status='unsupported', av=?, last_verified=?, "
                'backoff_until=NULL, ' + cols + ' WHERE id=?',
                (av, now) + tail + (source['id'],))
            log.info('源 #%s scheme 不支持 -> unsupported (%s)', source['id'], verdict_reason)
        elif verdict in ('need_key', 'need_client_cap'):
            conn.execute(
                "UPDATE sources SET status='drm', profile=?, av=?, last_verified=?, "
                'backoff_until=NULL, ' + cols + ' WHERE id=?',
                (profile, av, now) + tail + (source['id'],))
            log.info('源 #%s 加密待处理 -> drm/%s (%s)',
                     source['id'], profile, verdict_reason)
        elif verdict == 'abnormal':
            conn.execute(
                'UPDATE sources SET av=?, last_verified=?, backoff_until=NULL, ' + cols
                + ' WHERE id=?',
                (av, now) + tail + (source['id'],))
        else:  # fail
            streak = int(source['fail_streak'] or 0) + 1
            code = result.get('code')
            hours = 0
            if code is not None and int(code) in COOLDOWN_CODES:
                if _is_signed_url(source['url'], self._signed_params(source['url'])):
                    # 带签名参数的 403 -> 时效过期（短退避），不适用"403 直接 30 天"
                    verdict_reason = 'expired'
                    hours = int(self.cfg.settings.get('expired_backoff_hours',
                                                      DEFAULT_SETTINGS['expired_backoff_hours']))
                else:
                    hours = COOLDOWN_DAYS * 24
            elif streak >= 2:
                hours = BACKOFF_DAYS[min(streak - 2, len(BACKOFF_DAYS) - 1)] * 24
            until = iso_plus_hours(hours) if hours else None
            conn.execute(
                'UPDATE sources SET av=?, last_verified=?, fail_streak=?, backoff_until=?, '
                + cols + ' WHERE id=?',
                (av, now, streak, until)
                + (container, encryption, ns_drm, keyformat, ns_kid, caps_json,
                   verdict_reason or None)
                + (source['id'],))
            if until:
                log.info('源 #%s 验证失败(fail_streak=%d), 冷却至 %s',
                         source['id'], streak, until)
        return verdict

    def reevaluate_drm_pool(self):
        """客户端能力版本变更后的只读重判（FR-4 行为 4）。

        仅扫目标频道 status='drm' 的源；输入是库内已存 caps_required；**不发起任何网络请求**、
        **不写 verifications**、原子提交。密钥缺口（verdict_reason 标记）不受能力变更
        影响，保持 need_key；但库内已有有效内联密钥时不存在缺口，按能力重判。
        投递画像统一由唯一叶子 ``db.delivery_profile`` 派生。返回 {'scanned':n,'promoted':m}。
        """
        caps = self._client_caps()
        scope, params = channel_scope(self._target_channels())
        rows = self.db.query(f"SELECT * FROM sources WHERE status='drm' AND {scope}", params)
        scanned = promoted = 0
        with self.db.transaction() as conn:
            for r in rows:
                scanned += 1
                reason = r.get('verdict_reason') or ''
                needs_key = r['drm'] == 'clearkey' or reason in ('missing_key', 'key_unreachable')
                if needs_key and not _has_clearkey(r['drm_key'], r['kid']):
                    new_status, new_profile, new_reason = 'drm', 'need-key', 'missing_key'
                else:
                    allowed, missing = check_caps(
                        self._parse_caps_req(r.get('caps_required')), caps)
                    if allowed:
                        qualified = r['quality_tier'] == 'qualified' and r['media_verified_at']
                        new_status = 'active' if qualified else 'candidate'
                        new_profile = delivery_profile(r.get('encryption'), r.get('drm'))
                        new_reason = None
                    else:
                        new_status, new_profile = 'drm', 'unsupported-drm'
                        new_reason = 'caps:' + missing
                updated = conn.execute(
                    "UPDATE sources SET status=?, profile=?, verdict_reason=? WHERE id=? AND status='drm'",
                    (new_status, new_profile, new_reason, r['id']))
                if new_status == 'active':
                    promoted += updated.rowcount
        if scanned:
            log.info('能力门禁重判: 扫描 %d 条 drm 源, 提升 %d 条', scanned, promoted)
        return {'scanned': scanned, 'promoted': promoted}

    # 数量弱/质量弱阈值：有效线路或首发阵容干净线不足该数即弱（两处对齐）。
    _WEAK_MIN_LINES = 2

    def _line_counts(self):
        grouped = {}
        limit = int(self.cfg.settings['limits']['max_lines_per_channel'])
        for row in active_routes(self.db, self._target_channels() or None):
            if row['quality_tier'] not in ('pending', 'slow', 'rejected'):
                grouped.setdefault(row['channel_key'], []).append(row)
        return {key: len(lines) for key, rows in grouped.items()
                if (lines := available_lines(rows, limit))}

    def _clean_line_counts(self, channel_keys):
        h = self.cfg.settings['health']
        window = max(1, int(h.get('throughput_window', 3)))
        realtime = float(h.get('throughput_realtime_ratio', THROUGHPUT_REALTIME_RATIO))
        limit = int(self.cfg.settings['limits']['max_lines_per_channel'])
        out = dict.fromkeys((key for key in channel_keys if key), 0)
        keys = list(out)
        for start in range(0, len(keys), 500):
            grouped = {}
            for row in active_routes(self.db, keys[start:start + 500], window,
                                     peak_hours_cst=h.get('peak_hours_cst')):
                if row['quality_tier'] in ('pending', 'slow', 'rejected'):
                    continue
                grouped.setdefault(row['channel_key'], []).append(row)
            for key, rows in grouped.items():
                picked = select_lines(rows, limit if limit >= 0 else len(rows), diversify=False)
                out[key] = sum(r['quality_tier'] != 'dual' and not is_slow_window(
                    r['ratios'], min(realtime, THROUGHPUT_CLEAN_RATIO), r['container']) for r in picked)
        return out

    def _target_channels(self):
        targets = self.cfg.channels.get('channels') or ()
        return tuple(dict.fromkeys(k for k in targets if k))

    def _reverify_confirm_seconds(self):
        try:
            raw = float(self.cfg.settings.get('reverify_confirm_seconds',
                                              DEFAULT_REVERIFY_CONFIRM_S))
            return max(0.0, raw)
        except (TypeError, ValueError):
            return DEFAULT_REVERIFY_CONFIRM_S

    def next_reverify_retry_delay(self):
        """距最早一条等待确认的活跃源到达 reverify_after:<sid> 的剩余秒数；无则返回 None。"""
        channels = self._target_channels()
        if not channels:
            return None
        marks = ','.join('?' * len(channels))
        row = self.db.query_one(
            f"SELECT MIN(rv.value) AS earliest "
            f"FROM meta rv JOIN sources s ON rv.key = '{REVERIFY_AFTER_META_PREFIX}' || s.id "
            f"WHERE s.status='active' AND s.channel_key!='' AND s.channel_key IN ({marks})",
            channels)
        earliest = row['earliest'] if row else None
        if not earliest:
            return None
        target_dt = _parse_utc_iso(earliest)
        if target_dt is None:
            return 0.0
        remaining = (target_dt - _now_utc()).total_seconds()
        cap = self._reverify_confirm_seconds() + 1.0
        return max(0.0, min(remaining, cap))

    def _active_reverify(self):
        settings = self.cfg.settings
        channels = self._target_channels()
        if not channels:
            return []
        marks = ','.join('?' * len(channels))
        cutoff = iso_plus_hours(-int(settings.get('active_reverify_hours', 12)))
        now_iso = _utc_iso()
        regular_quota = max(0, int(settings.get('active_reverify_per_round', 30)))
        quota = regular_quota
        pending = pending_channels(self.db, channels)
        if pending:
            primary = self.db.query_one(f"""
                SELECT COUNT(*) AS n FROM lineups l JOIN sources s ON s.id=l.source_id
                WHERE l.rank=0 AND s.status='active' AND l.channel_key=s.channel_key
                  AND s.channel_key IN ({marks})""", channels)['n']
            quota = max(quota, int(settings['limits']['verify_batch']), primary, len(pending))
        rows = self.db.query(f"""
            WITH due AS (
                SELECT s.id, l.rank, (rv_after.value IS NULL AND s.media_verified_at IS NOT NULL) AS regular,
                       ROW_NUMBER() OVER (
                    PARTITION BY s.channel_key, l.rank
                    ORDER BY (rv_after.value IS NULL AND s.media_verified_at IS NOT NULL),
                             (s.startup_ms IS NOT NULL), s.media_verified_at,
                             s.score DESC, s.id) AS turn
                FROM sources s
                LEFT JOIN lineups l
                  ON s.id=l.source_id AND l.channel_key=s.channel_key
                LEFT JOIN meta rv_after
                  ON rv_after.key = '{REVERIFY_AFTER_META_PREFIX}' || s.id
                WHERE s.status='active' AND s.channel_key!='' AND s.channel_key IN ({marks})
                  AND (rv_after.value IS NOT NULL OR s.media_verified_at IS NULL OR s.media_verified_at <= ?
                       OR (s.startup_ms IS NULL AND s.container IN ('hls', 'dash', 'ts', 'm3u8')))
                  AND (rv_after.value IS NULL OR rv_after.value <= ?)
            )
            SELECT s.* FROM due JOIN sources s ON s.id=due.id
            ORDER BY (s.quality_tier='pending') DESC, (due.rank IS NULL),
                     due.regular, (due.rank != 0),
                     (s.startup_ms IS NOT NULL), due.rank, due.turn,
                     s.media_verified_at, s.score DESC, s.id LIMIT ?""",
            channels + (cutoff, now_iso, quota))
        # 只有旧版 pending 迁移可借用扩容名额，v13 的缺测项与在役源共用常规配额。
        if quota > regular_quota:
            return [row for index, row in enumerate(rows)
                    if index < regular_quota or row['quality_tier'] == 'pending']
        return rows

    def _select_batch(self, batch_size, *, recovery_only=False):
        """选取本轮待验证候选。

        过滤：仅目标频道中缓存与退避都已到期的 candidate。普通缓存 24h，
        曾合格且无拒收原因或仅初始化片、密钥获取失败，以及分辨率和音轨达标、
        仅慢速或样本不足的候选可反复复验。
        无有效线路的频道冷却 15 分钟，其余默认 1h。独立复活轮只选这两类到期源。
        排序（P1-F 弱频道优先，2026-09-25 扩展为三层）：
          tier0 数量弱：有效线路（active+video 且 profile ∈ DELIVERABLE_PROFILES）
                < _WEAK_MIN_LINES —— 看不了的频道最紧急；
          tier1 质量弱：首发阵容吞吐干净线不足 _WEAK_MIN_LINES —— "数量够但全是
                慢线"的频道（原两层设计里永远排不到验证预算）；
          tier2 其他。同级优先复验等待最久的短缓存候选，同时间按 score DESC。
        普通候选至少预留半批，名额不足时互补。单名额时无有效线的合格源优先。
        开关 settings.verify_quality_weak_enabled=False 时退回两层旧行为。
        """
        targets = self._target_channels()
        if batch_size <= 0 or (recovery_only and not targets):
            return []
        settings = self.cfg.settings
        quality = effective_quality_for_channel(settings, self.cfg.channels, None)
        cache_cutoff = iso_plus_hours(-int(settings['verify_cache_hours']))
        slow_hours = int(settings.get('slow_reverify_hours', DEFAULT_SETTINGS['slow_reverify_hours']))
        retry_cutoff = max(iso_plus_hours(-slow_hours), cache_cutoff)
        recovery_cutoff = max(iso_plus_seconds(-UNCOVERED_RETRY_SECONDS), cache_cutoff)
        line_counts = self._line_counts()
        covered, covered_channels = channel_scope(line_counts)
        # 候选选批沿用空清单时接受全部有名频道的规则。
        scope, channels = channel_scope(targets or None)
        resolution, resolution_params = _retry_resolution_sql(settings, self.cfg.channels)
        # 只取排序字段，整行（含 drm_key）留到入选后再取。旧库的一次性标记不参与判定。
        sql = f"""
            SELECT id, channel_key, score, last_verified, fast_retry FROM (
                SELECT id, channel_key, score, last_verified,
                       CASE WHEN (quality_tier='qualified' AND (verdict_reason IS NULL
                                  OR verdict_reason IN ('init_undetermined', 'key_unreachable')))
                              OR (verdict_reason IN (?, ?)
                                  AND ({resolution})
                                  AND (? = 0 OR has_audio = 1))
                            THEN CASE WHEN {covered} THEN 1 ELSE 2 END
                            ELSE 0 END AS fast_retry
                FROM sources
                WHERE status='candidate' AND {scope}
                  AND (backoff_until IS NULL OR backoff_until <= ?)
            )
            WHERE (last_verified IS NULL
               OR last_verified <= CASE fast_retry WHEN 2 THEN ? WHEN 1 THEN ? ELSE ? END)"""
        params = (*RETRYABLE_MEDIA_REASONS, *resolution_params, quality['require_audio'],
                  *covered_channels, *channels, utcnow(), recovery_cutoff, retry_cutoff, cache_cutoff)
        if recovery_only:
            # 复活轮只做限量取数，优先断粮频道，不扫描普通候选的吞吐窗口。
            rows = self.db.query(sql + """
                AND fast_retry > 0
                ORDER BY fast_retry DESC, last_verified, score DESC, id LIMIT ?""", (*params, batch_size))
            return self._load_candidates([r['id'] for r in rows])
        rows = self.db.query(sql, params)
        quality_enabled = bool(self.cfg.settings.get(
            'verify_quality_weak_enabled',
            DEFAULT_SETTINGS['verify_quality_weak_enabled']))
        clean_counts = (self._clean_line_counts({r['channel_key'] for r in rows})
                        if quality_enabled else {})

        def tier(ch):
            if line_counts.get(ch or '', 0) < Verifier._WEAK_MIN_LINES:
                return 0
            if (quality_enabled
                    and clean_counts.get(ch or '', Verifier._WEAK_MIN_LINES)
                    < Verifier._WEAK_MIN_LINES):
                return 1
            return 2

        rows.sort(key=lambda r: (tier(r['channel_key']), -r['fast_retry'],
                                 (r['last_verified'] or '') if r['fast_retry'] else '',
                                 -float(r['score'] or 0.0), r['id']))
        regular_count = sum(not r['fast_retry'] for r in rows)
        retries_left = max(batch_size // 2, batch_size - regular_count)
        picked = []
        for row in rows:
            if len(picked) >= batch_size:
                break
            if row['fast_retry']:
                if not retries_left and not (batch_size == 1 and row['fast_retry'] == 2):
                    continue
                retries_left -= 1
            picked.append(row['id'])
        return self._load_candidates(picked)

    def _load_candidates(self, picked, *, blacklist_recheck=False):
        # 两次查询间可能手工下线，须按原队列重新确认状态并保留挑选顺序。
        sql = 'SELECT * FROM sources WHERE id IN ({marks})'
        if blacklist_recheck:
            sql += " AND status='blacklisted' AND COALESCE(verdict_reason, '') NOT LIKE 'manual-offline:%'"
        full = {row['id']: row for row in query_in_batches(self.db.query, sql, picked)
                if blacklist_recheck or row['status'] == 'candidate'}
        return [full[i] for i in picked if i in full]

    def _rule_blocked(self, url):
        """现行死源规则判定（与 discovery.apply_rules 同一语义：host 前缀/域名子串）。"""
        try:
            host = urlsplit(url).hostname or ''
        except ValueError:
            return True
        rules = self.cfg.rules
        for pfx in rules.get('blacklist_host_prefixes') or []:
            if host.startswith(pfx.lower()):
                return True
        for dom in rules.get('blacklist_domains') or []:
            if dom.lower() in host:
                return True
        return False

    def _select_blacklist_recheck(self, quota):
        """陈旧拉黑复核：已不命中现行死源规则的 blacklisted 源，低频重回验证队列。

        背景（2026-09-25 实测）：拉黑是单向门 —— 规则删除/收窄后被旧规则拉黑的源
        永不复审（全库 3027 个拉黑源中 666 个已不命中现行规则；翡翠台 5 个此类源
        实测 2 个当前可播且吞吐优于首发线）。复核走 record() 既有六分类：ok 即
        转 active 复出；fail 保持 blacklisted 并记退避，不反复打扰。仍命中现行
        规则或手工下线的不复核；channel_key='' 的不复核（不参与输出，复核
        纯浪费预算，孤儿清理会按期回收）。配额独立于 verify_batch：候选按日滚动
        即饱和批次，若只放低优层级永远轮不到。
        """
        if quota <= 0:
            return []
        hours = int(self.cfg.settings.get(
            'blacklist_recheck_hours', DEFAULT_SETTINGS['blacklist_recheck_hours']))
        cutoff = iso_plus_hours(-hours)
        # 先只取 id/url 扫规则。命中现行规则的行占绝大多数，不必把 drm_key
        # 等整行读出来；配额内的少数再按原顺序取整行（record/probe 需要）。
        scope, params = channel_scope(self._target_channels())
        rows = self.db.query(
            f"SELECT id, url FROM sources WHERE status='blacklisted' AND {scope} "
            "AND COALESCE(verdict_reason, '') NOT LIKE 'manual-offline:%' "
            'AND (last_verified IS NULL OR last_verified < ?) '
            'AND (backoff_until IS NULL OR backoff_until < ?) '
            'ORDER BY score DESC, last_verified ASC',
            (*params, cutoff, utcnow()))
        picked = []
        for r in rows:
            if not self._rule_blocked(r['url']):
                picked.append(r['id'])
                if len(picked) >= quota:
                    break
        return self._load_candidates(picked, blacklist_recheck=True)

    @staticmethod
    def _should_circuit_open(results):
        """首次验证整批熔断判定（保守，纯函数、无副作用）。

        results 为已收集的 ``(row, result, dur_ms)`` 列表，且仅应在"本批计划结果
        全部正常收齐且未超时"时调用（run() 负责该完整性门禁）。返回 True 当且仅当：
        样本 >=3、全部 ``alive=False``，且每条失败原因为传输层异常
        （初始化片抓取失败看底层 why，其余优先看 verdict_reason，见
        app.throughput.is_transport_reason）。任一 HTTP 状态 / HTML 错误页 / 协议内容
        失败（含 reason 缺失）或任一条存活即拒绝熔断。
        """
        if len(results) < 3:
            return False
        for _row, result, _dur in results:
            if result.get('alive'):
                return False
            reason = result.get('verdict_reason') or result.get('why')
            if reason in ('init_undetermined', 'key_unreachable') and result.get('code') is None:
                reason = result.get('why')
            if not is_transport_reason(reason):
                return False
        return True

    def run_active_reverify(self):
        """仅针对在役待复验源（回流触发或连续失败确认）的快速验证轮。"""
        return self.run(active_only=True)

    def run_recovery(self):
        """仅复验目标频道的到期短缓存候选，沿用常规探测、熔断与落库。"""
        limit = min(RECOVERY_BATCH_LIMIT, int(self.cfg.settings['limits']['verify_batch']))
        return self._run_batch(self._select_batch(limit, recovery_only=True))

    def run(self, active_only=False):
        """一轮增量验证：batch_size 条、time_budget 分钟预算；返回统计 dict。

        批内先收集全部结果，再做整批熔断判定，最后逐条 record()：熔断时零落库
        （不写 verifications、不改 sources 状态/streak/backoff/last_verified），
        返回 ``circuit_open=True``。超时或结果未收齐时禁用熔断，按原逻辑落库。
        """
        batch = self._active_reverify()
        if not active_only:
            batch_size = int(self.cfg.settings['limits']['verify_batch'])
            if any(row['quality_tier'] == 'pending' for row in batch):
                batch_size = max(0, batch_size - len(batch))
            if batch_size:
                batch.extend(self._select_batch(batch_size))
            # 2026-09-25（方案C）：陈旧拉黑复核配额，独立于候选批次追加
            if self.cfg.settings.get('blacklist_recheck_enabled',
                                     DEFAULT_SETTINGS['blacklist_recheck_enabled']):
                quota = int(self.cfg.settings.get(
                    'blacklist_recheck_per_round',
                    DEFAULT_SETTINGS['blacklist_recheck_per_round']))
                recheck = self._select_blacklist_recheck(quota)
                if recheck:
                    log.info('验证轮: 追加陈旧拉黑复核 %d 条', len(recheck))
                    batch = batch + recheck
        return self._run_batch(batch)

    def _run_batch(self, batch):
        if not batch:
            log.info('验证轮: 无待验证候选')
            return {'batch': 0, 'ok': 0, 'abnormal': 0, 'fail': 0, 'unsupported': 0,
                    'need_key': 0, 'need_client_cap': 0, 'timeout': False,
                    'circuit_open': False, 'reverify_retry_pending': 0,
                    'demoted': 0, 'changed': False}
        limits = self.cfg.settings['limits']
        budget_s = float(limits['verify_budget_min']) * 60
        concurrency = int(limits['net_concurrency'])
        probe_limit = int(self.cfg.settings['network'].get('probe_fetch_limit', 393216))
        schemes = self.cfg.rules.get('unsupported_schemes')
        probe_bytes = self.cfg.settings.get('aes_probe_bytes', DEFAULT_SETTINGS['aes_probe_bytes'])
        log.info('验证轮: 取 %d 条候选 (预算 %.0f 分钟)', len(batch), budget_s / 60)
        # 预算用单调钟。墙上时钟前跳会在第一条结果后把本轮掐掉并禁用熔断；
        # 回拨则会把预算撑过整个批次，验证一直占着调度线程。
        deadline = time.monotonic() + budget_s
        stats = {'batch': len(batch), 'ok': 0, 'abnormal': 0, 'fail': 0,
                 'unsupported': 0, 'need_key': 0, 'need_client_cap': 0, 'timeout': False,
                 'circuit_open': False, 'reverify_retry_pending': 0,
                 'demoted': 0, 'changed': False}
        ua = self.net.ua
        requested = limits.get('media_concurrency', DEFAULT_SETTINGS['limits']['media_concurrency'])
        media_gate = threading.BoundedSemaphore(max(1, min(int(requested), concurrency)))
        net = _RoundNet(self.net, deadline, float(limits['timeout_s']), media_gate)

        def work(row):
            t0 = time.monotonic()
            if stopping(self.net) or t0 >= deadline:
                return None
            # DRM 期望值取自已入库的清单。worker 只探测，超时后不能自行落库。
            try:
                r = probe(net, row['url'], ua, limit=probe_limit,
                          unsupported_schemes=schemes, aes_probe_bytes=probe_bytes,
                          expect_drm=row['drm'], expect_kid=row['kid'], container=row['container'],
                          allow_range=(not row['drm'] and not row['encryption'] and not row['keyformat']
                                       and self.cfg.settings['health'].get('throughput_enabled', True)),
                          quality=effective_quality_for_channel(self.cfg.settings, self.cfg.channels,
                                                                row['channel_key']))
            except _RoundExpired:
                return None
            except TimeoutError:
                if time.monotonic() >= deadline:
                    return None
                raise
            finished = time.monotonic()
            if finished >= deadline:
                return None  # 整轮耗尽预算不能作为单源失败证据
            return row, dict(r, _measured_at=utcnow()), int((finished - t0) * 1000)

        results = []
        ex = ThreadPoolExecutor(max_workers=concurrency)
        try:
            futs = [ex.submit(work, row) for row in batch]
            remaining = max(0.0, deadline - time.monotonic())
            for f in completed_probes(self.net, futs, timeout=remaining):
                try:
                    result = f.result()
                    if result is None:
                        stats['timeout'] = True
                        break
                    results.append(result)
                except Exception as e:  # 单源异常不代表整批超时
                    log.error('验证探测异常: %s', redact_exc(e))
                if time.monotonic() >= deadline:
                    stats['timeout'] = True
                    break
        except TimeoutError:
            stats['timeout'] = True
        finally:
            # DNS 等阻塞操作不能强杀。到期取消排队任务，不在调度线程等迟到结果。
            ex.shutdown(wait=not stats['timeout'] and not stopping(self.net), cancel_futures=True)
        if stopping(self.net):
            return stats

        # 熔断门禁：仅"计划结果全部正常收齐且未超时"才允许判定，避免用超时前的
        # 部分样本错误代表整批；判定为真时本轮零落库。
        complete = (not stats['timeout']) and len(results) == len(batch)
        if complete and self._should_circuit_open(results):
            log.warning('验证轮: 本批 %d 条候选全部传输层失败, 触发整批熔断(零落库)',
                        len(results))
            stats['circuit_open'] = True
            log.info('验证轮完成(熔断): %s', stats)
            return stats

        # 非熔断：探测已结束。整批 verifications + sources 一次提交。
        # 单条 SAVEPOINT 失败不回滚其他源，也不中断本批。
        if results:
            media_cleared = False
            with self.db.transaction() as conn:
                for row, result, dur in results:
                    try:
                        verdict = self._guarded_record(conn, row, result, dur)
                    except Exception as e:  # noqa: BLE001 - 单条落库失败不中断
                        log.error('验证结果落库失败 source=%s: %s', row['id'], redact_exc(e))
                        continue
                    if verdict in stats:
                        stats[verdict] += 1
                    flags = getattr(self, '_last_guarded_flags', None) or {}
                    if flags.get('reverify_retry'):
                        stats['reverify_retry_pending'] += 1
                    if flags.get('demoted'):
                        stats['demoted'] += 1
                    if flags.get('media_cleared'):
                        media_cleared = True
                stats['changed'] = bool(stats['ok'] or stats['demoted'] or media_cleared)
                if not stats['changed']:
                    self.db.mark_non_deliverable()
        log.info('验证轮完成: %s', stats)
        return stats
