package io.kotandem.monitoring.export

import io.kotandem.monitoring.tracing.TraceSnapshot
import io.kotandem.monitoring.tracing.TraceSpan
import io.kotandem.monitoring.tracing.TraceSpanKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OtlpJsonExporterTest
 * Description: 验证 OTLP JSON 的空快照、资源与 scope 结构、多 span 字段、纳秒单位、受控属性、转义和跳过规则。
 */
class OtlpJsonExporterTest {
    private val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
    private val spanId = "00f067aa0ba902b7"
    private val parentSpanId = "b7ad6b7169203331"
    private val start = 1_700_000_000_000_000_000L
    private val end = start + 5_000_000L

    @Test
    fun encodesEmptySnapshotAsValidEmptyResourceSpans() {
        val root = Json.parseToJsonElement(OtlpJsonExporter.encode(TraceSnapshot())).jsonObject
        assertEquals(setOf("resourceSpans"), root.keys)
        assertTrue(root.getValue("resourceSpans").jsonArray.isEmpty())

        val invalidOnly = TraceSnapshot(
            spans = listOf(span().copy(traceId = "trace-1")),
            dropped = 3,
        )
        val skipped = Json.parseToJsonElement(OtlpJsonExporter.encode(invalidOnly)).jsonObject
        assertTrue(skipped.getValue("resourceSpans").jsonArray.isEmpty())
    }

    @Test
    fun encodesMultipleSpansWithOtlpFieldsAndNanosecondTimes() {
        val subscriptionStart = end + 1_000
        val subscriptionEnd = subscriptionStart + 10_000_000
        val rpc = span()
        val subscription = TraceSpan(
            traceId = traceId,
            requestId = null,
            kind = TraceSpanKind.SUBSCRIPTION,
            status = 503,
            durationMillis = 10,
            procedure = null,
            startTimeUnixNano = subscriptionStart,
            endTimeUnixNano = subscriptionEnd,
            spanId = "00f067aa0ba902b8",
            parentSpanId = null,
            isError = true,
        )
        val text = OtlpJsonExporter.encode(TraceSnapshot(listOf(rpc, subscription), dropped = 2))
        val resourceSpan = Json.parseToJsonElement(text).jsonObject
            .getValue("resourceSpans").jsonArray.single().jsonObject

        val resourceAttribute = resourceSpan.getValue("resource").jsonObject
            .getValue("attributes").jsonArray.single().jsonObject
        assertEquals("service.name", resourceAttribute.getValue("key").jsonPrimitive.content)
        assertEquals(
            "kotandem",
            resourceAttribute.getValue("value").jsonObject.getValue("stringValue").jsonPrimitive.content,
        )

        val scopeSpan = resourceSpan.getValue("scopeSpans").jsonArray.single().jsonObject
        assertEquals(
            OtlpJsonExporter.SCOPE_NAME,
            scopeSpan.getValue("scope").jsonObject.getValue("name").jsonPrimitive.content,
        )
        val spans = scopeSpan.getValue("spans").jsonArray
        assertEquals(2, spans.size)

        val rpcJson = spans[0].jsonObject
        assertEquals(traceId, rpcJson.getValue("traceId").jsonPrimitive.content)
        assertEquals(spanId, rpcJson.getValue("spanId").jsonPrimitive.content)
        assertEquals(parentSpanId, rpcJson.getValue("parentSpanId").jsonPrimitive.content)
        assertEquals("user.get", rpcJson.getValue("name").jsonPrimitive.content)
        assertEquals(2, rpcJson.getValue("kind").jsonPrimitive.int)
        val rpcStart = rpcJson.getValue("startTimeUnixNano").jsonPrimitive
        val rpcEnd = rpcJson.getValue("endTimeUnixNano").jsonPrimitive
        assertTrue(rpcStart.isString && rpcEnd.isString)
        assertEquals(start, rpcStart.content.toLong())
        assertEquals(end, rpcEnd.content.toLong())
        assertEquals(1, rpcJson.getValue("status").jsonObject.getValue("code").jsonPrimitive.int)
        assertAttribute(rpcJson, "kotandem.span.kind", "stringValue", "rpc", string = true)
        assertAttribute(rpcJson, "kotandem.status", "intValue", "200", string = true)
        assertAttribute(rpcJson, "kotandem.error", "boolValue", "false", string = false)
        assertAttribute(rpcJson, "kotandem.duration_ms", "intValue", "5", string = true)
        assertAttribute(rpcJson, "kotandem.rpc.procedure", "stringValue", "user.get", string = true)

        val subscriptionJson = spans[1].jsonObject
        assertFalse("parentSpanId" in subscriptionJson)
        assertEquals("subscription", subscriptionJson.getValue("name").jsonPrimitive.content)
        assertEquals(2, subscriptionJson.getValue("kind").jsonPrimitive.int)
        assertEquals(subscriptionStart, subscriptionJson.getValue("startTimeUnixNano").jsonPrimitive.content.toLong())
        assertEquals(subscriptionEnd, subscriptionJson.getValue("endTimeUnixNano").jsonPrimitive.content.toLong())
        assertEquals(2, subscriptionJson.getValue("status").jsonObject.getValue("code").jsonPrimitive.int)
        assertAttribute(subscriptionJson, "kotandem.span.kind", "stringValue", "subscription", string = true)
        assertAttribute(subscriptionJson, "kotandem.status", "intValue", "503", string = true)
        assertAttribute(subscriptionJson, "kotandem.error", "boolValue", "true", string = false)
        assertFalse(
            attributeKeys(subscriptionJson).any { it == "kotandem.rpc.procedure" },
        )
    }

