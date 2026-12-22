package io.kotandem.gradle.plugin.generation

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.gradle.api.tasks.JavaExec
import org.gradle.testfixtures.ProjectBuilder

/**
 * Project Name: KoTandem
 * Class Name: KoTandemPluginTest
 * Description: 验证兼容性与映射 DSL 注册外置 codegen 任务、固定输入输出和 jvmTest 自动挂接。
 */
class KoTandemPluginTest {
    @Test
    fun compatibilityRegistersTasksWithoutLoadingContractClasses() {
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
            assertTrue(generate is JavaExec)
            assertTrue(check is JavaExec)
            assertEquals("io.kotandem.codegen.generator.MainKt", generate.mainClass.get())
            assertEquals("io.kotandem.codegen.generator.MainKt", check.mainClass.get())
            assertTrue(generate.argumentProviders.isNotEmpty())
            assertEquals(
                File(contractDirectory, "build/reports/contract-manifest.json"),
                generate.outputs.files.singleFile,
            )
            assertTrue(check.inputs.files.files.any { it == File(contractDirectory, "contract.json") })
            val dependencies = check.taskDependencies.getDependencies(check).map { it.name }
            assertTrue("generateContractManifest" in dependencies)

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
            assertTrue(task is JavaExec)
            assertEquals("kotandem", task.group)
            assertEquals("io.kotandem.codegen.generator.MainKt", task.mainClass.get())
            assertEquals("--mappers", task.args[0])
            assertEquals("demo.mapping", task.args[1])
            assertEquals(4, task.args.size)
            assertTrue(task.args[2].replace('\\', '/').endsWith("server/build/generated/kotandem/mappers"))
            assertTrue(task.args[3].replace('\\', '/').endsWith("server/src/commonMain/kotlin"))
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
            assertTrue(task is JavaExec)
            assertEquals("kotandem", task.group)
            assertEquals("io.kotandem.codegen.generator.MainKt", task.mainClass.get())
            assertEquals("--declaratives", task.args[0])
            assertEquals("demo.usecase", task.args[1])
            assertEquals(4, task.args.size)
            assertTrue(task.args[2].replace('\\', '/').endsWith("service/src/commonMain/kotlin/demo/usecase"))
            assertTrue(task.args[3].replace('\\', '/').endsWith("service/build/generated/kotandem/declaratives"))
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
}
