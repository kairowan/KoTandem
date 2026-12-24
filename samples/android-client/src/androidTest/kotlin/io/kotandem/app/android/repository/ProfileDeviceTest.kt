package io.kotandem.app.android.repository

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.offline.queue.MutationState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/**
 * Project Name: KoTandem
 * Class Name: ProfileDeviceTest
 * Description: 两台独立模拟器共用临时账号，验证重启后的连续补读、离线冲突和人工确认。
 */
class ProfileDeviceTest {
    private fun password(pipe: File): String {
        val descriptor = Os.open(pipe.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
        try {
            val input = StructPollfd().apply {
                fd = descriptor
                events = OsConstants.POLLIN.toShort()
            }
            check(Os.poll(arrayOf(input), 10_000) == 1) { "Test credential unavailable" }
            val bytes = ByteArray(48)
            check(Os.read(descriptor, bytes, 0, bytes.size) == bytes.size)
            return bytes.decodeToString()
        } finally {
            Os.close(descriptor)
        }
    }

    @Test
    fun synchronizeDevices() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("koTestPort")?.toIntOrNull()
        val stage = args.getString("koDeviceStage")
        assumeNotNull(port, stage)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = "http://127.0.0.1:$port"
        val login = "device_user"
        val manager = WorkManager.getInstance(context)
        suspend fun finished(id: UUID): WorkInfo = checkNotNull(
            manager.getWorkInfoByIdFlow(id).first { it?.state?.isFinished == true },
        )

        runBlocking {
            withTimeout(45_000L) {
                AndroidProfiles(context, endpoint, login).use { client ->
                    if (stage == "queue" || stage == "change") {
                        // 仅通过应用私有的命名管道读取临时密码，避免进入命令行和测试报告。
                        val password = password(File(context.cacheDir, "ko-device-pipe"))
                        if (stage == "queue") {
                            KoTandemClient(endpoint) { null }.use {
                                RemoteAccountApi(it).register(Credentials(login, password))
                            }
                        }
                        client.access.forget()
                        client.access.login(password)
                    }
                    when (stage) {
                        "queue" -> client.withProfiles { profiles, _ ->
                            assertEquals("Member", profiles.watch().first().username)
                            profiles.enqueue("Local")
                        }
                        "change" -> client.withProfiles { profiles, _ ->
                            profiles.get()
                            profiles.enqueue("PeerOne")
                            profiles.enqueue("PeerTwo")
                            profiles.flush()
                            assertEquals("PeerTwo", profiles.watch().first().username)
                        }
                        "resolve" -> {
                            client.withProfiles { profiles, _ ->
                                // 缺少原游标时只会收到最新快照，无法读到两个连续版本。
                                assertEquals("Member", profiles.cached()?.username)
                                val updates = profiles.watch().take(2).toList()
                                assertEquals(listOf("PeerOne", "PeerTwo"), updates.map { it.username })
                            }
                            val blocked = finished(checkNotNull(client.recoverBackgroundSync()))
                            assertEquals("blocked", blocked.outputData.getString("reason"))
                            client.withProfiles { profiles, _ ->
                                val head = profiles.outstanding().single()
                                assertEquals(MutationState.CONFLICT, head.state)
                                val latest = profiles.latest()
                                assertEquals("PeerTwo", latest.user.username)
                                assertTrue(profiles.reapply(head.id, latest.revision))
                            }
                            val result = finished(checkNotNull(client.recoverBackgroundSync()))
                            assertEquals(WorkInfo.State.SUCCEEDED, result.state)
                            client.access.logout()
                        }
                        "confirm" -> {
                            client.withProfiles { profiles, _ ->
                                assertEquals("PeerTwo", profiles.cached()?.username)
                                assertEquals("Local", profiles.watch().first().username)
                                assertEquals("Local", profiles.cached()?.username)
                                assertTrue(profiles.outstanding().isEmpty())
                            }
                            client.access.logout()
                        }
                        else -> error("Invalid device stage")
                    }
                }
            }
        }
    }
}
