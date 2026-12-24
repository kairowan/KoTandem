# 发布包与部署

`./build.sh package <目标> <release|debug>` 把已链接的原生后端、示例客户端、配置、迁移脚本和部署说明打成一个带清单的归档。当前的发布目标是 `macosArm64`、`linuxX64` 和 `linuxArm64`，服务端运行时不需要 JVM。

## 生成并验证

```sh
./build.sh package macosArm64 release
python3 tools/test_release.py macosArm64 release
```

产物位于 `build/release/kotandem-<版本>-<目标>.tar.gz`，旁边是 `.sha256`。`debug` 包的文件名带 `-debug` 后缀，仅用于本机验证。`./build.sh ci` 会用调试包走同一打包和验证流程。

版本默认取自 [gradle.properties](../gradle.properties) 的 `koVersion`。发版时在命令前设置 `KOTANDEM_VERSION`，例如 `KOTANDEM_VERSION=0.2.0 ./build.sh package linuxX64 release`；脚本会同时用 `-PkoVersion` 构建并写入清单。标签驱动的发布工作流从 `v0.2.0` 这样的标签取版本。

验证脚本检查归档校验和、清单中的每个摘要、包结构与必须文件；在目标与宿主一致时还会解压并执行打包后的后端：`--check-config`、启动、`/health`、`/ready`、一次 `v1.user.get`、收到 `SIGTERM` 后退出。跨目标打包只做结构检查，不代替目标机运行。

可以使用系统校验工具核对归档：

```sh
sha256sum -c kotandem-0.1.0-linuxX64.tar.gz.sha256      # Linux
shasum -a 256 -c kotandem-0.1.0-macosArm64.tar.gz.sha256 # macOS
```

## 包内容

| 路径 | 用途 |
|---|---|
| `bin/backend.kexe`、`bin/user-client.kexe` | 已链接的后端与示例客户端 |
| `config/` | 基础配置、环境覆盖示例、数据库与 Redis 示例以及客户端配置；不包含任何 `*-local.yaml` |
| `sql/` | 001 至 008 的版本迁移脚本，供核对或人工管理旧库使用；运行时执行的是编译进产物的脚本 |
| `deploy/` | 本文副本、systemd 单元与 nginx 示例 |
| `DEPLOY.md`、`README.md` | 部署说明与项目文档 |
| `gradle.properties` | `koVersion` 等版本和构建元数据，不含凭证 |
| `manifest.json` | 格式版本、版本、目标、变体、源码修订（可从环境取得时）、工具链版本及逐文件字节数和 SHA-256 |

清单用于核对交付内容是否完整一致，不是数字签名。生产分发应保留受控归档和发布流水线自身的访问控制；当前没有签名与来源证明。

## 目标主机

- Linux 主机需要可用的 glibc、`libpq` 5 和 OpenSSL 3 的 `libcrypto`。macOS 需要 `libpq` 和 OpenSSL 3。可用 `KOTANDEM_LIBPQ`、`KOTANDEM_LIBCRYPTO` 指定动态库绝对路径。
- 准备专用系统用户与目录。下面的目录布局保留旧版本，便于回滚。

```sh
sudo useradd --system --no-create-home --shell /usr/sbin/nologin kotandem
sudo install -d -m 755 /opt/kotandem/releases/0.1.0 /etc/kotandem
sudo tar -xzf kotandem-0.1.0-linuxX64.tar.gz -C /opt/kotandem/releases/0.1.0 --strip-components=1
sudo ln -sfn /opt/kotandem/releases/0.1.0 /opt/kotandem/current
```

## 配置、结构校验与迁移

