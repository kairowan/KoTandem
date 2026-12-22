package io.kotandem.data.annotation

import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation

/**
 * Project Name: KoTandem
 * Class Name: Transactional
 * Description: 标记服务接口的挂起方法，由构建期生成的包装类在调用实现前建立事务边界。
 *
 * 仅通过生成的包装类调用时生效。默认加入当前事务，超时为零时沿用连接池或外层设置。
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Transactional(
    val propagation: Propagation = Propagation.REQUIRED,
    val isolation: Isolation = Isolation.DEFAULT,
    val timeoutMillis: Long = 0,
)
