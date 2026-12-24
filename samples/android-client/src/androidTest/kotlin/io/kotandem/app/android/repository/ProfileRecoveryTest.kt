package io.kotandem.app.android.repository

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.app.client.proxy.RemoteUserApi
import io.kotandem.client.transport.IdempotentRpcClient
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.api.updateVersionedMethod
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.offline.queue.MutationState
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/**
 * Project Name: KoTandem
 * Class Name: ProfileRecoveryTest
 * Description: 跨进程验证未调度队列恢复、未确认写入重放和过期凭证轮换。
 */
class ProfileRecoveryTest {
    @Test
    fun recoverAcrossProcesses() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("koTestPort")?.toIntOrNull()
        val stage = args.getString("koStage")
        assumeNotNull(port, stage)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = "http://127.0.0.1:$port"
        val unconfirmed = args.getString("koUnconfirmed") == "true"
        val retry = args.getString("koRetry") == "true"
        val login = when {
            retry -> "retry_user"
            unconfirmed -> "unconfirmed_user"
            else -> "restart_user"
        }
        val process = context.getSharedPreferences("test_restart", 0)
        runBlocking {
            AndroidProfiles(context, endpoint, login).use { client ->
                when (stage) {
                    "queue" -> {
                        val password = UUID.randomUUID().toString()
                        KoTandemClient(endpoint) { null }.use {
                            RemoteAccountApi(it).register(Credentials(login, password))
                        }
                        client.access.forget()
                        client.access.login(password)
                        client.withProfiles { profiles, _ ->
                            profiles.get()
                            profiles.enqueue("Restored")
                            if (unconfirmed) {
                                // 用队首原键提交到真实后端，保留 Room 队首，模拟确认未落盘时进程退出。
                                val item = profiles.outstanding().single()
                                client.access.run { subject, token ->
                                    KoTandemClient(endpoint) { token }.use { connection ->
                                        val rpc = IdempotentRpcClient(connection, updateVersionedMethod, item.idempotencyKey)
                                        RemoteUserApi(rpc).updateVersioned(
                                            subject, UpdateUserRequest(item.payload), checkNotNull(item.expectedVersion),
                                        )
                                    }
                                }
                            }
                        }
                        check(process.edit().putInt("pid", Process.myPid()).commit())
                    }
                    "retry" -> {
                        // 宿主已断开回环转发。等真实传输失败后再结束进程，让系统保留退避任务。
                        val work = checkNotNull(client.recoverBackgroundSync())
                        withTimeout(30_000L) {
                            WorkManager.getInstance(context).getWorkInfoByIdFlow(work).first {
                                it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0
                            }
                        }
                        client.withProfiles { profiles, _ ->
                            val head = profiles.outstanding().single()
                            assertEquals(MutationState.RETRY, head.state)
                            assertEquals(1, head.attempts)
                        }
                        check(process.edit().putInt("pid", Process.myPid()).putString("work", work.toString()).commit())
                    }
                    "resume" -> {
                        val previous = process.getInt("pid", 0)
                        assertTrue(previous > 0 && previous != Process.myPid())
                        val session = checkNotNull(client.access.sessionId())
                        // 重启后直接观察原任务，避免主动补调掩盖系统任务丢失。
                        val work = if (retry) UUID.fromString(checkNotNull(process.getString("work", null)))
                        else checkNotNull(client.recoverBackgroundSync())
                        val result = withTimeout(30_000L) {
                            WorkManager.getInstance(context).getWorkInfoByIdFlow(work).first { it?.state?.isFinished == true }
                        }
                        assertEquals(WorkInfo.State.SUCCEEDED, result?.state)
                        assertTrue(session == client.access.sessionId())
                        client.withProfiles { profiles, _ ->
                            assertTrue(profiles.outstanding().isEmpty())
                            assertEquals("Restored", profiles.cached()?.username)
                        }
                        client.clearLocalAccountData()
                    }
                    else -> error("Invalid stage")
                }
            }
        }
    }
}
