# KanTV 服务端（iptv-nas）架构总览

> 运行环境：**Python 3.12 标准库零 pip 依赖**（由 `server/tests/test_stdlib_only.py` 静态守卫），Docker 基础镜像 `python:3.12-slim`，SQLite WAL 存储（幂等迁移定义于 `server/app/schema.py`），对外提供播放列表与 **Hub Contract v1.1（`hub_schema=2`）**。
>
> 契约规范以 [HUB_CONTRACT_V1.md](HUB_CONTRACT_V1.md) 与 [HUB_CONTRACT_CHANGELOG.md](HUB_CONTRACT_CHANGELOG.md) 为准；部署步骤见 [../deploy/README.md](../deploy/README.md)，交接边界见 [HANDOFF.md](HANDOFF.md)。

## 1. 运行拓扑与部署边界

```text
  上游 M3U 仓库 / URL 清单 / 本地种子
                │  (NetClient: 公网单播 SSRF 防护 + 显式 private_source_origins)
                ▼
     ┌──────────────────────┐
     │  Scheduler (daemon)  │  discovery ─▶ verifier (HLS/DASH/FLV/吞吐) ─▶ health (探活) ─▶ builder
     └──────────┬───────────┘
                │ 读写
                ▼
        SQLite (WAL)  +  原子输出文件 (/app/data/output/: live.m3u, live.media3.json)
                │ 只读（除 POST /api/hub/v1/feedback 落库）
                ▼
     ┌──────────────────────┐
     │  HttpServer (:8420)  │  GET/HEAD 列表 & 状态 & Hub 订阅 / POST Hub 回流 (Bearer Token)
     └──────────────────────┘
```

- **容器化部署**：`server/Dockerfile` 与 `server/docker-compose.yml` 默认将宿主 `127.0.0.1:8420` 映射到容器 `8420`，挂载 `server/runtime/config -> /app/config` 与 `server/runtime/data -> /app/data`；配置、数据库、令牌与签名 URL 产物均被 `.gitignore` 与 `.dockerignore` 排除，不进入仓库或镜像。
- **默认安全边界**：空配置启动不抓取任何来源，默认关闭 Hub（`hub.enabled=false`）且拒绝所有私网出站；内网媒体源须在 `settings.json` 的 `network.private_source_origins` 中逐条显式授权协议、IP 与端口。

## 2. 模块地图（`server/app/`）

| 分层 | 模块 | 职责 |
| --- | --- | --- |
| 入口与调度 | `main.py`, `config.py`, `scheduler.py`, `logutil.py` | 启动装配、信号优雅退出、配置热重载（含 `private_source_origins` 启动期固定与错误隔离）、后台任务调度、脱敏日志 |
| 存储与迁移 | `db.py`, `schema.py`, `dbbackup.py` | SQLite WAL 线程安全封装、幂等 schema 迁移、`url_key` 指纹守卫与重建、在线备份与 90 天历史裁剪 |
| 网络与抓取 | `net.py`, `discovery.py`, `parser.py` | SSRF/DNS 绑定与并发限流、GitHub 仓库 / URL 清单 / 种子来源发现与签名轮换更新、M3U/TXT 与 `#KODIPROP` 解析 |
| 验证与测速 | `verifier.py`, `bitstream.py`, `manifests.py`, `health.py`, `throughput.py` | HLS（含 AES-128）/ DASH / FLV 媒体探测与容器/DRM 分类、画质与下载比评估、周期探活与退避/熔断 |
| 身份与投递 | `urlkey.py`, `delivery.py`, `builder.py` | HUB CONTRACT v1.1 §2 `url_key` 唯一事实来源、fail-closed 投递画像过滤、播放列表与元数据原子生成 |
| HTTP 与枢纽 | `httpserver.py`, `hub.py`, `status.py` | 有界并发 `ThreadingHTTPServer`、Hub v1.1 四路由（订阅/回流/聚合/向量）、`/healthz` + `/api/status` + 纯 HTML `/status` |

## 3. SQLite 核心表（`app/schema.py`）

- **来源与归因**：`sources`（物理源、`url_hash` 字面唯一键、`url_key` 剥离签名后的物理身份键、容器/加密/DRM/投递画像 `profile`/质量分与退避状态）、`source_origins`（多来源溯源）、`repos`（上游仓库同步状态）。
- **验证与健康**：`verifications`（媒体深度验证记录）、`health_checks` / `health_events`（探活与状态跃迁）、`throughput_checks`（实时下载比窗口）、`lineups`（最终入选频道线路快照）。
- **Hub 回流与元数据**：`playback_reports`（客户端真机播放与冻结字段回流，遵循 §4.1 只记不自动删源/拉黑）、`hub_notices`（协议级通知计数）、`meta`（`schema_version`、`url_key` 名单指纹与统计锚点）。

## 4. HTTP 端点一览

| 端点 | 方法 | 鉴权 | 说明 |
| --- | --- | --- | --- |
| `/live.m3u`, `/live.media3.json` | GET / HEAD | 无 | 原子替换的静态 M3U 播放列表与 Media3 投递元数据产物（旧版 TVBox `/live.txt` 与 `/tvbox_lives_snippet.json` 已退役） |
| `/healthz` | GET / HEAD | 无 | 进程与调度器心跳（失联返回 `503`，驱动 Docker healthcheck） |
| `/api/status`, `/status` | GET / HEAD | 无 | JSON 运行快照（含数据不变量检查）与无 JS 预渲染 HTML 状态页 |
| `/api/hub/v1/subscription` | GET / HEAD | 无 | Hub v1.1（`hub_schema=2`）频道/线路/别名/`signed_params` 投递，支持 `If-None-Match` → `304`；复验期返回 `503` |
| `/api/hub/v1/feedback` | POST | Bearer Token | 接收客户端 `results[]` 与 `notices[]` 回流（`401` / `202` / `413`） |
| `/api/hub/v1/feedback/summary` | GET / HEAD | 无 | 回流聚合、冻结口径与通知计数（只读） |
| `/api/hub/v1/urlkey-vectors` | GET / HEAD | 无 | 导出后的权威 `url_key` 测试向量（文件缺失按 §2.5 fail-closed 返回 `404`） |

## 5. 工具与验证入口

- **配置与运维工具**（`server/tools/`、`server/deploy/`）：`init_config.py`（初始化干净公开配置）、`renormalize_channels.py`（增补目标频道后认领既有源）、`export_urlkey_vectors.py`（导出权威向量）、`server/deploy/verify_instance.py`（只读预检与线上接口巡检）。
- **离线验证**：`python3.12 server/tests/run_offline.py`（覆盖所有单元测试、`test_stdlib_only.py` 零第三方依赖守卫、以及 `test_urlkey_parity.py` 跨语言 `url_key` 一致性检查），或通过全仓统一入口 `python3.12 tools/verify.py --fast`。
- **容器验收**：`python3.12 server/tests/run_docker_private_sources.py`（隔离 Docker 环境下的合成媒体与 SSRF/内网白名单端到端验收）。
