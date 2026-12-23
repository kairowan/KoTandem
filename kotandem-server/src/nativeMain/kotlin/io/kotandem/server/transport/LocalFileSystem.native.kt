package io.kotandem.server.transport

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem = FileSystem.SYSTEM
