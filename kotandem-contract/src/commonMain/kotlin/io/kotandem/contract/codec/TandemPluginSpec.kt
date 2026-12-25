package io.kotandem.contract.codec

/**
 * Project Name: KoTandem
 * Class Name: TandemPluginSpec
 * Description: 描述前后端成对安装的 KoTandem 双人插件共享标识、接口版本与可选协议头名称。
 */
data class TandemPluginSpec(
    val id: String,
    val apiVersion: Int = 1,
    val headerName: String? = null,
) {
    init {
        require(id.isNotBlank() && id.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid tandem plugin ID: $id"
        }
        require(apiVersion > 0) { "Invalid tandem plugin version: $id" }
        if (headerName != null) {
            require(headerName.matches(Regex("[A-Za-z0-9-]{1,64}"))) {
                "Invalid tandem plugin header name: $headerName"
            }
        }
    }
}
