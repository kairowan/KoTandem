package io.kotandem.cli.project

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: OpenApiTest
 * Description: 对照契约清单验证 OpenAPI 的参数位置、外部名、标准响应信封和订阅路径。
 */
class OpenApiTest {
    private fun parameter(
        name: String,
        binding: String? = null,
        externalName: String? = null,
    ) = ContractParameter(name, ContractTypeRef("kotlin.String"), emptyList(), binding, externalName)

    private fun method(
        route: String = "http_api.lookup",
        httpMethod: String? = "GET",
        httpPath: String? = "/search",
        parameters: List<ContractParameter> = emptyList(),
        response: String? = null,
        streaming: Boolean = false,
    ) = ContractMethod(
        method = "lookup",
        route = route,
        streaming = streaming,
        anonymous = false,
        readOnly = false,
        idempotent = false,
        roles = emptyList(),
        permissions = emptyList(),
        parameters = parameters,
        returns = ContractTypeRef("kotlin.String"),
        httpMethod = httpMethod,
        httpPath = httpPath,
        response = response,
    )

    private fun document(method: ContractMethod): JsonObject = buildOpenApiDocument(
        ContractManifest(
            "kotandem-contract-manifest",
            1,
            listOf(ContractApi("demo.HttpApi", listOf(method))),
            emptyList(),
        )
    )

    private fun JsonObject.operation(path: String, verb: String): JsonObject =
        ((get("paths") as JsonObject).getValue(path) as JsonObject).getValue(verb) as JsonObject

    @Test
    fun queryUsesManifestExternalNameInsteadOfKotlinName() {
        val operation = document(method(parameters = listOf(parameter("search", "query", "term"))))
            .operation("/search", "get")
        val parameters = operation.getValue("parameters") as JsonArray
        assertEquals("term", (parameters.single() as JsonObject).getValue("name").toString().trim('"'))
        assertNull(operation["requestBody"])
    }

    @Test
    fun mixedQueryAndBodyAreSeparated() {
        val operation = document(
            method(
                httpMethod = "POST",
                httpPath = "/save",
                parameters = listOf(parameter("mode", "query", "mode"), parameter("payload", "body")),
            ),
        ).operation("/save", "post")
        val query = (operation.getValue("parameters") as JsonArray).single() as JsonObject
        assertEquals("query", query.getValue("in").toString().trim('"'))
        val body = operation.getValue("requestBody") as JsonObject
        val schema = body.getValue("content").let { it as JsonObject }
            .getValue("application/json").let { it as JsonObject }
            .getValue("schema") as JsonObject
        assertEquals("string", schema.getValue("type").toString().trim('"'))
    }

    @Test
    fun standardResponseDescribesEnvelopeAndErrors() {
        val method = method(
            response = "io.kotandem.contract.response.StandardResponseCodec",
        )
        val operation = document(method).operation("/search", "get")
        val responses = operation.getValue("responses") as JsonObject
        val success = (responses.getValue("200") as JsonObject).getValue("content").let { it as JsonObject }
            .getValue("application/json").let { it as JsonObject }.getValue("schema") as JsonObject
        val properties = success.getValue("properties") as JsonObject
        assertEquals("0", properties.getValue("code").let { it as JsonObject }.getValue("const").toString().trim('"'))
        assertEquals("string", properties.getValue("data").let { it as JsonObject }
            .getValue("type").toString().trim('"'))
        assertNotNull(properties["requestId"])
        val error = (responses.getValue("400") as JsonObject).getValue("content").let { it as JsonObject }
            .getValue("application/json").let { it as JsonObject }.getValue("schema") as JsonObject
        val errorProperties = error.getValue("properties") as JsonObject
        assertEquals("integer", errorProperties.getValue("code").let { it as JsonObject }.getValue("type").toString().trim('"'))
        assertNotNull(errorProperties["fields"])
    }

    @Test
    fun streamingMethodUsesEventAndWebSocketPaths() {
        val operation = document(
            method(
                route = "v1.items.watch",
                httpMethod = null,
                httpPath = null,
                parameters = listOf(parameter("id")),
                streaming = true,
            ),
        )
        val paths = operation.getValue("paths") as JsonObject
        assertTrue("/events/v1.items.watch" in paths)
        assertTrue("/sync/v1.items.watch" in paths)
        assertTrue("/rpc/v1.items.watch" !in paths)
        val sse = (paths.getValue("/events/v1.items.watch") as JsonObject).getValue("get") as JsonObject
        val websocket = (paths.getValue("/sync/v1.items.watch") as JsonObject).getValue("get") as JsonObject
        assertEquals("sse", sse.getValue("x-kotandem-transport").toString().trim('"'))
        assertEquals("websocket", websocket.getValue("x-kotandem-transport").toString().trim('"'))
        assertTrue(sse.getValue("responses").let { it as JsonObject }.getValue("200").let { it as JsonObject }
            .getValue("content").let { it as JsonObject }.keys.single() == "text/event-stream")
    }

    @Test
    fun groupedPoliciesAreRecordedInOperationExtension() {
        val policy = document(
            method().copy(
                roleGroups = listOf(listOf("admin", "operator")),
                permissionGroups = listOf(listOf("reports:read")),
            ),
        ).operation("/search", "get").getValue("x-kotandem-policy") as JsonObject
        val groups = policy.getValue("roleGroups") as JsonArray
        val permissionGroups = policy.getValue("permissionGroups") as JsonArray
        assertEquals(
            listOf("admin", "operator"),
            (groups.single() as JsonArray).map { it.toString().trim('"') },
        )
        assertEquals("reports:read", (permissionGroups.single() as JsonArray).single().toString().trim('"'))
    }

    @Test
    fun lifecycleMetadataIsRepresentedAsOpenApiFields() {
        val operation = document(
            method().copy(apiVersion = "v1", deprecatedSince = "1.2.0", deprecatedReplacement = "lookupV2"),
        ).operation("/search", "get")
        assertEquals("v1", operation.getValue("x-kotandem-api-version").toString().trim('"'))
        assertEquals("true", operation.getValue("deprecated").toString())
        assertEquals(
            "lookupV2",
            (operation.getValue("x-kotandem-deprecated") as JsonObject).getValue("replacement").toString().trim('"'),
        )
    }
}
