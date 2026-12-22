package io.kotandem.offline.store

import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.random.Random

internal actual fun testFileStorageAvailable(): Boolean = true

internal actual fun testStorePath(label: String): String =
    (FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
        ("kotandem-offline-$label-${Random.nextLong().toString(16)}") / "nested" / "store.json").toString()

internal actual fun deleteTestStoreFile(path: String) {
    val file = path.toPath()
    val root = file.parent?.parent ?: return
    FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
}
