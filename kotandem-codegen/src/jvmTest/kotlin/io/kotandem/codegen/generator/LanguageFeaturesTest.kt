package io.kotandem.codegen.generator

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: LanguageFeaturesTest
 * Description: 验证契约接口继承、非泛型顶层类型别名展开以及跨包实体的仓储代码生成能力。
 */
class LanguageFeaturesTest {
    @Test
    fun supportsContractInterfaceInheritanceAndTypeAliases() {
        val root = Files.createTempDirectory("kotandem-lang-api").toFile()
        try {
            val apiDir = File(root, "demo/contract/api").apply { mkdirs() }
            val dtoDir = File(root, "demo/contract/dto").apply { mkdirs() }
            File(dtoDir, "Aliases.kt").writeText(
                """
                package demo.contract.dto

                typealias ItemId = String
                typealias ItemIdList = List<ItemId>
                data class ItemDto(val id: String, val name: String)
                """.trimIndent(),
            )
            File(apiDir, "BaseItemApi.kt").writeText(
                """
                package demo.contract.api

                import demo.contract.dto.ItemDto
                import demo.contract.dto.ItemId
                import io.kotandem.contract.codec.ReadOnly
                import io.kotandem.contract.codec.RpcMethod

                interface BaseItemApi {
                    @RpcMethod("v1.item.get")
                    @ReadOnly
                    suspend fun getItem(id: ItemId): ItemDto
                }
                """.trimIndent(),
            )
            val childFile = File(apiDir, "AdminItemApi.kt")
            childFile.writeText(
                """
                package demo.contract.api

                import demo.contract.dto.ItemDto
                import demo.contract.dto.ItemIdList
                import io.kotandem.contract.codec.RpcMethod

                interface AdminItemApi : BaseItemApi {
                    @RpcMethod("v1.item.batch")
                    suspend fun getItems(ids: ItemIdList): List<ItemDto>
                }
                """.trimIndent(),
            )

            val parsed = parseApi("demo.contract.api.AdminItemApi", childFile.readText(), root)
            assertEquals(listOf("v1.item.batch", "v1.item.get"), parsed.methods.map { it.route })
            val getMethod = parsed.methods.single { it.name == "getItem" }
            assertEquals("String", getMethod.params.single().type)
            val batchMethod = parsed.methods.single { it.name == "getItems" }
            assertEquals("List<String>", batchMethod.params.single().type)

            val generated = parsed.generate("demo.client.proxy", "demo.server.routing")
            assertContains(generated.getValue("client/demo/client/proxy/RemoteAdminItemApi.kt"), "override suspend fun getItem(id: String)")
            assertContains(generated.getValue("client/demo/client/proxy/RemoteAdminItemApi.kt"), "override suspend fun getItems(ids: List<String>)")

            val manifest = generateContractManifest(root, listOf("demo.contract.api.AdminItemApi"))
            assertEquals(2, manifest.apis.single().methods.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsCyclicApiInheritance() {
        val root = Files.createTempDirectory("kotandem-lang-cycle").toFile()
        try {
            val apiDir = File(root, "demo/contract/api").apply { mkdirs() }
            val a = File(apiDir, "AlphaApi.kt")
            a.writeText(
                """
                package demo.contract.api
                import io.kotandem.contract.codec.RpcMethod
                interface AlphaApi : BetaApi {
                    @RpcMethod("v1.a") suspend fun a(): String
                }
                """.trimIndent(),
            )
            File(apiDir, "BetaApi.kt").writeText(
                """
                package demo.contract.api
                import io.kotandem.contract.codec.RpcMethod
                interface BetaApi : AlphaApi {
                    @RpcMethod("v1.b") suspend fun b(): String
                }
                """.trimIndent(),
            )
            val failure = assertFailsWith<IllegalArgumentException> {
                parseApi("demo.contract.api.AlphaApi", a.readText(), root)
            }
            assertContains(failure.message.orEmpty(), "Cyclic API inheritance")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supportsCrossPackageEntitiesAndScalarTypeAliasesInRepositories() {
        val root = Files.createTempDirectory("kotandem-lang-repo").toFile()
        try {
            val entityDir = File(root, "src/commonMain/kotlin/demo/entity").apply { mkdirs() }
            val persistenceDir = File(root, "src/commonMain/kotlin/demo/persistence").apply { mkdirs() }
            val outputDir = File(root, "build/generated").apply { mkdirs() }

            File(entityDir, "OrderEntity.kt").writeText(
                """
                package demo.entity

                import io.kotandem.data.annotation.Entity
                import io.kotandem.data.annotation.Id
                import io.kotandem.data.annotation.Writable

                typealias OrderId = Long

                @Entity(schema = "demo", table = "orders")
                class OrderEntity(
                    @Id val orderId: OrderId,
                    @Writable val title: String,
                )
                """.trimIndent(),
            )
            File(persistenceDir, "OrderRepository.kt").writeText(
                """
                package demo.persistence

                import demo.entity.OrderEntity
                import demo.entity.OrderId
                import io.kotandem.data.annotation.Repository

                @Repository(OrderEntity::class)
                interface OrderRepository {
                    suspend fun findById(orderId: OrderId): OrderEntity?
                    suspend fun insert(orderId: OrderId, title: String): OrderEntity
                }
                """.trimIndent(),
            )

            generateRepositories(listOf("demo.persistence", persistenceDir.path, outputDir.path))
            val generated = File(outputDir, "GeneratedRepositories.kt").readText()
            assertContains(generated, "import demo.entity.OrderEntity")
            assertContains(generated, "Column<Long>(\"order_id\", SqlParameter::long)")
            assertContains(generated, "class GeneratedOrderRepository")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supportsTypeAliasesInTransactionsAndDeclaratives() {
        val txSource = """
            package demo.service

            import io.kotandem.data.annotation.Transactional

            typealias AccountId = String

            interface BillingService {
                @Transactional
                suspend fun charge(accountId: AccountId): Boolean
            }
        """.trimIndent()
        val txGenerated = renderTransactions("demo.service", mapOf("BillingService.kt" to txSource))
        assertContains(txGenerated, "override suspend fun charge(accountId: String): Boolean")

        val declSource = """
            package demo.service

            import io.kotandem.contract.declarative.Cacheable

            typealias ProfileKey = String

            interface ProfileService {
                @Cacheable(name = "profiles", key = "{id}", ttlSeconds = 60)
                suspend fun load(id: ProfileKey): String
            }
        """.trimIndent()
        val declGenerated = renderDeclaratives("demo.service", mapOf("ProfileService.kt" to declSource))
        assertContains(declGenerated, "override suspend fun load(id: String): String")
    }

    @Test
    fun supportsDeclarativeErrorCodesInApiCodegenManifestAndCompatibility() {
        val root = Files.createTempDirectory("kotandem-error-codes").toFile()
        try {
            val apiFile = File(root, "demo/contract/api/BillingApi.kt")
            apiFile.parentFile.mkdirs()
            apiFile.writeText(
                """
                package demo.contract.api

                import io.kotandem.contract.codec.RpcMethod
                import io.kotandem.contract.error.ErrorCodes

                @ErrorCodes("account_frozen")
                interface BillingApi {
                    @RpcMethod("v1.billing.charge")
                    @ErrorCodes("insufficient_balance", "currency_mismatch")
                    suspend fun charge(amount: Long): String
                }
                """.trimIndent(),
            )

            val parsed = parseApi("demo.contract.api.BillingApi", apiFile.readText(), root)
            assertEquals(
                listOf("account_frozen", "currency_mismatch", "insufficient_balance"),
                parsed.methods.single().errorCodes,
            )

            val generated = parsed.generate("demo.client", "demo.server")
            val procedures = generated.getValue("contract/demo/contract/api/BillingApiProcedures.kt")
            assertContains(procedures, "object BillingApiErrors")
            assertContains(procedures, "const val INSUFFICIENT_BALANCE: String = \"insufficient_balance\"")
            assertContains(procedures, "const val ACCOUNT_FROZEN: String = \"account_frozen\"")

            val manifest = generateContractManifest(root, listOf("demo.contract.api.BillingApi"))
            val encoded = encodeContractManifest(manifest)
            assertContains(encoded, "\"errorCodes\"")
            assertContains(encoded, "\"insufficient_balance\"")
            val decoded = decodeContractManifest(encoded, "billing.json")
            assertEquals(manifest, decoded)

            val changed = manifest.copy(
                apis = manifest.apis.map { api ->
                    api.copy(methods = api.methods.map { it.copy(errorCodes = listOf("account_frozen")) })
                },
            )
            val diff = compareContractManifests(manifest, changed)
            assertContains(diff.single(), "error codes changed")

            // 拒绝与框架错误码冲突的声明。
            val conflictSource = """
                package demo.contract.api

                import io.kotandem.contract.codec.RpcMethod
                import io.kotandem.contract.error.ErrorCodes

                interface BadApi {
                    @RpcMethod("v1.bad.run")
                    @ErrorCodes("not_found")
                    suspend fun run(): String
                }
            """.trimIndent()
            val ex = kotlin.test.assertFailsWith<IllegalArgumentException> {
                parseApi("demo.contract.api.BadApi", conflictSource)
            }
            assertContains(ex.message.orEmpty(), "conflicts with framework error code")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun generatesValidatorAndKeepsClassFieldsForValidatableDtos() {
        val root = Files.createTempDirectory("kotandem-validatable-codegen").toFile()
        try {
            val dtoFile = File(root, "demo/contract/dto/DateWindow.kt")
            dtoFile.parentFile.mkdirs()
            dtoFile.writeText(
                """
                package demo.contract.dto

                import io.kotandem.contract.validation.Validatable
                import io.kotandem.contract.validation.ValidationSink
                import kotlinx.serialization.Serializable

                @Serializable
                data class DateWindow(val start: Long, val end: Long) : Validatable {
                    override fun validate(sink: ValidationSink) {
                        sink.check(end > start, "end", "must_be_after_start")
                    }
                }
                """.trimIndent(),
            )
            val apiFile = File(root, "demo/contract/api/BookingApi.kt")
            apiFile.parentFile.mkdirs()
            apiFile.writeText(
                """
                package demo.contract.api

                import demo.contract.dto.DateWindow
                import io.kotandem.contract.codec.RpcMethod

                interface BookingApi {
                    @RpcMethod("v1.booking.reserve")
                    suspend fun reserve(window: DateWindow): Boolean
                }
                """.trimIndent(),
            )

            val parsed = parseApi("demo.contract.api.BookingApi", apiFile.readText(), root)
            val types = parseValidationTypes(root)
            val generated = parsed.generate("demo.client", "demo.server", types = types)
            val validator = generated.getValue("contract/demo/contract/request/ReserveValidator.kt")
            assertContains(validator, "import io.kotandem.contract.validation.collectValidatableViolations")
            assertContains(validator, "collectValidatableViolations(value0, \"window\", violations)")

            // 实现 Validatable 的 DTO 仍应保持 class 字段展开，供 TS/Swift SDK 生成强类型接口。
            val manifest = generateContractManifest(root, listOf("demo.contract.api.BookingApi"))
            val dtoManifest = manifest.types.single { it.name == "demo.contract.dto.DateWindow" }
            assertEquals("class", dtoManifest.kind)
            assertEquals(listOf("end", "start"), dtoManifest.fields.map { it.name })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun generatesAfterCommitAndImmediatePublishChangeWrappers() {
        val source = """
            package demo.service

            import io.kotandem.contract.declarative.PublishChange
            import io.kotandem.data.annotation.Transactional

            interface OrderService {
                @Transactional
                @PublishChange(topic = "order:{id}")
                suspend fun save(id: String, name: String): String

                @PublishChange(topic = "orders", afterCommit = false)
                suspend fun notifyAll(): String?
            }
        """.trimIndent()
        val generated = renderDeclaratives("demo.service", mapOf("OrderService.kt" to source))
        assertContains(generated, "val _publishTopic = _runtime.publishTopic(\"order:\", id)")
        assertContains(generated, "afterCommit { _runtime.publishChange(_publishTopic, _result) }")
        assertContains(generated, "val _publishTopic = \"orders\"")
        assertContains(generated, "if (_result != null) _runtime.publishChange(_publishTopic, _result)")

        val unitReturn = """
            package demo.service

            import io.kotandem.contract.declarative.PublishChange

            interface BadOrderService {
                @PublishChange(topic = "orders")
                suspend fun delete(id: String): Unit
            }
        """.trimIndent()
        val ex = kotlin.test.assertFailsWith<IllegalArgumentException> {
            renderDeclaratives("demo.service", mapOf("BadOrderService.kt" to unitReturn))
        }
        assertContains(ex.message.orEmpty(), "not Unit")
    }
}
