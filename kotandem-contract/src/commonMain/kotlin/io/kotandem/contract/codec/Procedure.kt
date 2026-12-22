package io.kotandem.contract.codec

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import io.kotandem.contract.response.ResponseCodec
import io.kotandem.contract.route.ProcedureRoute
import io.kotandem.contract.validation.RequestValidator

/**
 * Project Name: KoTandem
 * Class Name: Procedure
 * Description: 将稳定的调用标识与请求、响应序列化器绑定，供两端共同编译。
 */
class Procedure<I, O>(
    val name: String,
    val input: KSerializer<I>,
    val output: KSerializer<O>,
    val policy: RpcMethodPolicy = RpcMethodPolicy(),
    val route: ProcedureRoute = ProcedureRoute(),
) {
    init {
        require(name.matches(Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*")) && name.length <= 128) {
            "Expected a dotted or single-segment procedure name"
        }
    }
}

/** 描述方法在两端共享的稳定协议属性，不包含部署端的数量、时限或凭证配置。 */
data class RpcMethodPolicy(
    val readOnly: Boolean = false,
    val idempotent: Boolean = false,
    val anonymous: Boolean = false,
    val roles: Set<String> = emptySet(),
    val permissions: Set<String> = emptySet(),
    val roleGroups: List<Set<String>> = emptyList(),
    val permissionGroups: List<Set<String>> = emptyList(),
    val validator: RequestValidator? = null,
    val responseCodec: ResponseCodec? = null,
    val apiVersion: String? = null,
    val deprecatedSince: String? = null,
    val deprecatedReplacement: String? = null,
)

/** 使用已生成的序列化器声明一个调用，名称不随 Kotlin 类型重命名而变化。 */
inline fun <reified I, reified O> procedure(
    name: String,
    policy: RpcMethodPolicy = RpcMethodPolicy(),
    route: ProcedureRoute = ProcedureRoute(),
): Procedure<I, O> = Procedure(name, serializer<I>(), serializer<O>(), policy, route)

/** 服务端严格解析写入，拒绝未在请求模型中声明的字段。 */
val requestJson: Json = Json { ignoreUnknownKeys = false }

/** 客户端容忍新版响应增加的字段，缺失字段仍须由类型提供默认值。 */
val responseJson: Json = Json { ignoreUnknownKeys = true }
