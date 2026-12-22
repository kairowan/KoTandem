package io.kotandem.codegen.generator

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: AssemblyTest
 * Description: 验证静态装配的依赖顺序、工厂替换约束、失败诊断和增量清理。
 */
class AssemblyTest {
    private val input = listOf("input", "config", "demo.Config", "config", "", "", "0")
    private val store = listOf("bind", "db", "demo.Store", "database", "demo.open", "demo.close", "1", "config")
    private val app = listOf("bind", "app", "demo.App", "app", "demo.App", "", "2", "db", "config")

    @Test
    fun sortsFactoriesAndLeavesInputsToTheCaller() {
        val result = renderAssembly("demo.boot", app + input + store)
        assertEquals(result, renderAssembly("demo.boot", input + store + app))
        assertFalse("provide(configKey" in result)
        assertContains(result, "provide(dbKey, configKey, close = { demo.close(it) }) { demo.open(this[configKey]) }")
        assertContains(result, "demo.App(this[dbKey], this[configKey])")
        assertTrue(result.indexOf("provide(dbKey") < result.indexOf("provide(appKey"))
    }

    @Test
    fun rejectsInvalidGraphsBeforeWriting() {
        fun rejects(fields: List<String>, reason: String) {
            val error = assertFailsWith<IllegalArgumentException> { renderAssembly("demo.boot", fields) }
            assertContains(error.message.orEmpty(), reason)
        }
        rejects(store, "Missing dependency: config")
        rejects(app + store.dropLast(1) + "app" + input, "app -> db -> app")
        rejects(input + input, "Duplicate module")
        rejects(input + store.map { if (it == "database") "config" else it }, "Duplicate module")
        rejects(input + store.map { if (it == "demo.open") "demo.open()" else it }, "Invalid factory")
    }

    @Test
    fun requiresExistingBindingWithSameTypeAndIdForOverrides() {
        val replacement = listOf("replace", "db", "demo.Store", "database", "demo.fake", "", "0")
        val result = renderAssembly("demo.boot", input + store + replacement)
        assertContains(result, "provide(dbKey) { demo.fake() }")
        assertFalse("demo.open" in result)
        for (bad in listOf("db", "demo.Store", "database")) {
            assertFailsWith<IllegalArgumentException> {
                renderAssembly("demo.boot", input + store + replacement.map { if (it == bad) it + "x" else it })
            }
        }
    }

    @Test
    fun retiresOnlyGeneratorOwnedFilesAfterSuccess() {
        val root = Files.createTempDirectory("assembly").toFile()
        try {
            val keep = root.resolve("GeneratedModules.kt").apply { writeText("// handwritten") }
            generateAssembly(listOf("demo.old", root.path) + input + store)
            val old = root.resolve("demo/old/GeneratedModules.kt")
            assertFailsWith<IllegalArgumentException> { generateAssembly(listOf("demo.next", root.path) + store) }
            assertTrue(old.exists())
            generateAssembly(listOf("demo.next", root.path) + input + store)
            assertFalse(old.exists())
            assertEquals("// handwritten", keep.readText())
            assertTrue(root.resolve("demo/next/GeneratedModules.kt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
