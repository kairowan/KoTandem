package io.kotandem.codegen.generator

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ContractCompatibilityTest
 * Description: 验证源码级清单稳定、兼容增量和所有拒绝类别及基线诊断。
 */
class ContractCompatibilityTest {
    private val allApis = listOf("demo.contract.api.Catalog", "demo.contract.api.Updates", "demo.contract.api.Public")

    private val catalog = """
        package demo.contract.api

        import demo.contract.dto.Filter
        import demo.contract.dto.Item
        import io.kotandem.contract.authorization.RequirePermission
        import io.kotandem.contract.authorization.RequireRole
        import io.kotandem.contract.codec.Idempotent
        import io.kotandem.contract.codec.ReadOnly
        import io.kotandem.contract.codec.RpcMethod
        import io.kotandem.contract.validation.Length
        import io.kotandem.contract.validation.NotBlank

        interface Catalog {
            @RpcMethod("v1.items.get")
            @ReadOnly
            @RequireRole("admin", "operator")
            @RequirePermission("items:read")
            suspend fun get(
                @NotBlank
                @Length(min = 1, max = 64)
                id: String,
                filter: Filter,
            ): Item

            @RpcMethod("v1.items.update")
            @Idempotent
            suspend fun update(id: String, filter: Filter): Item
        }
    """.trimIndent()

    private val updates = """
        package demo.contract.api

        import demo.contract.dto.Item
        import io.kotandem.contract.codec.RpcMethod
        import kotlinx.coroutines.flow.Flow

        interface Updates {
            @RpcMethod("v1.items.watch")
            fun watch(id: String): Flow<Item>
        }
    """.trimIndent()

    private val publicApi = """
        package demo.contract.api

        import io.kotandem.contract.codec.Anonymous
        import io.kotandem.contract.codec.RpcMethod

        interface Public {
            @RpcMethod("v1.public.ping")
            @Anonymous
            suspend fun ping(): Boolean
        }
    """.trimIndent()

    private val models = """
        package demo.contract.dto

        import io.kotandem.contract.validation.NotBlank
        import kotlinx.serialization.Serializable

        @Serializable
        data class Filter(
            @NotBlank
            val name: String,
            val tags: List<String> = emptyList(),
            val nested: Nested? = null,
        )

        @Serializable
        data class Item(
            val id: String,
            val owner: String?,
            val nested: Nested? = null,
            val labels: Set<String> = emptySet(),
            val counts: Map<String, Int> = emptyMap(),
        )

        @Serializable
        data class Nested(val value: String, val note: String? = null)
    """.trimIndent()

    private fun baseFiles(catalog: String = this.catalog, models: String = this.models) = mapOf(
        "demo/contract/api/Catalog.kt" to catalog,
        "demo/contract/api/Updates.kt" to updates,
        "demo/contract/api/Public.kt" to publicApi,
        "demo/contract/dto/Models.kt" to models,
    )

