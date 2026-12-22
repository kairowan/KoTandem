package io.kotandem.contract.codec

/** 声明方法不修改服务端状态，客户端可在网络故障后按部署策略重试。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class ReadOnly

/** 声明方法需要调用方提供稳定的幂等键，服务端只在已启用存储时接受写调用。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Idempotent

/** 声明方法无需访问令牌，生成器只对它生成的公开绑定使用无身份处理器。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Anonymous
