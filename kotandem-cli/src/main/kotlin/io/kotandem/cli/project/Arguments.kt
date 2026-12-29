package io.kotandem.cli.project

import java.nio.file.InvalidPathException
import java.nio.file.Path

internal val USAGE = """
KoTandem CLI

Usage:
  kotandem init DIRECTORY [--package io.example.app]
                [--preset minimal|backend|kmp-mobile|fullstack]
                [--client native-cli|kmp-shared]
                [--db none|sqlite|postgres|mysql]
                [--offline] [--android-app] [--ios-app]
                [--sdk-mode local|maven] [--sdk-version VERSION] [--maven-repo URL]
                [--dry-run] [--json]
  kotandem generate feature NAME [--http] [--full]
  kotandem generate repository NAME
  kotandem generate offline NAME
  kotandem generate test NAME
  kotandem generate plugin NAME
  kotandem migration create NAME
  kotandem migration status [--json] [--connect]
  kotandem migration preview [VERSION|NAME] [--json] [--sql]
  kotandem inspect SELECTOR [--json] [--contract FILE]
  kotandem contract check|update
  kotandem openapi [--contract FILE] [--out FILE] [--check]
  kotandem sdk --language typescript|swift --out DIR [--contract FILE] [--check] [--force]
  kotandem doctor [--database] [--json]
  kotandem dev [--fast] [--run [--watch]] [--once] [--target TARGET] [--task TASK]
  kotandem --version
  kotandem --help

Commands:
  init                     Create a standalone Gradle project from the SDK.
                           --preset chooses a starter bundle (minimal, backend,
                           kmp-mobile, fullstack); --client, --db, --offline,
                           --android-app and --ios-app override it.
                           kmp-mobile and fullstack include a shared Compose UI,
                           Android app and Xcode project. Select a single host with
                           --android-app or --ios-app. Use --client kmp-shared for
                           a library without hosts. --sdk-mode maven uses
                           kotandem-bom and Maven repositories. --dry-run previews
                           planned files without writing; --json prints JSON.
  generate feature NAME    Generate a shared API and DTO, a server implementation
                           stub, and the RPC and assembly wiring. NAME is a lowercase
                           identifier such as user. --http generates @Get/@Path
                           HTTP routes instead of @RpcMethod. --full also generates
                           the repository entity/interface, SQL migration, KMP client
                           facade (with offline support when enabled) and tests.
                           Repeat with the same flags to reuse matching files or
                           add --full to upgrade untouched service and test stubs.
                           Migrations are written to disk and never run by the CLI.
  generate repository NAME Generate an @Entity and @Repository interface in the
                           server persistence package. NAME is UpperCamelCase.
  generate offline NAME    Generate a KMP offline client facade (OfflineRepository +
                           OfflineWriteQueue) and test in :client for feature NAME.
  generate test NAME       Generate unit test stubs for feature NAME in :server
                           and :client (when KMP shared).
  generate plugin NAME     Generate an external integration ApplicationPlugin and
                           unit test in :server/plugin for NAME.
  migration create NAME    Add the next NNN_NAME.sql transaction template. NAME uses
                           lowercase snake_case.
  migration status         List local migrations with SHA-256 digests and contiguity.
                           --connect checks whether a datasource is configured and
                           still reports SKIP: this CLI never opens a connection.
  migration preview        Preview migration envelopes, statement counts and
                           destructive-operation warnings. VERSION is 001-style and
                           NAME is the snake_case suffix; omit it to preview all.
                           --sql includes script text in the preview.
  inspect SELECTOR         Preview a contract from contract.json. SELECTOR is a route
                           such as v1.user.get, an API FQCN or simple name, or a
                           unique method name. Use --contract FILE to choose the
                           manifest and --json for the stable JSON form.
  contract check|update    Run contract compatibility check on JVM (check) or sync the
                           generated contract manifest back to contract.json (update).
  openapi                  Validate contract.json and print an OpenAPI 3.1 document.
                           --out FILE writes it; without --out the JSON goes to
                           stdout. --check requires --out, compares the generated
                           document with that file and never writes. Output may not
                           replace the contract manifest.
  sdk                      Generate a transport-neutral TypeScript or Swift client
                           skeleton. --language selects typescript or swift and
                           --out selects the directory. Existing differing files
                           are rejected unless --force is given; unrelated files
                           are untouched. --check compares without writing.
  doctor                   Check SDK, Java, Gradle wrapper, project structure, known
                           config keys, generated sources, SQL numbering and contract
                           baselines without connecting to databases or Redis.
                           --database adds datasource presence, migration envelope and
                           destructive-operation preflight. Database connection checks
                           are reported as SKIP, never as a pass. --json prints JSON.
  dev                      Delegate to Gradle's linkDebugExecutable task with configuration
                           cache enabled. Gradle watches its own inputs and reruns; press
                           Ctrl-C to stop. Use --fast for the fast JVM compile/test loop
                           without Native linking, --run to boot the server on JVM in
                           seconds for local curl/mobile debugging (add --watch to auto-
                           recompile and restart on file edits), --once for one round,
                           --target to select -PkoTarget and --task to choose another task.

Run project commands from a KoTandem project root. The SDK is resolved from
KOTANDEM_HOME first, then from the project's .kotandem-home file.
Generated files are never overwritten: identical content stays unchanged and
different content at the same path is rejected. The sdk command allows explicit
--force replacement of its own generated files only.
Exit codes: 0 success or an offline check with SKIP items, 1 failed operation or
check failure, 2 invalid arguments. SKIP means the check was not performed.
""".trim()

