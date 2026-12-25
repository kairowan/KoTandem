import org.gradle.api.publish.PublishingExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

buildscript {
    if (providers.gradleProperty("koAndroid").orNull == "true") {
        repositories {
            google()
            mavenCentral()
        }
        dependencies {
            classpath("com.android.tools.build:gradle:9.2.1")
            classpath("com.google.devtools.ksp:symbol-processing-gradle-plugin:2.3.11")
        }
    }
}

plugins {
    alias(libs.plugins.multiplatform) apply false
    alias(libs.plugins.serialization) apply false
    id("io.kotandem")
}

val selected = providers.gradleProperty("koTarget").orNull
val koGroup = providers.gradleProperty("koGroup").orElse("io.kotandem")
val koVersion = providers.gradleProperty("koVersion").orElse("0.1.0-SNAPSHOT")
val koPublishUrl = providers.gradleProperty("koPublishUrl").orElse(
    layout.buildDirectory.dir("repository").map { it.asFile.toURI().toString() }
)
val koPublishRepositoryUrl = uri(koPublishUrl.get())
require(
    selected == null || selected in setOf(
        "jvm",
        "macosArm64",
        "linuxX64",
        "linuxArm64",
        "iosArm64",
        "iosSimulatorArm64",
        "js"
    )
) {
    "Unsupported koTarget"
}

subprojects {
    group = koGroup.get()
    version = koVersion.get()
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "staging"
                    url = koPublishRepositoryUrl
                }
            }
        }
    }
    if (name == "kotandem-bom" || name == "kotandem-offline-room" || name == "android-client") return@subprojects
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    if (name.startsWith("kotandem-")) apply(plugin = "maven-publish")
    val clientSide = name !in setOf(
        "backend",
        "user-service",
        "kotandem-config",
        "kotandem-monitoring",
        "kotandem-monitoring-otlp",
        "kotandem-audit",
        "kotandem-cache",
        "kotandem-cache-redis",
        "kotandem-auth",
        "kotandem-server",
        "kotandem-test",
        "kotandem-data",
        "kotandem-data-postgres",
        "kotandem-data-sqlite",
        "kotandem-data-mysql",
        "kotandem-declarative",
        "kotandem-scheduler"
    )
    extensions.configure<KotlinMultiplatformExtension> {
        sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
        if (project.name == "kotandem-codegen") {
            jvm()
            return@configure
        }
        if (project.name !in setOf(
                "kotandem-data-postgres",
                "kotandem-data-sqlite",
                "kotandem-data-mysql",
                "kotandem-cache-redis"
            ) && (selected == null || selected == "jvm")
        ) jvm()
        if (selected == null || selected == "macosArm64") macosArm64()
        if (selected == null || selected == "linuxX64") linuxX64()
        if (selected == null || selected == "linuxArm64") linuxArm64()
        if (clientSide) {
            if (selected == null || selected == "iosArm64") iosArm64()
            if (selected == null || selected == "iosSimulatorArm64") iosSimulatorArm64()
            if (selected == null || selected == "js") js { browser() }
        }
    }
}
apply(from = "tools/standards.gradle.kts")
apply(from = "tools/publishing.gradle.kts")

dependencies { add("kotandemGenerator", project(":kotandem-codegen")) }

kotandem {
    findProject(":backend")?.let { backend ->
        migrations(backend, "io.kotandem.app.backend.migration")
        migrations(backend, "io.kotandem.app.backend.migration.sqlite", "sqlite")
        migrations(backend, "io.kotandem.app.backend.migration.mysql", "mysql")
        sql(backend, "io.kotandem.app.backend.query")
        repositories(backend, "io.kotandem.app.backend.persistence")
    }
    for (name in listOf("UserApi", "UserUpdates", "AccountApi", "SessionApi")) {
        rpc(
            api = "io.kotandem.feature.user.contract.api.$name",
            contract = project(":user-contract"),
            client = project(":user-client"),
            server = findProject(":backend"),
            proxyPackage = "io.kotandem.app.client.proxy",
            bindingPackage = "io.kotandem.app.backend.routing",
        )
    }
    findProject(":user-service")?.let { service ->
        declaratives(service, "io.kotandem.feature.user.service.usecase")
    }
    if (selected != "jvm") findProject(":backend")?.let { backend ->
        assembly(backend, "io.kotandem.app.backend.bootstrap", sourceSet = "nativeMain") {
            input("database", "io.kotandem.data.transaction.Database")
            input("limits", "io.kotandem.cache.policy.WindowCounter", id = "credential-limits")
            input("sessionLookup", "kotlin.Boolean", id = "session-lookup")
            bind(
                "authentication", "io.kotandem.auth.authentication.AuthService",
                "io.kotandem.app.backend.bootstrap.createAuthentication", "database", "limits", "sessionLookup",
            )
        }
    }
}
repositories {
    mavenCentral()
}