    private fun <T> withSources(files: Map<String, String>, block: (File) -> T): T {
        val root = Files.createTempDirectory("kotandem-contract-compatibility").toFile()
        try {
            for ((path, source) in files) {
                val file = File(root, path)
                file.parentFile.mkdirs()
                file.writeText(source + "\n")
            }
            return block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun ContractManifest.method(route: String): ContractMethod =
        apis.flatMap { it.methods }.single { it.route == route }

    private fun ContractManifest.withMethod(route: String, change: (ContractMethod) -> ContractMethod): ContractManifest =
        copy(
            apis = apis.map { api ->
                api.copy(methods = api.methods.map { if (it.route == route) change(it) else it })
            },
        )

    private fun ContractManifest.withType(name: String, change: (ContractType) -> ContractType): ContractManifest =
        copy(types = types.map { if (it.name == name) change(it) else it })

    private fun incompatible(baseline: ContractManifest, transform: (ContractManifest) -> ContractManifest): List<String> =
        compareContractManifests(baseline, transform(baseline))

    private fun assertIncompatible(errors: List<String>, vararg fragments: String) {
        assertTrue(errors.isNotEmpty())
        for (fragment in fragments) {
            assertTrue(errors.any { it.contains(fragment) }, "Expected \"$fragment\" in $errors")
        }
    }

    @Test
    fun manifestsAreStableSortedAndCoverPoliciesAndDtos() = withSources(baseFiles()) { root ->
        val first = generateContractManifest(root, allApis)
        val reversed = generateContractManifest(root, allApis.reversed())
        val encoded = encodeContractManifest(first)
        assertEquals(encoded, encodeContractManifest(reversed))
        assertEquals(first, decodeContractManifest(encoded, "test manifest"))
        assertTrue(encoded.endsWith("\n"))
        assertEquals(
            listOf("demo.contract.api.Catalog", "demo.contract.api.Public", "demo.contract.api.Updates"),
            first.apis.map { it.name },
        )
        assertContains(encoded, "\"format\": \"kotandem-contract-manifest\"")
        assertContains(encoded, "\"route\": \"v1.items.get\"")
        assertContains(encoded, "\"streaming\": true")
        assertContains(encoded, "\"anonymous\": true")
        assertContains(encoded, "\"readOnly\": true")
        assertContains(encoded, "\"idempotent\": true")
        assertContains(encoded, "\"roles\": [")
        assertContains(encoded, "\"permissions\": [")
        assertContains(encoded, "\"fields\": [")
        assertContains(encoded, "\"default\": true")

        val get = first.method("v1.items.get")
        assertEquals("get", get.method)
        assertFalse(get.streaming)
        assertFalse(get.anonymous)
        assertTrue(get.readOnly)
        assertFalse(get.idempotent)
        assertEquals(listOf("admin", "operator"), get.roles)
        assertEquals(listOf("items:read"), get.permissions)
        assertEquals(listOf("id", "filter"), get.parameters.map { it.name })
        assertEquals("kotlin.String", get.parameters[0].type.name)
        assertFalse(get.parameters[0].type.nullable)
        assertEquals(listOf("length", "not_blank"), get.parameters[0].constraints.map { it.kind })
        assertEquals(ContractConstraint("length", 1L, 64L), get.parameters[0].constraints.first())
        assertEquals("demo.contract.dto.Filter", get.parameters[1].type.name)
        assertEquals("demo.contract.dto.Item", get.returns.name)

        val update = first.method("v1.items.update")
        assertTrue(update.idempotent)
        assertFalse(update.readOnly)
        assertEquals(listOf("id", "filter"), update.parameters.map { it.name })
        val watch = first.method("v1.items.watch")
        assertTrue(watch.streaming)
        assertFalse(watch.anonymous)
        val ping = first.method("v1.public.ping")
        assertTrue(ping.anonymous)
        assertFalse(ping.streaming)
        assertEquals("kotlin.Boolean", ping.returns.name)

        assertEquals(
            listOf("Filter", "Item", "Nested"),
            first.types.filter { it.kind == "class" }.map { it.name.substringAfterLast('.') }.distinct(),
        )
        val item = first.types.single { it.name == "demo.contract.dto.Item" }
        assertEquals(listOf("counts", "id", "labels", "nested", "owner"), item.fields.map { it.name })
        val owner = item.fields.single { it.name == "owner" }
        assertTrue(owner.type.nullable)
        assertFalse(owner.defaultValue)
        val nested = item.fields.single { it.name == "nested" }
        assertEquals("demo.contract.dto.Nested", nested.type.name)
        assertTrue(nested.type.nullable)
        assertTrue(nested.defaultValue)
        val labels = item.fields.single { it.name == "labels" }
        assertEquals("kotlin.collections.Set", labels.type.name)
        assertEquals("kotlin.String", labels.type.arguments.single().name)
        assertTrue(labels.defaultValue)
        val counts = item.fields.single { it.name == "counts" }
        assertEquals("kotlin.collections.Map", counts.type.name)
        assertEquals(listOf("kotlin.String", "kotlin.Int"), counts.type.arguments.map { it.name })
        assertTrue(counts.defaultValue)

        val filter = first.types.single { it.name == "demo.contract.dto.Filter" }
        val name = filter.fields.single { it.name == "name" }
        assertEquals(listOf("not_blank"), name.constraints.map { it.kind })
        val tags = filter.fields.single { it.name == "tags" }
        assertEquals("kotlin.collections.List", tags.type.name)
        assertEquals("kotlin.String", tags.type.arguments.single().name)
        assertTrue(tags.defaultValue)
        val nestedType = first.types.single { it.name == "demo.contract.dto.Nested" }
        assertEquals(listOf("note", "value"), nestedType.fields.map { it.name })
    }

    @Test
    fun lifecycleMetadataChangesAreReported() = withSources(baseFiles()) { root ->
        val manifest = generateContractManifest(root, allApis)
        assertIncompatible(
            incompatible(manifest) { it.withMethod("v1.items.get") { method -> method.copy(apiVersion = "v1") } },
            "API version changed",
        )
        assertIncompatible(
            incompatible(manifest) {
                it.withMethod("v1.items.get") { method ->
                    method.copy(deprecatedSince = "1.2.0", deprecatedReplacement = "get")
                }
            },
            "deprecation changed",
        )
    }

    @Test
    fun httpParameterBindingAndExternalNameAreChecked() = withSources(
        mapOf(
            "demo/contract/api/HttpApi.kt" to """
                package demo.contract.api

                import io.kotandem.contract.route.Body
                import io.kotandem.contract.route.Get
                import io.kotandem.contract.route.Path
                import io.kotandem.contract.route.Query

                interface HttpApi {
                    @Get("/users/{uid}")
                    suspend fun lookup(
                        @Path("uid") userId: String,
                        @Query("q") search: String,
                    ): String
                }
            """.trimIndent(),
        ),
    ) { root ->
        val source = File(root, "demo/contract/api/HttpApi.kt")
        val api = listOf("demo.contract.api.HttpApi")
        val manifest = generateContractManifest(root, api)
        val method = manifest.apis.single().methods.single()
        assertEquals(listOf("path", "query"), method.parameters.map { it.binding })
        assertEquals(listOf("uid", "q"), method.parameters.map { it.externalName })
        assertContains(encodeContractManifest(manifest), "\"externalName\": \"q\"")
        assertEquals(
            manifest.apis.single().methods.single(),
            decodeContractManifest(encodeContractManifest(manifest), "test").apis.single().methods.single(),
        )

        source.writeText(
            source.readText().replace("@Query(\"q\")", "@Query(\"term\")"),
        )
        val renamed = compareContractManifests(manifest, generateContractManifest(root, api))
        assertTrue(renamed.any { it.contains("external name changed") }, "Expected external name diagnostic: $renamed")
        source.writeText(source.readText().replace("@Query(\"term\")", "@Query(\"q\")").replace("@Query(\"q\")", "@Body"))
        val repurposed = compareContractManifests(manifest, generateContractManifest(root, api))
        assertTrue(repurposed.any { it.contains("binding changed") }, "Expected binding diagnostic: $repurposed")
    }

    @Test
    fun newRoutesAndDefaultedOptionalResponseFieldsAreCompatible() = withSources(baseFiles()) { root ->
        val baseline = generateContractManifest(root, allApis)
        val extendedModels = models.replace(
            "    val counts: Map<String, Int> = emptyMap(),\n",
            "    val counts: Map<String, Int> = emptyMap(),\n" +
                "    val version: Int = 0,\n" +
                "    val ownerRef: Nested? = null,\n",
        )
        val extendedCatalog = catalog.replace(
            "    @RpcMethod(\"v1.items.update\")",
            "    @RpcMethod(\"v1.items.list\")\n" +
                "    suspend fun list(): List<Item>\n\n" +
                "    @RpcMethod(\"v1.items.update\")",
        )
        assertTrue(extendedModels != models && extendedCatalog != catalog)
        val candidate = withSources(baseFiles(catalog = extendedCatalog, models = extendedModels)) { extendedRoot ->
            generateContractManifest(extendedRoot, allApis)
        }
        assertEquals(emptyList(), compareContractManifests(baseline, candidate))
        assertTrue(candidate.apis.flatMap { it.methods }.any { it.route == "v1.items.list" })
        val version = candidate.types.single { it.name == "demo.contract.dto.Item" }
            .fields.single { it.name == "version" }
        assertTrue(version.defaultValue)
        assertEquals("kotlin.Int", version.type.name)
        val ownerRef = candidate.types.single { it.name == "demo.contract.dto.Item" }
            .fields.single { it.name == "ownerRef" }
        assertTrue(ownerRef.type.nullable)
        assertTrue(ownerRef.defaultValue)
        val direct = incompatible(baseline) { manifest ->
            manifest.withType("demo.contract.dto.Item") { type ->
                type.copy(
                    fields = type.fields + ContractField(
                        "createdAt", ContractTypeRef("kotlin.String"), defaultValue = true, constraints = emptyList(),
                    ),
                )
            }
        }
        assertEquals(emptyList(), direct)
    }

    @Test
    fun detectsEveryIncompatibleCategory() = withSources(baseFiles()) { root ->
        val baseline = generateContractManifest(root, allApis)
        val route = "v1.items.get"
        val item = "demo.contract.dto.Item"
        val filter = "demo.contract.dto.Filter"

        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.copy(
                    apis = manifest.apis.map { api ->
                        api.copy(methods = api.methods.filterNot { it.route == route })
                    },
                )
            },
            "route $route: removed",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { method ->
                    method.copy(
                        parameters = method.parameters + ContractParameter(
                            "extra", ContractTypeRef("kotlin.String"), emptyList(),
                        ),
                    )
                }
            },
            "parameter 'extra' added",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { it.copy(parameters = it.parameters.dropLast(1)) }
            },
            "parameter 'filter' removed",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { method ->
                    method.copy(
                        parameters = method.parameters.mapIndexed { index, parameter ->
                            if (index == 0) parameter.copy(name = "userId") else parameter
                        },
                    )
                }
            },
            "renamed id -> userId",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { method ->
                    method.copy(
                        parameters = method.parameters.mapIndexed { index, parameter ->
                            if (index == 0) parameter.copy(type = parameter.type.copy(nullable = true)) else parameter
                        },
                    )
                }
            },
            "type changed kotlin.String -> kotlin.String?",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { it.copy(parameters = it.parameters.reversed()) }
            },
            "renamed id -> filter",
            "renamed filter -> id",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { it.copy(returns = ContractTypeRef("demo.contract.dto.Other")) }
            },
            "return type changed demo.contract.dto.Item -> demo.contract.dto.Other",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { method ->
                    method.copy(anonymous = true)
                }
            },
            "access changed authenticated -> anonymous",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod("v1.items.watch") { it.copy(streaming = false) }
            },
            "streaming changed true -> false",
        )
        assertIncompatible(
            incompatible(baseline) { manifest -> manifest.withMethod(route) { it.copy(readOnly = false) } },
            "readOnly changed true -> false",
        )
        assertIncompatible(
            incompatible(baseline) { manifest -> manifest.withMethod("v1.items.update") { it.copy(idempotent = false) } },
            "idempotent changed true -> false",
        )
        assertIncompatible(
            incompatible(baseline) { manifest -> manifest.withMethod(route) { it.copy(roles = listOf("admin")) } },
            "roles changed [admin, operator] -> [admin]",
        )
        assertIncompatible(
            incompatible(baseline) { manifest -> manifest.withMethod(route) { it.copy(permissions = emptyList()) } },
            "permissions changed [items:read] -> []",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withMethod(route) { method ->
                    method.copy(
                        parameters = method.parameters.mapIndexed { index, parameter ->
                            if (index == 0) parameter.copy(constraints = emptyList()) else parameter
                        },
                    )
                }
            },
            "validation constraints changed",
        )

        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(item) { type -> type.copy(fields = type.fields.filterNot { it.name == "owner" }) }
            },
            "field 'owner' removed",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(item) { type ->
                    type.copy(
                        fields = type.fields.map { field ->
                            if (field.name == "owner") field.copy(type = field.type.copy(nullable = false)) else field
                        },
                    )
                }
            },
            "field 'owner' type changed kotlin.String? -> kotlin.String",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(item) { type ->
                    type.copy(
                        fields = type.fields.map { field ->
                            if (field.name == "owner") field.copy(defaultValue = true) else field
                        },
                    )
                }
            },
            "field 'owner' default flag changed false -> true",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(item) { type ->
                    type.copy(
                        fields = type.fields.map { field ->
                            if (field.name == "nested") field.copy(defaultValue = false) else field
                        },
                    )
                }
            },
            "field 'nested' default flag changed true -> false",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(item) { type ->
                    type.copy(
                        fields = type.fields + ContractField(
                            "required", ContractTypeRef("kotlin.String"), defaultValue = false, constraints = emptyList(),
                        ),
                    )
                }
            },
            "field 'required' added to an output structure without a default value",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(filter) { type ->
                    type.copy(
                        fields = type.fields + ContractField(
                            "strictExtra", ContractTypeRef("kotlin.String"), defaultValue = true, constraints = emptyList(),
                        ),
                    )
                }
            },
            "input structure",
            "strict request decoding rejects new fields",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType("demo.contract.dto.Nested") { type ->
                    type.copy(
                        fields = type.fields + ContractField(
                            "extra", ContractTypeRef("kotlin.String"), defaultValue = true, constraints = emptyList(),
                        ),
                    )
                }
            },
            "input structure",
        )
        assertIncompatible(
            incompatible(baseline) { manifest ->
                manifest.withType(filter) { type ->
                    type.copy(
                        fields = type.fields.map { field ->
                            if (field.name == "name") field.copy(constraints = emptyList()) else field
                        },
                    )
                }
            },
            "field 'name' validation constraints changed",
        )
        assertEquals(emptyList(), compareContractManifests(baseline, baseline))
    }

    @Test
    fun unresolvableTypesAreRecordedAsSignatureText() {
        val api = """
            package demo.contract.api
            import demo.contract.dto.Hook
            import io.kotandem.contract.codec.RpcMethod
            interface Ext {
                @RpcMethod("v1.ext.get")
                suspend fun get(): Hook
            }
        """.trimIndent()
        val dto = """
            package demo.contract.dto
            data class Hook(
                val callback: (String) -> Unit,
                val stamp: java.time.Instant,
            )
        """.trimIndent()
        withSources(mapOf("demo/contract/api/Ext.kt" to api, "demo/contract/dto/Hook.kt" to dto)) { root ->
            val manifest = generateContractManifest(root, listOf("demo.contract.api.Ext"))
            val hook = manifest.types.single { it.name == "demo.contract.dto.Hook" }
            val callback = hook.fields.single { it.name == "callback" }
            assertTrue(callback.type.raw)
            assertContains(callback.type.name, "->")
            val stamp = hook.fields.single { it.name == "stamp" }
            assertTrue(stamp.type.raw)
            assertContains(stamp.type.name, "java.time.Instant")
            val candidate = manifest.withType("demo.contract.dto.Hook") { type ->
                type.copy(
                    fields = type.fields.map { field ->
                        if (field.name == "callback") {
                            field.copy(type = ContractTypeRef("(Int) -> Unit", raw = true))
                        } else field
                    },
                )
            }
            assertIncompatible(
                compareContractManifests(manifest, candidate),
                "field 'callback' type changed",
            )
        }
    }

    @Test
    fun emptyLegacyAndMalformedBaselinesGiveClearDiagnostics() {
        val directory = Files.createTempDirectory("kotandem-baseline").toFile()
        try {
            val legacyFile = File(directory, "contract.json")
            val legacy = "{\n    \"v1.user.get\": \"rpc authenticated\"\n}\n"
            legacyFile.writeText(legacy)
            val legacyFailure = assertFailsWith<IllegalArgumentException> {
                loadContractManifest(legacyFile, "Contract baseline")
            }
            assertContains(legacyFailure.message.orEmpty(), "legacy flat descriptor manifest")
            assertContains(legacyFailure.message.orEmpty(), "never overwrites")
            assertFailsWith<IllegalArgumentException> {
                main(arrayOf("--contract-check", legacyFile.path, File(directory, "candidate.json").path))
            }
            assertEquals(legacy, legacyFile.readText())

            val emptyFile = File(directory, "empty.json").apply { writeText("") }
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    loadContractManifest(emptyFile, "Contract baseline")
                }.message.orEmpty(),
                "Contract baseline is empty",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    decodeContractManifest("{}", "Contract baseline")
                }.message.orEmpty(),
                "empty",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    decodeContractManifest("{", "Contract baseline")
                }.message.orEmpty(),
                "not valid JSON",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    decodeContractManifest("{\"apis\":[]}", "Contract baseline")
                }.message.orEmpty(),
                "missing \"format\"",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    decodeContractManifest(
                        "{\"format\":\"other\",\"version\":1,\"apis\":[],\"types\":[]}",
                        "Contract baseline",
                    )
                }.message.orEmpty(),
                "unsupported format",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    decodeContractManifest(
                        "{\"format\":\"kotandem-contract-manifest\",\"version\":2,\"apis\":[],\"types\":[]}",
                        "Contract baseline",
                    )
                }.message.orEmpty(),
                "unsupported version 2",
            )
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    loadContractManifest(File(directory, "missing.json"), "Contract baseline")
                }.message.orEmpty(),
                "Contract baseline not found",
            )

            val emptyManifest = File(directory, "empty-manifest.json")
            emptyManifest.writeText(
                "{\"format\":\"kotandem-contract-manifest\",\"version\":1,\"apis\":[],\"types\":[]}",
            )
            val emptyManifestText = emptyManifest.readText()
            assertContains(
                assertFailsWith<IllegalArgumentException> {
                    main(arrayOf("--contract-check", emptyManifest.path, File(directory, "candidate.json").path))
                }.message.orEmpty(),
                "Contract baseline contains no APIs",
            )
            assertEquals(emptyManifestText, emptyManifest.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun commandLineGeneratesAndChecksManifest() = withSources(baseFiles()) { root ->
        val output = File(root, "reports/contract.json")
        val arguments = arrayOf(
            "--contract-manifest", root.path, output.path,
            "demo.contract.api.Catalog", "demo.contract.api.Updates", "demo.contract.api.Public",
        )
        main(arguments)
        val baseline = decodeContractManifest(output.readText(), "cli manifest")
        assertEquals(4, baseline.apis.flatMap { it.methods }.size)
        val original = output.readText()
        main(arguments)
        assertEquals(original, output.readText())
        main(arrayOf("--contract-check", output.path, output.path))

        val reduced = baseline.copy(
            apis = baseline.apis.map { api ->
                api.copy(methods = api.methods.filterNot { it.route == "v1.items.get" })
            },
        )
        val candidate = File(root, "reports/candidate.json")
        candidate.writeText(encodeContractManifest(reduced))
        val failure = assertFailsWith<IllegalStateException> {
            main(arrayOf("--contract-check", output.path, candidate.path))
        }
        assertContains(failure.message.orEmpty(), "route v1.items.get: removed")
        assertEquals(original, output.readText())
    }
}
