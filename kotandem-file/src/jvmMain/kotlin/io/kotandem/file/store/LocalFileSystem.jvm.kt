package io.kotandem.file.store

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem = FileSystem.SYSTEM
