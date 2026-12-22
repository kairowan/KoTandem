package io.kotandem.data.repository

/**
 * Project Name: KoTandem
 * Class Name: SortOrder
 * Description: 保存列或聚合表达式及其升序或降序方向，供筛选声明与类型安全查询排序。
 */
class SortOrder internal constructor(
    internal val target: Expression<*>,
    internal val descending: Boolean,
)
