package io.kotandem.offline.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Project Name: KoTandem
 * Class Name: JsonFileLocalStore
 * Description: 通过 Okio 将全部命名空间写入单个 JSON 文件的跨平台 LocalStore 实现，适用于桌面与 Native 客户端。
 *
 * 同一实例用互斥锁串行化读写，每次修改先写同目录临时文件再原子替换，避免调用方看到半个 JSON。
 * 只保证本实例内的并发安全，不支持多个进程同时写同一文件，也不提供跨进程文件锁；需要多进程共享时
 * 应改用平台数据库适配器。文件保存值为明文，不得用于令牌等秘密。文件系统不可用的平台（例如浏览器）
 * 不应在运行时调用本类：JS 目标可编译，但文件操作会抛出 UnsupportedOperationException；JVM 与 Native
 * 使用 Okio 的平台文件系统。
 */
class JsonFileLocalStore internal constructor(
    private val readDocument: () -> String?,
    private val writeDocument: (String) -> Unit,
) : LocalStore {
    private val mutex = Mutex()
    private var loaded = false
    private var texts: Map<String, Map<String, String>> = emptyMap()
    private var blobs: Map<String, Map<String, ByteArray>> = emptyMap()

    constructor(filePath: String) : this(
        { readLocalFileText(filePath) },
        { document -> writeLocalFileTextAtomically(filePath, document) },
    ) {
        require(filePath.isNotBlank()) { "Missing file path" }
    }

    override suspend fun getString(namespace: String, key: String): String? {
        validate(namespace, key)
        return mutex.withLock {
            ensureLoaded()
            texts[namespace]?.get(key)
        }
    }

    override suspend fun putString(namespace: String, key: String, value: String) {
        validate(namespace, key)
        mutex.withLock {
            ensureLoaded()
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            removeFromNamespace(nextBlobs, namespace, key)
            nextTexts.getOrPut(namespace) { mutableMapOf() }[key] = value
            persist(nextTexts, nextBlobs)
            texts = nextTexts
            blobs = nextBlobs
        }
    }

    override suspend fun getBytes(namespace: String, key: String): ByteArray? {
        validate(namespace, key)
        return mutex.withLock {
            ensureLoaded()
            blobs[namespace]?.get(key)?.copyOf()
        }
    }

    override suspend fun putBytes(namespace: String, key: String, value: ByteArray) {
        validate(namespace, key)
        val stored = value.copyOf()
        mutex.withLock {
            ensureLoaded()
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            removeFromNamespace(nextTexts, namespace, key)
            nextBlobs.getOrPut(namespace) { mutableMapOf() }[key] = stored
            persist(nextTexts, nextBlobs)
            texts = nextTexts
            blobs = nextBlobs
        }
    }

    override suspend fun list(namespace: String, prefix: String): List<String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            ensureLoaded()
            val keys = mutableSetOf<String>()
            texts[namespace]?.keys?.let(keys::addAll)
            blobs[namespace]?.keys?.let(keys::addAll)
            keys.filter { it.startsWith(prefix) }.sorted()
        }
    }

    override suspend fun delete(namespace: String, key: String): Boolean {
        validate(namespace, key)
        return mutex.withLock {
            ensureLoaded()
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            val existed = removeFromNamespace(nextTexts, namespace, key) or
                removeFromNamespace(nextBlobs, namespace, key)
            if (existed) {
                persist(nextTexts, nextBlobs)
                texts = nextTexts
                blobs = nextBlobs
            }
            existed
        }
    }

    override suspend fun getStrings(namespace: String, keys: Collection<String>): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        for (key in keys) requireOfflineIdentifier(key, "key")
        if (keys.isEmpty()) return emptyMap()
        return mutex.withLock {
            ensureLoaded()
            val entries = texts[namespace] ?: return@withLock emptyMap()
            val result = LinkedHashMap<String, String>()
            for (key in keys) {
                if (key !in result) entries[key]?.let { result[key] = it }
            }
            result
        }
    }

    override suspend fun getAllStrings(namespace: String, prefix: String): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            ensureLoaded()
            val entries = texts[namespace] ?: return@withLock emptyMap()
            val result = LinkedHashMap<String, String>()
            for (key in entries.keys.filter { it.startsWith(prefix) }.sorted()) {
                result[key] = entries.getValue(key)
            }
            result
        }
    }

    override suspend fun readTextNamespace(namespace: String): Map<String, String> {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            ensureLoaded()
            check(blobs[namespace].isNullOrEmpty()) { "Invalid text namespace" }
            texts[namespace].orEmpty().toMap()
        }
    }

    override suspend fun putStrings(namespace: String, entries: Map<String, String>) {
        requireOfflineIdentifier(namespace, "namespace")
        for (key in entries.keys) requireOfflineIdentifier(key, "key")
        if (entries.isEmpty()) return
        mutex.withLock {
            ensureLoaded()
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            val textValues = nextTexts.getOrPut(namespace) { mutableMapOf() }
            for ((key, value) in entries) {
                removeFromNamespace(nextBlobs, namespace, key)
                textValues[key] = value
            }
            persist(nextTexts, nextBlobs)
            texts = nextTexts
            blobs = nextBlobs
        }
    }

    override suspend fun deleteAll(namespace: String, keys: Collection<String>): Int {
        requireOfflineIdentifier(namespace, "namespace")
        val distinct = LinkedHashSet<String>(keys.size)
        for (key in keys) {
            requireOfflineIdentifier(key, "key")
            distinct.add(key)
        }
        if (distinct.isEmpty()) return 0
        return mutex.withLock {
            ensureLoaded()
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            var removed = 0
            for (key in distinct) {
                val existed = removeFromNamespace(nextTexts, namespace, key) or
                    removeFromNamespace(nextBlobs, namespace, key)
                if (existed) removed++
            }
            if (removed > 0) {
                persist(nextTexts, nextBlobs)
                texts = nextTexts
                blobs = nextBlobs
            }
            removed
        }
    }

    override suspend fun deleteNamespace(namespace: String, prefix: String): Int {
        requireOfflineIdentifier(namespace, "namespace")
        return mutex.withLock {
            ensureLoaded()
            val keys = mutableSetOf<String>()
            texts[namespace]?.keys?.filterTo(keys) { it.startsWith(prefix) }
            blobs[namespace]?.keys?.filterTo(keys) { it.startsWith(prefix) }
            if (keys.isEmpty()) return@withLock 0
            val nextTexts = mutableTexts(texts)
            val nextBlobs = mutableBlobs(blobs)
            for (key in keys) {
                removeFromNamespace(nextTexts, namespace, key)
                removeFromNamespace(nextBlobs, namespace, key)
            }
            persist(nextTexts, nextBlobs)
            texts = nextTexts
            blobs = nextBlobs
            keys.size
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val raw = readDocument()
        if (raw == null) {
            texts = emptyMap()
            blobs = emptyMap()
            loaded = true
            return
        }
        val root = Json.parseToJsonElement(raw) as? JsonObject
            ?: throw IllegalArgumentException("Invalid local store file")
        if (root.requireLong("format") != 1L) throw IllegalArgumentException("Invalid local store file")
        val entries = root["entries"] as? JsonArray
            ?: throw IllegalArgumentException("Invalid local store file")
        val parsedTexts = mutableMapOf<String, MutableMap<String, String>>()
        val parsedBlobs = mutableMapOf<String, MutableMap<String, ByteArray>>()
        for (element in entries) {
            val entry = element as? JsonObject ?: throw IllegalArgumentException("Invalid local store file")
            val namespace = entry.requireString("namespace")
            val key = entry.requireString("key")
            validate(namespace, key)
            val text = entry["text"]
            val hex = entry["hex"]
            when {
                text is JsonPrimitive && text.isString && hex == null -> {
                    if (parsedBlobs[namespace]?.containsKey(key) == true) {
                        throw IllegalArgumentException("Invalid local store file")
                    }
                    val values = parsedTexts.getOrPut(namespace) { mutableMapOf() }
                    if (values.put(key, text.content) != null) {
                        throw IllegalArgumentException("Invalid local store file")
                    }
                }
                hex is JsonPrimitive && hex.isString && text == null -> {
                    if (parsedTexts[namespace]?.containsKey(key) == true) {
                        throw IllegalArgumentException("Invalid local store file")
                    }
                    val values = parsedBlobs.getOrPut(namespace) { mutableMapOf() }
                    if (values.put(key, decodeHex(hex.content)) != null) {
                        throw IllegalArgumentException("Invalid local store file")
                    }
                }
                else -> throw IllegalArgumentException("Invalid local store file")
            }
        }
        texts = parsedTexts
        blobs = parsedBlobs
        loaded = true
    }

    private fun persist(nextTexts: Map<String, Map<String, String>>, nextBlobs: Map<String, Map<String, ByteArray>>) {
        val document = buildJsonObject {
            put("format", 1)
            put("entries", buildJsonArray {
                for (namespace in nextTexts.keys.sorted()) {
                    val values = nextTexts.getValue(namespace)
                    for (key in values.keys.sorted()) {
                        val value = values.getValue(key)
                        add(buildJsonObject {
                            put("namespace", namespace)
                            put("key", key)
                            put("text", value)
                        })
                    }
                }
                for (namespace in nextBlobs.keys.sorted()) {
                    val values = nextBlobs.getValue(namespace)
                    for (key in values.keys.sorted()) {
                        val value = values.getValue(key)
                        add(buildJsonObject {
                            put("namespace", namespace)
                            put("key", key)
                            put("hex", encodeHex(value))
                        })
                    }
                }
            })
        }.toString()
        writeDocument(document)
    }

    private fun mutableTexts(source: Map<String, Map<String, String>>): MutableMap<String, MutableMap<String, String>> =
        source.mapValues { (_, values) -> values.toMutableMap() }.toMutableMap()

    private fun mutableBlobs(source: Map<String, Map<String, ByteArray>>): MutableMap<String, MutableMap<String, ByteArray>> =
        source.mapValues { (_, values) -> values.toMutableMap() }.toMutableMap()

    private fun <T> removeFromNamespace(
        source: MutableMap<String, MutableMap<String, T>>,
        namespace: String,
        key: String,
    ): Boolean {
        val values = source[namespace] ?: return false
        val existed = values.remove(key) != null
        if (values.isEmpty()) source.remove(namespace)
        return existed
    }

    private fun validate(namespace: String, key: String) {
        requireOfflineIdentifier(namespace, "namespace")
        requireOfflineIdentifier(key, "key")
    }
}
