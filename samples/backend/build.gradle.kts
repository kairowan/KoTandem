import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.konan.target.KonanTarget

plugins { alias(libs.plugins.multiplatform) }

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
