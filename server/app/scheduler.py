# -*- coding: utf-8 -*-
"""Scheduler：定时流水线调度（P0-4）。

- daemon 线程 while True 循环，按 `last_run + 周期` 判到期；
  进程内的到期、休眠和心跳用单调钟，墙上时钟回拨不会把任务冻住；
  落盘的清理水位仍用墙上时钟（单调钟重启后归零，不能写入 meta）；
- 优先级：probe > verify > discovery > rebuild（探活最轻优先插队）；
- running 字典互斥防重入（上轮未完自动跳过，不排队堆积）；
- 每 tick 重读配置（热加载，改周期/阈值下轮生效）；
- 每个 tick 的每个任务 try/except 到任务粒度，任何异常只记日志继续循环（无人值守硬要求）。
"""
import copy
import threading
import time
import traceback

from app import schema
from app.builder import OutputBuilder
from app.config import Config, schedule_seconds
from app.db import Database, utcnow
from app.delivery import pending_channels
from app.discovery import SourceDiscovery
from app.health import HealthMonitor
from app.logutil import get_logger, redact_exc, redact_text
from app.net import NetClient
from app.verifier import DEFAULT_REVERIFY_CONFIRM_S, Verifier

log = get_logger('scheduler')

# 任务优先级（越小越先执行）
TASK_ORDER = ['probe', 'verify', 'discovery', 'rebuild']
# 周期字段名 -> settings.schedule 键
PERIOD_KEYS = {
    'probe': ('probe_minutes', 60.0),
    'verify': ('verify_hours', 3600.0),
    'discovery': ('discovery_hours', 3600.0),
    'rebuild': (None, None),   # rebuild 无独立周期，由 probe/verify 触发
}


# 回流去抖与候选复活各自排期。按源失败确认间隔与 Verifier 共用。
DEFAULT_REVERIFY_DEBOUNCE_S = 8.0
RECOVERY_INTERVAL_S = 15 * 60
TASK_RETRY_SECONDS = 30.0

# 记入 scheduler.history['stats'] 的精简标量键白名单（不含 URL 或私密文本）
_SUMMARY_STAT_KEYS = (
    'probed', 'alive', 'dead', 'circuit_open',
    'batch', 'ok', 'fail', 'abnormal', 'timeout', 'reverify_retry_pending', 'demoted',
    'discovered', 'new', 'dup', 'blocked', 'repos_added',
    'channels', 'changed', 'scanned', 'promoted',
)


def _compact_stats(res):
    if not isinstance(res, dict):
        return None
    out = {}
    for k in _SUMMARY_STAT_KEYS:
        if k in res and isinstance(res[k], (bool, int)):
            out[k] = res[k]
    return out or None


def _format_task_detail(name, res, elapsed):
    base = '完成 %.1fs' % elapsed
    if not isinstance(res, dict):
        return '完成, 耗时 %.1fs' % elapsed
    if name == 'probe':
        if res.get('circuit_open'):
            return '%s (熔断 dead=%s)' % (base, res.get('dead', 0))
        if 'alive' in res or 'dead' in res:
            return '%s (alive=%s dead=%s)' % (base, res.get('alive', 0), res.get('dead', 0))
    elif name in ('verify', 'reverify', 'recovery'):
        if res.get('circuit_open'):
            return '%s (熔断 batch=%s)' % (base, res.get('batch', 0))
        if 'batch' in res:
            tail = ' 超时' if res.get('timeout') else ''
            return '%s (ok=%s fail=%s abnormal=%s%s)' % (
                base, res.get('ok', 0), res.get('fail', 0), res.get('abnormal', 0), tail)
    elif name in ('discovery', 'url_lists'):
        if 'new' in res or 'blocked' in res:
            return '%s (new=%s dup=%s blocked=%s)' % (
                base, res.get('new', 0), res.get('dup', 0), res.get('blocked', 0))
    elif name == 'rebuild':
        if 'channels' in res:
            suffix = ' 未变化' if res.get('changed') is False else ''
            return '%s (channels=%s%s)' % (base, res.get('channels', 0), suffix)
    elif name == 'drm_reeval':
        if 'scanned' in res:
            return '%s (scanned=%s promoted=%s)' % (
                base, res.get('scanned', 0), res.get('promoted', 0))
    return '完成, 耗时 %.1fs' % elapsed


