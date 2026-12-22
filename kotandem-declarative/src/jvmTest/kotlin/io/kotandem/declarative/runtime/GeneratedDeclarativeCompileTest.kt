package io.kotandem.declarative.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/**
 * Project Name: KoTandem
 * Class Name: GeneratedDeclarativeCompileTest
 * Description: 在真实运行期类路径上编译当前生成器产出的声明式包装类，发现签名与导入漂移。
 */
class GeneratedDeclarativeCompileTest {
    @Test
    fun compilesGeneratedWrapperAgainstRuntimeApis() {
        val directory = Files.createTempDirectory("kotandem-declarative-compile").toFile()
        try {
            val sources = File(directory, "src").apply { mkdirs() }
            File(sources, "UserDto.kt").writeText(
                "package demo.dto\n\nclass UserDto(val id: String, val username: String)\n",
            )
            val serviceDir = File(directory, "service").apply { mkdirs() }
            File(serviceDir, "UserService.kt").writeText(serviceSource)
            val output = File(directory, "generated")
            val entry = Class.forName("io.kotandem.codegen.generator.MainKt")
            entry.getMethod("main", Array<String>::class.java).invoke(
                null,
                arrayOf("--declaratives", "demo.service", serviceDir.path, output.path),
            )
            val inputs = listOf(
                File(sources, "UserDto.kt"),
                File(serviceDir, "UserService.kt"),
                File(output, "GeneratedDeclaratives.kt"),
                File(output, "GeneratedSchedules.kt"),
            )
            val log = ByteArrayOutputStream()
            val arguments = listOf(
                "-no-stdlib",
                "-no-reflect",
                "-classpath",
                System.getProperty("java.class.path"),
                "-d",
                File(directory, "classes").path,
            ) + inputs.map { it.path }
            val exit = K2JVMCompiler().exec(PrintStream(log), *arguments.toTypedArray())
            assertEquals(ExitCode.OK, exit, log.toString())
        } finally {
            directory.deleteRecursively()
        }
    }

    private val serviceSource = """
        package demo.service

        import demo.dto.UserDto
        import io.kotandem.contract.authorization.RequirePermission
        import io.kotandem.contract.declarative.Audit
        import io.kotandem.contract.declarative.CacheEvict
        import io.kotandem.contract.declarative.Cacheable
        import io.kotandem.contract.declarative.RateLimit
        import io.kotandem.contract.declarative.RateLimitScope
        import io.kotandem.contract.declarative.Scheduled
        import io.kotandem.data.annotation.Transactional
        import io.kotandem.data.transaction.Isolation
        import io.kotandem.data.transaction.Propagation

        interface UserService {
            @Cacheable(name = "profile", key = "{id}", ttlSeconds = 30)
            @RateLimit(requests = 5, periodSeconds = 60, scope = RateLimitScope.USER)
            @Audit(action = "user.profile", resource = "user")
            suspend fun profile(id: String): UserDto

            @RequirePermission("users:write")
            @Transactional(propagation = Propagation.REQUIRES_NEW, timeoutMillis = 1_000L)
            @CacheEvict(name = "profile", key = "{id}")
            suspend fun rename(id: String, name: String): UserDto

            @RequirePermission("users:write")
            @Transactional(isolation = Isolation.SERIALIZABLE)
            @CacheEvict(name = "profile", key = "{id}")
            @Audit(action = "user.rename", resource = "user")
            suspend fun renameWithAudit(id: String, name: String): UserDto

            @Cacheable(name = "avatar", key = "{id}", ttlSeconds = 5)
            suspend fun avatar(id: String): String?

            @Scheduled(cron = "0 0 3 * * *", jobId = "user-service.refresh")
            suspend fun refresh(): Unit

            suspend fun ping(): String
        }

        internal class Maintenance {
            @Scheduled(cron = "0 */10 * * * *")
            suspend fun cleanup() {
            }
        }
    """.trimIndent() + "\n"
}