从发布包的 `config/application.yaml` 开始写 `/etc/kotandem/application.yaml`，设置 `kotandem.application.environment: production`，按[环境配置](../docs/guide/reference.md#环境配置与启动预检)填写数据源、Redis、监听地址与监控。生产环境会用 `application-production.yaml` 的 `auth.mode: accounts`；凭证放在 `/etc/kotandem/kotandem.env`（建议 `0600`，由 systemd 读取）或主机密钥管理中，不要写进发布包。`/etc/kotandem` 需允许服务用户读取，例如 `root:kotandem` 和 `0750`。

至少需要准备数据库连接与监听设置，例如通过环境文件提供 `KOTANDEM_POSTGRES`、`KOTANDEM_REDIS_HOST`、`KOTANDEM_REDIS_NAMESPACE` 等。完整键名和默认值见根 README 的配置表。改动后用新包里的二进制做离线预检：

```sh
sudo -u kotandem /opt/kotandem/current/bin/backend.kexe \
  --check-config --config /etc/kotandem/application.yaml
```

预检不连接数据库。确认配置后，显式查看并执行迁移；启动服务本身只做只读结构校验，不会改表：

```sh
sudo -u kotandem /opt/kotandem/current/bin/backend.kexe \
  --migration-status --config /etc/kotandem/application.yaml
sudo -u kotandem /opt/kotandem/current/bin/backend.kexe \
  --migrate --config /etc/kotandem/application.yaml
```

迁移命令需要读取 `/etc/kotandem/kotandem.env` 中的数据库凭据；`sudo` 默认不继承环境变量，应按主机策略把它加载到受限环境后再执行。只有确认目标库和备份后才运行 `--migrate`。已应用版本不可改写，也没有自动降级。

## systemd 与反向代理

示例单元位于 `deploy/systemd/kotandem.service`，它假定当前版本链接到 `/opt/kotandem/current`，配置和凭据位于 `/etc/kotandem/`。按实际路径、用户和停机时限调整后安装：

```sh
sudo install -m 644 /opt/kotandem/current/deploy/systemd/kotandem.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now kotandem
curl --fail http://127.0.0.1:8080/health
curl --fail http://127.0.0.1:8080/ready
journalctl -u kotandem -f
```

单元以 `SIGTERM` 停止服务并给 30 秒退出时间。进程先撤销就绪，再等待进行中的请求、关闭监听并逆序释放模块；外部网关应停止向该实例新发请求并观察 `/ready` 返回 503，直到进程退出。

服务端只提供明文 HTTP。对外暴露时需由可信网关终止 TLS：[deploy/nginx/kotandem.conf](nginx/kotandem.conf) 是 HTTPS 与 WebSocket Upgrade 的起点，包含升级所需的 `map`，长连接读写空闲期限设为 1 小时。`/health` 是固定存活响应；`/health/live` 只评估 liveness，`/health/ready`（与 `/ready` 同义）和 `/health/startup` 评估已注册的对应探针。**样例后端在配置 PostgreSQL 时注册执行 `SELECT 1` 的探针，因此就绪和启动检查会访问数据库；没有 Redis 探针。** 未完成装配或开始接收流量前 `/health/live`、`/ready`、`/health/ready` 和 `/health/startup` 返回 503。`/health/details` 和受保护的 `GET/HEAD /metrics` 需要 Bearer（指标默认只允许 `admin` 角色，且只有入口配置了导出回调才注册），不能作为匿名探针。网关把 `/ready` 作为新流量的就绪条件。不要为写请求配置自动重试，除非调用方复用同一个 `Idempotency-Key`。

## 滚动发布与回滚

1. 把新包解压到新的 `releases/<version>`，更新 `current` 符号链接前先对新二进制和配置执行 `--check-config`。
2. 先执行兼容的数据库迁移，再逐个实例切换。旧实例仍能读取的结构变更才可先迁移后发布；删除列、收紧约束等破坏性变更需要单独设计和备份。
3. 每次只切换一个实例并观察 `/ready`、错误率、数据库连接与日志。订阅连接会重新连接并按游标补读；数据库通知已支持多实例。网关不需要粘性会话。
4. 保留旧版本目录和包校验和。回滚时把 `current` 指回旧版本并逐个重启；数据库迁移只向前，若旧二进制不兼容新结构，需要恢复备份或前向修复，不能直接删除迁移记录。

## 尚未验证的边界

systemd 单元和 nginx 示例没有在真实 systemd/nginx 主机上执行。`test_release.py` 只在目标与宿主一致时启动打包的后端；`ci` 工作流覆盖 macOS ARM64 与 Linux x64 的调试包，`release` 工作流为三个目标分别配置了匹配的运行器（尚未在本机执行）。Linux 目标的动态库路径、TLS 证书轮换、多实例滚动发布和真实生产负载仍需按实际部署环境演练。
