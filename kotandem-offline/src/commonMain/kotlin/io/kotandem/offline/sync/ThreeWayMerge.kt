package io.kotandem.offline.sync

/** 三路合并时当本地与服务端同时修改同一字段的冲突解决策略。 */
enum class FieldMergeStrategy {
    /** 冲突时采用服务端值，不记录未解决冲突。 */
    SERVER_WINS,

    /** 冲突时采用本地值，不记录未解决冲突。 */
    CLIENT_WINS,

    /** 冲突时记录精确的字段冲突项，交由上层业务或用户界面决定。 */
    MANUAL,
}

/** 单个字段的精确三路冲突详情，保留基线、本地与服务端三份值以便 UI 对比展示。 */
data class FieldConflict<V>(
    val field: String,
    val base: V,
    val local: V,
    val server: V,
)

/** 一次三路合并的最终结果；[hasConflicts] 为 false 表示可无痛自动合并并重新提交。 */
data class MergeOutcome<T>(
    val merged: T,
    val conflicts: List<FieldConflict<Any?>>,
) {
    /** 是否仍存在需要人工或上层策略介入的未解决字段冲突。 */
    val hasConflicts: Boolean get() = conflicts.isNotEmpty()
}

/**
 * 收集多字段三路合并结果的构建器：
 * - 只有本地修改 -> 自动保留本地值；
 * - 只有服务端修改 -> 自动采用服务端值；
 * - 两端改成了相同值 -> 自动收敛无冲突；
 * - 两端改成了不同值 -> 按 [FieldMergeStrategy] 自动取舍或记录 [FieldConflict]。
 */
class ThreeWayMergeScope internal constructor() {
    private val detected = mutableListOf<FieldConflict<Any?>>()

    /** 对单个字段执行三路合并并返回合并后的字段值。 */
    fun <V> field(
        name: String,
        base: V,
        local: V,
        server: V,
        strategy: FieldMergeStrategy = FieldMergeStrategy.MANUAL,
    ): V {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid merge field name"
        }
        if (local == server) return local
        if (local == base) return server
        if (server == base) return local
        return when (strategy) {
            FieldMergeStrategy.SERVER_WINS -> server
            FieldMergeStrategy.CLIENT_WINS -> local
            FieldMergeStrategy.MANUAL -> {
                detected.add(FieldConflict(name, base, local, server))
                server
            }
        }
    }

    internal fun buildConflicts(): List<FieldConflict<Any?>> = detected.toList()
}

/**
 * 对离线编辑的记录执行字段级三路合并（共同祖先 [base]、本地修改 [local]、服务端最新 [server]），
 * 返回合并后的实体及所有未自动收敛的字段冲突清单，适用于多设备离线并发编辑场景。
 */
fun <T> threeWayMerge(
    base: T,
    local: T,
    server: T,
    merge: ThreeWayMergeScope.(base: T, local: T, server: T) -> T,
): MergeOutcome<T> {
    val scope = ThreeWayMergeScope()
    val merged = scope.merge(base, local, server)
    return MergeOutcome(merged = merged, conflicts = scope.buildConflicts())
}
