package io.kotandem.cli.project

import java.nio.file.Path

/** 已解析且尚未执行的 CLI 命令。 */
internal sealed interface Command

/** 打印根级使用说明。 */
internal object HelpCommand : Command

/** 打印当前 CLI 版本号。 */
internal object VersionCommand : Command

/** 在目标目录创建独立的 KoTandem Gradle 工程，或通过 dryRun 预览文件清单。 */
internal data class InitCommand(
    val target: Path,
    val packageName: String? = null,
    val preset: ProjectPreset = ProjectPreset.MINIMAL,
    val client: ClientKind? = null,
    val database: DatabaseKind? = null,
    val offline: Boolean? = null,
    val androidApp: Boolean? = null,
    val iosApp: Boolean? = null,
    val sdkMode: SdkMode = SdkMode.LOCAL,
    val sdkVersion: String = CLI_VERSION,
    val mavenRepo: String? = null,
    val dryRun: Boolean = false,
    val json: Boolean = false,
) : Command

/** 在现有工程中生成共享契约、服务端实现桩和生成任务接线；--full 追加持久化、迁移与客户端离线切片。 */
internal data class FeatureCommand(
    val name: String,
    val http: Boolean = false,
    val full: Boolean = false,
) : Command

/** 在现有持久化包中生成实体和仓储接口。 */
internal data class RepositoryCommand(val name: String) : Command

/** 在 KMP 客户端模块中生成面向指定功能的离线缓存与写队列门面及测试。 */
internal data class OfflineCommand(val name: String) : Command

/** 为指定功能生成服务端与共享客户端测试骨架。 */
internal data class TestCommand(val name: String) : Command

/** 在服务端生成外部能力插件封装与测试骨架。 */
internal data class PluginCommand(val name: String) : Command

/** 为现有后端模块追加下一个事务版本脚本。 */
internal data class MigrationCommand(val name: String) : Command

/** 列出本地迁移清单；--connect 只报告数据源是否存在，不建立连接。 */
internal data class MigrationStatusCommand(
    val connect: Boolean = false,
    val json: Boolean = false,
) : Command

/** 只读预览迁移脚本的事务包络、语句数量和破坏性操作。 */
internal data class MigrationPreviewCommand(
    val selector: String? = null,
    val json: Boolean = false,
    val sql: Boolean = false,
) : Command

/** 按路由或接口名预览 contract.json 的契约。 */
internal data class InspectCommand(
    val selector: String,
    val json: Boolean = false,
    val contract: String? = null,
) : Command

/** 从版本 1 契约清单生成或检查 OpenAPI 3.1 文档。 */
internal data class OpenApiCommand(
    val contract: String? = null,
    val out: String? = null,
    val check: Boolean = false,
) : Command

/** 从版本 1 契约清单生成与运行时无关的 TypeScript 或 Swift 客户端骨架。 */
internal data class SdkCommand(
    val language: String,
    val out: String,
    val contract: String? = null,
    val check: Boolean = false,
    val force: Boolean = false,
) : Command

/** 对当前工程执行离线诊断；--database 追加数据库配置与迁移预检，--json 输出稳定结构。 */
internal data class DoctorCommand(
    val database: Boolean = false,
    val json: Boolean = false,
) : Command

/** 运行契约兼容性检查或将最新生成的契约清单同步回基线文件。 */
internal data class ContractSyncCommand(
    val update: Boolean,
) : Command

/** 委托现有 Gradle 任务构建，默认持续构建；--fast 走 JVM 极速单测循环，--run 在 JVM 启动本地开发服务（--watch 自动热重启）。 */
internal data class DevCommand(
    val once: Boolean,
    val target: String?,
    val task: String,
    val fast: Boolean = false,
    val run: Boolean = false,
    val watch: Boolean = false,
) : Command
