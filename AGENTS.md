# Repository Guidelines

## NAS 连接（EasyTier）

本项目需要访问用户 NAS 时，自动选择家庭 NAS `home-nas`，默认通过 EasyTier。连接方式统一使用本机共享技能 `$nas-easytier`；未自动加载时读取 `~/.codex/skills/nas-easytier/SKILL.md`，目标地址、SSH 账号/端口、认证与身份核验以技能私有映射为准，不在仓库复制私有连接信息。当前工作树及子目录规则优先，worktree 按所属仓库识别；仅本地开发时不连接 NAS。

服务端操作继续读取 `server/AGENTS.md` 与 `server/docs/HANDOFF.md`；部署方法见 `server/deploy/README.md`。 连接技能不扩大当前任务的生产、数据、凭据或发布授权；已有明确授权不重复确认。共享技能缺失时报告缺失并继续可独立完成的本地工作，不猜账号、改认证或自动切回旧 LAN 地址。

## Project Structure & Module Organization

KanTV is a single-module Android TV application. Production Kotlin code lives in `app/src/main/java/com/kantv/app`, grouped by concerns such as `catalog/`, `epg/`, `playback/`, and `diagnostics/`. Android resources are under `app/src/main/res`; distributable, non-sensitive assets belong in `app/src/main/assets`.

`server/` is the iptv-nas list & hub service (Python 3.12 standard library only, zero pip deps, guarded by `server/tests/test_stdlib_only.py`) that runs in a Docker container on the home NAS (port 8420) and feeds this app subscriptions/lineups and receives playback feedback. It moved into this repo on 2026-09-25; its code of record is the NAS production deployment. Server tests run offline with `python3.12 server/tests/run_offline.py` (or via the unified entrypoint `python3.12 tools/verify.py --fast`). The frozen two-side contract v1.1 lives at `server/docs/HUB_CONTRACT_V1.md` (single canonical copy since 2026-09-25; `docs/HUB_CONTRACT_V1.md` is now just a pointer). Register changes per `server/docs/HUB_CONTRACT_CHANGELOG.md`. Server runtime data and credentials (`server/data/`, `server/config/settings.json`, `server/config/hub_client_token.txt`, signed-URL artifacts) never enter the repo; see the ignore rules and `server/AGENTS.md`.

Local unit tests mirror the production packages in `app/src/test/java`. Device instrumentation lives in `app/src/androidTest`. Both `debug` and `release` use the shared production sources. Keep product decisions and validation records in `docs/` (index in `docs/README.md`) and repeatable analysis utilities in `tools/`. `reference/` and `.tools/` contain local research material and are intentionally ignored.

## 工程原则

- 不保留向后兼容：旧写法/旧接口该删就删。底线：数据和数据库结构的改动先备份或先问。
- 选最简单的实现。
- 系统分层生长：先做基础层，需要再加。
- 组件模块化，每块只管一件事。
- 优先用成熟库，不重复造轮子。
- 加新依赖前先查现有依赖能不能用。
- 架构决策看长远。
- 拿不准时参考成熟产品的做法。

以上原则不覆盖、不放宽本文其余条款。删除旧写法或旧接口时，既有的数据库备份与回滚保留、凭据隔离与隐私门禁、不增加播放监测负担、Hub 合同 v1.1 及其变更门禁、`server/` 仅用 Python 3 标准库且零 pip 依赖仍然优先。

## Build, Test, and Development Commands

- `python3.12 tools/verify.py --fast` is the unified fast offline check (public tree/history privacy gates, tools tests, `bash -n tools/lan_release/release_local.sh`, `server/tests/run_offline.py` incl. stdlib-only and `url_key` parity guards, and diagnostics receiver tests).
- `python3.12 tools/verify.py --android` runs `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` (standard Android pre-PR check).
- `python3.12 tools/verify.py --release-check` runs ABI and release-diagnostics contract tests plus release runtime inventory, release build/lint, and exact runtime notice verification.
- `python3.12 tools/verify.py --docker` runs `server/tests/run_docker_private_sources.py` (isolated local Docker acceptance); `--all` runs every profile (`--all --skip-docker` omits Docker).
- Privacy & history gates (also included in `--fast`): `python3.12 tools/check_public_tree.py` and `python3.12 tools/check_public_history.py` (add `--all` on isolated public mirrors).
- Individual Gradle tasks: `./gradlew :app:testDebugUnitTest`, `./gradlew :app:assembleDebug` (`app/build/outputs/apk/debug/app-debug.apk`), `./gradlew :app:lintDebug`.
- Hub contract gate (required whenever `server/docs/HUB_CONTRACT_V1.md` §2 or `catalog/UrlKey.kt` changes):
  fetch the server's authoritative vectors and the `signed_params` they were produced with, then run
  `./gradlew :app:testDebugUnitTest --tests '*UrlKeyTest*' -Dkantv.urlkey.vectors=/tmp/server_vectors.json -Dkantv.hub.payload=/tmp/hub_payload.json`.
  0 failures is the acceptance condition; the vector files contain real URLs, so they stay in `/tmp` (explicit `-Dkantv.hub.payload` fails closed if missing/invalid/lacking `signed_params`).
