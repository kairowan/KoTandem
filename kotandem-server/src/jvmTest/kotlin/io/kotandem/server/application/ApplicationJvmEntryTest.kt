package io.kotandem.server.application

import io.kotandem.core.lifecycle.ModuleKey
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ApplicationJvmEntryTest
 * Description: 验证 kotandemApplication 入口与 ServerDsl 在 JVM 开发态支持配置预检、模块装配与直接启动。
 */
class ApplicationJvmEntryTest {
    @Test
    fun checkConfigAndStartWorkOnJvm() {
        val temp = Files.createTempFile("kotandem-jvm-app", ".yaml")
        val originalOut = System.out
        try {
            Files.writeString(
                temp,
                """
                kotandem:
                  server:
                    host: 127.0.0.1
                    port: 18080
                """.trimIndent() + "\n",
            )
            val greetingKey = ModuleKey<String>("greeting")
            val buffer = ByteArrayOutputStream()
            System.setOut(PrintStream(buffer, true, Charsets.UTF_8))
            kotandemApplication(arrayOf("--config", temp.toString(), "--check-config")) {
                server { port = 18081 }
                install { provide(greetingKey) { "hello-jvm" } }
                start { error("check-config must not launch server") }
            }
            val output = buffer.toString(Charsets.UTF_8)
            assertTrue(""""event":"config.valid"""" in output)
            assertTrue(""""port":18081""" in output)
            assertTrue(""""greeting"""" in output)

            var resolved = ""
            kotandemApplication(arrayOf("--config", temp.toString())) {
                install { provide(greetingKey) { "hello-jvm" } }
                start { resolved = this[greetingKey] }
            }
            assertEquals("hello-jvm", resolved)
        } finally {
            System.setOut(originalOut)
            Files.deleteIfExists(temp)
        }
    }
}
