package io.kotandem.contract.codec

/**
 * Project Name: KoTandem
 * Class Name: RpcMethod
 * Description: 为共享接口的方法固定传输层路由，构建时生成双端绑定。
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class RpcMethod(val name: String)
