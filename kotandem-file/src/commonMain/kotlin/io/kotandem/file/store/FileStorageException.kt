package io.kotandem.file.store

/** 文件存储的公开异常基类；消息只描述稳定类别，不包含内容或远端原始错误文本。 */
open class FileStorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 未允许覆盖时目标标识已经有已提交文件。 */
class FileExistsException(val id: String) : FileStorageException("A file with this identifier already exists")

/** 实际字节数与声明的期望大小不一致。 */
class FileSizeMismatchException(val expectedSize: Long, val actualSize: Long) :
    FileStorageException("File size does not match the expected size")

/** 本地文件头损坏、长度不符或无法解析；不会把损坏内容当作空结果或部分内容。 */
class FileStorageCorruptedException(val id: String, cause: Throwable? = null) :
    FileStorageException("Stored file is corrupted", cause)
