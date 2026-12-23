# kotandem-server

KoTandem 的服务端运行时与原生应用入口模块。生产交付面向 Kotlin/Native（`macosArm64`、`linuxX64`、`linuxArm64`），无 JVM 依赖；同时保留 `jvm` 目标用于快速单元测试。

## 核心能力

- **正式应用启动入口**：`kotandemApplication(args, fields = ...)`（见 [KoTandemApplication.kt](src/nativeMain/kotlin/io/kotandem/server/application/KoTandemApplication.kt)），统一完成配置文件加载、环境变量覆盖、`--check-config` 离线脱敏预检、插件与模块依赖校验、`resources { ... }` 作用域管理以及可选的配置热重载轮询。
- **传输与路由**：基于 Ktor CIO 引擎承载 `/rpc/{procedure}`、`/rpc/batch`、声明式 HTTP 路由与 `Bindings.group` 分组前缀、单订阅 `/sync/{procedure}`、多路复用 `/sync/multiplex`、SSE `/events/{procedure}` 以及受 Bearer 保护的 `/files/{id}`（含单段 Range 与可续传上传）。
- **请求保护边界**：统一执行相关性头与 `traceparent` / `X-Tenant-Id` 校验、全局准入与排队（`ServerLimits`）、全链路 `Deadline`、Bearer 认证、`@Idempotent` 幂等存储、`RpcInterceptor`、自动参数校验与角色/权限复核。
- **运维端点与优雅停机**：内置 `/health`、`/ready`、`/health/ready`、`/health/live`、`/health/startup`、受保护 `/health/details` 与指标出口；收到 `SIGTERM` / `SIGINT` 后撤销就绪、排空在途请求并逆序释放资源。

延伸阅读：[框架通用能力](../docs/engineering/framework-capabilities.md) · [路由分组与响应格式](../docs/engineering/routing-and-responses.md) · [原生发布包与部署](../deploy/README.md)

## 验证

```sh
./gradlew -PkoTarget=jvm :kotandem-server:jvmTest
./build.sh smoke
```
