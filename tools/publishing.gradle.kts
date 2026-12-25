import java.util.Base64
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.jvm.tasks.Jar
import org.gradle.plugins.signing.Sign
import org.gradle.plugins.signing.SigningExtension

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

subprojects {
    plugins.withId("maven-publish") {
        val javadocJar = if (project.name != "kotandem-bom") {
            tasks.register<Jar>("javadocJar") {
                archiveClassifier.set("javadoc")
            }
        } else {
            null
        }

        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                if (javadocJar != null) {
                    artifact(javadocJar)
                }
                pom {
                    name.set("KoTandem (${project.name})")
                    description.set("KoTandem Kotlin Multiplatform and Kotlin/Native full-stack framework module: ${project.name}")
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

        if (!signingKey.isNullOrBlank()) {
            apply(plugin = "signing")
            val publishing = extensions.getByType(PublishingExtension::class.java)
            extensions.configure<SigningExtension> {
                useInMemoryPgpKeys(signingKey, signingPassword)
                sign(publishing.publications)
            }
            tasks.withType<AbstractPublishToMaven>().configureEach {
                mustRunAfter(tasks.withType<Sign>())
            }
        }
    }
}
