package io.kotandem.offline.store

/** 拒绝空白存储标识，错误文本只包含字段语义，不回显账户或键内容。 */
internal fun requireOfflineIdentifier(value: String, label: String) {
    require(value.isNotBlank()) { "Missing $label" }
}
