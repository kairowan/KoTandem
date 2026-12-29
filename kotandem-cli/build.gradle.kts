plugins {
    alias(libs.plugins.jvm)
    application
}

dependencies {
    implementation(libs.json)
    testImplementation(kotlin("test"))
}

application { mainClass.set("io.kotandem.cli.project.MainKt") }
apply(from = "../tools/standards.gradle.kts")

// 复用 SDK 的 Room 与 Keystore 实现。独立工程无需依赖未发布的 Android AAR。
tasks.processResources {
    from("../kotandem-offline-room/src/main/kotlin/io/kotandem/offline/room/store") {
        include("AndroidCredentialStore.kt", "RoomLocalStore.kt")
        into("templates")
        rename { "$it.tpl" }
        filter { line -> line.replace("package io.kotandem.offline.room.store", "package @pkg@.android.store") }
    }
}
