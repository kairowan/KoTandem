plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":kotandem-contract"))
        api(project(":kotandem-sync"))
    }
}

val kotandem = rootProject.extensions.getByType<io.kotandem.gradle.plugin.generation.KoTandemExtension>()
kotandem.compatibility(project, "contract.json")

// 只在 JVM 验证产物中读取实际序列化描述，客户端和 Native 服务端不包含检查工具。
kotlin.targets.withType<org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget>().configureEach {
    val tests = compilations.getByName("test")
    val registrations = kotandem.registeredApis(project)
    val manifest = layout.buildDirectory.file("reports/contract-runtime.json")
    val baseline = layout.projectDirectory.file("contract-runtime.json")
    val generate = tasks.register<JavaExec>("generateRuntimeContractManifest") {
        group = "verification"
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("io.kotandem.feature.user.contract.api.ContractManifestKt")
        outputs.file(manifest)
        args("generate", manifest.get().asFile)
        registrations.toSortedMap().forEach { (api, anonymous) -> args(api, anonymous.sorted().joinToString(",")) }
    }
    val verify = tasks.register<JavaExec>("checkRuntimeContractCompatibility") {
        group = "verification"
        dependsOn(generate)
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("io.kotandem.feature.user.contract.api.ContractManifestKt")
        inputs.files(baseline, manifest)
        args("check", baseline.asFile, manifest.get().asFile)
    }
    tasks.named("jvmTest") { dependsOn(verify) }
}
