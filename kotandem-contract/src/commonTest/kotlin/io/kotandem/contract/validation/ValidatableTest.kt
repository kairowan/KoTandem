package io.kotandem.contract.validation

import io.kotandem.contract.codec.TandemPluginSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ValidatableTest
 * Description: 验证同构 Validatable 跨字段校验、嵌套路径前缀拼接与 TandemPluginSpec 共享契约校验。
 */
class ValidatableTest {
    /**
     * Project Name: KoTandem
     * Class Name: DateRange
     * Description: 示例嵌套可校验值对象，用于验证跨字段起止时间不变量。
     */
    private data class DateRange(val startMillis: Long, val endMillis: Long) : Validatable {
        override fun validate(sink: ValidationSink) {
            sink.check(endMillis > startMillis, "endMillis", "must_be_after_start")
        }
    }

    /**
     * Project Name: KoTandem
     * Class Name: CreateCoupon
     * Description: 示例顶层可校验请求，组合自身跨字段规则与嵌套对象校验。
     */
    private data class CreateCoupon(
        val price: Long,
        val discount: Long,
        val window: DateRange,
    ) : Validatable {
        override fun validate(sink: ValidationSink) {
            sink.check(discount in 0..price, "discount", "exceeds_price")
            sink.nested("window", window)
        }
    }

    @Test
    fun validatesCrossFieldAndNestedInvariantsConsistently() {
        val invalid = CreateCoupon(price = 100, discount = 120, window = DateRange(200, 100))
        assertEquals(
            listOf(
                FieldViolation("discount", "exceeds_price"),
                FieldViolation("window.endMillis", "must_be_after_start"),
            ),
            invalid.validate(),
        )

        val valid = CreateCoupon(price = 100, discount = 20, window = DateRange(100, 200))
        assertTrue(valid.validate().isEmpty())

        val combined = validateRequest(
            RequestValidator { listOf(FieldViolation("code", "not_blank")) },
            invalid,
        )
        assertEquals(
            listOf(
                FieldViolation("code", "not_blank"),
                FieldViolation("discount", "exceeds_price"),
                FieldViolation("window.endMillis", "must_be_after_start"),
            ),
            combined,
        )
    }

    @Test
    fun validatesTandemPluginSpecMetadata() {
        val spec = TandemPluginSpec(id = "tandem.version", apiVersion = 2, headerName = "X-App-Version")
        assertEquals("tandem.version", spec.id)
        assertEquals("X-App-Version", spec.headerName)
        assertFailsWith<IllegalArgumentException> { TandemPluginSpec(id = "bad id") }
        assertFailsWith<IllegalArgumentException> { TandemPluginSpec(id = "ok", apiVersion = 0) }
        assertFailsWith<IllegalArgumentException> { TandemPluginSpec(id = "ok", headerName = "Bad Header") }
    }
}
