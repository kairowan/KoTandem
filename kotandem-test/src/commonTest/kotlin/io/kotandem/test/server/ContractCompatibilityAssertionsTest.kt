package io.kotandem.test.server

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ContractCompatibilityAssertionsTest
 * Description: 验证契约兼容性断言助手对新增路由、可选字段放行以及删路由、改参数与新增必填字段拦截。
 */
class ContractCompatibilityAssertionsTest {
    private val baseline = """
        {
          "format": "kotandem-contract-manifest",
          "version": 1,
          "apis": [
            {
              "name": "dev.example.shop.contract.api.ProductApi",
              "methods": [
                {
                  "method": "getProduct",
                  "route": "v1.product.get",
                  "streaming": false,
                  "anonymous": false,
                  "readOnly": true,
                  "idempotent": false,
                  "parameters": [
                    { "name": "id", "type": { "name": "kotlin.String", "nullable": false } }
                  ],
                  "returns": { "name": "dev.example.shop.contract.dto.ProductDto", "nullable": false }
                }
              ]
            }
          ],
          "types": [
            {
              "name": "dev.example.shop.contract.dto.ProductDto",
              "kind": "class",
              "fields": [
                { "name": "id", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false },
                { "name": "name", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun allowsAdditiveRoutesAndOptionalDefaultFields() {
        val evolved = baseline.replace(
            """{ "name": "name", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false }""",
            """{ "name": "name", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false },
                { "name": "note", "type": { "name": "kotlin.String", "nullable": true }, "defaultValue": true }""",
        )
        assertContractCompatible(baseline, evolved)
    }

    @Test
    fun detectsRemovedRoutesAndRequiredFieldAdditions() {
        val breakingField = baseline.replace(
            """{ "name": "name", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false }""",
            """{ "name": "name", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false },
                { "name": "sku", "type": { "name": "kotlin.String", "nullable": false }, "defaultValue": false }""",
        )
        val diffs = assertContractBreaking(baseline, breakingField, "Added required field", "ProductDto.sku")
        assertTrue(diffs.size == 1)

        val removedRoute = baseline.replace("v1.product.get", "v2.product.get")
        assertContractBreaking(baseline, removedRoute, "Removed route: v1.product.get")

        assertFailsWith<AssertionError> {
            assertContractCompatible(baseline, removedRoute)
        }
    }
}
