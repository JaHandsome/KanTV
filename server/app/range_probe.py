"""One optional two-part measurement of the exact clear HLS segment just sampled."""
import http.client
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import AbstractContextManager
from dataclasses import dataclass
from email.utils import parsedate_to_datetime

from app.delivery import landing_key
from app.logutil import get_logger
from app.throughput import dual_candidate

log = get_logger('range_probe')


def _failure_reason(exc):
    code = getattr(exc, 'code', None)
    if isinstance(code, int) and 300 <= code <= 599:
        return f'http_{code}'
    if isinstance(exc, TimeoutError):
        return 'timeout'
    if isinstance(exc, (ValueError, http.client.IncompleteRead)) or code in (200, 206):
        return 'mismatch'
    if isinstance(exc, InterruptedError):
        return 'cancelled'
    return 'transport'


_UNSAFE = re.compile(rb'^[ \t]*#EXT-X-(?:KEY|SESSION-KEY|BYTERANGE|MAP|PART|PRELOAD-HINT|PREFETCH|'
                     rb'SERVER-CONTROL|RENDITION-REPORT|SKIP|I-FRAMES-ONLY)', re.I | re.M)
_ETAG = re.compile(r'"[!#-~]*"')
_COOLDOWN_S = 3600
_MAX_COOLDOWN_S = 86400


def plain_playlist(body):
    return not _UNSAFE.search(body.removeprefix(b'\xef\xbb\xbf').replace(b'\r', b'\n'))


def _header(headers, name):
    if hasattr(headers, 'get_all') and len(headers.get_all(name, [])) > 1:
        raise ValueError('duplicate response header')
    return headers.get(name)


def _identity(headers, length):
    encoding = _header(headers, 'Content-Encoding')
    return (_header(headers, 'Transfer-Encoding') is None
            and (encoding is None or encoding.lower() == 'identity')
            and _header(headers, 'Content-Length') == str(length))


def _date(value):
    try:
        parsed = parsedate_to_datetime(value)
        if parsed.tzinfo is not None:
            return parsed.timestamp()
    except (ValueError, TypeError, OverflowError, OSError):
        pass
    return None


def range_validator(status, headers, length):
    """只取 If-Range 所需的单个验证器，绝不携带 Cookie 等响应头。"""
    try:
        if (status != 200 or not (1 << 20) <= length <= (16 << 20)
                or not _identity(headers, length) or _header(headers, 'Content-Range') is not None
                or (_header(headers, 'Accept-Ranges') or '').lower() != 'bytes'):
            return None
        tag = _header(headers, 'ETag')
        if tag and _ETAG.fullmatch(tag):
            return 'ETag', tag
        modified = _header(headers, 'Last-Modified')
        if modified and modified.isascii() and modified.isprintable() and _date(modified) is not None:
            return 'Last-Modified', modified
    except ValueError:
        return None
    return None


@dataclass(frozen=True)
class RangePart:
    start: int
    end: int
    total: int
    validator: tuple
    cancelled: threading.Event

    @property
    def length(self):
        return self.end - self.start + 1

    def check(self, status, headers):
        name, value = self.validator
        expected = f'bytes {self.start}-{self.end}/{self.total}'
        if (status != 206 or _header(headers, 'Content-Range') != expected
                or not _identity(headers, self.length) or _header(headers, name) != value):
            raise ValueError('invalid partial response')


class RangeSample(AbstractContextManager):
    """Hold only the last segment's actual site through the optional Range measurement."""

    def __init__(self):
        self.segment = None
        self.lease = None

    def __exit__(self, *exc):
        if self.lease is not None:
            probe, site = self.lease
            probe.release(site)
            self.lease = None
        self.segment = None


class RangeProbe:
    """Shared by verification and throughput workers of one NetClient."""

    def __init__(self):
        self._lock = threading.Condition()
        self._busy = set()
        self._until = {}

    def acquire(self, site, timeout):
        with self._lock:
            if not self._lock.wait_for(lambda: site not in self._busy, timeout):
                raise TimeoutError('media site busy')
            self._busy.add(site)

    def release(self, site):
        with self._lock:
            self._busy.remove(site)
            self._lock.notify_all()

    def cooldown(self, site, headers, reason='unknown'):
        retry = headers.get('Retry-After') if headers else None
        retry = retry.strip() if isinstance(retry, str) else ''
        if retry.isascii() and retry.isdigit():
            # Skip leading zeros and cap before converting untrusted, arbitrarily long integers.
            digits = retry.lstrip('0')
            delay = _MAX_COOLDOWN_S if len(digits) > len(str(_MAX_COOLDOWN_S)) else int(digits or '0')
        else:
            delay = (_date(retry) or 0) - time.time()
        duration = min(_MAX_COOLDOWN_S, max(_COOLDOWN_S, delay))
        until = time.monotonic() + duration
        with self._lock:
            if until <= self._until.get(site, 0):
                return
            self._until[site] = until
        # Only landing_key digests and closed reason codes may reach the log.
        prefix = site[:12] if isinstance(site, str) and re.fullmatch('[0-9a-f]{64}', site) else 'unknown'
        if not re.fullmatch(r'http_[3-5][0-9]{2}|timeout|mismatch|cancelled|transport', reason):
            reason = 'unknown'
        log.warning('site=%s reason=%s cooldown_s=%d', prefix, reason, duration)

    def active_cooldown_count(self):
        with self._lock:
            now = time.monotonic()
            for site in [key for key, until in self._until.items() if until <= now]:
                del self._until[site]
            return len(self._until)

    def measure(self, net, row, sample, ua, timeout, deadline=None, *, lease=None):
        """Only one extra segment per source, no redirects, retries or speculative requests."""
        if not sample or not dual_candidate(row) or net.concurrency < 2:
            return None
        url, data, duration_ms, validator = sample
        if not validator or not duration_ms or duration_ms <= 0:
            return None
        site = landing_key(url)
        with self._lock:
            if self._until.get(site, 0) > time.monotonic():
                return None
            if lease is not None:
                if lease != (self, site) or site not in self._busy:
                    return None
            else:
                if site in self._busy:
                    return None
                self._busy.add(site)
        try:
            start = time.monotonic()
            end = start + timeout
            if deadline is not None:
                end = min(end, deadline)
            if end <= start:
                return None
            cancel = threading.Event()

            def fetch(lo, hi):
                part = RangePart(lo, hi, len(data), validator, cancel)
                if cancel.is_set():
                    return False
                try:
                    status, body, _, final = net.fetch_ex(
                        url, ua=ua, limit=part.length, timeout=timeout, budget_s=end - time.monotonic(),
                        require_complete=True, range_part=part)
                    if status != 206 or final != url or body != memoryview(data)[lo:hi + 1]:
                        raise ValueError('range mismatch')
                    return True
                except (OSError, http.client.HTTPException, ValueError, RuntimeError) as exc:
                    cancel.set()
                    self.cooldown(site, getattr(exc, 'headers', None), _failure_reason(exc))
                    return False

            mid = len(data) // 2
            with ThreadPoolExecutor(max_workers=2) as pool:
                left = pool.submit(fetch, 0, mid - 1)
                right = pool.submit(fetch, mid, len(data) - 1)
                complete = all((left.result(), right.result()))
            finished = time.monotonic()
            if complete and finished <= end:
                return (finished - start) * 1000 / duration_ms
            if complete:
                self.cooldown(site, None, 'timeout')
            return None
        finally:
            if lease is None:
                self.release(site)