private val targetPattern = Regex("[A-Za-z][A-Za-z0-9]*")
private val taskPattern = Regex("[:A-Za-z0-9_.-]+")
private val sdkVersionPattern = Regex("[A-Za-z0-9_.+-]{1,64}")
private val migrationSelectorPattern = Regex("[0-9A-Za-z_.-]{1,128}")
private val inspectSelectorPattern = Regex("[A-Za-z0-9_.]+")
private const val initUsage =
    "Usage: kotandem init DIRECTORY [--package io.example.app] " +
        "[--preset minimal|backend|kmp-mobile|fullstack] [--client native-cli|kmp-shared] " +
        "[--db none|sqlite|postgres|mysql] [--offline] [--android-app] [--ios-app] " +
        "[--sdk-mode local|maven] [--sdk-version VERSION] [--maven-repo URL] " +
        "[--dry-run] [--json]"
private const val migrationUsage =
    "Usage: kotandem migration create NAME | status [--json] [--connect] | " +
        "preview [VERSION|NAME] [--json] [--sql]"

/** 将命令行参数转换为已校验的命令；所有用法错误都以退出码 2 结束。 */
internal fun parseCommand(args: Array<String>): Command {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) return HelpCommand
    if (args.size == 1 && args[0] in setOf("-v", "--version", "version")) return VersionCommand
    if (args.any { it == "-h" || it == "--help" }) return HelpCommand
    return when (args[0]) {
        "init" -> parseInit(args.drop(1))
        "generate" -> parseGenerate(args.drop(1))
        "migration" -> parseMigration(args.drop(1))
        "inspect" -> parseInspect(args.drop(1))
        "contract" -> parseContract(args.drop(1))
        "openapi" -> parseOpenApi(args.drop(1))
        "sdk" -> parseSdk(args.drop(1))
        "doctor" -> parseDoctor(args.drop(1))
        "dev" -> parseDev(args.drop(1))
        else -> throw CliUsageException("Unknown command: ${args[0]}")
    }
}

private const val openApiUsage =
    "Usage: kotandem openapi [--contract FILE] [--out FILE] [--check]"
private const val sdkUsage =
    "Usage: kotandem sdk --language typescript|swift --out DIR [--contract FILE] [--check] [--force]"

private fun parseOpenApi(args: List<String>): Command {
    var contract: String? = null
    var out: String? = null
    var check = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--check" -> {
                if (check) throw CliUsageException("Duplicate option: --check")
                check = true
            }
            argument == "--contract" || argument.startsWith("--contract=") -> {
                if (contract != null) throw CliUsageException("Duplicate option: --contract")
                contract = optionValue(args, index, "--contract", openApiUsage)
                if (argument == "--contract") index++
            }
            argument == "--out" || argument.startsWith("--out=") -> {
                if (out != null) throw CliUsageException("Duplicate option: --out")
                out = optionValue(args, index, "--out", openApiUsage)
                if (argument == "--out") index++
            }
            else -> throw CliUsageException(openApiUsage)
        }
        index++
    }
    if (check && out == null) throw CliUsageException("--check requires --out FILE")
    return OpenApiCommand(contract = contract, out = out, check = check)
}