- Hub live smoke (run before reporting hub work as done):
  `./gradlew :app:testDebugUnitTest --tests '*HubServerPayloadSmokeTest*' -Dkantv.hub.payload=/tmp/hub_payload.json`
  It does not replace the vector gate: live routes are currently all zero-hit shapes.

Use JDK 17 (with Android SDK Platform 36 and Build-Tools 36.0.0, matching CI) and Python 3.12 for server/tooling scripts. The Gradle wrapper supplies the required Gradle version. Heavy debug diagnostics have been removed. `ReleaseDiagnosticsContractTest.kt` guards against reintroducing `KANTV_DIAGNOSTICS` or `DIAGNOSTIC_DEFAULT_*` fields in Gradle or BuildConfig for either build type.

## Coding Style & Naming Conventions

Follow the official Kotlin style configured in `gradle.properties`: four-space indentation, trailing commas in multiline declarations, and focused files. Use `PascalCase` for classes and objects, `camelCase` for functions and properties, and `UPPER_SNAKE_CASE` for constants. Keep playback policy and state transitions testable outside Android UI classes.

## Testing Guidelines

Name test files `*Test.kt` and test methods by observable behavior, for example `staleErrorCannotReplaceNewChannelState`. Add regression tests for playback lifecycle, source fallback, parsing, persistence, and privacy changes. A green emulator build does not prove TV compatibility; report unit tests, APK build, emulator checks, and each real-device check separately.

For a suspected regression, first run the pre-change build as a control on the *same* environment before digging into environment-specific hypotheses (simulator fingerprint, UA, codec, etc.). The 2026-09-28 央视频 case was settled by exactly such a control — the pre-refactor build failed identically on the same emulator — after hours of speculation without one.

## 已验收的播放稳定基线

电视真机验收由用户负责，助手不主动安排、催验或将其列为助手未收尾任务；用户反馈问题时，查看已有日志和必要的单次、限量状态排查，不增加监测负担。分工细则见 [播放稳定性约定](docs/PLAYBACK_STABILITY.md)，以下基线、回滚和发布授权边界继续适用。

用户于 2026-10-14 将 **0.2.40（versionCode 53，com.kantv.app）** 固定为播放稳定基线：M3U 原生播放逻辑来自 **0.2.37（50）**，保留当时最新且正常的 Gecko，正式包重诊断关闭。用户已在 **5X** 实际验收通过；这不代表其他设备、所有频道或音画偏移的自动测量已通过。基线身份、产物哈希、源码归档和后续验证要求统一见 [播放稳定性约定](docs/PLAYBACK_STABILITY.md)；原始签名包、源码归档与家庭验收原件私有保留。

- 修改 M3U 或 Gecko 播放行为、缓冲、音频输出、解码/渲染、HLS 代理、换源与恢复、播放生命周期、相关依赖或监测调度前，先在同一 **5X、频道、实际线路** 上运行基线对照。记录版本/包哈希、线路指纹、启动周期、输出设置、网络条件和操作步骤；只保存脱敏证据。基线异常时先重新判断环境和来源，不直接归因候选代码。
- 候选包重复相同操作与播放观察窗口。实际线路改变、盒子重启或输出/网络条件变化时不能当作有效同条件对照；记录差异并重新验证。覆盖本次影响的首次播放、持续播放、换台或前后台恢复，至少完整越过已知故障窗口，不以短暂出声/出画替代持续播放检查。
- 原始签名 APK 是正式对照产物。不得覆盖或删除基线 APK、源码归档与清单，也不得清空订阅、频道或应用数据来强行降级。如果安装限制必须重建对照，仅允许基于归档源码调整安装/发布编号和既有构建环境注入，播放源码、依赖、Gecko 和监测开关必须保持一致并核对哈希；明确标记为“重建对照包”，不能称为原始基线 APK。
- **不得增加播放监测负担。** 调试包和正式包均不得恢复已移除的重诊断功能、开关或默认配置。保留基线已有的必要错误处理与低频播放保护。不得新增或恢复持续采集器、提高采样频率、逐帧音画配对、持续日志拉取、周期性 PSS/全 TS 扫描、PixelCopy/GPU 画面读回或性能追踪来代替真实验收。诊断仅使用已有错误信息和必要的单次、限量状态读取；不得因工具或 Skill 建议自行放宽此约束。
- 每次播放变更仍分开报告本地检查、线上部署/更新核验与未覆盖的真机观看范围。软件测试与构建成功不等于真机音画同步验收，但作为家庭自用项目，通过本地检查与代码审查后可直接上传并激活家庭 NAS 更新入口，同时保留旧版本 APK 与回滚快照。
- 新版本号、构建、CI 或短时运行成功不会自动更新此基线。只有用户明确验收并要求替换稳定基线后，才新增基线记录并更新当前指针；旧版归档与验收证据必须保留。

