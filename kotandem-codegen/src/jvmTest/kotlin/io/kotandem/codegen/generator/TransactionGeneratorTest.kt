package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Project Name: KoTandem
 * Class Name: TransactionGeneratorTest
 * Description: 验证服务包装类的类型解析、事务参数和错误声明诊断。
 */
class TransactionGeneratorTest {
    private val service = """
        package demo.service
        import demo.request.CreateOrder
        import io.kotandem.data.annotation.Transactional
        import io.kotandem.data.transaction.Isolation
        import io.kotandem.data.transaction.Propagation

        interface Orders {
            @Transactional(Propagation.REQUIRES_NEW, isolation = Isolation.SERIALIZABLE, timeoutMillis = 2_000L)
            suspend fun create(request: CreateOrder): List<Receipt?>
            @Transactional
            suspend fun clear()
            fun name(): String
        }
    """.trimIndent()

    private fun render(source: String): String = renderTransactions("demo.service", mapOf(
        "Orders.kt" to source, "Receipt.kt" to "package demo.service\nclass Receipt",
    ))

    @Test
    fun generatesOnlyAnnotatedMethodsWithExplicitTypes() {
        val text = render(service)
        assertEquals(text, render(service))
        assertContains(text, " * Class Name: TransactionalOrders")
        assertContains(text, ") : Orders by _service")
        assertContains(text, "suspend fun create(request: demo.request.CreateOrder): List<demo.service.Receipt?>")
        assertContains(text, "propagation = io.kotandem.data.transaction.Propagation.REQUIRES_NEW")
        assertContains(text, "isolation = io.kotandem.data.transaction.Isolation.SERIALIZABLE, timeoutMillis = 2000L")
        assertContains(text, "_service.create(request)")
        assertContains(text, "_db.transaction() { _service.clear() }")
        assertFalse("override fun name" in text)
        assertFalse("TransactionalOrders" in render("package demo.service"))
    }

    @Test
    fun rejectsUnsupportedTargetsAndInvalidOptions() {
        for (invalid in listOf(
            service.replace("interface Orders", "abstract class Orders"),
            service.replace("suspend fun clear()", "fun clear()"),
            service.replace("suspend fun clear()", "suspend fun clear() { }"),
            service.replace("2_000L", "-1"), service.replace("2_000L", "value()"),
            service.replace("Isolation.SERIALIZABLE", "Isolation.UNSAFE"),
            service.replace("data.annotation.Transactional", "another.Transactional"),
            service.replace("import demo.request.CreateOrder", ""),
        )) {
            assertFailsWith<IllegalArgumentException> { render(invalid) }
        }
    }
}
