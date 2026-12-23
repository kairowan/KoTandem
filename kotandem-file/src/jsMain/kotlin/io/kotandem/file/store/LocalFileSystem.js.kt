package io.kotandem.file.store

import okio.FileSystem

internal actual fun localFileSystem(): FileSystem =
    throw UnsupportedOperationException("Local file storage is unavailable on JavaScript")
