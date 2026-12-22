package io.kotandem.file.model

import kotlinx.serialization.Serializable

/** 算法名和偶数长度的小写十六进制摘要；只比较值是否相等，不解释算法语义。 */
@Serializable
data class FileChecksum(val algorithm: String, val value: String) {
    init {
        require(ALGORITHM_PATTERN.matches(algorithm)) { "Invalid checksum algorithm" }
        require(value.length % 2 == 0 && VALUE_PATTERN.matches(value)) { "Invalid checksum value" }
    }

    companion object {
        /** 本模块内置的 FNV-1a 64 位算法名。 */
        const val FNV1A64: String = "fnv1a64"

        /** 一次性计算 FNV-1a 64 位摘要，输出 16 位小写十六进制值。 */
        fun fnv1a64(bytes: ByteArray): FileChecksum = FileChecksumAccumulator().apply { update(bytes) }.finish()
    }
}

/**
 * 增量计算 FNV-1a 64 位摘要，允许流式分块校验而不复制完整内容。
 *
 * FNV-1a 跨平台结果稳定，但不是密码学哈希：只用于发现意外损坏和校验传输一致性，不能抵御能选择内容的
 * 攻击者替换或构造碰撞。需要抗篡改证明时由上层使用可信的 SHA-256 或签名，本模块没有引入密码库。
 */
class FileChecksumAccumulator {
    private var hash: ULong = FNV_OFFSET_BASIS

    /** 累计 [bytes] 的 `[offset, offset + length)` 区间；非法区间抛出 [IllegalArgumentException]。 */
    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && offset <= bytes.size) { "Invalid checksum offset" }
        require(length >= 0 && length <= bytes.size - offset) { "Invalid checksum length" }
        for (index in offset until offset + length) {
            hash = hash xor bytes[index].toUByte().toULong()
            hash *= FNV_PRIME
        }
    }

    /** 返回当前累计值的副本；之后继续 [update] 不影响已经返回的校验和。 */
    fun finish(): FileChecksum = FileChecksum(FileChecksum.FNV1A64, hash.toString(16).padStart(16, '0'))
}

/** 实际校验和与期望值不相等；只携带摘要，不携带文件内容。 */
class FileChecksumMismatchException(
    val expected: FileChecksum,
    val actual: FileChecksum,
) : Exception("File checksum does not match the expected checksum")

private val ALGORITHM_PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,31}")
private val VALUE_PATTERN = Regex("[0-9a-f]{2,128}")
private const val FNV_OFFSET_BASIS: ULong = 14695981039346656037uL
private const val FNV_PRIME: ULong = 1099511628211uL
