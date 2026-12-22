package io.kotandem.file.model

/**
 * Project Name: KoTandem
 * Class Name: FileLimits
 * Description: 定义文件标识、名称、默认大小和分块大小的共享边界，供存储和传输辅助共同引用。
 *
 * 最大文件大小取决于部署环境，默认值只是对本模块自带存储与策略的安全起点；入口可以注入更严格的
 * [io.kotandem.file.transfer.FilePolicy]，但分块读取的绝对上限由本对象固定。
 */
object FileLimits {
    /** 安全文件标识的最大长度；标识只允许 ASCII 字母、数字、下划线和连字符。 */
    const val MAX_ID_LENGTH: Int = 64

    /** 展示用文件名的最大 UTF-16 字符数；名称不会直接成为本地路径。 */
    const val MAX_FILE_NAME_LENGTH: Int = 255

    /** [io.kotandem.file.transfer.FilePolicy] 的默认文件大小上限：64 MiB。 */
    const val DEFAULT_MAX_FILE_SIZE_BYTES: Long = 64L * 1024 * 1024

    /** 默认顺序读取分块大小：256 KiB。 */
    const val DEFAULT_CHUNK_SIZE_BYTES: Int = 256 * 1024

    /** 单次 [io.kotandem.file.store.FileSource.read] 请求允许的最大字节数：1 MiB。 */
    const val MAX_CHUNK_SIZE_BYTES: Int = 1024 * 1024
}
