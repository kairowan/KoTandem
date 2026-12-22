package io.kotandem.file.store

import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileRange

/**
 * Project Name: KoTandem
 * Class Name: FileStorage
 * Description: 异步文件内容存储端口，用流式分块隐藏内存、本地或远端实现。
 *
 * 标识由调用方生成并满足文件 ID 规则；所有方法在标识非法时抛出 [IllegalArgumentException]。实现必须以
 * 原子提交的方式发布内容：保存失败、校验失败或取消不得暴露半个文件，也不得破坏旧版本。成功保存返回
 * 实际大小、重新计算的 FNV-1a 64 位校验和和创建时间。已打开的 [FileSource] 必须是打开时的稳定快照，
 * 之后的删除或覆盖不能使正在读取的字节混合版本；调用方负责关闭源。实现应串行化必要的元数据操作并
 * 允许独立标识并发，读取使用挂起为背压留出空间。
 *
 * kotandem-server 的 `/files` 路由通过本端口提供流式上传、下载和续传，kotandem-client 的
 * `FileTransferClient` 提供对应客户端调用；本模块本身不处理 HTTP。
 */
interface FileStorage {
    /**
     * 顺序消费 [source] 并保存为一个文件；`source` 归调用方所有，本方法不关闭它。保存前执行策略的类型、
     * 扩展名和大小检查，内容写完后校验期望长度和 FNV-1a 校验和；任何失败都不写入新版本。
     */
    suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo

    /**
     * 打开已存文件的只读快照；不存在时返回 null。`range` 为 null 打开完整内容（包括空文件），否则必须
     * 完整落在文件内，返回源的长度为区间长度并从 0 开始索引该区间。源资源由调用方关闭。
     */
    suspend fun open(id: String, range: FileRange? = null): FileSource?

    /** 返回文件的公开元数据；不存在时返回 null。 */
    suspend fun stat(id: String): FileInfo?

    /** 删除文件；删除前存在返回 true，不存在返回 false。已经打开的源继续读取其快照。 */
    suspend fun delete(id: String): Boolean
}