private fun parseSdk(args: List<String>): Command {
    var language: String? = null
    var out: String? = null
    var contract: String? = null
    var check = false
    var force = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--check" -> {
                if (check) throw CliUsageException("Duplicate option: --check")
                check = true
            }
            argument == "--force" -> {
                if (force) throw CliUsageException("Duplicate option: --force")
                force = true
            }
            argument == "--language" || argument.startsWith("--language=") -> {
                if (language != null) throw CliUsageException("Duplicate option: --language")
                language = optionValue(args, index, "--language", sdkUsage)
                if (argument == "--language") index++
            }
            argument == "--out" || argument.startsWith("--out=") -> {
                if (out != null) throw CliUsageException("Duplicate option: --out")
                out = optionValue(args, index, "--out", sdkUsage)
                if (argument == "--out") index++
            }
            argument == "--contract" || argument.startsWith("--contract=") -> {
                if (contract != null) throw CliUsageException("Duplicate option: --contract")
                contract = optionValue(args, index, "--contract", sdkUsage)
                if (argument == "--contract") index++
            }
            else -> throw CliUsageException(sdkUsage)
        }
        index++
    }
    val selected = language ?: throw CliUsageException(sdkUsage)
    if (selected != "typescript" && selected != "swift") {
        throw CliUsageException("Invalid SDK language: use typescript or swift")
    }
    val target = out ?: throw CliUsageException(sdkUsage)
    if (check && force) throw CliUsageException("--check and --force cannot be combined")
    return SdkCommand(language = selected, out = target, contract = contract, check = check, force = force)
}

private fun optionValue(args: List<String>, index: Int, name: String, usage: String): String {
    val argument = args[index]
    val value = if (argument.startsWith("$name=")) {
        argument.substringAfter('=')
    } else {
        args.getOrNull(index + 1) ?: throw CliUsageException(usage)
    }
    if (value.isEmpty()) throw CliUsageException("Missing value for $name")
    return value
}

