package io.kotandem.data.transaction

/**
 * 在当前 SQL 事务登记提交后副作用并返回业务结果 [value]。
 * 只有物理事务真正提交成功后才会调用 [onCommit]；若事务回滚或提交失败则自动丢弃，
 * 避免向实时订阅流、缓存失效或外部系统发出“未提交的脏事件”。
 */
suspend fun <T> SqlSession.afterCommitValue(
    value: T,
    onCommit: suspend (T) -> Unit,
): T {
    afterCommit { onCommit(value) }
    return value
}

/** 按声明顺序登记多个仅在当前 SQL 事务提交成功后执行的异步动作。 */
suspend fun SqlSession.afterCommitAll(vararg actions: suspend () -> Unit) {
    if (actions.isEmpty()) return
    afterCommit {
        for (action in actions) action()
    }
}
