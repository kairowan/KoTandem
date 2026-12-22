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
class JsonFileLocalStore(private val filePath: String) : LocalStore {
    private val mutex = Mutex()
    private var loaded = false
    private var texts: Map<String, Map<String, String>> = emptyMap()
    private var blobs: Map<String, Map<String, ByteArray>> = emptyMap()

    init {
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

    private fun ensureLoaded() {
        if (loaded) return
        val raw = readLocalFileText(filePath)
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
        writeLocalFileTextAtomically(filePath, document)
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
