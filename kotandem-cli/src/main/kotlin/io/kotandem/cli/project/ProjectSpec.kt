package io.kotandem.cli.project

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val CENTRAL_VERSION = "0.0.1"
internal val CLI_VERSION = ProjectPreset::class.java.`package`.implementationVersion ?: "0.1.0-SNAPSHOT"

/** 项目初始化预设，统一映射客户端形态、数据库适配器、离线能力与移动端宿主壳默认值。 */
internal enum class ProjectPreset(val cliValue: String) {
    MINIMAL("minimal"),
    BACKEND("backend"),
    KMP_MOBILE("kmp-mobile"),
    FULLSTACK("fullstack"),
    ;

    companion object {
        fun parse(raw: String): ProjectPreset? = entries.firstOrNull { it.cliValue == raw }
    }
}

/** 初始化工程中客户端模块的构建形态。 */
internal enum class ClientKind(val cliValue: String) {
    NATIVE_CLI("native-cli"),
    KMP_SHARED("kmp-shared"),
    ;

    companion object {
        fun parse(raw: String): ClientKind? = entries.firstOrNull { it.cliValue == raw }
    }
}

/** 初始化工程中后端默认启用的持久化适配器。 */
internal enum class DatabaseKind(val cliValue: String) {
    NONE("none"),
    SQLITE("sqlite"),
    POSTGRES("postgres"),
    MYSQL("mysql"),
    ;

    companion object {
        fun parse(raw: String): DatabaseKind? = entries.firstOrNull { it.cliValue == raw }
    }
}

/** 生成工程消费 KoTandem 框架构件的方式。 */
internal enum class SdkMode(val cliValue: String) {
    LOCAL("local"),
    MAVEN("maven"),
    ;

    companion object {
        fun parse(raw: String): SdkMode? = entries.firstOrNull { it.cliValue == raw }
    }
}

/**
 * 可复用的项目生成规格；CLI、Web 向导与未来的 IDE 插件共享同一份规格与文件规划逻辑。
 */
internal data class ProjectSpec(
    val name: String,
    val packageName: String,
    val preset: ProjectPreset = ProjectPreset.MINIMAL,
    val client: ClientKind = ClientKind.NATIVE_CLI,
    val database: DatabaseKind = DatabaseKind.NONE,
    val offline: Boolean = false,
    val androidApp: Boolean = false,
    val iosApp: Boolean = false,
    val sdkMode: SdkMode = SdkMode.LOCAL,
    val sdkVersion: String = CLI_VERSION,
    val mavenRepo: String? = null,
) {
    val mobile: Boolean get() = androidApp || iosApp
    val serverPort: Int get() = if (mobile) 18080 else 8080

    // 私有仓库沿用 SDK 本地发布坐标，Central 使用已发布的命名空间。
    val central: Boolean get() = sdkMode == SdkMode.MAVEN && mavenRepo == null
    val group: String get() = if (central) "io.github.kairowan" else "io.kotandem"

    /** 兼容最简根构建布局的条件；其余组合采用分模块独立的 build.gradle.kts 布局。 */
    val modularLayout: Boolean
        get() = client != ClientKind.NATIVE_CLI ||
            database != DatabaseKind.NONE ||
            offline ||
            androidApp ||
            iosApp ||
            sdkMode != SdkMode.LOCAL

    /** 生成用于 iOS XCFramework 与 SwiftUI 入口的大驼峰基础名称，只包含安全 ASCII 字母与数字。 */
    fun appTypePrefix(): String = name.split('-')
        .filter { it.isNotEmpty() }
        .joinToString("") { part -> part.replaceFirstChar { it.uppercaseChar() } }

    /** 生成用于 iOS XCFramework 的大驼峰名称，只包含安全 ASCII 字母与数字。 */
    fun frameworkBaseName(): String = appTypePrefix() + "Client"

    /** 输出稳定的规格 JSON 对象，供 --json 与外部工具（如 IDE 插件或自动化脚本）消费。 */
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("package", packageName)
        put("preset", preset.cliValue)
        put("client", client.cliValue)
        put("database", database.cliValue)
        put("offline", offline)
        put("androidApp", androidApp)
        put("iosApp", iosApp)
        put("sdkMode", sdkMode.cliValue)
        put("sdkVersion", sdkVersion)
        put("mavenRepo", mavenRepo?.let { JsonPrimitive(it) } ?: JsonNull)
        put("layout", if (modularLayout) "modular" else "minimal")
    }
}
