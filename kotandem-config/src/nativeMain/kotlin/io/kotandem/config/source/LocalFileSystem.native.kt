package io.kotandem.config.source

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem = FileSystem.SYSTEM
