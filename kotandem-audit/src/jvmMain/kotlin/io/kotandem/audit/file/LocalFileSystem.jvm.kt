package io.kotandem.audit.file

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem = FileSystem.SYSTEM
