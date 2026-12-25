package io.kotandem.benchmark.ktor

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.security.MessageDigest
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val QUERY = "SELECT id, username, avatar FROM kotandem.users WHERE id = ?"

private fun statement(directory: String): PreparedStatement {
    val properties = Properties().apply {
        setProperty("user", "kotandem_test")
        setProperty("sslmode", "disable")
        setProperty("socketFactory", "org.newsclub.net.unix.AFUNIXSocketFactory\$FactoryArg")
        setProperty("socketFactoryArg", "$directory/.s.PGSQL.5432")
        setProperty("prepareThreshold", "1")
    }
    return DriverManager.getConnection("jdbc:postgresql://localhost/postgres", properties).prepareStatement(QUERY)
}

private fun lookup(pool: ArrayBlockingQueue<PreparedStatement>, id: String): Map<String, String> {
    val query = pool.take()
    try {
        query.setString(1, id)
        query.executeQuery().use { rows ->
            check(rows.next())
            return mapOf("id" to rows.getString(1), "username" to rows.getString(2))
        }
    } finally {
        pool.add(query)
    }
}

/** 仅供同机压测，父进程通过标准输入提供临时令牌和可选的隔离库套接字目录。 */
fun main() = runBlocking<Unit> {
    val config = Json.parseToJsonElement(System.`in`.bufferedReader().readText()).jsonObject
    val auth = ("Bearer " + config.getValue("token").jsonPrimitive.content).encodeToByteArray()
    val pool = config["directory"]?.jsonPrimitive?.contentOrNull?.let { directory ->
        ArrayBlockingQueue<PreparedStatement>(4).apply { repeat(4) { add(statement(directory)) } }
    }
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        routing {
            post("/rpc/v1.user.get") {
                val header = call.request.headers["Authorization"].orEmpty()
                if (!MessageDigest.isEqual(header.encodeToByteArray(), auth)) {
                    return@post call.respondText("", status = HttpStatusCode.Unauthorized)
                }
                val input = try {
                    Json.decodeFromString<Map<String, String>>(call.receiveText())
                } catch (_: IllegalArgumentException) {
                    return@post call.respondText("", status = HttpStatusCode.BadRequest)
                }
                val id = input["id"]
                if (id != "10001" || input.size != 1) {
                    return@post call.respondText("", status = HttpStatusCode.Forbidden)
                }
                val result = if (pool == null) mapOf("id" to id, "username" to "Ada")
                else withContext(Dispatchers.IO) { lookup(pool, id) }
                call.respondText(Json.encodeToString(result), ContentType.Application.Json)
            }
        }
    }
    server.start(wait = false)
    val port = server.engine.resolvedConnectors().single().port
    println("""{"event":"server.ready","port":$port}""")
    awaitCancellation()
}
