package io.kotandem.client.transport

import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.version.AppVersionCheckRequest
import io.kotandem.contract.version.AppVersionStatus
import io.kotandem.contract.version.AppVersionTandemSpec
import io.kotandem.contract.version.EmptyGovernanceRequest
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.contract.version.SemanticVersion
import io.kotandem.contract.version.UpgradeRequiredError
import io.kotandem.contract.version.appVersionCheckProcedure
import io.kotandem.contract.version.featureFlagsFetchProcedure

/**
 * Project Name: KoTandem
 * Class Name: AppVersionClientConfig
 * Description: 端侧版本上报插件配置，指定当前客户端语义化版本。
 */
class AppVersionClientConfig {
    /** 当前应用语义化版本（`major.minor.patch`）。 */
    var appVersion: String = "1.0.0"
}

/**
 * 与服务端 `AppVersionGatePlugin` 成对安装的客户端插件：
 * 校验版本格式并在每次网络尝试自动附加 `X-App-Version` 协议头。
 */
val AppVersionClientPlugin: ClientFeaturePlugin<AppVersionClientConfig> = createClientPlugin(
    id = AppVersionTandemSpec.id,
    createConfig = ::AppVersionClientConfig,
    apiVersion = AppVersionTandemSpec.apiVersion,
) {
    val validated = SemanticVersion.parse(config.appVersion).toString()
    val headerName = requireNotNull(AppVersionTandemSpec.headerName)
    header(headerName) { validated }
}

/** 向服务端查询当前客户端版本状态；[enforce] 为 true 且需要强制升级时抛出 [UpgradeRequiredError] 对应的业务异常。 */
suspend fun KoTandemClient.checkAppVersion(
    currentVersion: String,
    enforce: Boolean = false,
): AppVersionStatus {
    val normalized = SemanticVersion.parse(currentVersion).toString()
    val status = call(appVersionCheckProcedure, AppVersionCheckRequest(normalized))
    if (enforce && status.upgradeRequired) {
        throw BusinessException(UpgradeRequiredError)
    }
    return status
}

/** 从服务端拉取当前端云功能开关快照，可直接写入 `OfflineRepository` 实现断网兜底。 */
suspend fun KoTandemClient.fetchFeatureFlags(): FeatureFlagSnapshot =
    call(featureFlagsFetchProcedure, EmptyGovernanceRequest())
