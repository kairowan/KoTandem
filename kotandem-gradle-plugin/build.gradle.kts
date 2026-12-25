import java.util.Base64
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.jvm.tasks.Jar
import org.gradle.plugins.signing.Sign

plugins {
    alias(libs.plugins.jvm)
    `java-gradle-plugin`
    `maven-publish`
}

val koGroup = providers.gradleProperty("koGroup").orElse("io.kotandem")
val koVersion = providers.gradleProperty("koVersion").orElse("0.1.0-SNAPSHOT")
val koPublishUrl = providers.gradleProperty("koPublishUrl").orElse(
    layout.projectDirectory.dir("../build/repository").asFile.toURI().toString(),
)
val koPublishRepositoryUrl = uri(koPublishUrl.get())

group = koGroup.get()
version = koVersion.get()

java {
    withSourcesJar()
}

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    testImplementation(kotlin("test"))
    testImplementation(gradleTestKit())
}

val generatePluginMetadata = tasks.register("generatePluginMetadata") {
    val outputDir = layout.buildDirectory.dir("generated/resources/main")
    val resolvedGroup = koGroup.get()
    val resolvedVersion = koVersion.get()
    inputs.property("group", resolvedGroup)
    inputs.property("version", resolvedVersion)
    outputs.dir(outputDir)
    doLast {
        val target = outputDir.get().file("META-INF/kotandem-plugin.properties").asFile
        target.parentFile.mkdirs()
        target.writeText("group=$resolvedGroup\nversion=$resolvedVersion\n")
    }
}

sourceSets.named("main") {
    resources.srcDir(generatePluginMetadata)
}

val javadocJar = tasks.register<Jar>("javadocJar") {
    archiveClassifier.set("javadoc")
}

gradlePlugin {
    plugins {
        create("kotandem") {
            id = "io.kotandem"
            implementationClass = "io.kotandem.gradle.plugin.generation.KoTandemPlugin"
            displayName = "KoTandem Gradle Plugin"
            description = "Build-time code generation and contract checking plugin for KoTandem"
        }
        create("kotandemCentral") {
            id = "io.github.kairowan.kotandem"
            implementationClass = "io.kotandem.gradle.plugin.generation.KoTandemPlugin"
            displayName = "KoTandem Gradle Plugin"
            description = "Build-time code generation and contract checking plugin for KoTandem"
        }
    }
}

publishing {
    repositories {
        maven {
            name = "staging"
            url = koPublishRepositoryUrl
        }
    }
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") {
            artifact(javadocJar)
        }
        pom {
            name.set("KoTandem Gradle Plugin")
            description.set("Build-time code generation and contract compatibility plugin for KoTandem")
            url.set("https://github.com/kairowan/KoTandem")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("kairowan")
                    name.set("KoTandem Contributors")
                    url.set("https://github.com/kairowan")
                }
            }
            scm {
                url.set("https://github.com/kairowan/KoTandem")
                connection.set("scm:git:https://github.com/kairowan/KoTandem.git")
                developerConnection.set("scm:git:ssh://git@github.com:kairowan/KoTandem.git")
            }
        }
    }
}

// 发布到非 io.kotandem 命名空间（例如 Maven Central 的 io.github.kairowan）时，跳过 io.kotandem 插件标记坐标。
tasks.withType<AbstractPublishToMaven>().configureEach {
    if (koGroup.get() != "io.kotandem" && name.contains("KotandemPluginMarkerMaven")) {
        enabled = false
    }
}

fun decodeSigningKey(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("-----BEGIN PGP")) return trimmed
    return runCatching { String(Base64.getDecoder().decode(trimmed), Charsets.UTF_8) }
        .getOrDefault(trimmed)
}

val signingKey = decodeSigningKey(
    providers.environmentVariable("SIGNING_KEY").orNull
        ?: providers.gradleProperty("signingKey").orNull,
)
val signingPassword = (
    providers.environmentVariable("SIGNING_PASSWORD").orNull
        ?: providers.gradleProperty("signingPassword").orNull
    ).orEmpty()
val requireSigning = providers.gradleProperty("koRequireSigning").orNull == "true"

if (requireSigning && signingKey.isNullOrBlank()) {
    error("Maven Central signing is required: set SIGNING_KEY (env) or -PsigningKey outside the repository")
}

if (!signingKey.isNullOrBlank()) {
    apply(plugin = "signing")
    extensions.configure<org.gradle.plugins.signing.SigningExtension> {
        useInMemoryPgpKeys(signingKey, signingPassword)
        publishing.publications
            .matching { koGroup.get() == "io.kotandem" || it.name != "kotandemPluginMarkerMaven" }
            .all { sign(this) }
    }
    tasks.withType<AbstractPublishToMaven>().configureEach {
        mustRunAfter(tasks.withType<Sign>())
    }
}

apply(from = "../tools/standards.gradle.kts")
