package io.kotandem.offline.store

/** 读取整个平台文件；文件不存在时返回 null，其他文件系统故障向调用方传播。 */
internal expect fun readLocalFileText(path: String): String?

/** 用完整文本原子替换平台文件；父目录不存在时创建，未尝试原子写成功前不返回。 */
internal expect fun writeLocalFileTextAtomically(path: String, text: String)
