#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""一次性频道重归一化（OPTIMIZATION_ANALYSIS #26 配套工具）。

背景：discovery.ingest() 对重复 URL 只刷新 last_seen，不回改 channel_key——
扩充 config/channels.json 别名表后，已入库的未匹配源（channel_key=''）不会
自动被认领，需要本脚本按当前配置重新归一化一遍。

行为：
- 只处理 channel_key='' 的行（含 candidate/active/flaky/dead；blacklisted
  一并重算仅作留痕一致性，不影响验证队列——黑名单在入库阶段已拦截）；
- normalize_channel 命中目标频道 -> UPDATE channel_key；
- 幂等可重跑；结果统计写 meta('renormalize_last_run')；
- 不改 status/av/score——认领后的 candidate 由下一轮 verify 自然消费，
  active/dead 等状态由 health 按既有状态机管理。

用法（项目根目录）:
    python tools/renormalize_channels.py            # 执行重归一化
    python tools/renormalize_channels.py --dry-run # 只统计不写库

NAS 容器内执行:
    docker exec iptv-nas python3 /app/tools/renormalize_channels.py
"""
from contextlib import closing
import os
import sqlite3
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app.config import Config          # noqa: E402
from app.db import Database, utcnow    # noqa: E402
from app.dbbackup import _readonly_uri  # noqa: E402
from app.logutil import get_logger, setup_logging  # noqa: E402
from app.parser import ChannelParser   # noqa: E402

log = get_logger('renormalize')


_UNMATCHED = "SELECT id, channel_name FROM sources WHERE channel_key=''"


def _scan(rows, parser):
    updates = []
    for r in rows:
        key = parser.normalize_channel(r['channel_name'])
        if key:
            updates.append((key, r['id']))
    return updates


def renormalize(db, parser, dry_run=False):
    """重归一化所有未匹配源，返回 (scanned, claimed, updates)。"""
    rows = db.query(_UNMATCHED)
    updates = _scan(rows, parser)
    if dry_run:
        return len(rows), len(updates), []
    if updates:
        db.executemany('UPDATE sources SET channel_key=? WHERE id=?', updates)
    db.set_meta('renormalize_last_run', utcnow())
    return len(rows), len(updates), updates


def main(argv):
    dry = '--dry-run' in argv
    cfg = Config(ROOT)
    parser = ChannelParser(cfg)
    if dry:
        path = os.path.realpath(cfg.db_path)
        if not os.path.isfile(path):
            print('[dry-run] 数据库不存在')
            return 1
        uri = _readonly_uri(path)
        # 已关闭的 WAL 库用普通 mode=ro 也会新建 -wal/-shm。活库必须读到 WAL。
        if not os.path.exists(path + '-wal'):
            uri += '&immutable=1'
        elif not os.path.exists(path + '-shm'):
            print('[dry-run] WAL 缺少共享索引，无法无写入扫描')
            return 1
        try:
            with closing(sqlite3.connect(uri, uri=True)) as conn:
                conn.row_factory = sqlite3.Row
                rows = conn.execute(_UNMATCHED).fetchall()
        except sqlite3.Error:
            print('[dry-run] 无法只读扫描数据库')
            return 1
        print('[dry-run] 扫描 %d 条未匹配源, 可认领 %d 条' % (len(rows), len(_scan(rows, parser))))
        return 0

    setup_logging(cfg.log_dir)
    with closing(Database(cfg.db_path)) as db:
        db.migrate(cfg.settings)
        scanned, n, _ = renormalize(db, parser)
        log.info('重归一化完成: 扫描 %d 条, 认领 %d 条', scanned, n)
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
