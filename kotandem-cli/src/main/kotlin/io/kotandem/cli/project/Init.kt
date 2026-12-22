package io.kotandem.cli.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

/** 按原 init 约定创建独立工程；校验失败在写入任何文件之前发生。 */
internal fun createProject(command: InitCommand) {
    val target = command.target
    val name = target.fileName?.toString()
        ?: throw CliUsageException("Invalid destination")
    if (!name.matches(Regex("[a-z][a-z0-9-]{0,62}"))) throw CliUsageException("Invalid project name")
    val pkg = command.packageName ?: "io.kotandem.example.${name.replace("-", "")}"
    if (!validPackage(pkg)) throw CliUsageException("Invalid Kotlin package")
    val empty = !Files.exists(target) ||
        Files.isDirectory(target) && Files.list(target).use { it.findAny().isEmpty }
    if (Files.isSymbolicLink(target) || !empty) {
        throw CliUsageException("Destination must be absent or an empty directory")
    }
    val home = System.getenv("KOTANDEM_HOME")
        ?: throw CliUsageException("Set KOTANDEM_HOME to the SDK directory")
    val files = projectFiles(Path.of(home).toRealPath(), name, pkg)
    for ((path, bytes) in files) {
        val file = target.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, bytes, CREATE_NEW)
        if (path == "gradlew" || path == "build.sh") {
            if (!file.toFile().setExecutable(true)) throw IOException("Cannot make $path executable")
        }
    }
    println("Created $target. Run ./build.sh in that directory.")
}

private fun projectFiles(home: Path, name: String, pkg: String): Map<String, ByteArray> = buildMap {
    fun template(file: String, path: String = file) {
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("templates/$file.tpl")
            ?: throw IOException("Missing template $file")
        val source = stream.bufferedReader().use { it.readText() }
        put(path, source.replace("@pkg@", pkg).replace("@name@", name).toByteArray())
    }
    for (file in listOf(
        "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar",
        "gradle/wrapper/gradle-wrapper.properties", "gradle/libs.versions.toml", "tools/standards.gradle.kts",
    )) {
        put(file, Files.readAllBytes(home.resolve(file)))
    }
    val base = pkg.replace('.', '/')
    template("settings.gradle.kts")
    template("build.gradle.kts")
    template("build.sh")
    template("README.md")
    template("application.yaml", "config/application.yaml")
    template("client.yaml", "config/client.yaml")
    template("GreetingApi.kt", "contract/src/commonMain/kotlin/$base/contract/api/GreetingApi.kt")
    template("contract.json", "contract/contract.json")
    template("GreetingService.kt", "server/src/commonMain/kotlin/$base/server/service/GreetingService.kt")
    for (role in listOf("server", "client")) {
        template("$role.kt", "$role/src/nativeMain/kotlin/$base/$role/bootstrap/Main.kt")
    }
    put(".kotandem-home", "$home\n".toByteArray())
    put(".gitignore", ".kotandem-home\n.gradle/\n.kotlin/\n.idea/\nbuild/\n.env\nconfig/*-local.yaml\nconfig/*-local.yml\nconfig/*-local.json\n".toByteArray())
}