private fun parseInit(args: List<String>): Command {
    var directory: String? = null
    var packageName: String? = null
    var preset: ProjectPreset? = null
    var client: ClientKind? = null
    var database: DatabaseKind? = null
    var offline: Boolean? = null
    var androidApp: Boolean? = null
    var iosApp: Boolean? = null
    var sdkMode: SdkMode? = null
    var sdkVersion: String? = null
    var mavenRepo: String? = null
    var dryRun = false
    var json = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--package" || argument.startsWith("--package=") -> {
                if (packageName != null) throw CliUsageException("Duplicate option: --package")
                packageName = optionValue(args, index, "--package", initUsage)
                if (argument == "--package") index++
            }
            argument == "--preset" || argument.startsWith("--preset=") -> {
                if (preset != null) throw CliUsageException("Duplicate option: --preset")
                val raw = optionValue(args, index, "--preset", initUsage)
                preset = ProjectPreset.parse(raw)
                    ?: throw CliUsageException("Invalid preset: use minimal, backend, kmp-mobile or fullstack")
                if (argument == "--preset") index++
            }
            argument == "--client" || argument.startsWith("--client=") -> {
                if (client != null) throw CliUsageException("Duplicate option: --client")
                val raw = optionValue(args, index, "--client", initUsage)
                client = ClientKind.parse(raw)
                    ?: throw CliUsageException("Invalid client kind: use native-cli or kmp-shared")
                if (argument == "--client") index++
            }
            argument == "--db" || argument.startsWith("--db=") -> {
                if (database != null) throw CliUsageException("Duplicate option: --db")
                val raw = optionValue(args, index, "--db", initUsage)
                database = DatabaseKind.parse(raw)
                    ?: throw CliUsageException("Invalid database: use none, sqlite, postgres or mysql")
                if (argument == "--db") index++
            }
            argument == "--offline" -> {
                if (offline == true) throw CliUsageException("Duplicate option: --offline")
                offline = true
            }
            argument == "--android-app" -> {
                if (androidApp == true) throw CliUsageException("Duplicate option: --android-app")
                androidApp = true
            }
            argument == "--ios-app" -> {
                if (iosApp == true) throw CliUsageException("Duplicate option: --ios-app")
                iosApp = true
            }
            argument == "--sdk-mode" || argument.startsWith("--sdk-mode=") -> {
                if (sdkMode != null) throw CliUsageException("Duplicate option: --sdk-mode")
                val raw = optionValue(args, index, "--sdk-mode", initUsage)
                sdkMode = SdkMode.parse(raw)
                    ?: throw CliUsageException("Invalid SDK mode: use local or maven")
                if (argument == "--sdk-mode") index++
            }
            argument == "--sdk-version" || argument.startsWith("--sdk-version=") -> {
                if (sdkVersion != null) throw CliUsageException("Duplicate option: --sdk-version")
                val raw = optionValue(args, index, "--sdk-version", initUsage)
                if (!sdkVersionPattern.matches(raw)) throw CliUsageException("Invalid SDK version")
                sdkVersion = raw
                if (argument == "--sdk-version") index++
            }
            argument == "--maven-repo" || argument.startsWith("--maven-repo=") -> {
                if (mavenRepo != null) throw CliUsageException("Duplicate option: --maven-repo")
                val raw = optionValue(args, index, "--maven-repo", initUsage)
                if (!validMavenRepo(raw)) {
                    throw CliUsageException("Invalid Maven repository URL: use http://, https:// or file:")
                }
                mavenRepo = raw
                if (argument == "--maven-repo") index++
            }
            argument == "--dry-run" -> {
                if (dryRun) throw CliUsageException("Duplicate option: --dry-run")
                dryRun = true
            }
            argument == "--json" -> {
                if (json) throw CliUsageException("Duplicate option: --json")
                json = true
            }
            argument.startsWith("-") -> throw CliUsageException(initUsage)
            directory != null -> throw CliUsageException(initUsage)
            else -> directory = argument
        }
        index++
    }
    val rawTarget = directory ?: throw CliUsageException(initUsage)
    val resolvedMode = sdkMode ?: SdkMode.LOCAL
    if (mavenRepo != null && resolvedMode != SdkMode.MAVEN) {
        throw CliUsageException("--maven-repo requires --sdk-mode maven")
    }
    val target = try {
        Path.of(rawTarget).toAbsolutePath().normalize()
    } catch (_: InvalidPathException) {
        throw CliUsageException("Invalid destination path")
    }
    return InitCommand(
        target = target,
        packageName = packageName,
        preset = preset ?: ProjectPreset.MINIMAL,
        client = client,
        database = database,
        offline = offline,
        androidApp = androidApp,
        iosApp = iosApp,
        sdkMode = resolvedMode,
        sdkVersion = sdkVersion ?: if (resolvedMode == SdkMode.MAVEN && mavenRepo == null) CENTRAL_VERSION else CLI_VERSION,
        mavenRepo = mavenRepo,
        dryRun = dryRun,
        json = json,
    )
}

private fun validMavenRepo(url: String): Boolean =
    (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("file:")) &&
        url.length <= 512 &&
        url.none { it.isWhitespace() || it.isISOControl() || it == '"' || it == '\'' || it == '\\' || it == '$' }

