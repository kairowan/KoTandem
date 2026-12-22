package io.kotandem.offline.store

internal actual fun readLocalFileText(path: String): String? {
    throw UnsupportedOperationException("Local file storage is unavailable on JavaScript")
}

internal actual fun writeLocalFileTextAtomically(path: String, text: String) {
    throw UnsupportedOperationException("Local file storage is unavailable on JavaScript")
}
