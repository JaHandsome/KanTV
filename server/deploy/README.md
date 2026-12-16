# KanTV 服务端部署

本服务使用 Python 标准库，无需安装 pip 依赖。建议宿主机使用 Python 3.12 或更新版本运行初始化工具；Docker 镜像与 CI 统一使用 Python 3.12。公开默认配置不包含播放来源，首次启动时列表为空属于预期状态。以下步骤从仓库根目录开始，使用 Docker Compose 和独立的 `server/runtime/` 持久化目录。

## 首次启动

需要已安装 Docker Engine 和 Docker Compose v2 或更新版本的插件。首次构建还需要 Docker daemon 能下载 Python 基础镜像；终端能访问网站不等于 daemon 能访问镜像仓库。先克隆公开仓库，在仓库根目录生成全新的配置，再从 `server/` 启动：

```sh
git clone https://github.com/JaHandsome/KanTV.git
cd KanTV
python3.12 server/tools/init_config.py --output server/runtime/config
cd server
docker compose config --quiet
docker compose up -d --build
docker compose ps
```

初始化器仅用代码中的公开默认值生成 `settings.json`、`channels.json`、`repos.json`、`rules.json` 和 `url_lists.json`。若目标目录已有这些文件之一或同名符号链接，命令会失败且不会覆盖；保留现有配置，或改用新的空目录并调整下文的 `IPTV_CONFIG_DIR`。`docker compose config --quiet` 在创建容器前检查 Compose 配置语法，不连接 Docker daemon。

Compose 默认把宿主机 `127.0.0.1:8420` 映射到容器 `8420`，容器内服务监听 `0.0.0.0:8420`。程序启动时先构建播放列表文件，再启动 HTTP 服务，所以在正常启动后 `/live.m3u` 会存在，即使尚无频道。检查服务和当前列表：

```sh
curl -i http://127.0.0.1:8420/healthz
curl -i http://127.0.0.1:8420/live.m3u
```

`/healthz` 检查进程和调度器心跳；它成功不代表已有可播放来源。默认空配置会生成不含频道条目的播放列表；M3U 仍有文件头和 EPG 元数据。`/live.m3u` 返回 `404 not ready` 表示输出文件尚未生成，通常应先查看容器日志和启动错误。

## 基础镜像下载失败

默认基础镜像为 Docker Hub 的 `python:3.12-slim`。如果构建在下载镜像或访问 `auth.docker.io` 时失败，先检查 Docker daemon 所用的网络、DNS 和代理；这类错误发生在应用运行之前。不要为了绕过下载问题改服务端代码或换成来源不明的镜像。

