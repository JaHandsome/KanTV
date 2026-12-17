# KanTV

KanTV 是极简的 Android TV 原生直播客户端（纯 Media3 引擎），支持在运行期直接配对自己的家庭服务（Hub）或导入自己的 M3U 播放列表与本地文件。可选服务端位于 `server/`，提供列表生成、线路健康检查与 Hub 接口；客户端和服务端在同一仓库维护。

源码、FFmpeg r2 构建材料和首个公开 APK 测试版一并提供。仓库及通用 APK 不附带私人播放源、订阅凭据或家庭服务器配对；只使用客户端无需部署服务端。

公开 APK 候选的构建、分发材料以及 NAS 更新清单的关系见 [APK 发布说明](docs/APK_RELEASE.md)。源码更新不会自动切换家庭应用的稳定更新入口。

## 下载公开测试版

`0.2.41-rc1`（versionCode `54`，包名 `com.kantv.app`）是公开测试版。打开[预发布页面](https://github.com/JaHandsome/KanTV/releases/tag/v0.2.41-rc1)，按设备 ABI 只下载并安装一个 APK：

- [arm64-v8a APK](https://github.com/JaHandsome/KanTV/releases/download/v0.2.41-rc1/com.kantv.app-v54-arm64-v8a.apk)
- [armeabi-v7a APK](https://github.com/JaHandsome/KanTV/releases/download/v0.2.41-rc1/com.kantv.app-v54-armeabi-v7a.apk)

需要 Android 8.0 / API 26 或更新版本。当前主分支已移除 GeckoView 浏览器内核与内置官网频道，客户端可独立使用，不需要 NAS：首次打开后可在引导页或管理中连接自己的家庭服务，或导入自己有权使用的 M3U 订阅与本地文件。仓库与通用 APK 不内置任何播放源；NAS 是可选的额外列表与 Hub 服务，见[服务端部署说明](server/deploy/README.md)。

发行 tag 对应本次 APK 使用的精确源码提交；发行附件中的 `kantv-source.tar.gz` 与该 APK 绑定。后续 `main` 上的文档或发布权限修复不属于这个 APK 的构建来源，不能用可变的 `main` 当前版本替代 tag 和发行附件。此公开测试版不改变家庭稳定更新入口。签名、SHA256、构建来源及测试覆盖见 [APK 发布说明](docs/APK_RELEASE.md)。

## 快速开始：构建客户端

准备 Git、**JDK 17**、Android SDK Platform **36** 和 Build-Tools **36.0.0**（与 CI 一致）。可以通过 Android Studio 的 SDK Manager 安装 SDK，并把项目的 Gradle JDK 设为 17；命令行构建需配置自己的 `JAVA_HOME` 和 `ANDROID_HOME`。

```sh
git clone https://github.com/JaHandsome/KanTV.git
cd KanTV
./gradlew :app:assembleDebug
```

以上命令面向 macOS / Linux；仓库当前不提供 Windows 原生 `gradlew.bat` 脚本。首次构建需要联网下载固定的 Gradle 和 Maven 依赖。

输出为 `app/build/outputs/apk/debug/app-debug.apk`，默认面向 **arm64-v8a**，最低 Android **8.0 / API 26**。32 位 ARM 设备改用：

```sh
./gradlew :app:assembleDebug -Pkantv.abi=armeabi-v7a
```

两种构建使用同一输出路径；需要保留两个包时，先保存前一个产物。将开发包安装到自己的测试设备后，可在首次引导页或管理中连接家庭服务，或导入自己的 M3U 订阅与本地文件。ABI 选择、SDK 安装、签名与常见问题见 [构建与实例配置](docs/CONFIGURATION.md)。

## 客户端：连接家庭服务或添加自己的列表

通用 APK 首次打开展示居中欢迎引导页，提供三个直达入口：

- **连接家庭服务**：在应用内填写局域网服务地址（如 `http://192.168.1.10:8420` 或 `hub.local:8420`，公网地址须使用 HTTPS）及可选播放反馈密钥，验证连通后自动同步精养的高清多线路池。
- **添加网络列表**：导入一个或多个自己有权使用的标准 `#EXTM3U` 订阅链接，同名频道自动合并为多条备用线路；无后台爬虫，仅在观看中按持续稳定播放与失败冷却自动优化本地选线顺序。
- **导入本地文件**：从电视或盒子本地存储导入标准 M3U 文件。

历史版本的内置官网网页播放（GeckoView）已退役，升级启动时会自动无感清理旧库中的官网网页来源并保留用户的自建订阅与观看记录；历史说明见 [官网频道退役说明](docs/OFFICIAL_WEBSITES.md)。

## 可选：部署自己的列表服务

需要集中维护播放源时，准备 Python 3.12 或更新版本、Docker Engine 和 Docker Compose v2 或更新版本，在仓库根目录执行：

```sh
python3.12 server/tools/init_config.py --output server/runtime/config
cd server
docker compose config --quiet
docker compose up -d --build
curl -fsS http://127.0.0.1:8420/healthz
```

容器启动后再检查健康接口；若尚未就绪，用 `docker compose ps` 和 `docker compose logs --tail=100 iptv-nas` 查看状态。若 Docker Hub 基础镜像下载失败，见 [官方镜像备用路径](server/deploy/README.md#基础镜像下载失败)。初始配置没有来源和目标频道，空播放列表是正常结果。按 [服务端部署说明](server/deploy/README.md#添加自己有权使用的来源) 先配置目标频道，再添加自己有权使用的来源，并显式配置局域网访问。

在 KanTV 或其他 M3U 播放器中导入 `http://你的服务地址:8420/live.m3u`。KanTV 要求播放列表以 `#EXTM3U` 开头。普通 M3U 订阅无需 Hub 配对（旧版 TVBox 专用 `/live.txt` 与 `/tvbox_lives_snippet.json` 已退役）。

默认 Compose 只向宿主机回环地址映射端口，不适合直接映射公网。

NAS 上的固定内网媒体来源可按 [显式内网授权](server/deploy/README.md#显式授权内网来源) 逐条配置协议、IP 和端口；默认仍拒绝内网抓取，不开放整个网段。

## FFmpeg r2 下载与来源

普通客户端构建直接使用仓库已附带的 AAR，无需先重编 FFmpeg。需要核对来源、重建或修改库时，使用 [r2 构建材料页面](https://github.com/JaHandsome/KanTV/releases/tag/ffmpeg-build-1.11.0-b37bf81-20261018)：

| 材料 | 下载与说明 |
| --- | --- |
| AAR | [固定版本 FFmpeg 库](https://github.com/JaHandsome/KanTV/releases/download/ffmpeg-build-1.11.0-b37bf81-20261018/media3-decoder-ffmpeg-1.11.0-ffmpeg6.0-b37bf81-repro.aar)，与 `app/libs/` 中默认制品相同 |
| 完整对应源码 | [r2 源码与重链接材料](https://github.com/JaHandsome/KanTV/releases/download/ffmpeg-build-1.11.0-b37bf81-20261018/media3-ffmpeg-1.11.0-b37bf81-corresponding-source-r2.tar.gz)，约 499 MB，含固定源码、补丁、许可、工具链记录与四 ABI 重链接输入 |
| 来源与校验 | [provenance](https://github.com/JaHandsome/KanTV/releases/download/ffmpeg-build-1.11.0-b37bf81-20261018/media3-ffmpeg-provenance.properties) · [SHA256SUMS](https://github.com/JaHandsome/KanTV/releases/download/ffmpeg-build-1.11.0-b37bf81-20261018/SHA256SUMS) |

这些附件是库的构建材料，不能作为应用安装包使用。Gradle 会校验默认 AAR 的 SHA256；详细复现方法见 [FFmpeg 构建说明](tools/ffmpeg/README.md)，制品与验证记录见 [默认 FFmpeg 记录](docs/FFMPEG_DEFAULT_20261015.md)。

## 开发与验证

仓库提供统一的验证入口 `tools/verify.py`（Python 3.12 标准库，与 `.github/workflows/ci.yml` 对齐），在仓库根目录运行：

```sh
# 快速离线检查（隐私树/历史、工具单测、release_local.sh 语法、服务端离线单测、诊断接收器单测）
python3.12 tools/verify.py --fast

# Android 调试单测、APK 构建与 Lint
python3.12 tools/verify.py --android

# 正式构建契约（ABI / 两种构建均无重诊断字段）与精确 runtime notice 校验
python3.12 tools/verify.py --release-check

# 完整本地 CI 校验（包含 Docker；跳过 Docker 可加 --skip-docker）
python3.12 tools/verify.py --all
```

服务端没有 pip 依赖（由 `server/tests/test_stdlib_only.py` 静态守卫）；CI 与 Docker 镜像统一使用 Python 3.12，TLS 回归需本机 `openssl`。Android 中依赖真实 Hub 载荷或外部 EPG 快照的检查需要另行提供输入。更多验证范围见 [构建说明](docs/CONFIGURATION.md#验证与故障排查)。

安装并启动本机 Docker 后，还可运行内网源授权的完整合成验收；CI 的 `server-docker` 任务执行相同入口：

```sh
python3.12 tools/verify.py --docker
# 或直接调用：
python3.12 server/tests/run_docker_private_sources.py
```

脚本覆盖默认拒绝、精确放行、撤销及容器重建后的持久化，使用独立配置和 Docker 资源。前提、证据与失败处理见 [Docker 自动验收](server/deploy/README.md#docker-内网源自动验收)。

### 可选 Git Hooks（提交前隐私与邮箱守卫）

仓库在 `.githooks/` 提供可选的本地 Git hooks：`pre-commit` 校验 author/committer 邮箱是否为 GitHub noreply 地址并执行 `tools/check_public_tree.py`，`pre-push` 执行 `tools/check_public_history.py`。按需在本机克隆中启用：

```sh
git config core.hooksPath .githooks
```

## 项目结构与使用边界

| 目录 | 内容 |
| --- | --- |
| `app/` | Android TV 客户端、JVM 单测和设备测试 |
| `server/` | 可选的 Python 自托管列表与 Hub 服务 |
| `tools/` | 构建、材料复现与受控发布工具 |
| `docs/` | 配置、接口契约和验证记录（目录索引见 [docs/README.md](docs/README.md)） |
| `third_party/` | 随仓库保留的第三方许可与来源记录 |

当前开发树的播放候选仍待真实设备持续播放验收，构建或模拟器通过不代表音画同步通过。[播放稳定性约定](docs/PLAYBACK_STABILITY.md) 记录 v53 的验收边界；v53 原件、旧历史、家庭配置与签名资料继续私有保留。公开源码与库材料不会自动更新已安装的家庭应用或稳定入口。

请使用自己有权访问的播放源。真实播放 URL、请求头、令牌、数据库和现场日志不进入 Git；服务端只部署在自己的受信网络中。客户端已移除重诊断报告上传功能，保留 Hub 播放反馈。Hub 和更新端点默认留空，按需配置自己的实例，详见 [实例配置](docs/CONFIGURATION.md#实例配对与签名)。

## 许可

项目自身代码采用 [MIT 许可证](LICENSE)。第三方组件保留各自许可和源码提供义务，见 [第三方说明](THIRD_PARTY_NOTICES.md)。
