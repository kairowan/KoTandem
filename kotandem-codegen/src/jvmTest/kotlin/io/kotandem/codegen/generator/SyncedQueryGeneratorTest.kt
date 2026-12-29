package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SyncedQueryGeneratorTest
 * Description: 验证 @SyncedQuery 注解在代码生成器中的正例生成与非法用法拦截。
 */
class SyncedQueryGeneratorTest {
    @Test
    fun generatesSyncedLocalFirstHelperForStreamingMethods() {
        val source = """
            package demo.contract.api

            import io.kotandem.contract.codec.RpcMethod
            import io.kotandem.contract.codec.SyncedQuery
            import kotlinx.coroutines.flow.Flow

            interface ProfileUpdates {
                @RpcMethod("v1.profile.observe")
                @SyncedQuery(entity = "user.profile", keyParam = "id")
                fun observeProfile(id: String): Flow<String>
            }
        """.trimIndent()

        val api = parseApi("demo.contract.api.ProfileUpdates", source)
        val generated = api.generate("demo.client.proxy", "demo.server.routing")
        val synced = assertNotNull(generated["client/demo/client/proxy/SyncedProfileUpdates.kt"])
        assertTrue("object SyncedProfileUpdates" in synced)
        assertTrue("val _cacheKey = \"user.profile:\$id\"" in synced)
        assertTrue("val _subscription = \"v1.profile.observe:\$id\"" in synced)
        assertTrue("monitor.observeLiveWithHealth(" in synced)
        assertTrue("repository.observeLive(" in synced)
    }

    @Test
    fun rejectsSyncedQueryOnUnaryMethodsOrUnknownKeyParam() {
        val unarySource = """
            package demo.contract.api

            import io.kotandem.contract.codec.RpcMethod
            import io.kotandem.contract.codec.SyncedQuery

            interface ProfileApi {
                @RpcMethod("v1.profile.get")
                @SyncedQuery(entity = "user.profile")
                suspend fun getProfile(id: String): String
            }
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            parseApi("demo.contract.api.ProfileApi", unarySource)
        }

        val badKeySource = """
            package demo.contract.api

            import io.kotandem.contract.codec.RpcMethod
            import io.kotandem.contract.codec.SyncedQuery
            import kotlinx.coroutines.flow.Flow

            interface ProfileUpdates {
                @RpcMethod("v1.profile.observe")
                @SyncedQuery(entity = "user.profile", keyParam = "missing")
                fun observeProfile(id: String): Flow<String>
            }
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            parseApi("demo.contract.api.ProfileUpdates", badKeySource)
        }
    }
}
