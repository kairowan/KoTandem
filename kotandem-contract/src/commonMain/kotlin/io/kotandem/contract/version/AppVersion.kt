package io.kotandem.contract.version

import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.TandemPluginSpec
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.error.BusinessError
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.ParameterLocation
import io.kotandem.contract.route.RouteParameter
import io.kotandem.contract.route.httpRoute
import kotlinx.serialization.Serializable

/** 三段式语义化版本号（major.minor.patch），供端云版本门禁跨平台精确比较。 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<SemanticVersion> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "Version segments must be non-negative" }
    }

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    /**
     * Project Name: KoTandem
     * Class Name: Companion
     * Description: 提供严格的 `major.minor.patch` 版本号解析工厂。
     */
    companion object {
        /** 解析 `major.minor.patch` 字符串；格式非法时返回 null。 */
        fun parseOrNull(raw: String): SemanticVersion? {
            val parts = raw.trim().split('.')
            if (parts.size != 3) return null
            val major = parts[0].toIntOrNull() ?: return null
            val minor = parts[1].toIntOrNull() ?: return null
            val patch = parts[2].toIntOrNull() ?: return null
            if (major < 0 || minor < 0 || patch < 0) return null
            return SemanticVersion(major, minor, patch)
        }

        /** 解析 `major.minor.patch` 字符串；格式非法时抛出 [IllegalArgumentException]。 */
        fun parse(raw: String): SemanticVersion =
            requireNotNull(parseOrNull(raw)) { "Invalid semantic version: expected major.minor.patch" }
    }
}

/** 客户端版本低于服务端最低要求时返回的稳定业务错误（HTTP 426 Upgrade Required）。 */
object UpgradeRequiredError : BusinessError {
    override val code: String = "upgrade_required"
    override val status: Int = 426
}

/** 版本门禁检查请求，携带客户端上报的语义化版本号。 */
@Serializable
data class AppVersionCheckRequest(val version: String)

/** 版本门禁检查响应，告知客户端当前最低版本、推荐版本与是否强制升级。 */
@Serializable
data class AppVersionStatus(
    val minimumVersion: String,
    val latestVersion: String,
    val upgradeRequired: Boolean,
    val updateRecommended: Boolean,
)

/** 端云实时同步的功能开关快照，携带单调修订号与布尔/字符串开关映射。 */
@Serializable
data class FeatureFlagSnapshot(
    val revision: Long,
    val flags: Map<String, Boolean> = emptyMap(),
    val variants: Map<String, String> = emptyMap(),
) {
    /** 读取布尔开关，未定义时返回 [defaultValue]。 */
    fun isEnabled(name: String, defaultValue: Boolean = false): Boolean = flags[name] ?: defaultValue

    /** 读取灰度变体字符串，未定义时返回 [defaultValue]。 */
    fun variant(name: String, defaultValue: String = ""): String = variants[name] ?: defaultValue
}

/** 开关查询与流式订阅共用的空请求体。 */
@Serializable
class EmptyGovernanceRequest

/** 端云成对版本门禁插件的共享协议规格（使用 `X-App-Version` 协议头）。 */
val AppVersionTandemSpec: TandemPluginSpec = TandemPluginSpec(
    id = "kotandem.app.version",
    apiVersion = 1,
    headerName = "X-App-Version",
)

/** 端云成对实时功能开关插件的共享协议规格。 */
val TandemFlagsSpec: TandemPluginSpec = TandemPluginSpec(
    id = "kotandem.flags",
    apiVersion = 1,
)

/** 共享版本门禁检查过程（`GET /tandem/version?version=1.0.0`），供端云共用同一契约。 */
val appVersionCheckProcedure: Procedure<AppVersionCheckRequest, AppVersionStatus> = procedure(
    name = "kotandem.version.check",
    policy = RpcMethodPolicy(readOnly = true, anonymous = true),
    route = httpRoute(
        HttpMethod.GET,
        "/tandem/version",
        RouteParameter("version", ParameterLocation.QUERY, "version"),
    ),
)

/** 共享功能开关快照读取过程（`GET /tandem/flags`），供客户端拉取最新开关。 */
val featureFlagsFetchProcedure: Procedure<EmptyGovernanceRequest, FeatureFlagSnapshot> = procedure(
    name = "kotandem.flags.fetch",
    policy = RpcMethodPolicy(readOnly = true, anonymous = true),
    route = httpRoute(HttpMethod.GET, "/tandem/flags"),
)
