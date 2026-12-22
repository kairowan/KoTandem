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
 * Class Name: ValidationGeneratorTest
 * Description: 验证生成器对校验注解参数的检查、嵌套递归、可空保护及双端挂接。
 */
class ValidationGeneratorTest {
    private val apiName = "demo.contract.api.Profiles"

    private fun tempRoot(sources: Map<String, String>): File {
        val root = Files.createTempDirectory("kotandem-validation").toFile()
        for ((path, source) in sources) {
            val file = File(root, path)
            file.parentFile.mkdirs()
            file.writeText(source.trimIndent() + "\n")
        }
        return root
    }

    private fun render(api: String, sources: Map<String, String> = emptyMap()): Map<String, String> {
        val root = if (sources.isEmpty()) null else tempRoot(sources)
        return try {
            val types = root?.let(::parseValidationTypes) ?: emptyValidationTypes
            parseApi(apiName, api.trimIndent()).generate("demo.proxy", "demo.binding", types = types)
        } finally {
            root?.deleteRecursively()
        }
    }

    private fun api(imports: String = "", params: String) = """
        package demo.contract.api
        import io.kotandem.contract.codec.RpcMethod
        import io.kotandem.contract.validation.Length
        import io.kotandem.contract.validation.Matches
        import io.kotandem.contract.validation.NoControlCharacters
        import io.kotandem.contract.validation.NotBlank
        import io.kotandem.contract.validation.Range
        import io.kotandem.contract.validation.Size
        import io.kotandem.contract.validation.Trimmed
        $imports

        interface Profiles {
            @RpcMethod("v1.profiles.save")
            suspend fun save($params): String
        }
    """.trimIndent()

    private val profile = """
        package demo.contract.dto
        import io.kotandem.contract.validation.Length
        import io.kotandem.contract.validation.NoControlCharacters
        import io.kotandem.contract.validation.NotBlank
        import io.kotandem.contract.validation.Size
        import io.kotandem.contract.validation.Trimmed
        import kotlinx.serialization.Serializable

        @Serializable
        data class Profile(
            @NotBlank
            @Length(min = 1, max = 40)
            @NoControlCharacters
            @Trimmed
            val username: String,
            @Size(min = 1, max = 3)
            val tags: List<String> = emptyList(),
        )
    """

    @Test
    fun generatesValidatorsAndWiresServerAndClient() {
        val files = render(
            api(
                "import demo.contract.dto.Profile",
                "@Range(min = 1, max = 9) id: Int, profile: Profile",
            ),
            mapOf("demo/contract/dto/Profile.kt" to profile),
        )
        val validator = files.getValue("contract/demo/contract/request/SaveValidator.kt")
        assertContains(validator, " * Class Name: SaveValidator\n * Description: ")
        assertContains(validator, "internal object SaveValidator : RequestValidator {")
        assertContains(validator, "val value0 = request.id")
        assertContains(
            validator,
            "if (value0.toLong() < 1L || value0.toLong() > 9L) violations.add(FieldViolation(\"id\", \"range\"))",
        )
        assertContains(validator, "val value1 = request.profile.username")
        assertContains(validator, "FieldViolation(\"profile.username\", \"not_blank\")")
        assertContains(validator, "value1.length < 1 || value1.length > 40")
        assertContains(validator, "FieldViolation(\"profile.username\", \"no_control_characters\")")
        assertContains(validator, "value1 != value1.trim()")
        assertContains(validator, "value2.size < 1 || value2.size > 3")
        assertFalse("reflect" in validator.lowercase())

        val procedures = files.getValue("contract/demo/contract/api/ProfilesProcedures.kt")
        assertContains(procedures, "import demo.contract.request.SaveValidator")
        assertContains(procedures, "RpcMethodPolicy(validator = SaveValidator)")

        val proxy = files.getValue("client/demo/proxy/RemoteProfiles.kt")
        assertContains(proxy, "val _request = Save(id, profile)")
        assertContains(proxy, "val _violations = _saveMethod.policy.validator?.validate(_request).orEmpty()")
        assertContains(proxy, "if (_violations.isNotEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST, _violations)")
        assertContains(proxy, "return this.rpc.call(_saveMethod, _request)")

        val repeated = render(
            api(
                "import demo.contract.dto.Profile",
                "@Range(min = 1, max = 9) id: Int, profile: Profile",
            ),
            mapOf("demo/contract/dto/Profile.kt" to profile),
        )
        assertEquals(files, repeated)
    }

    @Test
    fun guardsNullableValuesAndStopsAtRecursiveTypes() {
        val node = """
            package demo.contract.dto
            import io.kotandem.contract.validation.Length
            import io.kotandem.contract.validation.NotBlank
            import io.kotandem.contract.validation.Size
            import kotlin.time.Duration

            data class Node(
                @Length(max = 10)
                val label: String?,
                val next: Node?,
                @Size(min = 1, max = 5)
                val children: Set<Node>?,
                val details: Details?,
                val ttl: Duration? = null,
            )

            data class Details(@NotBlank val city: String)
        """
        val files = render(
            api(
                "import demo.contract.dto.Node",
                "@Length(max = 12) note: String?, node: Node?",
            ),
            mapOf("demo/contract/dto/Node.kt" to node),
        )
        val validator = files.getValue("contract/demo/contract/request/SaveValidator.kt")
        assertContains(validator, "val value0 = request.note")
        assertContains(validator, "if (value0 != null) {")
        assertContains(validator, "if (value0.length > 12)")
        assertContains(validator, "val value1 = request.node?.label")
        assertContains(validator, "if (value1.length > 10)")
        assertContains(validator, "val value2 = request.node?.children")
        assertContains(validator, "value2.size < 1 || value2.size > 5")
        assertContains(validator, "val value3 = request.node?.details?.city")
        assertContains(validator, "FieldViolation(\"node.details.city\", \"not_blank\")")
        assertFalse("request.node?.next" in validator)
        assertFalse("ttl" in validator)
    }