private fun parseGenerate(args: List<String>): Command {
    if (args.isEmpty()) {
        throw CliUsageException(
            "Usage: kotandem generate feature NAME [--http] [--full] | repository NAME | offline NAME | test NAME | plugin NAME"
        )
    }
    return when (args[0]) {
        "feature" -> {
            var name: String? = null
            var http = false
            var full = false
            for (argument in args.drop(1)) {
                when {
                    argument == "--http" -> {
                        if (http) throw CliUsageException("Duplicate option: --http")
                        http = true
                    }
                    argument == "--full" -> {
                        if (full) throw CliUsageException("Duplicate option: --full")
                        full = true
                    }
                    argument.startsWith("-") -> {
                        throw CliUsageException("Usage: kotandem generate feature NAME [--http] [--full]")
                    }
                    name != null -> {
                        throw CliUsageException("Usage: kotandem generate feature NAME [--http] [--full]")
                    }
                    else -> name = argument
                }
            }
            val selected = name ?: throw CliUsageException("Usage: kotandem generate feature NAME [--http] [--full]")
            if (!validFeatureName(selected)) {
                throw CliUsageException("Invalid feature name: use a lowercase identifier such as user")
            }
            FeatureCommand(selected, http = http, full = full)
        }
        "repository" -> {
            val name = args.getOrNull(1)
            if (args.size != 2 || name == null) {
                throw CliUsageException("Usage: kotandem generate repository NAME")
            }
            if (!validRepositoryName(name)) {
                throw CliUsageException("Invalid repository name: use an UpperCamelCase type name such as User")
            }
            RepositoryCommand(name)
        }
        "offline" -> {
            val name = args.getOrNull(1)
            if (args.size != 2 || name == null) {
                throw CliUsageException("Usage: kotandem generate offline NAME")
            }
            if (!validFeatureName(name)) {
                throw CliUsageException("Invalid feature name: use a lowercase identifier such as product")
            }
            OfflineCommand(name)
        }
        "test" -> {
            val name = args.getOrNull(1)
            if (args.size != 2 || name == null) {
                throw CliUsageException("Usage: kotandem generate test NAME")
            }
            if (!validFeatureName(name)) {
                throw CliUsageException("Invalid feature name: use a lowercase identifier such as product")
            }
            TestCommand(name)
        }
        "plugin" -> {
            val name = args.getOrNull(1)
            if (args.size != 2 || name == null) {
                throw CliUsageException("Usage: kotandem generate plugin NAME")
            }
            if (!validFeatureName(name)) {
                throw CliUsageException("Invalid plugin name: use a lowercase identifier such as stripe")
            }
            PluginCommand(name)
        }
        else -> throw CliUsageException("Unknown generate kind: ${args[0]}. Use feature, repository, offline or test.")
    }
}

private fun parseMigration(args: List<String>): Command {
    if (args.isEmpty()) throw CliUsageException(migrationUsage)
    return when (args[0]) {
        "create" -> {
            if (args.size != 2) throw CliUsageException("Usage: kotandem migration create NAME")
            if (!validMigrationName(args[1])) {
                throw CliUsageException("Invalid migration name: use lowercase snake_case such as add_user_email")
            }
            MigrationCommand(args[1])
        }
        "status" -> parseMigrationStatus(args.drop(1))
        "preview" -> parseMigrationPreview(args.drop(1))
        else -> throw CliUsageException("Unknown migration command: ${args[0]}. Use create, status or preview.")
    }
}

private fun parseMigrationStatus(args: List<String>): Command {
    var connect = false
    var json = false
    for (argument in args) {
        when (argument) {
            "--connect" -> {
                if (connect) throw CliUsageException("Duplicate option: --connect")
                connect = true
            }
            "--json" -> {
                if (json) throw CliUsageException("Duplicate option: --json")
                json = true
            }
            else -> throw CliUsageException("Usage: kotandem migration status [--json] [--connect]")
        }
    }
    return MigrationStatusCommand(connect = connect, json = json)
}

private fun parseMigrationPreview(args: List<String>): Command {
    var selector: String? = null
    var json = false
    var sql = false
    for (argument in args) {
        when {
            argument == "--json" -> {
                if (json) throw CliUsageException("Duplicate option: --json")
                json = true
            }
            argument == "--sql" -> {
                if (sql) throw CliUsageException("Duplicate option: --sql")
                sql = true
            }
            argument.startsWith("-") -> throw CliUsageException(migrationUsage)
            selector != null -> throw CliUsageException("Only one migration selector may be passed")
            !migrationSelectorPattern.matches(argument) || ".." in argument ->
                throw CliUsageException("Invalid migration selector: use a version such as 001 or a snake_case name")
            else -> selector = argument
        }
    }
    return MigrationPreviewCommand(selector = selector, json = json, sql = sql)
}

private fun parseDoctor(args: List<String>): Command {
    var database = false
    var json = false
    for (argument in args) {
        when (argument) {
            "--database" -> {
                if (database) throw CliUsageException("Duplicate option: --database")
                database = true
            }
            "--json" -> {
                if (json) throw CliUsageException("Duplicate option: --json")
                json = true
            }
            else -> throw CliUsageException("Usage: kotandem doctor [--database] [--json]")
        }
    }
    return DoctorCommand(database = database, json = json)
}