也可以使用 [AWS ECR Public 上的 Docker 官方镜像](https://aws.amazon.com/blogs/containers/docker-official-images-now-available-on-amazon-elastic-container-registry-public/)。Dockerfile 已提供 `BASE_IMAGE` 参数；在 `server/` 目录中执行：

```sh
docker compose build --build-arg BASE_IMAGE=public.ecr.aws/docker/library/python:3.12-slim
docker compose up -d --no-build --pull never
```

这一路径不需要 AWS 登录，使用的是 [Docker 官方 Python 仓库](https://gallery.ecr.aws/docker/library/python)。它仍需要能访问 ECR Public，不能保证解决所有网络问题。`--no-build --pull never` 使用上一步生成的本地服务镜像；如果还未成功构建，启动会失败。

构建参数不会自动保存。以后需要重建镜像时，仍用上面两条命令，并重复自己需要的 `IPTV_*` 变量；直接运行 `up --build` 会重新使用默认的 Docker Hub 基础镜像。参数行为见 [Compose build 说明](https://docs.docker.com/reference/cli/docker/compose/build/)。

## 添加自己有权使用的来源

先配置要输出的目标频道，再添加来源。初始化器生成的 `server/runtime/config/channels.json` 中 `channels` 为空；仅填播放源不会自动接受所有频道。可以在该文件中配置最小目标清单，例如：

```json
{
  "channels": ["CCTV1"],
  "order": ["CCTV1"],
  "aliases": {
    "CCTV-1": "CCTV1"
  }
}
```

`channels` 是允许进入验证和输出的频道键，`order` 指定输出顺序，`aliases` 将来源中的别名映射到已列出的键。示例仅声明名称，不附带任何播放源；请按自己的来源配置目标和别名。未匹配的条目可能被发现为候选，但不会进入频道验证或播放列表。文件中省略的字段由代码默认值补齐；不要用此示例覆盖已有部署的完整频道配置。

如果已经导入来源，之后才补目标频道或别名，旧的未匹配条目不会因重复发现自动改名。以下恢复流程用于已经由当前版本正常启动、完成数据库迁移的部署。保存频道配置后，用镜像内的现有重归一化工具认领这些条目；先停止服务以避免同时更新，再预览可认领数量、执行并启动：

```sh
docker compose stop iptv-nas
docker compose run --rm --no-deps --pull never iptv-nas python3 tools/renormalize_channels.py --dry-run
docker compose run --rm --no-deps --pull never iptv-nas python3 tools/renormalize_channels.py
docker compose up -d --no-build --pull never
```

频道认领阶段只为 `channel_key` 为空的既有条目匹配当前目标，不删除来源，不改来源状态、验证结果或得分；认领后的候选由启动后的验证轮处理。`--dry-run` 以只读 URI 打开数据库，不写入数据库、日志或 WAL，可直接预览可认领数量；正式写入前请先备份旧版本数据库并完成当前版本升级。

所有命令沿用同一组 Compose 项目、配置与数据目录变量。已有旧镜像需先按自己的基础镜像路径重建，才能使用该工具。

可以配置仓库清单或直接配置 M3U URL 清单。每个清单项的字段按服务端实际解析规则填写。以下 URL 使用保留示例域名 `example.invalid`，不会指向真实服务；使用前应替换为自己有权访问的实际来源。

仓库清单写入 `server/runtime/config/repos.json`。每项使用 `repo`（GitHub `OWNER/REPO`）、`branch`、仓库内 `path`、`channel`（`jsdelivr` 或 `ghproxy`）、`enabled` 和可选 `note`：

```json
{
  "repos": [
    {
      "repo": "OWNER/REPO",
      "branch": "main",
      "path": "playlist.m3u",
      "channel": "jsdelivr",
      "enabled": true,
      "note": "替换为自己维护或获准使用的仓库"
    }
  ]
}
```

直接 M3U URL 清单写入 `server/runtime/config/url_lists.json`。必需字段为 `id`、`url`、`enabled`；`refresh_minutes` 和 `user_agent` 可选：

```json
{
  "lists": [
    {
      "id": "my-playlist",
      "url": "https://example.invalid/playlist.m3u",
      "enabled": true,
      "refresh_minutes": 360
    }
  ]
}
```

列表应是服务可访问的 M3U 文本。服务端出站抓取仅接受 HTTP/HTTPS，默认要求清单、播放地址及重定向的 DNS 结果都是允许的公网单播地址。回环、内网、链路本地和保留网段默认会被 SSRF 防护拒绝；NAS 的可信内网媒体服务需按下一节逐条授权。这里的来源限制与下文“电视通过 LAN 访问本服务”是两个方向。

### 显式授权内网来源

在自己的 `server/runtime/config/settings.json` 中合并以下字段，保留其他配置。默认值为空列表，不会自动信任 NAS 所在网段：

```json
{
  "network": {
    "private_source_origins": [
      "http://192.168.1.10:8080",
      "https://[fd00::10]:8443"
    ]
  }
}
```

每项只授权“协议＋固定 IP＋端口”，必须显式写端口，不能带结尾斜杠、路径、查询、片段、用户名或密码。支持 IPv4 RFC1918 私网地址和 IPv6 ULA；不支持域名、CIDR、通配符、IPv6 zone 或映射地址。示例地址需替换为自己的专用媒体服务，实际清单 URL 则仍完整填写在 `url_lists.json` 中。

授权覆盖该 origin 上的全部 GET 路径。只列出自己控制的专用媒体端口，不授予 NAS 管理、Docker API 或路由器管理端口访问权限。名单只能由部署者维护，不能从播放列表、回流内容或外部请求动态生成。HLS 子清单、分片或密钥若位于另一内网 IP、端口或协议，也需要分别授权。

以下防护继续生效：

- 回环、链路本地、CGNAT、组播、保留网段及已知云元数据地址不能通过名单放行。IPv6 ULA 中也有 [AWS](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instancedata-data-retrieval.html) 和 [Google Cloud](https://docs.cloud.google.com/compute/docs/metadata/querying-metadata) 的标准元数据端点，仍予以拒绝。
- 授权固定 IP 直接绑定到确切连接地址，不经 DNS；给某个私网 IP 授权，不会允许任意域名解析到这个 IP。普通公网域名继续校验全部 DNS 结果并绑定连接，环境代理保持禁用。
- 同一内网 origin 内的路径重定向可跟随；公网跳入内网、内网跳到另一内网 origin 都拒绝，即使目标也在名单中。需要这类跨源跳转时，应在来源中直接配置最终目标。内网跳转到合规公网目标仍按普通公网策略校验。
- HTTPS 证书验证、请求体上限、总超时和并发限制不变；授权内网地址不会让自签名或不匹配的证书自动受信。

授权集合在网络客户端启动时固定，新增和删除都需要重启生效。撤销权限时先停止服务、删除对应条目，再启动；仅保存文件不会立即收回运行中客户端的旧授权。错误的名单会拒绝启动；热重载遇到无效配置时沿用上一次有效设置。配置检查只报告字段和条目序号，不输出条目内容。

撤销只阻止服务端后续抓取，不会自动删除数据库、已生成列表或客户端已有的来源 URL；停用已投递来源还需要另外整理来源与订阅。

调度器每次 tick 开始时都会重读配置；空闲等待最多 30 秒，但若当前 tick 正在执行网络任务，要等该任务结束后才会重新读取。读到配置不等于立即拉取来源。默认来源发现周期是 6 小时，验证周期 2 小时，探测周期 30 分钟。若希望配置来源后立即触发发现，可以重启服务：

```sh
docker compose restart iptv-nas
```

重启会重新开始调度，启动后的首轮会按当前配置运行到期任务；首次部署启动时也会立即开始首轮调度。若 `refresh_minutes` 阻止 URL 清单再次拉取，重启会清空该间隔的进程内计时并再次尝试。读取 `live.m3u` 确认最终生成内容；仅在 `/healthz` 返回成功时不能判断来源是否可用。

## 局域网客户端访问

默认仅本机可访问。先按前文完成镜像构建；若要让局域网电视或其他设备访问，在 `server/` 目录显式指定运行 Docker 主机的局域网地址，并复用已构建镜像，例如：

```sh
IPTV_BIND_ADDRESS=192.168.1.10 docker compose up -d --no-build --pull never
```

将示例地址替换为该主机当前实际使用的局域网 IP。先从另一台局域网设备确认订阅地址可达。

- KanTV 和其他 M3U 播放器使用 `http://192.168.1.10:8420/live.m3u`。KanTV 要求列表以 `#EXTM3U` 开头。
- 旧版 TVBox 专用输出（`/live.txt` 与 `/tvbox_lives_snippet.json`）已退役，不再由服务提供；请统一使用 `/live.m3u` 或 Hub 接口 `/api/hub/v1/*`。

不要把服务直接映射到公网。每次运行 `docker compose up` 创建或更新服务时都要带上相同的 `IPTV_BIND_ADDRESS` 赋值，否则 Compose 会按默认值改回 `127.0.0.1`。`docker compose start` 只是启动现有容器，不更改端口映射。`.gitignore` 已忽略 `.env`（包含 `server/.env`），但仍不建议将敏感值或本机部署覆盖长期留在仓库目录中。

普通 M3U 订阅不需要启用 Hub、配对或重编客户端。Hub 是独立的进阶接口，默认关闭且 token 为空；只有在了解既有 [Hub 契约](../docs/HUB_CONTRACT_V1.md)并完成独立的安全配置后才应启用。不要把 token 写入公开仓库、镜像或示例文件。

## 数据、配置与日常操作

Compose 把 `server/runtime/config` 和 `server/runtime/data` 分别挂载到容器的 `/app/config` 和 `/app/data`。数据目录保存数据库、种子和生成文件；配置与数据都留在仓库本机的 `server/runtime/` 下。不要把真实来源 URL、凭据、日志或运行数据提交到仓库。

从仓库根目录进入 `server/` 后，按需单独执行下列操作；实时日志用 Ctrl+C 退出查看，不会停止容器。创建或更新 LAN 服务时，仍需按上节重复同组 Compose 变量。

```sh
cd server
docker compose logs --tail=100 -f iptv-nas
docker compose stop
docker compose start
docker compose down
```

`stop` 停止容器但保留目录和数据；`start` 重新启动已有容器；`down` 移除容器和 Compose 网络，宿主机 bind mount 的 `runtime/config` 与 `runtime/data` 仍保留。代码没有变化时，用 `docker compose up -d --no-build --pull never` 重新创建容器。

拉取或切换代码后需要重建镜像：默认路径用 `docker compose up -d --build`；使用 ECR 备用路径时，重复 [基础镜像下载失败](#基础镜像下载失败) 中带 `BASE_IMAGE` 的构建与本地启动两步。两种路径都要保留原来的 `IPTV_*` 变量。首次部署或升级后查看 `docker compose ps` 和日志，再检查 `/healthz`、`/live.m3u`。不要用会删除卷或目录的命令清理运行数据。

可在 `server/` 启动命令前设置以下变量：

| 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `IPTV_BIND_ADDRESS` | `127.0.0.1` | 宿主监听地址；局域网访问时显式指定主机的局域网 IP |
| `IPTV_PORT` | `8420` | 宿主机端口；容器内仍使用 8420 |
| `IPTV_CONFIG_DIR` | `./runtime/config` | 宿主配置目录 |
| `IPTV_DATA_DIR` | `./runtime/data` | 宿主数据目录 |
| `TZ` | `UTC` | 容器时区 |

Compose 文件中的相对挂载路径以 `server/`（`docker-compose.yml` 所在目录）为基准；从仓库根目录用 `-f server/docker-compose.yml` 启动时也仍使用 `server/runtime/`。使用其他配置目录时，先通过初始化器为其生成全新配置，再设置 `IPTV_CONFIG_DIR` 指向它。

## 常见问题

- **`/live.m3u` 返回 `404 not ready`：** 正常启动会在开放 HTTP 服务前生成列表文件，因此此响应通常表示启动构建失败或输出目录挂载/权限异常。查看 `docker compose logs --tail=100 iptv-nas`。若列表返回 `200` 但为空，才表示当前没有可输出线路；配置自己有权使用的来源后重启服务立即触发首轮发现，或等待发现周期。
- **局域网设备连接失败：** 检查 `IPTV_BIND_ADDRESS` 是否是 Docker 主机的局域网 IP、端口映射是否生效，以及主机防火墙是否允许该局域网端口。默认 `127.0.0.1` 只接受本机访问。
- **来源日志出现 `blocked non-public address`：** 默认拒绝私网解析结果；NAS 媒体源需按 [内网授权](#显式授权内网来源) 配置固定 IP、协议和端口并重启。回环、链路本地、保留网段等禁用地址仍不可授权，域名也不能借用某个 IP 的授权。
- **已发现来源但列表仍为空：** 先确认 `channels.json` 的目标清单不是空的，来源频道名能匹配目标或别名；发现候选不等于验证成功。再查看验证结果，只有符合输出条件的已激活线路才会进入列表。
- **初始化提示目标已有配置：** 这是保护现有配置的行为。不要删除或覆盖未知数据；为公开部署选择新的空目录并相应设置 `IPTV_CONFIG_DIR`。
- **`docker compose` 命令不可用：** 安装并启用 Docker Compose 插件，再从 `server/` 目录运行命令。

## 本地配置检查与只读实例巡检

从仓库根目录执行以下命令，只验证样例和 Compose 配置，不连接远端服务：

```sh
python3.12 -m unittest discover -s server/tests -p test_public_config.py
cd server
docker compose config --quiet
```

启动实例后，可用只读校验脚本 `server/deploy/verify_instance.py` 一次性核对 Compose 配置、`/healthz`、`/api/status`（含数据不变量）、播放列表输出以及 Hub 订阅（`hub_schema=2` 与 `ETag`/`304`），脚本不读取凭据、不做任何写操作：

```sh
# 仅检查本地 Compose 语法
python3.12 server/deploy/verify_instance.py --compose-dir server

# 检查本地 Compose 与已运行实例（示例地址替换为自己的实例）
python3.12 server/deploy/verify_instance.py --compose-dir server --base-url http://127.0.0.1:8420

# 仅对已运行实例做 HTTP 只读巡检（如已启用 Hub 可加 --expect-hub enabled）
python3.12 server/deploy/verify_instance.py --skip-compose --base-url http://127.0.0.1:8420
```

## Docker 内网源自动验收

在 macOS / Linux 的 Git 检出目录中，准备 Python 3.12 或更新版本、已启动的本机 Docker 和 Compose v2 或更新版本，然后从仓库根目录执行：

```sh
python3.12 server/tests/run_docker_private_sources.py
```

这是一项联网构建、只使用合成媒体源的集成测试。首次运行需要 Docker daemon 能下载 `python:3.12-slim`。脚本只允许本机 Unix socket，拒绝 SSH/TCP 远端；请先选中自己的本机 Docker context，不要将 NAS 设置为本次测试目标。它不会部署到 NAS，也不构建或发布 APK。

脚本只导出当前检出目录中已跟踪的公开 Docker 构建输入，再在新的工作目录使用原 Compose 文件及独立覆盖文件运行。测试配置由初始化器全新生成，不读取现有部署配置、令牌、来源或数据。每次创建唯一项目和镜像名，宿主 HTTP 端口只绑定随机回环端口，两个合成媒体服务不发布宿主端口；应用的默认授权仍为空，Hub 默认关闭。

验收覆盖：

- 默认空配置启动、真实 Docker 健康检查及回环绑定；配置测试频道和来源后，空授权仍拒绝抓取。
- 精确授权协议、IP 和端口后，完成来源发现、HLS 主清单、相对子清单和分片验证，并检查 M3U 输出。
- 拒绝错误 IP、端口、协议、域名借用授权及跨内网来源重定向；同来源重定向正常工作。
- 按停止、删除授权、启动流程撤销，检查真实服务启动任务与新网络客户端都不再抓取；容器重建后，记录身份保留且撤销继续生效。
- 非法授权拒绝启动，错误不回显配置值。撤销不会自动删除数据库、既有列表或客户端已持有的 URL。

默认会创建唯一的临时证据目录，并在输出中打印其位置。也可以显式指定一个尚不存在的目录：

```sh
python3.12 server/tests/run_docker_private_sources.py --output-dir .scratch/docker-private-acceptance
```

重复执行时使用默认唯一目录，或为 `--output-dir` 换一个新目录；脚本拒绝覆盖已有目录。阶段结果、命令日志、退出状态和最终 `RESULT.json` 留在证据目录，只有全部检查和清理成功才写入 `COMPLETE` 并返回 0。失败时返回非零，控制台提供阶段和限量日志，便于在 CI 中定位。

成功、失败及可处理的中断都会尝试清理本次唯一项目的容器、网络和镜像，不执行全局 prune，也不删除其他部署。若进程被强制杀死或 Docker daemon 失联，检查证据中的清理结果，再仅处理该次项目；不能据此清理同机其他资源。

Docker Hub 下载失败时，可显式选择前文的官方镜像备用路径，不会自动切换镜像来源：

```sh
python3.12 server/tests/run_docker_private_sources.py --base-image public.ecr.aws/docker/library/python:3.12-slim
```

GitHub Actions 的 `server-docker` 任务在 Ubuntu 上执行相同脚本，使用只读仓库权限；日志属于合成验收，不上传 APK、创建 Release 或执行部署。这项测试验证本机 Docker 中的 IPv4/HTTP 合成流程，不代表家庭 NAS、IPv6/HTTPS 实网或真实电视播放验收。
