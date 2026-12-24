# 教程 06：可观测性、配置热重载与无 JVM 原生部署

写完功能只是第一步，把服务稳定跑在生产环境同样关键。本章介绍 KoTandem 的配置预检、不停机热重载、脱敏可观测性、本地诊断控制台以及单文件原生部署。

## 1. 分环境配置覆盖与启动前预检

KoTandem 使用声明式 `config/application.yaml`，按顺序叠加 `application-{env}.yaml` 与开发环境 `application-local.yaml`，环境变量优先级最高。所有敏感值强制使用 `${ENV_NAME}` 占位符：

```yaml
kotandem:
  application:
    environment: production
  server:
    host: 0.0.0.0
    port: 8080
    maxRequestBytes: 65536
  datasource:
    default:
      driver: postgresql
      connection: ${KOTANDEM_POSTGRES}
      pool:
        maximumSize: 16
        acquireTimeoutMillis: 5000
        reloadIntervalMillis: 15000
```

上线前用 `--check-config` 离线校验配置合法性与模块启动顺序（不连数据库、不占端口、绝不打印密码或连接串）：

```sh
KOTANDEM_ENV=production ./backend.kexe --check-config --config /etc/kotandem/application.yaml
```

## 2. 配置与连接池热重载

当配置了 `reloadIntervalMillis` 时，后端会在不重启进程的情况下轮询配置文件变化：

- **数据库连接池热重载**：支持在线调整 `maximumSize`、`acquireTimeoutMillis`、`idleTimeoutMillis`、`maxLifetimeMillis` 和 `transaction.timeoutMillis`。新池验证通过后接管新流量，旧池等待在途事务和流完成后优雅关闭；候选配置失败则保留旧池。
- **OTLP 端点热更新**：同样支持按配置轮询切换采集接收端。

## 3. 结构化日志、指标与脱敏审计

框架内建 `Monitoring` 插件与 `SqlTelemetry` 出口：

- **结构化 JSON Lines 日志**：每条事件记录 `rpc.completed`、`sql.slow`、`transaction.completed`、`sync.closed` 等核心指标，**白名单字段过滤**保证令牌、密码、SQL 原文和用户载荷绝不进入日志。
- **Prometheus 与 OTLP/HTTP 增量批导出**：直接对接 OpenTelemetry Collector 与 Prometheus 抓取。
- **健康探针**：内置 `/health/live` 与 `/health/ready`，适配 systemd、Nginx 与 Kubernetes 探针。

开发或排障时，既可以启动本地只读控制台：

```sh
python3 tools/dev_console.py --port 8080 --events events.jsonl --offline profiles.json
```

也可以直接把日志或离线 JSON 贴进 [在线调试台 → Dev Console 诊断页](../../debugger/)（纯浏览器本地解析，不上传任何数据）。

## 4. 无 JVM 单二进制构建与发布

通过 `./build.sh package` 打包目标平台的原生发布目录（Linux x64 / Linux ARM64 / macOS ARM64）：

```sh
./build.sh package linuxX64
```

产物是一个极简的原生发布包：包含编译好的 `backend.kexe`、`config/` 示例、SQL 迁移脚本与运行检查说明。部署到目标主机时**不需要安装 JDK / JRE**，配合仓库提供的 `deploy/README.md` 中的 `systemd` 与 `nginx` 模板即可完成零 JVM 上线与灰度回滚。

---

🎉 **恭喜完成全部 6 章实战教程！**
接下来你可以继续探索：
- [全栈项目初始化向导](../../initializer/) — 可视化定制你的第一个工程
- [在线调试台 & 契约浏览器](../../debugger/) — 交互调试 RPC / HTTP / WebSocket 与日志
- [14 页矢量架构与工程图册](../../architecture/) — 深入理解模块边界与编译期生成原理
- [完整技术参考手册](../guide/reference.md) — 查询全部环境变量、CLI 参数与验收脚本
