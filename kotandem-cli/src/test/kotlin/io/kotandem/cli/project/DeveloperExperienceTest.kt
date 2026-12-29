package io.kotandem.cli.project

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: DeveloperExperienceTest
 * Description: 验证极速 JVM 开发循环、契约基线一键同步命令、自动发现工程兼容与仓储接线全栈切片。
 */
class DeveloperExperienceTest {
    @Test
    fun devFastModeDefaultsToJvmTestWithConfigurationCache() {
        val command = parseCommand(arrayOf("dev", "--fast", "--once")) as DevCommand
        assertTrue(command.fast)
        assertTrue(command.once)
        assertEquals("jvm", command.target)
        assertEquals("jvmTest", command.task)

        assertFailsWith<CliUsageException> {
            parseCommand(arrayOf("dev", "--fast", "--target", "macosArm64"))
        }

        val root = Files.createTempDirectory("kotandem-dev-fast")
        try {
            val wrapper = root.resolve("gradlew")
            Files.writeString(wrapper, "#!/usr/bin/env sh\n")
            wrapper.toFile().setExecutable(true)

            val args = buildDevGradleArguments(root, command, windows = false)
            assertTrue("--configuration-cache" in args)
            assertTrue("-PkoTarget=jvm" in args)
            assertTrue("jvmTest" in args)
            assertFalse("--continuous" in args)

            val continuous = buildDevGradleArguments(
                root,
                parseCommand(arrayOf("dev", "--fast")) as DevCommand,
                windows = false,
            )
            assertTrue("--continuous" in continuous)
            assertTrue("-PkoTarget=jvm" in continuous)

            val runServer = parseCommand(arrayOf("dev", "--run")) as DevCommand
            assertTrue(runServer.run)
            assertTrue(runServer.once)
            assertEquals("jvm", runServer.target)
            assertEquals(":server:runJvm", runServer.task)
            val runArgs = buildDevGradleArguments(root, runServer, windows = false)
            assertFalse("--continuous" in runArgs)
            assertTrue("-PkoTarget=jvm" in runArgs)
            assertEquals(":server:runJvm", runArgs.last())
            assertFailsWith<CliUsageException> { parseCommand(arrayOf("dev", "--fast", "--run")) }
            assertFailsWith<CliUsageException> { parseCommand(arrayOf("dev", "--run", "--target", "linuxX64")) }
            assertFailsWith<CliUsageException> { parseCommand(arrayOf("dev", "--watch")) }
            assertFailsWith<CliUsageException> { parseCommand(arrayOf("dev", "--run", "--watch", "--once")) }

            val watchRun = parseCommand(arrayOf("dev", "--run", "--watch")) as DevCommand
            assertTrue(watchRun.run && watchRun.watch)
            val compileArgs = buildJvmCompileArguments(root, watchRun.task, windows = false)
            assertTrue("-PkoTarget=jvm" in compileArgs)
            assertEquals(":server:jvmMainClasses", compileArgs.last())
            val directCompileArgs = buildJvmCompileArguments(root, watchRun.task, windows = false, directLaunch = true)
            assertEquals(":server:prepareJvmDev", directCompileArgs.last())
            val descriptor = root.resolve("jvm-dev.txt")
            Files.writeString(descriptor, "dev.example.MainKt\n/a.jar:/b.jar\n")
            val directLaunch = resolveServerLaunchArguments(descriptor, listOf("fallback"), windows = false)
            assertEquals("-cp", directLaunch[1])
            assertEquals("/a.jar:/b.jar", directLaunch[2])
            assertEquals("dev.example.MainKt", directLaunch[3])
            assertFalse(requiresJvmRecompile(listOf("config/application.yaml")))
            assertTrue(requiresJvmRecompile(listOf("config/application.yaml", "server/src/A.kt")))
            assertTrue(isWatchableRelativePath("server/src/commonMain/kotlin/App.kt"))
            assertFalse(isWatchableRelativePath("server/build/generated/App.kt"))
            assertFalse(isWatchableRelativePath("config/.tmp.yaml"))
            assertEquals(
                listOf("server/src/A.kt"),
                diffWatchedFiles(mapOf("server/src/A.kt" to "10:1"), mapOf("server/src/A.kt" to "12:2")),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun modularFullstackInitUsesAutoDiscoveryAndJvmDevServer() {
        val tempRoot = Files.createTempDirectory("kotandem-init-dx")
        try {
            val spec = resolveProjectSpec(
                InitCommand(
                    target = tempRoot.resolve("dx-app"),
                    packageName = "dev.example.dx",
                    preset = ProjectPreset.FULLSTACK,
                ),
            )
            val plan = planProject(spec, sdkHome = null)
            val files = plan.files.associate { it.relativePath to it.bytes.decodeToString() }
            val mainSource = files.getValue("server/src/commonMain/kotlin/dev/example/dx/server/bootstrap/Main.kt")
            assertTrue("HealthPlugin" in mainSource)
            assertTrue("LiveSyncPlugin" in mainSource)
            assertTrue("observeLiveHello" in files.getValue("client/src/commonMain/kotlin/dev/example/dx/client/sdk/GreetingClient.kt"))
            assertTrue("application(" in files.getValue("build.gradle.kts"))
            assertTrue("tasks.register(\"prepareJvmDev\")" in files.getValue("server/build.gradle.kts"))
            assertTrue("tasks.register<JavaExec>(\"runJvm\")" in files.getValue("server/build.gradle.kts"))
            assertTrue("run)" in files.getValue("build.sh"))
            assertTrue("expect fun openConfiguredDatabase" in files.getValue("server/src/commonMain/kotlin/dev/example/dx/server/bootstrap/DatabaseBootstrap.kt"))
            assertTrue("jdbcDatabase(" in files.getValue("server/src/jvmMain/kotlin/dev/example/dx/server/bootstrap/DatabaseBootstrap.kt"))
            assertTrue("SqliteDialect" in files.getValue("server/src/jvmMain/kotlin/dev/example/dx/server/bootstrap/DatabaseBootstrap.kt"))
            assertTrue("actual fun openConfiguredDatabase" in files.getValue("server/src/nativeMain/kotlin/dev/example/dx/server/bootstrap/DatabaseBootstrap.kt"))

            val pgPlan = planProject(
                resolveProjectSpec(
                    InitCommand(
                        target = tempRoot.resolve("pg-app"),
                        packageName = "dev.example.pg",
                        preset = ProjectPreset.BACKEND,
                        database = DatabaseKind.POSTGRES,
                    ),
                ),
                sdkHome = null,
            ).files.associate { it.relativePath to it.bytes.decodeToString() }
            assertTrue("PostgresDialect" in pgPlan.getValue("server/src/jvmMain/kotlin/dev/example/pg/server/bootstrap/DatabaseBootstrap.kt"))
            assertTrue("jdbc:postgresql://" in pgPlan.getValue("server/src/jvmMain/kotlin/dev/example/pg/server/bootstrap/DatabaseBootstrap.kt"))

            val mysqlPlan = planProject(
                resolveProjectSpec(
                    InitCommand(
                        target = tempRoot.resolve("mysql-app"),
                        packageName = "dev.example.mysql",
                        preset = ProjectPreset.BACKEND,
                        database = DatabaseKind.MYSQL,
                    ),
                ),
                sdkHome = null,
            ).files.associate { it.relativePath to it.bytes.decodeToString() }
            assertTrue("MySqlDialect" in mysqlPlan.getValue("server/src/jvmMain/kotlin/dev/example/mysql/server/bootstrap/DatabaseBootstrap.kt"))
            assertTrue("jdbc:mysql://" in mysqlPlan.getValue("server/src/jvmMain/kotlin/dev/example/mysql/server/bootstrap/DatabaseBootstrap.kt"))
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun generatedTypeScriptAndSwiftSdksExposeTypedBusinessErrorHelpers() {
        val tempRoot = Files.createTempDirectory("kotandem-sdk-errors")
        try {
            val contract = tempRoot.resolve("contract.json")
            Files.writeString(
                contract,
                """
                {
                  "format": "kotandem-contract-manifest",
                  "version": 1,
                  "apis": [
                    {
                      "api": "dev.example.BillingApi",
                      "methods": [
                        {
                          "method": "charge",
                          "route": "v1.billing.charge",
                          "streaming": false,
                          "anonymous": false,
                          "readOnly": false,
                          "idempotent": false,
                          "roles": [],
                          "permissions": [],
                          "parameters": [
                            {
                              "name": "amount",
                              "type": { "name": "kotlin.Long", "nullable": false, "arguments": [] },
                              "constraints": []
                            }
                          ],
                          "returns": { "name": "kotlin.String", "nullable": false, "arguments": [] },
                          "errorCodes": ["account_frozen", "insufficient_balance"]
                        }
                      ]
                    }
                  ],
                  "types": []
                }
                """.trimIndent(),
            )
            assertEquals(0, runSdk(tempRoot, SdkCommand(language = "typescript", out = "ts", contract = "contract.json")))
            assertEquals(0, runSdk(tempRoot, SdkCommand(language = "swift", out = "swift", contract = "contract.json")))

            val ts = Files.readString(tempRoot.resolve("ts/kotandem-client.ts"))
            assertTrue("export type KotandemFrameworkErrorCode =" in ts)
            assertTrue("\"payload_too_large\"" in ts)
            assertTrue("\"service_unavailable\"" in ts)
            assertTrue("\"slow_consumer\"" in ts)
            assertTrue("export const KotandemBusinessErrorCodes = {" in ts)
            assertTrue("ACCOUNT_FROZEN: \"account_frozen\"" in ts)
            assertTrue("INSUFFICIENT_BALANCE: \"insufficient_balance\"" in ts)
            assertTrue("export type KotandemBusinessErrorCode =" in ts)
            assertTrue("export type KotandemErrorCode = KotandemFrameworkErrorCode | KotandemBusinessErrorCode;" in ts)
            assertTrue("get isBusinessError(): boolean" in ts)
            assertTrue("isCode(expected: KotandemErrorCode | (string & {})): boolean" in ts)
            assertTrue("export function isKotandemError(error: unknown, code?: KotandemErrorCode | (string & {})): error is KotandemHttpError" in ts)

            val swift = Files.readString(tempRoot.resolve("swift/KotandemClient.swift"))
            assertTrue("public enum KotandemErrorCode: String, CaseIterable, Sendable" in swift)
            assertTrue("case payloadTooLarge = \"payload_too_large\"" in swift)
            assertTrue("case serviceUnavailable = \"service_unavailable\"" in swift)
            assertTrue("case slowConsumer = \"slow_consumer\"" in swift)
            assertTrue("public enum KotandemBusinessErrorCode: String, CaseIterable, Sendable" in swift)
            assertTrue("case accountFrozen = \"account_frozen\"" in swift)
            assertTrue("case insufficientBalance = \"insufficient_balance\"" in swift)
            assertTrue("public var businessErrorCode: KotandemBusinessErrorCode?" in swift)
            assertTrue("public func matches(_ expected: KotandemBusinessErrorCode) -> Bool" in swift)
            assertTrue("public var isBusinessError: Bool { KotandemErrorCode(rawValue: code) == nil }" in swift)
            assertTrue("public func matches(_ expected: KotandemErrorCode) -> Bool" in swift)
            assertTrue("public func matches(_ expected: String) -> Bool" in swift)

            // 验证 dev watch 交互快捷键与端点摘要格式。
            assertEquals(WatchAction.RESTART, parseWatchAction("r"))
            assertEquals(WatchAction.ENDPOINTS, parseWatchAction("endpoints"))
            assertEquals(WatchAction.QUIT, parseWatchAction("Q"))
            assertEquals(WatchAction.HELP, parseWatchAction("?"))
            assertEquals(null, parseWatchAction("noop"))

            Files.createDirectories(tempRoot.resolve("config"))
            Files.writeString(
                tempRoot.resolve("config/application.yaml"),
                "kotandem:\n  server:\n    host: 0.0.0.0\n    port: 9090\n",
            )
            Files.createDirectories(tempRoot.resolve("contract"))
            Files.copy(contract, tempRoot.resolve("contract/contract.json"))
            assertEquals("http://127.0.0.1:9090", resolveDevServerBaseUrl(tempRoot, emptyMap()))
            val summary = formatDevEndpointSummary(tempRoot, emptyMap()).joinToString("\n")
            assertTrue("http://127.0.0.1:9090" in summary)
            assertTrue("POST /rpc/v1.billing.charge [errors: account_frozen, insufficient_balance]" in summary)

            // 验证 kotandem generate plugin 生成外部能力插件骨架与测试。
            assertEquals(PluginCommand("stripe"), parseCommand(arrayOf("generate", "plugin", "stripe")))
            val pluginProject = KoTandemProject(
                root = tempRoot,
                appPackage = "dev.example.shop",
                modules = listOf("contract", "client", "server"),
                contractModule = "contract",
                clientModule = "client",
                serverModule = "server",
                sdk = null,
            )
            val pluginPlan = planPlugin(pluginProject, "stripe")
            val pluginFiles = pluginPlan.files.associate { it.relativePath to it.content }
            val pluginSource = pluginFiles.getValue("server/src/commonMain/kotlin/dev/example/shop/server/plugin/StripePlugin.kt")
            assertTrue("externalServicePlugin(" in pluginSource)
            assertTrue("\"stripe.endpoint\" to \"STRIPE_ENDPOINT\"" in pluginSource)
            assertTrue("val stripeClientKey: ModuleKey<StripeClient>" in pluginSource)
            val pluginTestSource = pluginFiles.getValue("server/src/commonTest/kotlin/dev/example/shop/server/plugin/StripePluginTest.kt")
            assertTrue("pluginFields(StripePlugin)" in pluginTestSource)
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun contractCheckAndUpdateCommandsTargetFastJvmGradleTasks() {
        val check = parseCommand(arrayOf("contract", "check")) as ContractSyncCommand
        assertFalse(check.update)
        val update = parseCommand(arrayOf("contract", "update")) as ContractSyncCommand
        assertTrue(update.update)
        val syncAlias = parseCommand(arrayOf("contract", "sync")) as ContractSyncCommand
        assertTrue(syncAlias.update)
        assertFailsWith<CliUsageException> { parseCommand(arrayOf("contract", "unknown")) }

        val root = Files.createTempDirectory("kotandem-contract-sync")
        try {
            val wrapper = root.resolve("gradlew")
            Files.writeString(wrapper, "#!/usr/bin/env sh\n")
            wrapper.toFile().setExecutable(true)

            val project = KoTandemProject(
                root = root,
                appPackage = "dev.example.shop",
                modules = listOf("user-contract", "client", "server"),
                contractModule = "user-contract",
                clientModule = "client",
                serverModule = "server",
                sdk = null,
            )
            val checkArgs = buildContractSyncArguments(project, check, windows = false)
            assertTrue("-PkoTarget=jvm" in checkArgs)
            assertTrue("--configuration-cache" in checkArgs)
            assertEquals("checkUserContractCompatibility", checkArgs.last())

            val updateArgs = buildContractSyncArguments(project, update, windows = false)
            assertEquals("syncUserContractBaseline", updateArgs.last())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun fullFeatureWiresRepositoryServiceAndSkipsManualRpcWhenAutoDiscoveryEnabled() {
        val tempRoot = Files.createTempDirectory("kotandem-full-dx")
        try {
            val spec = resolveProjectSpec(
                InitCommand(
                    target = tempRoot.resolve("demo-shop"),
                    packageName = "dev.example.shop",
                    preset = ProjectPreset.FULLSTACK,
                ),
            )
            val projectDir = tempRoot.resolve("demo-shop")
            val initPlan = planProject(spec, sdkHome = null)
            for (entry in initPlan.files) {
                val target = projectDir.resolve(entry.relativePath)
                Files.createDirectories(target.parent)
                Files.write(target, entry.bytes)
            }
            val buildScript = Files.readString(projectDir.resolve("build.sh"))
            assertTrue("fast)" in buildScript)
            assertTrue("sync-contract)" in buildScript)
            assertTrue(":server:jvmTest :client:jvmTest" in buildScript)

            val project = KoTandemProject(
                root = projectDir,
                appPackage = "dev.example.shop",
                modules = moduleDirectories(projectDir),
                contractModule = "contract",
                clientModule = "client",
                serverModule = "server",
                sdk = null,
                sdkMode = SdkMode.LOCAL,
                clientKind = ClientKind.KMP_SHARED,
                offline = true,
                androidApp = true,
                iosApp = true,
            )
            val fullPlan = planFullFeature(project, "product")
            applyPlan(projectDir, fullPlan)
            val serviceSource = Files.readString(
                projectDir.resolve("server/src/commonMain/kotlin/dev/example/shop/server/service/ProductService.kt"),
            )
            assertTrue("ProductRepository" in serviceSource)
            assertTrue("saveProduct" in serviceSource)
            assertTrue("deleteProduct" in serviceSource)
            assertFalse("ponytail:" in serviceSource)

            val serviceTestSource = Files.readString(
                projectDir.resolve("server/src/commonTest/kotlin/dev/example/shop/server/service/ProductServiceTest.kt"),
            )
            assertTrue("service.saveProduct" in serviceTestSource)
            assertTrue("service.deleteProduct" in serviceTestSource)
            assertTrue("RpcError.INVALID_REQUEST" in serviceTestSource)
            val dtoSource = Files.readString(
                projectDir.resolve("contract/src/commonMain/kotlin/dev/example/shop/contract/dto/ProductDto.kt"),
            )
            assertTrue(": Validatable" in dtoSource)
            val clientSource = Files.readString(
                projectDir.resolve("client/src/commonMain/kotlin/dev/example/shop/client/sdk/ProductClient.kt"),
            )
            assertTrue("offlineJsonCodec(ProductDto.serializer())" in clientSource)
            assertTrue("observeLiveProduct" in clientSource)

            // 切换到约定式 application(...) 后，generate feature 不应再重复写入手工 rpc(...) 块。
            val rootBuild = projectDir.resolve("build.gradle.kts")
            Files.writeString(
                rootBuild,
                """
                kotandem {
                    application(
                        packageName = "dev.example.shop",
                        contract = project(":contract"),
                        client = project(":client"),
                        server = findProject(":server"),
                    ) {
                        assembly {
                            bind("greeting", "dev.example.shop.server.service.GreetingService", "dev.example.shop.server.service.GreetingService")
                        }
                    }
                }
                """.trimIndent() + "\n",
            )
            val autoPlan = planFeature(project, "order")
            applyPlan(projectDir, autoPlan)
            val updatedBuild = Files.readString(rootBuild)
            assertFalse("OrderApi" in updatedBuild)
            assertTrue("OrderService" in updatedBuild)
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
