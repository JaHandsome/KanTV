# KanTV 文档索引

本目录包含**现役规格与操作文档**，以及早期保留原路径的 **2026-09-08 调研归档**。查找当前行为、构建、发布或播放稳定性规则时，优先阅读下方现役文档。

## 现役规格与运维文档

| 文档 | 内容 |
| --- | --- |
| [CONFIGURATION.md](CONFIGURATION.md) | 客户端构建环境（JDK 17 / API 36 / Build-Tools 36.0.0）、ABI 选择、实例配对与排障 |
| [APK_RELEASE.md](APK_RELEASE.md) | 公开测试版 APK 身份、从干净提交准备发行包与家庭稳定入口边界 |
| [PLAYBACK_STABILITY.md](PLAYBACK_STABILITY.md) | `0.2.40`（v53）播放稳定基线、真机对照约束与禁止增加监测负担约定（基线文件哈希见 [PLAYBACK_STABLE_SOURCE_V53.json](PLAYBACK_STABLE_SOURCE_V53.json)） |
| [OFFICIAL_WEBSITES.md](OFFICIAL_WEBSITES.md) | 官网网页频道退役与升级清理说明 |
| [HUB_CLIENT.md](HUB_CLIENT.md) | 枢纽客户端落地（`hub_schema=2`）、运行期配对、`url_key` 门禁与回流边界 |
| [lan-update-rollout-checklist.md](lan-update-rollout-checklist.md) | 局域网双 ABI 候选准备、真机验收与受控切换检查清单 |
| [FFMPEG_DEFAULT_20261015.md](FFMPEG_DEFAULT_20261015.md) | 默认可复现 FFmpeg r2 制品身份、SHA256 与构建记录（候选复现记录见 [FFMPEG_REPRODUCIBLE_CANDIDATE_20261015.md](FFMPEG_REPRODUCIBLE_CANDIDATE_20261015.md)） |
| [REVIEW_REMEDIATION_20261015.md](REVIEW_REMEDIATION_20261015.md) | 2026-10-15 公开化审查整改记录 |

> **Hub 契约唯一权威副本位于 `server/docs/`**：[HUB_CONTRACT_V1.md](HUB_CONTRACT_V1.md) 与 [HUB_CONTRACT_CHANGELOG.md](HUB_CONTRACT_CHANGELOG.md) 为指向 [`../server/docs/HUB_CONTRACT_V1.md`](../server/docs/HUB_CONTRACT_V1.md) 和 [`../server/docs/HUB_CONTRACT_CHANGELOG.md`](../server/docs/HUB_CONTRACT_CHANGELOG.md) 的指针文件。

## 相关服务端与工具文档

- 服务端架构总览：[`server/docs/ARCHITECTURE.md`](../server/docs/ARCHITECTURE.md)
- 服务端交接说明：[`server/docs/HANDOFF.md`](../server/docs/HANDOFF.md)
- 服务端 Docker 部署与巡检：[`server/deploy/README.md`](../server/deploy/README.md)
- 受控双 ABI 局域网发布工具：[`tools/lan_release/README.md`](../tools/lan_release/README.md)
- FFmpeg 可复现构建配方：[`tools/ffmpeg/README.md`](../tools/ffmpeg/README.md)

## 历史调研归档（2026-09-08，仅供背景参考）

以下 10 份文档记录项目初期对 LibVLC、TiviMate、Kodi、Media3 与浏览器原型的调研；为保持历史链接有效保留在原路径，**不代表当前架构**（例如 VLC 引擎和 `OfficialWebLiveActivity` 均已于 2026-09-15 移除）：

- [requirements.md](requirements.md) — 初始需求草案
- [playback-strategy.md](playback-strategy.md) — 早期播放策略调研
- [adaptive-playback-routing.md](adaptive-playback-routing.md) — 早期多内核路由调研
- [remote-behavior.md](remote-behavior.md) — 初始遥控器交互草案
- [tivimate-feature-matrix.md](tivimate-feature-matrix.md) — TiviMate 功能对比矩阵
- [reference-analysis.md](reference-analysis.md) — 第三方客户端参考分析
- [kodi-source-analysis.md](kodi-source-analysis.md) — Kodi 播放源实现调研
- [media3-exoplayer-evaluation.md](media3-exoplayer-evaluation.md) — Media3 / ExoPlayer 评估记录
- [metadata-presets.md](metadata-presets.md) — 频道元数据与分组预设调研
- [validation.md](validation.md) — 初期验证方案记录
