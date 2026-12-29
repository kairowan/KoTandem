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

/**
 * 声明流式订阅方法面向 Local-First 离线同步模型，由生成器产出带本地缓存首屏、游标持久化与健康监控的
 * 客户端扩展，省去移动端手写 `observeLive` 与订阅键拼装样板代码。
 *
 * @property entity 稳定的离线实体命名空间（例如 `"user"`、`"order"`），只允许小写字母、数字、`_`、`-` 与 `.`。
 * @property keyParam 可选参数名，用于把方法参数值映射为离线缓存键；留空且方法恰好有一个参数时默认取该参数，
 * 无参数时固定使用 `"default"`。
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class SyncedQuery(
    val entity: String,
    val keyParam: String = "",
)