class Scheduler(threading.Thread):
    """流水线调度线程。"""

    def __init__(self, root, cfg=None):
        super(Scheduler, self).__init__(daemon=True, name='scheduler')
        self.root = root
        # threading.Thread 已定义内部方法 _stop()，不能用 Event 覆盖它；
        # 否则 join() 收尾时会把 Event 当函数调用并抛 TypeError。
        self._stop_event = threading.Event()
        self._wake_event = threading.Event()
        self._reverify_lock = threading.Lock()
        self._reverify_due_at = None
        self._recovery_due_at = None
        # 0 表示该任务本进程还没成功跑过。到期判断用单调钟，不能把 0 当成开机时刻。
        self.last_run = {t: 0.0 for t in TASK_ORDER}
        self.running = {t: False for t in TASK_ORDER}
        self._last_result = {}
        self._retry_at = {}
        # P1-E 调度心跳：最近一次 tick 的单调钟读数（healthz 判活依据，None=尚未运行）
        self.last_tick_time = None
        # P1-G 状态页：最近流水线任务结果（内存环形，上限 50 条）
        self.history = []
        # 正式入口与 HTTP/Hub/状态页共享配置；独立工具仍可只传 root。
        self.cfg = cfg if cfg is not None else Config(root)
        # 独立构建待办标志：输出相关配置热变更或任意任务变更投递产物时置 True，仅 build() 成功后清零。
        self.pending_rebuild = False
        with self.cfg.lock:
            self._last_client_caps = copy.deepcopy(self.cfg.settings.get('client_caps'))
            self._last_output_cfg = self._output_config_snapshot(self.cfg)
        self.db = Database(self.cfg.db_path)
        self.db.migrate(self.cfg.settings)   # 传 settings：v5 回填需 host 作用域签名参数
        self.net = NetClient(self.cfg)
        self.net.stop_event = self._stop_event
        self.discovery = SourceDiscovery(self.cfg, self.db, self.net)
        self.verifier = Verifier(self.cfg, self.db, self.net)
        self.health = HealthMonitor(self.cfg, self.db, self.net)
        self.builder = OutputBuilder(self.cfg, self.db)

    def request_reverify(self, delay_s=None):
        """请求去抖的快速在役复验唤醒（合批突发回流，不等待 verify_hours）。"""
        if delay_s is None:
            try:
                with self.cfg.lock:
                    delay_s = float(self.cfg.settings.get('reverify_debounce_s',
                                                          DEFAULT_REVERIFY_DEBOUNCE_S))
            except (TypeError, ValueError):
                delay_s = DEFAULT_REVERIFY_DEBOUNCE_S
        else:
            try:
                delay_s = float(delay_s)
            except (TypeError, ValueError):
                delay_s = DEFAULT_REVERIFY_DEBOUNCE_S
        target = time.monotonic() + max(0.0, delay_s)
        with self._reverify_lock:
            if self._reverify_due_at is None or target < self._reverify_due_at:
                self._reverify_due_at = target
        self._wake_event.set()

    @staticmethod
    def _output_config_snapshot(cfg):
        """提取影响产物/Hub 输出的配置快照，用于热加载后触发独立 rebuild。"""
        ch = cfg.channels if isinstance(cfg.channels, dict) else {}
        st = cfg.settings if isinstance(cfg.settings, dict) else {}
        limits = st.get('limits') if isinstance(st.get('limits'), dict) else {}
        paths = st.get('paths') if isinstance(st.get('paths'), dict) else {}
        return copy.deepcopy({
            'channels': {
                'channels': ch.get('channels'),
                'order': ch.get('order'),
                'channel_groups': ch.get('channel_groups'),
                'groups': ch.get('groups'),
                'group_index': ch.get('group_index'),
                'aliases': ch.get('aliases'),
                't2s_map': ch.get('t2s_map'),
                'epg_names': ch.get('epg_names'),
                'epg_xmltv': ch.get('epg_xmltv'),
                'epg_template': ch.get('epg_template'),
                'logo_template': ch.get('logo_template'),
            },
            'max_lines_per_channel': limits.get('max_lines_per_channel'),
            'output_dir': paths.get('output_dir'),
            'client_caps': st.get('client_caps'),
            'quality': st.get('quality'),
            'hub': st.get('hub'),
            'signed_url_params': st.get('signed_url_params'),
            'signed_url_params_by_host': st.get('signed_url_params_by_host'),
        })

    def _reverify_confirm_seconds(self):
        try:
            with self.cfg.lock:
                raw = float(self.cfg.settings.get('reverify_confirm_seconds',
                                                  DEFAULT_REVERIFY_CONFIRM_S))
                return max(1.0, raw)
        except (TypeError, ValueError):
            return DEFAULT_REVERIFY_CONFIRM_S

    def _next_reverify_retry_delay(self):
        next_delay_fn = getattr(self.verifier, 'next_reverify_retry_delay', None)
        if not callable(next_delay_fn):
            return None
        delay = next_delay_fn()
        if isinstance(delay, (int, float)) and not isinstance(delay, bool):
            return float(delay)
        return None

    def _has_pending_reverify(self, res=None):
        if self._next_reverify_retry_delay() is not None:
            return True
        return bool(isinstance(res, dict) and res.get('reverify_retry_pending'))

    def _schedule_pending_reverify(self, res=None, just_ran=False):
        """按最早一条待确认源的 reverify_after:<sid> 安排唤醒。"""
        if isinstance(res, dict) and res.get('circuit_open'):
            if self._has_pending_reverify(res):
                self.request_reverify(delay_s=self._reverify_confirm_seconds())
            return
        delay = self._next_reverify_retry_delay()
        if delay is not None:
            if just_ran and delay <= 0.0:
                batch = res.get('batch', 0) if isinstance(res, dict) else 0
                delay = (DEFAULT_REVERIFY_DEBOUNCE_S if batch > 0
                         else self._reverify_confirm_seconds())
            self.request_reverify(delay_s=delay)
        elif isinstance(res, dict) and res.get('reverify_retry_pending'):
            self.request_reverify(delay_s=self._reverify_confirm_seconds())

    # ---------- 周期 ----------
    def _period(self, task):
        """任务周期（秒）。

        P0 僵尸模式防御：settings.json 的 schedule 写成非法类型/值时，
        回退默认周期而非抛异常（否则调度线程会死于 _sleep_seconds）。
        """
        key, unit = PERIOD_KEYS[task]
        if key is None:
            return None
        return schedule_seconds(self.cfg.settings, key, unit)

    def _tick_fns(self):
        return {
            'probe': self.health.run,
            'verify': self.verifier.run,
            'discovery': self.discovery.run,
            'rebuild': self.builder.build,
        }

    def _run_task(self, name, fn):
        """互斥执行单个任务；异常只记日志（单轮异常不得杀进程）。

        P1-G：每次执行结果与精简统计写入 history（供 /status 与 /api/status 展示）。
        """
        if self._stop_event.is_set() or time.monotonic() < self._retry_at.get(name, 0):
            return False
        if self.running.get(name):
            log.warning('任务 %s 上轮未完成, 本轮跳过', name)
            return False
        self.running[name] = True
        t0 = time.monotonic()
        try:
            res = fn()
            self._retry_at.pop(name, None)
            self._last_result[name] = res
            finished = time.monotonic()
            if name in self.last_run:
                self.last_run[name] = finished
            elapsed = finished - t0
            detail = _format_task_detail(name, res, elapsed)
            self._push_history(name, True, detail, stats=_compact_stats(res))
            log.info('任务 %s %s', name, detail)
            return True
        except Exception as e:  # noqa: BLE001 - tick 粒度异常兜底
            self._retry_at[name] = time.monotonic() + TASK_RETRY_SECONDS
            safe = redact_exc(e)
            self._last_result.pop(name, None)
            self._push_history(name, False, '异常: %s' % safe)
            log.error('任务 %s 异常: %s\n%s', name, safe,
                      redact_text(traceback.format_exc()))
            return False
        finally:
            self.running[name] = False

    def _push_history(self, task, ok, detail, stats=None):
        """追加一条任务结果到环形历史（上限 50 条，超出裁剪最旧）。"""
        entry = {'task': task, 'ts': utcnow(), 'ok': bool(ok),
                 'detail': str(detail)[:120]}
        if stats:
            entry['stats'] = stats
        self.history.append(entry)
        if len(self.history) > 50:
            del self.history[:-50]

    def _has_active_sources(self):
        row = self.db.query_one("SELECT 1 AS x FROM sources WHERE status='active' LIMIT 1")
        return bool(row)

    def _rebuild_lineups_safe(self):
        if self._stop_event.is_set():
            return False
        try:
            changed = bool(self.health.rebuild_lineups())
            log.info('verify 后线路重排完成')
            return changed
        except Exception as e:  # noqa: BLE001 - 失败由下一轮探活兜底
            log.error('verify 后线路重排异常(下一轮探活兜底): %s', redact_exc(e))
            return False

    @staticmethod
    def _should_rebuild_after(task, res, extra_changed=False):
        if extra_changed:
            return True
        if isinstance(res, dict):
            if res.get('circuit_open'):
                return False
            if 'changed' in res:
                return bool(res['changed'])
            if task == 'discovery':
                return False
            return True
        if task == 'discovery':
            return False
        return res is not None

    def _run_rebuild(self, fns):
        if self._stop_event.is_set():
            return False
        self.pending_rebuild = True
        if not self.running.get('rebuild'):
            if self._run_task('rebuild', fns['rebuild']):
                self.pending_rebuild = False
                return True
        return False

    def tick(self):
        """一次调度判定：重读配置 -> 找到期任务 -> 按优先级串行执行并及时发布产物。"""
        # P1-E 心跳：tick 开始即刷新（后续任何异常都不影响心跳判定）。
        # 用单调钟：NTP 回拨时墙上时钟变小，不能把心跳年龄夹成 0。
        if self._stop_event.is_set():
            return
        self.last_tick_time = time.monotonic()
        # 订阅生成不能夹在名单发布与 url_key 刷新之间。
        with self.cfg.lock:
            previous_settings = self.cfg.settings
            try:
                self.cfg.reload()   # 热加载（JSON 小文件，开销可忽略）
            except Exception as e:  # noqa: BLE001
                log.error('配置热加载失败, 沿用旧配置: %s', redact_exc(e))
            if self._stop_event.is_set():
                self.cfg.settings = previous_settings
                return
            # P0-2 方案 C：签名名单指纹守卫。配置热加载可能改了 signed_url_params（含
            # settings.json 覆盖）——指纹变化即全表按当前名单重算 url_key（幂等，指纹不变
            # 零操作）。挂在这里同时覆盖「启动首轮 tick」与「热重载名单变更」两个触发点。
            try:
                rebuilt = schema.ensure_url_keys_fresh(self.db, self.cfg.settings)
                if rebuilt is not None:
                    log.info('签名名单指纹变化, 已全表重算 url_key: %s', rebuilt)
                    if hasattr(self.cfg, 'bump_generation'):
                        self.cfg.bump_generation()
            except Exception as e:  # noqa: BLE001 - 失败由下一轮 tick 重试，不杀调度
                # DB 仍持旧签名语义时，不向 Hub 暴露新名单；其他配置域照常热更新。
                self.cfg.settings = previous_settings
                if hasattr(self.cfg, 'bump_generation'):
                    self.cfg.bump_generation()
                log.error('url_key 指纹守卫异常(下一轮重试): %s', redact_exc(e))
            current_caps = copy.deepcopy(self.cfg.settings.get('client_caps'))
            current_output_cfg = self._output_config_snapshot(self.cfg)

        if self._stop_event.is_set():
            return
        config_changed = current_output_cfg != self._last_output_cfg
        if config_changed:
            self._last_output_cfg = current_output_cfg
            self.pending_rebuild = True

        fns = self._tick_fns()
        rebuild_failed_this_tick = False
        # 配置热加载修改 client_caps 时自动重判 drm 池（只读库内能力需求，零网络）
        if current_caps != self._last_client_caps:
            reeval = getattr(self.verifier, 'reevaluate_drm_pool', None)
            if callable(reeval):
                self._last_result.pop('drm_reeval', None)
                if self._run_task('drm_reeval', reeval):
                    self._last_client_caps = current_caps
                    if self._stop_event.is_set():
                        return
                    res = self._last_result.get('drm_reeval')
                    if isinstance(res, dict) and (res.get('promoted', 0) > 0 or res.get('demoted', 0) > 0):
                        self._rebuild_lineups_safe()
                        if not self._run_rebuild(fns):
                            rebuild_failed_this_tick = True

        # 配置可能只改变 Hub 别名或签名参数，先发布，不等耗时的网络轮次。
        if config_changed and self.pending_rebuild and not rebuild_failed_this_tick:
            rebuild_failed_this_tick = not self._run_rebuild(fns)
        if self._stop_event.is_set():
            return
        now = time.monotonic()
        due = [t for t in TASK_ORDER if self._is_due(t, now)]
        if ('verify' in due and 'probe' in due and not self.last_run['verify']
                and pending_channels(self.db, self.cfg.channels.get('channels') or [])):
            due.remove('verify')
            due.insert(0, 'verify')
        elif ('discovery' in due and 'verify' in due
              and not self._has_active_sources()):
            # 冷启动 / 无在役源时先执行 discovery 再 verify，避免新发现源空等一个周期。
            due.remove('discovery')
            due.insert(due.index('verify'), 'discovery')

        reverify_due = False
        with self._reverify_lock:
            if (self._reverify_due_at is not None and now >= self._reverify_due_at
                    and now >= self._retry_at.get('reverify', 0)):
                self._reverify_due_at = None
                reverify_due = True

        # 回流和失败确认触发的快速在役复验独立于常规 verify。
        if self._stop_event.is_set():
            return
        if reverify_due and 'verify' not in due:
            rev_fn = getattr(self.verifier, 'run_active_reverify', None)
            if not callable(rev_fn):
                rev_fn = fns['verify']
            self._last_result.pop('reverify', None)
            if self._run_task('reverify', rev_fn):
                res = self._last_result.get('reverify')
                lineups_changed = self._rebuild_lineups_safe()
                if self._stop_event.is_set():
                    return
                self._schedule_pending_reverify(res, just_ran=True)
                if self._should_rebuild_after('verify', res, lineups_changed):
                    if not self._run_rebuild(fns):
                        rebuild_failed_this_tick = True
            elif not self._stop_event.is_set():
                self.request_reverify(delay_s=TASK_RETRY_SECONDS)

        # 旧配置可能把 verify 周期固定在 1~2 小时。单调钟独立排期，同轮常规验证已覆盖候选。
        if self._recovery_due_at is None:
            self._recovery_due_at = (self.last_run['verify'] or now) + RECOVERY_INTERVAL_S
        if now >= self._recovery_due_at:
            if 'verify' in due:
                self._recovery_due_at = now + RECOVERY_INTERVAL_S
            elif self._run_task('recovery', self.verifier.run_recovery):
                self._recovery_due_at = now + RECOVERY_INTERVAL_S
                if self._should_rebuild_after('recovery', self._last_result.get('recovery')):
                    self._rebuild_lineups_safe()
                    if not self._run_rebuild(fns):
                        rebuild_failed_this_tick = True

        for task in due:
            if self._stop_event.is_set():
                return
            self._last_result.pop(task, None)
            if self._run_task(task, fns[task]):
                if self._stop_event.is_set():
                    return
                res = self._last_result.get(task)
                if task == 'verify':
                    # P0 修复：verify 激活/降级的源立即进 lineups 并立即构建发布，不等待后续 discovery
                    lineups_changed = self._rebuild_lineups_safe()
                    if self._stop_event.is_set():
                        return
                    self._schedule_pending_reverify(res, just_ran=True)
                    if self._should_rebuild_after('verify', res, lineups_changed):
                        if not self._run_rebuild(fns):
                            rebuild_failed_this_tick = True
                elif task == 'probe':
                    if self._should_rebuild_after('probe', res, False):
                        if not self._run_rebuild(fns):
                            rebuild_failed_this_tick = True
                elif task == 'discovery':
                    if self._should_rebuild_after('discovery', res, False):
                        if not self._run_rebuild(fns):
                            rebuild_failed_this_tick = True
            elif task == 'verify' and not self._stop_event.is_set() and self._has_pending_reverify():
                self.request_reverify(delay_s=self._reverify_confirm_seconds())

        if self._stop_event.is_set():
            return
        # 独立尊重 UrlListProvider.refresh_minutes（无需等待 6h discovery_hours）
        if 'discovery' not in due:
            has_due_ul = getattr(self.discovery, 'has_due_url_lists', None)
            run_ul = getattr(self.discovery, 'run_url_lists', None)
            if callable(has_due_ul) and callable(run_ul) and has_due_ul():
                self._last_result.pop('url_lists', None)
                if self._run_task('url_lists', run_ul):
                    res = self._last_result.get('url_lists')
                    if self._should_rebuild_after('discovery', res, False):
                        if not self._run_rebuild(fns):
                            rebuild_failed_this_tick = True

        if self._stop_event.is_set():
            return
        # 重启恢复 / 异常兜底：若库中仍有未排期的待确认源，自动补挂最早唤醒时间。
        with self._reverify_lock:
            has_due_at = self._reverify_due_at is not None
        if not has_due_at:
            self._schedule_pending_reverify(just_ran=False)

        # 输出配置变更或上一轮 rebuild 失败留下的待办：在常规任务后独立刷新产物。
        if self.pending_rebuild and not rebuild_failed_this_tick:
            self._run_rebuild(fns)

        if self._stop_event.is_set():
            return
        # 数据清理（低频：每天最多一次）。水位写在 meta 里，必须用墙上时钟：
        # 单调钟在重启后归零，写进去会让清理永远等到开机满一天。
        try:
            wall = time.time()
            last_cleanup = float(self.db.get_meta('last_cleanup', '0') or 0)
            if wall - last_cleanup > 86400 or last_cleanup > wall + 300:
                with self.cfg.lock:
                    settings = self.cfg.settings
                if self.db.cleanup(
                        settings.get('retention_days', 90),
                        settings.get('dead_retention_days', 30),
                        settings.get('checks_retention_days', 7),
                        settings.get('orphan_retention_days', 30)):
                    self.db.set_meta('last_cleanup', str(int(wall)),
                                     affects_deliverables=False)
        except Exception as e:  # noqa: BLE001
            log.error('数据清理异常: %s', redact_exc(e))

    def _is_due(self, task, now):
        """周期任务是否到期。last_run<=0 表示本进程尚未成功执行，立即到期。"""
        if now < self._retry_at.get(task, 0):
            return False
        period = self._period(task)
        if period is None:
            return False
        last = self.last_run[task]
        return last <= 0.0 or now - last >= period

    def _sleep_seconds(self):
        """距下一个到期任务的时间（上限 30s，保证热加载响应性）。"""
        now = time.monotonic()
        waits = []
        for t in TASK_ORDER:
            p = self._period(t)
            if p is None:
                continue
            last = self.last_run[t]
            due_at = 0 if last <= 0.0 else last + p
            waits.append(max(1.0, max(due_at, self._retry_at.get(t, 0)) - now))
        if self.pending_rebuild:
            waits.append(max(1.0, self._retry_at.get('rebuild', 0) - now))
        if self._recovery_due_at is not None:
            waits.append(max(1.0, max(self._recovery_due_at, self._retry_at.get('recovery', 0)) - now))
        with self._reverify_lock:
            rev_at = self._reverify_due_at
        if rev_at is not None:
            waits.append(max(0.05, max(rev_at, self._retry_at.get('reverify', 0)) - now))
        ul_wait_fn = getattr(self.discovery, 'next_url_list_wait', None)
        if callable(ul_wait_fn):
            ul_wait = ul_wait_fn()
            if ul_wait is not None:
                waits.append(max(1.0, float(ul_wait), self._retry_at.get('url_lists', 0) - now))
        return min(min(waits) if waits else 30.0, 30.0)

    # ---------- 主循环 ----------
    def run(self):
        sched = self.cfg.settings.get('schedule')
        if not isinstance(sched, dict):
            log.error('配置 settings.schedule 非法(%r), 周期将回退默认值', sched)
            sched = {}
        log.info('调度器启动: discovery=%sh verify=%sh probe=%smin',
                 sched.get('discovery_hours', '?'),
                 sched.get('verify_hours', '?'),
                 sched.get('probe_minutes', '?'))
        while not self._stop_event.is_set():
            self._wake_event.clear()
            try:
                self.tick()
            except Exception as e:  # noqa: BLE001 - 任何 tick 异常不杀线程
                log.error('调度 tick 异常: %s\n%s', redact_exc(e),
                          redact_text(traceback.format_exc()))
            if self._stop_event.is_set():
                break
            try:
                self._wake_event.wait(self._sleep_seconds())
            except Exception as e:  # noqa: BLE001 - P0 僵尸模式防御：休眠计算异常退避而非杀线程
                log.error('调度休眠计算异常, 退避 30s: %s', redact_exc(e))
                self._wake_event.wait(30.0)
        try:
            self.db.close()
        except Exception:  # noqa: BLE001
            pass
        log.info('调度器退出')

    def stop(self):
        self._stop_event.set()
        self._wake_event.set()
