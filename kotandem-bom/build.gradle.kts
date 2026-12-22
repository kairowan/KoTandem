import org.gradle.api.publish.maven.MavenPublication

plugins {
    `java-platform`
    `maven-publish`
}

val publishedModules = rootProject.subprojects
    .map { it.name }
    .filter { it.startsWith("kotandem-") && it != "kotandem-bom" }
    .sorted()
val bomGroup = project.group.toString()
val bomVersion = project.version.toString()

dependencies {
    constraints {
        for (module in publishedModules) {
            api("$bomGroup:$module:$bomVersion")
        }
    }
}

publishing {
    publications {
        create<MavenPublication>("bom") {
            from(components["javaPlatform"])
        }
    }
}