private fun parseInspect(args: List<String>): Command {
    var selector: String? = null
    var json = false
    var contract: String? = null
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when {
            argument == "--json" -> {
                if (json) throw CliUsageException("Duplicate option: --json")
                json = true
            }
            argument == "--contract" -> {
                if (contract != null) throw CliUsageException("Duplicate option: --contract")
                contract = args.getOrNull(++index) ?: throw CliUsageException("Missing value for --contract")
                if (contract.isEmpty()) throw CliUsageException("Missing value for --contract")
            }
            argument.startsWith("--contract=") -> {
                if (contract != null) throw CliUsageException("Duplicate option: --contract")
                contract = argument.substringAfter("--contract=")
                if (contract.isEmpty()) throw CliUsageException("Missing value for --contract")
            }
            argument.startsWith("-") ->
                throw CliUsageException("Usage: kotandem inspect SELECTOR [--json] [--contract FILE]")
            selector != null ->
                throw CliUsageException("Usage: kotandem inspect SELECTOR [--json] [--contract FILE]")
            else -> selector = argument
        }
        index++
    }
    val value = selector ?: throw CliUsageException("Usage: kotandem inspect SELECTOR [--json] [--contract FILE]")
    if (!inspectSelectorPattern.matches(value)) {
        throw CliUsageException("Invalid inspect selector: use a route, API name or method name")
    }
    return InspectCommand(selector = value, json = json, contract = contract)
}

private fun parseContract(args: List<String>): Command {
    val action = args.singleOrNull()
        ?: throw CliUsageException("Usage: kotandem contract check|update")
    return when (action) {
        "check" -> ContractSyncCommand(update = false)
        "update", "sync" -> ContractSyncCommand(update = true)
        else -> throw CliUsageException("Unknown contract action: $action. Use check or update.")
    }
}

private fun parseDev(args: List<String>): Command {
    var once = false
    var fast = false
    var runServer = false
    var watch = false
    var target: String? = null
    var task: String? = null
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        val inline = argument.substringAfter('=', missingDelimiterValue = "")
        when {
            argument == "--once" -> {
                if (once) throw CliUsageException("Duplicate option: --once")
                once = true
            }
            argument == "--fast" -> {
                if (fast) throw CliUsageException("Duplicate option: --fast")
                fast = true
            }
            argument == "--run" -> {
                if (runServer) throw CliUsageException("Duplicate option: --run")
                runServer = true
            }
            argument == "--watch" -> {
                if (watch) throw CliUsageException("Duplicate option: --watch")
                watch = true
            }
            argument == "--target" -> {
                if (target != null) throw CliUsageException("Duplicate option: --target")
                target = args.getOrNull(++index) ?: throw CliUsageException("Missing value for --target")
            }
            argument.startsWith("--target=") -> {
                if (target != null) throw CliUsageException("Duplicate option: --target")
                target = inline
            }
            argument == "--task" -> {
                if (task != null) throw CliUsageException("Duplicate option: --task")
                task = args.getOrNull(++index) ?: throw CliUsageException("Missing value for --task")
            }
            argument.startsWith("--task=") -> {
                if (task != null) throw CliUsageException("Duplicate option: --task")
                task = inline
            }
            else -> throw CliUsageException("Usage: kotandem dev [--fast] [--run [--watch]] [--once] [--target TARGET] [--task TASK]")
        }
        index++
    }
    if (target != null && !targetPattern.matches(target)) throw CliUsageException("Invalid Gradle target")
    if (fast && runServer) throw CliUsageException("--fast and --run cannot be combined")
    if (watch && !runServer) throw CliUsageException("--watch requires --run")
    if (watch && once) throw CliUsageException("--watch and --once cannot be combined")
    if ((fast || runServer) && target != null && target != "jvm") {
        val flag = if (runServer) "--run" else "--fast"
        throw CliUsageException("$flag uses the JVM target and cannot be combined with --target $target")
    }
    val resolvedTarget = if (fast || runServer) "jvm" else target
    val selectedTask = task ?: when {
        runServer -> ":server:runJvm"
        fast -> "jvmTest"
        else -> "linkDebugExecutable"
    }
    if (!taskPattern.matches(selectedTask) || selectedTask.startsWith("-") || selectedTask.length > 200) {
        throw CliUsageException("Invalid Gradle task")
    }
    return DevCommand(
        once = once || runServer,
        target = resolvedTarget,
        task = selectedTask,
        fast = fast,
        run = runServer,
        watch = watch,
    )
}
