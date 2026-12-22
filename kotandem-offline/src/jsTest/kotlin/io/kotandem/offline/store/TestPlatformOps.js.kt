package io.kotandem.offline.store

internal actual fun testFileStorageAvailable(): Boolean = false

internal actual fun testStorePath(label: String): String {
    throw UnsupportedOperationException("Local file storage is unavailable on JavaScript")
}

internal actual fun deleteTestStoreFile(path: String) {
    throw UnsupportedOperationException("Local file storage is unavailable on JavaScript")
}
