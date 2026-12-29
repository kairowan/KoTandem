import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.konan.target.KonanTarget

plugins { alias(libs.plugins.multiplatform) }

val rustEngine = providers.gradleProperty("koBackendRustEngine").orNull?.toBooleanStrict() ?: false
val rustProbe = providers.gradleProperty("koBackendRustProbe").orNull?.toBooleanStrict() ?: false
val eventLoopProbe = providers.gradleProperty("koBackendEventLoopProbe").orNull?.toBooleanStrict() ?: false
val gcProbe = providers.gradleProperty("koBackendGcProbe").orNull?.toBooleanStrict() ?: false
val smallPages = providers.gradleProperty("koBackendSmallPages").orNull?.toBooleanStrict()
val pageKiB = providers.gradleProperty("koBackendPageKiB").orNull
require(pageKiB == null || pageKiB in setOf("4", "8", "16")) {
    "koBackendPageKiB must be 4, 8 or 16"
}
require(smallPages != true || pageKiB == null || pageKiB == "16") {
    "koBackendSmallPages=true selects 16 KiB and conflicts with koBackendPageKiB"
}

kotlin {
    sourceSets.commonMain.dependencies {
        implementation(project(":kotandem-server"))
        implementation(project(":kotandem-cache"))
        implementation(project(":kotandem-monitoring"))
        implementation(project(":kotandem-auth"))
        implementation(project(":kotandem-data"))
        implementation(project(":user-service"))
        implementation(libs.coroutines)
    }
    sourceSets.matching { it.name == "nativeMain" }.configureEach {
        dependencies {
            implementation(project(":kotandem-data-postgres"))
            implementation(project(":kotandem-data-mysql"))
            implementation(project(":kotandem-data-sqlite"))
            implementation(project(":kotandem-cache-redis"))
            implementation(project(":kotandem-monitoring-otlp"))
        }
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":user-client"))
        implementation(project(":kotandem-client"))
        implementation(libs.coroutines.test)
    }
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable {
            entryPoint = "io.kotandem.app.backend.bootstrap.main"
        }
        if (rustProbe || rustEngine) {
            val triple = when (konanTarget) {
                KonanTarget.MACOS_ARM64 -> "aarch64-apple-darwin"
                KonanTarget.LINUX_ARM64 -> "aarch64-unknown-linux-gnu"
                KonanTarget.LINUX_X64 -> "x86_64-unknown-linux-gnu"
                else -> return@configureEach
            }
            val main = compilations.getByName("main")
            fun transport(source: String, interop: String, archive: String, binary: String, entry: String) {
                val engine = if (source == "rustEngine") rootProject.file("kotandem-server/src/rustMain/engine")
                    else file("src/$source/engine")
                val output = layout.buildDirectory.dir(source)
                val library = output.get().file("$triple/release/lib$archive.a").asFile
                val cargo = tasks.register<Exec>("build${source.replaceFirstChar { it.uppercase() }}${name.replaceFirstChar { it.uppercase() }}") {
                    workingDir(engine)
                    inputs.files(fileTree(engine) { exclude("target/**") })
                    outputs.file(library)
                    commandLine("cargo", "build", "--locked", "--release", "--target", triple,
                        "--target-dir", output.get().asFile)
                }
                main.cinterops.create(interop) {
                    if (source == "rustEngine") definitionFile.set(engine.resolve("rustTransport.def"))
                    includeDirs(engine)
                }
                main.defaultSourceSet.kotlin.srcDir("src/$source/kotlin")
                binaries.executable(source, listOf(NativeBuildType.RELEASE)) {
                    baseName = binary
                    entryPoint = "io.kotandem.app.backend.bootstrap.$entry"
                    linkerOpts(library.absolutePath)
                    linkTaskProvider.configure {
                        dependsOn(cargo)
                        inputs.file(library)
                    }
                }
            }
            if (rustProbe) transport("rustProbe", "rustProbe", "kotandem_read_probe", "backend-rust-read", "rustProbeMain")
            if (rustEngine) transport("rustEngine", "rustTransport", "kotandem_transport", "backend-rust", "rustMain")
        }
        if (rustEngine || eventLoopProbe) {
            val main = compilations.getByName("main")
            main.defaultSourceSet.kotlin.srcDir(rootProject.file("kotandem-server/src/socketMain/kotlin"))
            if (rustEngine) {
                main.defaultSourceSet.kotlin.srcDir(rootProject.file("kotandem-server/src/rustMain/kotlin"))
                main.defaultSourceSet.kotlin.srcDir(rootProject.file("kotandem-server/src/rustPostgresMain/kotlin"))
            }
            if (eventLoopProbe) {
                main.cinterops.create("probeSockets")
                main.defaultSourceSet.kotlin.srcDir("src/eventLoopProbe/kotlin")
            }
            main.defaultSourceSet.dependencies { implementation(libs.ktor.server) }
        }
        if (eventLoopProbe) {
            binaries.executable("eventLoopProbe", listOf(NativeBuildType.RELEASE)) {
                baseName = "backend-event-loop"
                entryPoint = "io.kotandem.app.backend.bootstrap.eventLoopMain"
            }
        }
        if (gcProbe && konanTarget in setOf(KonanTarget.LINUX_ARM64, KonanTarget.LINUX_X64)) {
            compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/gcProbe/kotlin")
            binaries.executable("gcProbe", listOf(NativeBuildType.RELEASE)) {
                baseName = "backend-gc-probe"
                entryPoint = "io.kotandem.app.backend.bootstrap.gcProbeMain"
            }
        }
        binaries.withType<org.jetbrains.kotlin.gradle.plugin.mpp.Executable>().configureEach {
            // 仅对已实测的 Linux ARM64 发布版默认缩小分配页。显式 false 保留编译器默认值。
            val size = when {
                pageKiB != null -> pageKiB
                smallPages == true -> "16"
                smallPages == false -> null
                target.konanTarget == KonanTarget.LINUX_ARM64 && buildType == NativeBuildType.RELEASE -> "4"
                else -> null
            }
            size?.let { binaryOption("fixedBlockPageSize", it) }
        }
    }
}
