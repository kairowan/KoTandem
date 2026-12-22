package io.kotandem.offline.store

import okio.FileSystem
import okio.Path.Companion.toPath

internal actual fun readLocalFileText(path: String): String? {
    val file = path.toPath()
    if (!FileSystem.SYSTEM.exists(file)) return null
    return FileSystem.SYSTEM.read(file) { readUtf8() }
}

internal actual fun writeLocalFileTextAtomically(path: String, text: String) {
    val file = path.toPath()
    val temporary = (file.parent ?: ".".toPath()) / (file.name + ".tmp")
    file.parent?.let { FileSystem.SYSTEM.createDirectories(it) }
    FileSystem.SYSTEM.write(temporary) { writeUtf8(text) }
    FileSystem.SYSTEM.atomicMove(temporary, file)
}
