package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Path
import kotlin.system.exitProcess

/** CLI 入口：解析参数、执行命令，并把可预期失败映射为稳定退出码。 */
fun main(args: Array<String>) {
    val code = runCli(args)
    if (code != 0) exitProcess(code)
}

private fun runCli(args: Array<String>): Int {
    val command = try {
        parseCommand(args)
    } catch (error: CliUsageException) {
        return report(error, 2)
    } catch (error: CliFailure) {
        return report(error, 1)
    }
    return try {
        when (command) {
            HelpCommand -> {
                println(USAGE)
                0
            }
            VersionCommand -> {
                println("KoTandem CLI $CLI_VERSION")
                0
            }
            is InitCommand -> {
                createProject(command)
                0
            }
            is FeatureCommand -> {
                val project = loadProject(currentDirectory())
                val plan = if (command.full) {
                    planFullFeature(project, command.name, command.http)
                } else {
                    planFeature(project, command.name, command.http)
                }
                executeGeneration("Feature '${command.name}'", plan, project)
                0
            }
            is RepositoryCommand -> {
                val project = loadProject(currentDirectory())
                executeGeneration("Repository '${command.name}'", planRepository(project, command.name), project)
                0
            }
            is OfflineCommand -> {
                val project = loadProject(currentDirectory())
                executeGeneration("Offline client '${command.name}'", planOfflineClient(project, command.name), project)
                0
            }
            is TestCommand -> {
                val project = loadProject(currentDirectory())
                executeGeneration("Tests '${command.name}'", planFeatureTests(project, command.name), project)
                0
            }
            is PluginCommand -> {
                val project = loadProject(currentDirectory())
                executeGeneration("Plugin '${command.name}'", planPlugin(project, command.name), project)
                0
            }
            is MigrationCommand -> {
                val project = loadProject(currentDirectory())
                executeGeneration("Migration '${command.name}'", planMigration(project, command.name), project)
                0
            }
            is MigrationStatusCommand -> runMigrationStatus(currentDirectory(), command)
            is MigrationPreviewCommand -> runMigrationPreview(currentDirectory(), command)
            is InspectCommand -> runInspect(currentDirectory(), command)
            is ContractSyncCommand -> runContractSync(currentDirectory(), command)
            is OpenApiCommand -> runOpenApi(currentDirectory(), command)
            is SdkCommand -> runSdk(currentDirectory(), command)
            is DoctorCommand -> runDoctor(currentDirectory(), command)
            is DevCommand -> runDev(currentDirectory(), command)
        }
    } catch (error: CliUsageException) {
        report(error, 2)
    } catch (error: CliFailure) {
        report(error, 1)
    } catch (error: IOException) {
        System.err.println(error.message ?: "I/O failure")
        1
    } catch (error: Exception) {
        System.err.println("Command failed: ${error.message ?: error::class.simpleName}")
        1
    }
}

private fun currentDirectory(): Path = Path.of("").toAbsolutePath().normalize()

private fun report(error: CliFailure, code: Int): Int {
    System.err.println(error.message)
    if (code == 2) System.err.println("Run 'kotandem --help' for usage.")
    return code
}

private fun executeGeneration(label: String, plan: GenerationPlan, project: KoTandemProject) {
    val applied = applyPlan(project.root, plan)
    println("$label is ready in ${project.root}")
    if (applied.created.isNotEmpty()) {
        println("Created:")
        applied.created.forEach { println("  $it") }
    }
    if (applied.updated.isNotEmpty()) {
        println("Updated:")
        applied.updated.forEach { println("  $it") }
    }
    if (applied.unchanged.isNotEmpty()) {
        println("Unchanged:")
        applied.unchanged.forEach { println("  $it") }
    }
    for (note in plan.notes) println(note)
    println("Next:")
    plan.nextSteps.forEach { println("  $it") }
}
