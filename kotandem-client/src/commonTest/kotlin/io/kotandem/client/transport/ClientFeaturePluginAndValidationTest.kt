package io.kotandem.client.transport

import io.kotandem.contract.codec.Procedure
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.TandemPluginSpec
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation
import io.kotandem.contract.validation.RequestValidator
import io.kotandem.contract.validation.Validatable
import io.kotandem.contract.validation.ValidationSink
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Project Name: KoTandem
 * Class Name: ClientFeaturePluginAndValidationTest
 * Description: 验证客户端零网络同构预检、ClientFeaturePlugin 拓扑依赖与成对 Tandem 协议头注入。
 */
class ClientFeaturePluginAndValidationTest {
    /**
     * Project Name: KoTandem
     * Class Name: TransferInput
     * Description: 实现 Validatable 的测试请求体，用于验证客户端发网前拦截跨字段违规。
     */
    private data class TransferInput(val from: String, val to: String, val amount: Long) : Validatable {
        override fun validate(sink: ValidationSink) {
            sink.check(from != to, "to", "same_account")
            sink.check(amount > 0, "amount", "must_be_positive")
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: TransferInputSerializer
     * Description: 为测试请求体提供无插件依赖的轻量序列化器。
     */
    private object TransferInputSerializer : KSerializer<TransferInput> {
        override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("TransferInput", PrimitiveKind.STRING)
        override fun serialize(encoder: Encoder, value: TransferInput) =
            encoder.encodeString("${value.from}:${value.to}:${value.amount}")
        override fun deserialize(decoder: Decoder): TransferInput {
            val parts = decoder.decodeString().split(':')
            return TransferInput(parts[0], parts[1], parts[2].toLong())
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: ClientTagConfig
     * Description: 客户端功能插件示例配置类。
     */
    private class ClientTagConfig {
        var tag: String = "v1"
    }

    @Test
    fun rejectsInvalidRequestsBeforeTouchingNetwork() = runTest {
        var networkCalls = 0
        val mockHttp = HttpClient(MockEngine {
            networkCalls++
            respond(
                content = "\"ok\"",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val method = Procedure(
            name = "v1.wallet.transfer",
            input = TransferInputSerializer,
            output = String.serializer(),
            policy = RpcMethodPolicy(
                anonymous = true,
                validator = RequestValidator { input ->
                    val transfer = input as? TransferInput ?: return@RequestValidator emptyList()
                    if (transfer.from.isBlank()) listOf(FieldViolation("from", "not_blank")) else emptyList()
                },
            ),
        )
        val client = KoTandemClient.create("https://api.example.test", httpClient = mockHttp) {}
        try {
            val failure = assertFailsWith<RpcFailure> {
                client.call(method, TransferInput(from = "", to = "", amount = -5))
            }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
            assertEquals(
                listOf(
                    FieldViolation("from", "not_blank"),
                    FieldViolation("to", "same_account"),
                    FieldViolation("amount", "must_be_positive"),
                ),
                failure.fields,
            )
            assertEquals(0, networkCalls)
        } finally {
            client.close()
            mockHttp.close()
        }
    }

    @Test
    fun installsOrderedClientFeaturePluginsAndPairedTandemHeaders() = runTest {
        val observedHeaders = mutableMapOf<String, String?>()
        val executionOrder = mutableListOf<String>()
        val mockHttp = HttpClient(MockEngine { request ->
            observedHeaders["X-Tandem-App"] = request.headers["X-Tandem-App"]
            observedHeaders["X-Client-Tag"] = request.headers["X-Client-Tag"]
            respond(
                content = "\"ok\"",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        })
        val spec = TandemPluginSpec(id = "tandem.app", apiVersion = 2, headerName = "X-Tandem-App")
        val tandemPlugin = tandemHeaderClientPlugin(spec) { "ios-2.4" }
        val tagPlugin = createClientPlugin(
            id = "client.tag",
            createConfig = ::ClientTagConfig,
            requires = setOf(spec.id),
            minimumVersions = mapOf(spec.id to 2),
        ) {
            val tag = config.tag
            intercept { request, next ->
                executionOrder.add("tag:$tag")
                request.header("X-Client-Tag", tag)
                next()
            }
        }
        val method = Procedure(
            name = "v1.wallet.transfer",
            input = TransferInputSerializer,
            output = String.serializer(),
            policy = RpcMethodPolicy(anonymous = true),
        )
        val client = KoTandemClient.create("https://api.example.test", httpClient = mockHttp) {
            // 故意反序注册以验证拓扑排序。
            install(tagPlugin) { tag = "canary" }
            install(tandemPlugin)
        }
        try {
            val result = client.call(method, TransferInput("a", "b", 10))
            assertEquals("ok", result)
            assertEquals("ios-2.4", observedHeaders["X-Tandem-App"])
            assertEquals("canary", observedHeaders["X-Client-Tag"])
            assertEquals(listOf("tag:canary"), executionOrder)
        } finally {
            client.close()
            mockHttp.close()
        }

        // 循环与缺失依赖应在创建客户端时立即失败。
        val missingDep = createClientPlugin(id = "broken", requires = setOf("absent")) {}
        val err = assertFailsWith<IllegalArgumentException> {
            KoTandemClient.create("https://api.example.test") { install(missingDep) }
        }
        assertTrue("Missing client plugin" in err.message.orEmpty())
    }
}