    @Test
    fun skipsValidationOnlyWrappersWhenNoRuleRemains() {
        val files = render(api(params = "@Length credential: String"))
        assertFalse(files.keys.any { it.endsWith("Validator.kt") })
        assertFalse("validator = " in files.getValue("contract/demo/contract/api/ProfilesProcedures.kt"))
        assertFalse("RpcFailure" in files.getValue("client/demo/proxy/RemoteProfiles.kt"))
    }

    @Test
    fun rejectsInvalidAnnotationArgumentsAndTypes() {
        for ((params, reason) in listOf(
            "@NotBlank value: Int" to "@NotBlank is not supported",
            "@Range(min = 1, max = 2) value: String" to "@Range is not supported",
            "@Length(min = 5, max = 2) value: String" to "min must not exceed max",
            "@Length(min = -1) value: String" to "min must be non-negative",
            "@Length(min = 2147483648) value: String" to "outside Int range",
            "@Size(min = 3, max = 1) value: List<String>" to "min must not exceed max",
            "@Size(min = 1) value: String" to "@Size is not supported",
            "@Matches(pattern = \"[\") value: String" to "invalid @Matches pattern",
            "@Matches(pattern = 7) value: String" to "string literal",
            "@Length(foo = 1) value: String" to "unknown annotation argument",
            "@Length value: String" to "",
            "@Trimmed value: List<String>" to "@Trimmed is not supported",
        )) {
            if (reason.isEmpty()) {
                assertFalse(render(api(params = params)).keys.any { it.endsWith("Validator.kt") })
                continue
            }
            val failure = assertFailsWith<IllegalArgumentException> { render(api(params = params)) }
            assertContains(failure.message.orEmpty(), reason)
        }
    }

    @Test
    fun rejectsInvalidDtoAnnotationsDuringTypeScanning() {
        for ((rule, reason) in listOf(
            "@Length(min = 5, max = 2)" to "min must not exceed max",
            "@Length(min = -1)" to "min must be non-negative",
            "@Size(min = 4, max = 2)" to "min must not exceed max",
            "@Range(min = 4, max = 2)" to "min must not exceed max",
            "@Matches(pattern = \"(\")" to "invalid @Matches pattern",
            "@Matches(pattern = 2)" to "string literal",
            "@Length(unknown = 1)" to "unknown annotation argument",
        )) {
            val source = """
                package demo.contract.dto
                import io.kotandem.contract.validation.Length
                import io.kotandem.contract.validation.Matches
                import io.kotandem.contract.validation.Range
                import io.kotandem.contract.validation.Size
                import io.kotandem.contract.validation.NotBlank
                import io.kotandem.contract.validation.Trimmed
                import io.kotandem.contract.validation.NoControlCharacters

                data class Broken(
                    $rule
                    val value: String,
                )
            """
            val root = tempRoot(mapOf("demo/contract/dto/Broken.kt" to source))
            try {
                val failure = assertFailsWith<IllegalArgumentException> { parseValidationTypes(root) }
                assertContains(failure.message.orEmpty(), reason)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun rejectsValidationAnnotationOnNonStringDtoType() {
        val source = """
            package demo.contract.dto
            import io.kotandem.contract.validation.NotBlank

            data class Broken(@NotBlank val count: Int)
        """
        val failure = assertFailsWith<IllegalArgumentException> {
            render(api("import demo.contract.dto.Broken", "request: Broken"), mapOf("demo/contract/dto/Broken.kt" to source))
        }
        assertContains(failure.message.orEmpty(), "@NotBlank is not supported")
    }

    @Test
    fun commandLineAcceptsContractSourcesWithoutBreakingPositionalArguments() {
        val root = Files.createTempDirectory("kotandem-cli-validation").toFile()
        try {
            val source = File(root, "Profiles.kt")
            source.writeText(
                api("import demo.contract.dto.Profile", "profile: Profile").trimIndent() + "\n",
            )
            val contractRoot = File(root, "contract").apply { mkdirs() }
            val dto = File(contractRoot, "demo/contract/dto/Profile.kt")
            dto.parentFile.mkdirs()
            dto.writeText(profile)
            val output = File(root, "generated")
            main(
                arrayOf(
                    "--contract-sources", contractRoot.path,
                    source.path, apiName, "demo.proxy", "demo.binding", output.path,
                ),
            )
            val validator = File(output, "contract/demo/contract/request/SaveValidator.kt")
            assertTrue(validator.isFile)
            assertContains(validator.readText(), "FieldViolation(\"profile.username\", \"not_blank\")")

            val untouched = File(root, "legacy")
            main(arrayOf(source.path, apiName, "demo.proxy", "demo.binding", untouched.path))
            val legacy = File(untouched, "contract/demo/contract/request/SaveValidator.kt")
            assertFalse(legacy.isFile)
            assertFalse("validator = " in File(untouched, "contract/demo/contract/api/ProfilesProcedures.kt").readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
