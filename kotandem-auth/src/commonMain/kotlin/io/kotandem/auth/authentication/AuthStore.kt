package io.kotandem.auth.authentication

import io.kotandem.core.context.Principal

/** 仅供密码校验读取，禁止通过公开契约返回。 */
class Account(val subject: String, val passwordHash: String)

/** 持久层只接收随机令牌的摘要。 */
class SessionHashes(val access: String, val refresh: String)

/** 由登录或轮换操作直接返回给调用方的敏感数据，不生成包含令牌的 toString。 */
class IssuedSession(val subject: String, val access: String, val refresh: String)

/** 事务存储端口。驱动负责原子轮换、过期校验和撤销。 */
interface AuthStore {
    /** 原子创建账号和用户资料，已存在时保留原数据。 */
    suspend fun register(login: String, account: Account)

    /** 按规范化登录名读取凭证记录。 */
    suspend fun account(login: String): Account?

    /** 新设备登录时创建独立会话。 */
    suspend fun create(subject: String, hashes: SessionHashes)

    /** 校验访问凭证和有效期，取回当前角色。 */
    suspend fun resolve(accessHash: String): Principal?

    /** 原子消费刷新凭证，重放时撤销对应会话并返回 null。 */
    suspend fun rotate(refreshHash: String, next: SessionHashes): String?

    /** 只允许撤销该用户的对应会话。 */
    suspend fun logout(subject: String, sessionId: String)

    /** 撤销指定用户的全部会话，返回撤销数量。 */
    suspend fun revokeAll(subject: String): Int
}

/** 由宿主提供安全随机数、令牌摘要和密码散列实现。 */
interface AuthCrypto {
    /** 返回 32 字节随机数的小写十六进制表示。 */
    fun random(): String

    /** 将高熵令牌转换为持久层查找键。 */
    fun digest(token: String): String

    /** 使用独立随机盐和密码派生函数，避免阻塞网络调度器。 */
    suspend fun hash(password: String): String

    /** 未知账号也执行一次等成本的派生，始终返回 false。 */
    suspend fun verify(password: String, encoded: String?): Boolean
}
