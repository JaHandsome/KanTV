#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""一次性手动验证轮（部署后加速消化新增候选；跑完自动重排线路+重建输出）。"""
import sys


def main():
    sys.path.insert(0, '/app')

    from app.builder import OutputBuilder
    from app.config import Config
    from app.db import Database
    from app.health import HealthMonitor
    from app.net import NetClient
    from app.verifier import Verifier

    cfg = Config('/app')
    cfg.settings['limits']['verify_budget_min'] = 8   # 手动轮压缩预算，8 分钟内完成
    db = Database(cfg.db_path)
    try:
        db.migrate(cfg.settings)   # 传 settings：v5 回填需 host 作用域签名参数名单
        net = NetClient(cfg)
        stats = Verifier(cfg, db, net).run()
        HealthMonitor(cfg, db, net).rebuild_lineups()
        out = OutputBuilder(cfg, db).build()
        print('VERIFY:', stats)
        print('BUILD:', out)
    finally:
        db.close()


if __name__ == '__main__':
    main()
