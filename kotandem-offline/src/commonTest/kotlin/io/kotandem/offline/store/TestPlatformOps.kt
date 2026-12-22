package io.kotandem.offline.store

/** 返回当前测试目标是否提供可用于 JsonFileLocalStore 的 Okio 文件系统。 */
internal expect fun testFileStorageAvailable(): Boolean

/** 为单个测试创建唯一临时存储文件路径，并在路径中保留不存在的 nested 父目录以验证目录创建。 */
internal expect fun testStorePath(label: String): String

/** 删除由 [testStorePath] 创建的测试根目录，不影响其他随机路径。 */
internal expect fun deleteTestStoreFile(path: String)