## Commit & Pull Request Guidelines

History uses Conventional Commit-style prefixes such as `feat:` and `fix:`. Write a short imperative subject describing one logical change. PRs should explain the user-visible result, list exact commands run, link the relevant issue or requirement, and include screenshots for UI changes. Call out untested devices or playback paths explicitly.

## Security & Configuration

Do not commit playlists, stream URLs, request headers, credentials, diagnostic tokens, APKs, or `app/src/main/assets/bundled-default/`. Logs, screenshots, fixtures, and reports must remain redacted. Hub artifacts follow the same rule: authoritative `url_key` vectors and live subscription payloads contain real URLs, so they stay outside the repo and are injected through `-Dkantv.urlkey.vectors` / `-Dkantv.hub.payload`; only redacted fixtures may be committed.

**Credentials stay with the tools.** Whenever a task needs a credential (Keychain items, NAS tokens, `.env*`, registry logins, API keys), let the tool perform the authenticated action itself instead of extracting the secret into the agent's own view. The test is one question: "does this put the secret in my hands?" If yes, it is out of bounds. Text an agent can see enters the session context and is sent with model requests, and a leaked credential cannot be un-leaked. Any exception needs explicit, per-incident approval, must read once, passes the value only through the process environment, and never prints, logs, or writes it anywhere.

GitHub 仓库为 `JaHandsome/KanTV`。拟公开历史从经过隐私核对的通用快照开始，旧家庭历史、准备阶段旧二进制与稳定标签仅在私有归档保留，禁止重新推送旧引用，不使用 `push --all` 或 `--mirror`。本机可保留私有历史引用；只推送明确审核的目标分支。历史 v53 文件哈希见 `docs/PLAYBACK_STABLE_SOURCE_V53.json`；它描述历史基线，不表示当前开发树相同。发布前运行 `python3.12 tools/check_public_tree.py` 和 `python3.12 tools/check_public_history.py`（或 `python3.12 tools/verify.py --fast`）；历史检查必须使用完整历史，不能通过浅克隆、ignore 或替换引用隐藏旧内容。独立拟公开镜像另外运行历史检查的 `--all`。默认 FFmpeg 制品及配套源码由 `app/libs/media3-ffmpeg-provenance.properties` 绑定，禁止回退到私有旧库或把其重新加入公开历史。

公开历史的 author 和 committer 使用 GitHub noreply 邮箱（`@users.noreply.github.com` 或 GitHub 的 `noreply@github.com`）。本项目自动提交显式使用 `JaHandsome <JaHandsome@users.noreply.github.com>`，不得继承全局个人邮箱；历史门禁同时核对全部祖先的两类邮箱，拒绝时只输出提交 hash，不打印地址。未来有意保留其他公开贡献者邮箱时，须先明确其公开意图并调整此策略，不能通过跳过门禁发布。

## Deployment Authorization

本项目为家庭自用项目：功能或修复完成本地测试与跨模型代码审查后，可直接备份并部署服务端到家庭 NAS（`iptv-nas`）、构建并激活双 ABI 局域网更新入口、合并 `main`，再核验服务健康与更新清单完整性，无需每次停下来请求起验收副本或二次确认。仍严格遵守：升级前热备份数据库、保留旧镜像与回滚快照、凭据由工具处理绝不回显或提交、不删除业务数据或历史回滚文件、不轮换令牌、不对外暴露公网端口。
