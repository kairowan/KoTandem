package io.kotandem.gradle.plugin.generation

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.gradle.testfixtures.ProjectBuilder

/**
 * Project Name: KoTandem
 * Class Name: KoTandemPluginTest
 * Description: 验证隔离 Worker 生成任务、兼容性基线同步、映射与约定式自动发现 DSL 的任务登记行为。
 */
class KoTandemPluginTest {
    @Test
    fun compatibilityRegistersWorkerTasksAndBaselineSyncWithoutLoadingContractClasses() {
        val directory = Files.createTempDirectory("kotandem-plugin").toFile()
        try {
            val root = ProjectBuilder.builder().withName("root").withProjectDir(directory).build()
            val contractDirectory = File(directory, "contract").apply { mkdirs() }
            val contract = ProjectBuilder.builder().withName("contract").withParent(root)
                .withProjectDir(contractDirectory).build()
            root.pluginManager.apply("io.kotandem")
            val extension = root.extensions.getByType(KoTandemExtension::class.java)
            extension.compatibility(contract)

            val generate = root.tasks.getByName("generateContractManifest")
            val check = root.tasks.getByName("checkContractCompatibility")
            val sync = root.tasks.getByName("syncContractBaseline")
            assertTrue(generate is KoTandemCodegenTask)
            assertTrue(check is KoTandemCodegenTask)
            assertTrue(sync is SyncContractBaselineTask)
            assertEquals("--contract-manifest", generate.arguments.get().first())
            assertEquals("--contract-check", check.arguments.get().first())
            assertEquals(
                File(contractDirectory, "build/reports/contract-manifest.json"),
                generate.outputs.files.singleFile,
            )
            assertTrue(check.inputs.files.files.any { it == File(contractDirectory, "contract.json") })
            val dependencies = check.taskDependencies.getDependencies(check).map { it.name }
            assertTrue("generateContractManifest" in dependencies)
            val syncDependencies = sync.taskDependencies.getDependencies(sync).map { it.name }
            assertTrue("generateContractManifest" in syncDependencies)
            assertEquals(File(contractDirectory, "contract.json"), sync.baseline.get().asFile)

            val jvmTest = contract.tasks.register("jvmTest").get()
            val testDependencies = jvmTest.taskDependencies.getDependencies(jvmTest).map { it.name }
            assertTrue("checkContractCompatibility" in testDependencies)

            assertFailsWith<IllegalArgumentException> {
                extension.compatibility(contract)
            }
            assertNotNull(root.tasks.findByName("generateContractManifest"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun mappersRegisterFixedTaskInputsOutputsAndArguments() {
        val directory = Files.createTempDirectory("kotandem-plugin-mappers").toFile()
        try {
            val root = ProjectBuilder.builder().withName("root").withProjectDir(directory).build()
            val serverDirectory = File(directory, "server").apply { mkdirs() }
            val mapper = File(serverDirectory, "src/commonMain/kotlin/demo/Mapper.kt")
            mapper.parentFile.mkdirs()
            mapper.writeText("package demo\n")
            val server = ProjectBuilder.builder().withName("server").withParent(root)
                .withProjectDir(serverDirectory).build()
            root.pluginManager.apply("io.kotandem")
            val extension = root.extensions.getByType(KoTandemExtension::class.java)
            extension.mappers(server, "demo.mapping")
            val task = root.tasks.getByName("generateServerMappers")
            assertTrue(task is KoTandemCodegenTask)
            assertEquals("kotandem", task.group)
            val args = task.arguments.get()
            assertEquals("--mappers", args[0])
            assertEquals("demo.mapping", args[1])
            assertEquals(4, args.size)
            assertTrue(args[2].replace('\\', '/').endsWith("server/build/generated/kotandem/mappers"))
            assertTrue(args[3].replace('\\', '/').endsWith("server/src/commonMain/kotlin"))
            assertTrue(task.inputs.files.files.any { it == mapper })
            assertEquals(
                File(serverDirectory, "build/generated/kotandem/mappers"),
                task.outputs.files.singleFile,
            )
            assertFailsWith<IllegalArgumentException> { extension.mappers(server, "demo.mapping") }
            assertFailsWith<IllegalArgumentException> {
                extension.mappers(server, "demo.mapping", listOf("src/commonMain/kotlin"))
            }
            assertFailsWith<IllegalArgumentException> {
                extension.mappers(
                    ProjectBuilder.builder().withName("other").withParent(root)
                        .withProjectDir(File(directory, "other").apply { mkdirs() }).build(),
                    "invalid",
                    listOf("src/commonMain/kotlin"),
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun manifestArgumentsReadApisLazilyInSortedOrder() {
        val directory = Files.createTempDirectory("kotandem-plugin-args").toFile()
        try {
            val root = ProjectBuilder.builder().withName("root").withProjectDir(directory).build()
            val provider = root.provider { listOf("demo.contract.api.Alpha", "demo.contract.api.Zeta") }
            val arguments = ContractManifestArguments("src/commonMain/kotlin", "build/manifest.json", provider)
            assertEquals(
                listOf(
                    "--contract-manifest",
                    "src/commonMain/kotlin",
                    "build/manifest.json",
                    "demo.contract.api.Alpha",
                    "demo.contract.api.Zeta",
                ),
                arguments.asArguments().toList(),
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun declarativesRegisterFixedTaskInputsOutputsAndArguments() {
        val directory = Files.createTempDirectory("kotandem-plugin-declaratives").toFile()
        try {
            val root = ProjectBuilder.builder().withName("root").withProjectDir(directory).build()
            val serviceDirectory = File(directory, "service").apply { mkdirs() }
            val source = File(serviceDirectory, "src/commonMain/kotlin/demo/usecase/Orders.kt")
            source.parentFile.mkdirs()
            source.writeText("package demo.usecase\n")
            val service = ProjectBuilder.builder().withName("service").withParent(root)
                .withProjectDir(serviceDirectory).build()
            root.pluginManager.apply("io.kotandem")
            val extension = root.extensions.getByType(KoTandemExtension::class.java)
            extension.declaratives(service, "demo.usecase")
            val task = root.tasks.getByName("generateServiceDeclaratives")
            assertTrue(task is KoTandemCodegenTask)
            assertEquals("kotandem", task.group)
            val args = task.arguments.get()
            assertEquals("--declaratives", args[0])
            assertEquals("demo.usecase", args[1])
            assertEquals(4, args.size)
            assertTrue(args[2].replace('\\', '/').endsWith("service/src/commonMain/kotlin/demo/usecase"))
            assertTrue(args[3].replace('\\', '/').endsWith("service/build/generated/kotandem/declaratives"))
            assertTrue(task.inputs.files.files.any { it == source })
            assertEquals(
                File(serviceDirectory, "build/generated/kotandem/declaratives"),
                task.outputs.files.singleFile,
            )
            assertFailsWith<IllegalArgumentException> { extension.declaratives(service, "invalid") }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun applicationAutoDiscoversContractsAndServerConventions() {
        val directory = Files.createTempDirectory("kotandem-plugin-app").toFile()
        try {
            val root = ProjectBuilder.builder().withName("root").withProjectDir(directory).build()
            val contractDir = File(directory, "contract").apply { mkdirs() }
            val clientDir = File(directory, "client").apply { mkdirs() }
            val serverDir = File(directory, "server").apply { mkdirs() }
            val contract = ProjectBuilder.builder().withName("contract").withParent(root).withProjectDir(contractDir).build()
            val client = ProjectBuilder.builder().withName("client").withParent(root).withProjectDir(clientDir).build()
            val server = ProjectBuilder.builder().withName("server").withParent(root).withProjectDir(serverDir).build()

            File(contractDir, "contract.json").writeText("{}\n")
            val apiDir = File(contractDir, "src/commonMain/kotlin/dev/example/shop/contract/api").apply { mkdirs() }
            File(apiDir, "ProductApi.kt").writeText(
                """
                package dev.example.shop.contract.api
                interface ProductApi {
                    @RpcMethod("v1.product.get")
                    suspend fun getProduct(id: String): String
                }
                """.trimIndent(),
            )
            File(apiDir, "OrderApi.kt").writeText(
                """
                package dev.example.shop.contract.api
                @Group("/orders")
                interface OrderApi {
                    @Get("/{id}")
                    suspend fun getOrder(@Path id: String): String
                }
                """.trimIndent(),
            )
            // 仅注释里出现注解的辅助接口不应被误登记。
            File(apiDir, "Helper.kt").writeText(
                """
                package dev.example.shop.contract.api
                // @RpcMethod("v1.fake")
                interface Helper
                """.trimIndent(),
            )
            val persistenceDir = File(serverDir, "src/commonMain/kotlin/dev/example/shop/server/persistence").apply { mkdirs() }
            File(persistenceDir, "ProductEntity.kt").writeText(
                "package dev.example.shop.server.persistence\n@Entity(\"products\")\ninternal class ProductEntity\n",
            )
            val migrationDir = File(serverDir, "sql").apply { mkdirs() }
            File(migrationDir, "001_init.sql").writeText("BEGIN;\nCOMMIT;\n")
            val sqlDir = File(serverDir, "src/commonMain/sql/products").apply { mkdirs() }
            File(sqlDir, "findAll.sql").writeText("SELECT id FROM products;\n")
            val serviceDir = File(serverDir, "src/commonMain/kotlin/dev/example/shop/server/service").apply { mkdirs() }
            File(serviceDir, "ProductService.kt").writeText(
                "package dev.example.shop.server.service\ninternal interface ProductService { @Cacheable(name = \"p\", key = \"id\", ttlSeconds = 60) suspend fun get(id: String): String }\n",
            )

            root.pluginManager.apply("io.kotandem")
            val extension = root.extensions.getByType(KoTandemExtension::class.java)
            extension.application(
                packageName = "dev.example.shop",
                contract = contract,
                client = client,
                server = server,
            ) {
                assembly {
                    bind("product", "dev.example.shop.server.service.ProductService", "dev.example.shop.server.service.ProductService")
                }
            }

            val registered = extension.registeredApis(contract).keys
            assertEquals(
                setOf(
                    "dev.example.shop.contract.api.OrderApi",
                    "dev.example.shop.contract.api.ProductApi",
                ),
                registered,
            )
            assertNotNull(root.tasks.findByName("generateRpc.dev.example.shop.contract.api.ProductApi"))
            assertNotNull(root.tasks.findByName("generateRpc.dev.example.shop.contract.api.OrderApi"))
            assertNotNull(root.tasks.findByName("checkContractCompatibility"))
            assertNotNull(root.tasks.findByName("syncContractBaseline"))
            assertNotNull(root.tasks.findByName("generateServerRepositories"))
            assertNotNull(root.tasks.findByName("generateServerMigrations"))
            assertNotNull(root.tasks.findByName("generateServerSql"))
            assertNotNull(root.tasks.findByName("generateServerDeclaratives"))
            assertNotNull(root.tasks.findByName("generateServerAssembly"))
            assertFalse(root.tasks.findByName("generateServerMappers") != null)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun resolvesRelativeCodegenPathsWithoutMutatingLogicalFlags() {
        val base = File("/tmp/kotandem-workspace")
        val rpc = resolveCodegenArguments(
            base,
            listOf("--contract-sources", "contract/src", "contract/src/Api.kt", "demo.Api", "demo.p", "demo.b", "build/out", "v1.pub"),
        )
        assertEquals("--contract-sources", rpc[0])
        assertEquals(File(base, "contract/src").path, rpc[1])
        assertEquals(File(base, "contract/src/Api.kt").path, rpc[2])
        assertEquals("demo.Api", rpc[3])
        assertEquals(File(base, "build/out").path, rpc[6])
        assertEquals("v1.pub", rpc[7])

        val repo = resolveCodegenArguments(
            base,
            listOf("--repositories", "demo.persistence", "server/src", "server/build/out"),
        )
        assertEquals("demo.persistence", repo[1])
        assertEquals(File(base, "server/src").path, repo[2])
        assertEquals(File(base, "server/build/out").path, repo[3])
    }
}
