# KanTV 局域网更新服务

服务仅读取管理员发布的 APK 和清单。请在受信任的内网使用，禁止公网暴露和路由器端口转发。服务不记录请求内容或鉴权头。

| 请求 | 鉴权 | 响应 |
| --- | --- | --- |
| `GET /health` | 无 | `ok`，仅表示服务可用 |
| `GET /v1/releases/latest` | Bearer | 对应 ABI 的 JSON 清单 |
| `GET /v1/releases/apk/<文件名>` | Bearer | 清单指定的 APK，支持单段 Range |

## 运行

在本目录中用 Python 3.12 启动。默认监听 `127.0.0.1:8091`，可用 `--host` 和 `--port` 指定内网地址和端口。

```sh
UPDATE_RECEIVER_TOKEN_FILE=/private/path/update-token python3.12 receiver.py --release-dir /path/to/releases
```

发布目录由 `--release-dir` 或 `DIAGNOSTICS_RECEIVER_RELEASE_DIR` 指定，启用时必须配置更新令牌。`UPDATE_RECEIVER_TOKEN` 优先于 `UPDATE_RECEIVER_TOKEN_FILE`。令牌文件应限制为服务账号可读，禁止提交。主机与端口也可通过 `DIAGNOSTICS_RECEIVER_HOST`、`DIAGNOSTICS_RECEIVER_PORT` 设置。

使用 `docker-compose.example.yml` 时，准备 `secrets/update_receiver_token`，设置 `DIAGNOSTICS_LAN_IP` 和 `KANTV_RELEASE_DIR`，按需设置 `DIAGNOSTICS_PORT`。确保容器内非 root 账号可读 secret，发布目录只读挂载。

服务限制为 32 个并发请求。请求头总期限和单次 APK 写入超时均为 15 秒，APK 传输总期限为 300 秒。

## 只读更新契约

发布目录只允许管理员离线写入，容器以 `:ro` 挂载。正式发布必须同时放置两个单 ABI APK：`latest.json` 固定指向 `arm64-v8a`（兼容不带 ABI 头的旧客户端），`latest-armeabi-v7a.json` 指向 32 位包；新版客户端通过 `X-KanTV-ABI` 请求对应通道。清单可从 `release-manifest.example.json` 复制后填写实际值。`apkPath` 只能是无目录的 ASCII `.apk` 文件名，字段必须严格完整，APK 必须是普通文件、大小与清单一致且不超过 256 MiB，并且 `lib/<abi>/` 必须恰好只含通道对应 ABI。服务不接受发布写入，不跟随 APK 符号链接，也不暴露目录。

更新端点只接受独立更新 Bearer token。APK 响应固定 `Content-Length` 并支持单段 `Range: bytes=start-end`。Android 端仍会独立验证 SHA-256、包名、递增 versionCode，以及下载 APK 与当前安装 APK 的签名证书一致，任何一项失败都不进入系统安装流程。

Android 构建可用 `KANTV_UPDATE_ENDPOINT`（字面 RFC1918 地址，路径固定为 `/v1/releases/latest`）和 `KANTV_UPDATE_TOKEN` 注入更新配置。正式签名需同时设置 `KANTV_RELEASE_KEYSTORE_FILE`、`KANTV_RELEASE_KEYSTORE_PASSWORD`、`KANTV_RELEASE_KEY_ALIAS`、`KANTV_RELEASE_KEY_PASSWORD`；值不进入仓库或日志。请核对正式包签名证书的 SHA-256 与两份清单一致。

在仓库根目录构建和打包双 ABI 产物。

```bash
python3 tools/lan_release/build_dual_abi.py
python3 tools/lan_release/lan_release.py pack-dual \
  --arm64-apk app/build/outputs/dual-abi/app-release-arm64-v8a.apk \
  --v7a-apk app/build/outputs/dual-abi/app-release-armeabi-v7a.apk \
  --release-dir /path/to/release
python3 tools/lan_release/lan_release.py verify-dual --release-dir /path/to/release
```

`pack-dual` 要求两个包的包名、版本号和签名完全一致，先写不可变 APK，再切 32 位清单，最后切换 legacy `latest.json`；禁止只更新其中一个架构。
