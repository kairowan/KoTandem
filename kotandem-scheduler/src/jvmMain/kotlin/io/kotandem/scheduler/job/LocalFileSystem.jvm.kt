package io.kotandem.scheduler.job

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem = FileSystem.SYSTEM
