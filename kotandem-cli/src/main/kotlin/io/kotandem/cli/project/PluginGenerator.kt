package io.kotandem.cli.project

/** 为服务端生成标准的外部能力插件封装与单测骨架，不修改既有启动代码。 */
internal fun planPlugin(project: KoTandemProject, name: String): GenerationPlan {
    if (!validFeatureName(name)) {
        throw CliUsageException("Invalid plugin name: use a lowercase identifier such as stripe")
    }
    val typeName = name.replaceFirstChar { it.uppercaseChar() }
    val upperName = name.uppercase()
    val base = project.appPackage.replace('.', '/')
    val values = mapOf(
        "pkg" to project.appPackage,
        "name" to name,
        "Name" to typeName,
        "UPPER" to upperName,
    )
    val pluginPath = "${project.serverModule}/src/commonMain/kotlin/$base/server/plugin/${typeName}Plugin.kt"
    val testPath = "${project.serverModule}/src/commonTest/kotlin/$base/server/plugin/${typeName}PluginTest.kt"
    return GenerationPlan(
        files = listOf(
            PlannedFile(pluginPath, template("PluginIntegration.kt", values)),
            PlannedFile(testPath, template("PluginIntegrationTest.kt", values)),
        ),
        nextSteps = listOf(
            "Register ${typeName}Plugin in Main.kt via kotandemApplication(args, plugins = listOf(${typeName}Plugin))",
            "Add kotandem.$name.endpoint in config/application.yaml or set KOTANDEM_${upperName}_ENDPOINT",
            "Run ./build.sh fast to verify the generated plugin and tests on JVM",
        ),
    )
}
