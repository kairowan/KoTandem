package io.kotandem.cache.redis.store

private val respCrlf = "\r\n".encodeToByteArray()

/** 把一条命令编码为 RESP 数组帧，字节参数原样发送。 */
internal fun encodeRespCommand(vararg args: Any): ByteArray = encodeRespCommands(listOf(args.toList()))

/** 把多条命令编码为一个字节数组，用于在一次写出中完成 pipeline。 */
internal fun encodeRespCommands(commands: List<List<Any>>): ByteArray {
    val chunks = ArrayList<ByteArray>()
    for (command in commands) {
        chunks += "*${command.size}\r\n".encodeToByteArray()
        for (arg in command) {
            val bytes = when (arg) {
                is ByteArray -> arg
                is String -> arg.encodeToByteArray()
                else -> throw IllegalArgumentException("Unsupported RESP argument")
            }
            chunks += "\$${bytes.size}\r\n".encodeToByteArray()
            chunks += bytes
            chunks += respCrlf
        }
    }
    val result = ByteArray(chunks.sumOf { it.size })
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(result, destinationOffset = offset)
        offset += chunk.size
    }
    return result
}
