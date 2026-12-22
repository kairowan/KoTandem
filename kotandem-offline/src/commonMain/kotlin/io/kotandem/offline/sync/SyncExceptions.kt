package io.kotandem.offline.sync

/** 表示增量同步序列违反协议前置条件，例如尚无快照却收到非快照增量；消息固定且不含数据。 */
class OfflineSyncException(message: String) : Exception(message)

/** 表示收到的增量版本越过当前游标，必须等待缺失版本或重新接收快照；不会自动跳过缺口。 */
class OfflineSyncGapException(
    /** 应用当前游标，也就是上一条已应用版本。 */
    val expectedRevision: Long,
    /** 收到的非连续版本，实际版本严格大于 [expectedRevision] + 1。 */
    val actualRevision: Long,
) : Exception("Offline sync gap")