    @Test
    fun escapesJsonStringsInNamesServiceAndAttributes() {
        val procedure = "route\"quote\\slash\nline\u0001control\u2028sep"
        val serviceName = "service\"name\n\u0001"
        val text = OtlpJsonExporter.encode(
            TraceSnapshot(listOf(span(procedure = procedure))),
            serviceName = serviceName,
        )
        assertFalse('\n' in text)
        assertTrue("\\\"quote" in text)
        assertTrue("\\u0001" in text)
        assertTrue("\\u2028" in text)
        val resourceSpan = Json.parseToJsonElement(text).jsonObject
            .getValue("resourceSpans").jsonArray.single().jsonObject
        val resourceValue = resourceSpan.getValue("resource").jsonObject
            .getValue("attributes").jsonArray.single().jsonObject
            .getValue("value").jsonObject.getValue("stringValue").jsonPrimitive.content
        assertEquals(serviceName, resourceValue)
        val exported = resourceSpan.getValue("scopeSpans").jsonArray.single().jsonObject
            .getValue("spans").jsonArray.single().jsonObject
        assertEquals(procedure, exported.getValue("name").jsonPrimitive.content)
        assertAttribute(exported, "kotandem.rpc.procedure", "stringValue", "other", string = true)
    }

    @Test
    fun skipsSpansWithoutValidW3cIdsOrTimestamps() {
        val valid = span()
        val invalid = listOf(
            valid.copy(traceId = "trace-1"),
            valid.copy(spanId = null),
            valid.copy(spanId = "0".repeat(16)),
            valid.copy(startTimeUnixNano = null),
            valid.copy(endTimeUnixNano = null),
            valid.copy(startTimeUnixNano = 20, endTimeUnixNano = 10),
        )
        val encoded = OtlpJsonExporter.encode(TraceSnapshot(invalid + valid))
        val spans = exportedSpans(encoded)
        assertEquals(1, spans.size)
        assertEquals(valid.spanId, spans.single().jsonObject.getValue("spanId").jsonPrimitive.content)
    }

    private fun exportedSpans(text: String): JsonArray =
        Json.parseToJsonElement(text).jsonObject
            .getValue("resourceSpans").jsonArray.single().jsonObject
            .getValue("scopeSpans").jsonArray.single().jsonObject
            .getValue("spans").jsonArray

    private fun attributeKeys(span: JsonObject): List<String> =
        span.getValue("attributes").jsonArray.map { it.jsonObject.getValue("key").jsonPrimitive.content }

    private fun assertAttribute(
        span: JsonObject,
        key: String,
        valueType: String,
        expected: String,
        string: Boolean,
    ) {
        val value = span.getValue("attributes").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("key").jsonPrimitive.content == key }
            .getValue("value").jsonObject
            .getValue(valueType)
            .jsonPrimitive
        assertEquals(string, value.isString)
        assertEquals(expected, value.content)
    }

    private fun span(procedure: String = "user.get"): TraceSpan = TraceSpan(
        traceId = traceId,
        requestId = "request-1",
        kind = TraceSpanKind.RPC,
        status = 200,
        durationMillis = 5,
        procedure = procedure,
        startTimeUnixNano = start,
        endTimeUnixNano = end,
        spanId = spanId,
        parentSpanId = parentSpanId,
    )
}
