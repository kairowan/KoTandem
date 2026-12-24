package io.kotandem.app.android.repository

import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import io.kotandem.app.client.proxy.RemoteAccountApi
import io.kotandem.app.client.repository.offlineProfiles
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.dto.SessionTokens
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/**
 * Project Name: KoTandem
 * Class Name: AndroidProfilesTest
 * Description: 断网时关闭并重新打开真实 Room 数据库和凭证，验证待提交意图跨实例恢复。
 */
class AndroidProfilesTest {
    private suspend fun awaitFinished(id: UUID): WorkInfo {
        val manager = WorkManager.getInstance(InstrumentationRegistry.getInstrumentation().targetContext)
        return withTimeout(30_000L) {
            checkNotNull(manager.getWorkInfoByIdFlow(id).first { it?.state?.isFinished == true })
        }
    }

    @Test
    fun remoteWorkRequiresConnectivityAndCanBeCancelledWhileForegroundOwnsQueue() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AndroidProfiles(context, "https://example.invalid", "network_user").use { client ->
            client.access.forget()
            client.access.login({ SessionTokens("a".repeat(64), "b".repeat(64), "c".repeat(64)) }) {}
            client.withProfiles { _, _ ->
                val id = client.scheduleBackgroundSync()
                val info = checkNotNull(WorkManager.getInstance(context).getWorkInfoByIdFlow(id).first())
                assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
                client.cancelBackgroundSync()
                assertEquals(WorkInfo.State.CANCELLED, awaitFinished(id).state)
            }
            client.access.forget()
        }
    }

    @Test
    fun replacesAndCancelsWaitingWorkWithoutConsumingWrites() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val subject = UUID.randomUUID().toString().replace("-", "").repeat(2)
        AndroidProfiles(context, "http://127.0.0.1:1", "cancel_user").use { client ->
            client.access.forget()
            client.access.login({ SessionTokens(subject, "b".repeat(64), "c".repeat(64)) }) {}
            client.withProfiles { profiles, _ ->
                profiles.enqueue("Pending")
                val first = client.scheduleBackgroundSync()
                val second = client.scheduleBackgroundSync()
                // REPLACE 可能已删除被替换的工作记录。
                val previous = WorkManager.getInstance(context).getWorkInfoByIdFlow(first).first()
                assertTrue(previous == null || previous.state == WorkInfo.State.CANCELLED)
                client.cancelBackgroundSync()
                assertEquals(WorkInfo.State.CANCELLED, awaitFinished(second).state)
                assertEquals(0, profiles.outstanding().single().attempts)
            }
            // 缺少已确认版本时必须停止，不得自动重试或丢弃写入。
            // 持有仓储超过后台等待期限，系统任务必须保留，且不得触发任何资料调用。
            val waiting = client.withProfiles { profiles, _ ->
                val id = client.scheduleBackgroundSync()
                withTimeout(20_000L) {
                    WorkManager.getInstance(context).getWorkInfoByIdFlow(id).first {
                        it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0
                    }
                }
                assertEquals(0, profiles.outstanding().single().attempts)
                id
            }
            val blocked = awaitFinished(waiting)
            assertEquals(WorkInfo.State.FAILED, blocked.state)
            assertEquals("blocked", blocked.outputData.getString("reason"))
            client.withProfiles { profiles, _ ->
                val pending = profiles.outstanding().single()
                assertEquals("CONFLICT", pending.state.name)
                assertEquals(1, pending.attempts)
                assertTrue(profiles.reapply(pending.id, 1))
            }
            // 本地端口不可达，Worker 应交还调度权并保留同一条可重试记录。
            val original = client.withProfiles { profiles, _ -> profiles.outstanding().single() }
            val retry = client.scheduleBackgroundSync()
            withTimeout(45_000L) {
                WorkManager.getInstance(context).getWorkInfoByIdFlow(retry).first {
                    it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount >= 2
                }
            }
            client.cancelBackgroundSync()
            assertEquals(WorkInfo.State.CANCELLED, awaitFinished(retry).state)
            client.withProfiles { profiles, _ ->
                val pending = profiles.outstanding().single()
                assertEquals("RETRY", pending.state.name)
                assertTrue(pending.attempts >= 2)
                assertTrue(pending.id == original.id && pending.idempotencyKey == original.idempotencyKey)
            }
            client.access.forget()
        }
    }

    @Test
    fun anotherSessionCannotBeOverwrittenWithoutConfirmingTheNewVersion() {
        val port = InstrumentationRegistry.getArguments().getString("koTestPort")?.toIntOrNull()
        assumeNotNull(port)
        val endpoint = "http://127.0.0.1:$port"
        val login = "conflict_" + UUID.randomUUID().toString().take(8)
        val password = UUID.randomUUID().toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        runBlocking {
            val remote = KoTandemClient(endpoint) { null }.use {
                val accounts = RemoteAccountApi(it)
                accounts.register(Credentials(login, password))
                accounts.login(Credentials(login, password))
            }
            AndroidProfiles(context, endpoint, login).use { client ->
                client.access.login(password)
                client.withProfiles { profiles, _ ->
                    profiles.get()
                    profiles.enqueue("Local")
                }
                KoTandemClient(endpoint) { remote.accessToken }.use { connection ->
                    val other = connection.offlineProfiles(InMemoryLocalStore(), endpoint, true, remote.userId)
                    other.get()
                    other.enqueue("Other")
                    other.flush()
                }
                val blocked = awaitFinished(client.scheduleBackgroundSync())
                assertEquals("blocked", blocked.outputData.getString("reason"))
                assertNull(client.recoverBackgroundSync())
                client.withProfiles { profiles, _ ->
                    val head = profiles.outstanding().single()
                    assertEquals("CONFLICT", head.state.name)
                    val latest = profiles.latest()
                    assertEquals("Other", latest.user.username)
                    assertTrue(profiles.reapply(head.id, latest.revision))
                    assertTrue(head.idempotencyKey != profiles.outstanding().single().idempotencyKey)
                }
                val recovered = checkNotNull(client.recoverBackgroundSync())
                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinished(recovered).state)
                client.withProfiles { profiles, _ -> assertEquals("Local", profiles.latest().user.username) }
                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinished(client.enqueueAndSchedule("Next")).state)
                client.withProfiles { profiles, _ -> assertEquals("Next", profiles.cached()?.username) }
                client.access.logout()
            }
        }
    }

    @Test
    fun syncWithTemporaryBackend() {
        val port = InstrumentationRegistry.getArguments().getString("koTestPort")?.toIntOrNull()
        assumeNotNull(port)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = "http://127.0.0.1:$port"
        val login = "android_" + UUID.randomUUID().toString().take(8)
        val password = UUID.randomUUID().toString()
        fun open() = AndroidProfiles(context, endpoint, login)
        runBlocking {
            KoTandemClient(endpoint) { null }.use {
                RemoteAccountApi(it).register(Credentials(login, password))
            }
            open().use { client ->
                client.access.login(password)
                client.withProfiles { profiles, _ -> assertEquals("Member", profiles.get().username) }
            }
            open().use { client ->
                client.withProfiles { profiles, _ ->
                    assertEquals("Member", profiles.cached()?.username)
                    profiles.enqueue("Android")
                }
            }
            val stale = open().use { client ->
                client.withProfiles { _, _ ->
                    val scheduled = client.scheduleBackgroundSync()
                    client.access.logout()
                    client.access.login(password)
                    scheduled
                }
            }
            assertEquals("stale_task", awaitFinished(stale).outputData.getString("reason"))
            val scheduled = open().use { client ->
                client.withProfiles { profiles, _ -> assertEquals(0, profiles.outstanding().single().attempts) }
                client.scheduleBackgroundSync()
            }
            assertEquals(WorkInfo.State.SUCCEEDED, awaitFinished(scheduled).state)
            open().use { client ->
                client.withProfiles { profiles, sync ->
                    assertEquals("Android", profiles.cached()?.username)
                    profiles.enqueue("Foreground")
                    sync.drain()
                    assertEquals("Foreground", profiles.watch().first().username)
                    assertEquals(0, profiles.outstanding().size)
                }
                client.access.logout()
            }
        }
    }

    @Test
    fun reopenOfflineAccount() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun open() = AndroidProfiles(context, "http://127.0.0.1:1", "test_user")
        val subject = UUID.randomUUID().toString().replace("-", "").repeat(2)
        open().use { first ->
            first.access.forget()
            first.access.login({ SessionTokens(subject, "b".repeat(64), "c".repeat(64)) }) {}
            first.withProfiles { profiles, _ -> profiles.enqueue("Pending") }
        }
        open().use { next ->
            next.withProfiles { profiles, _ -> assertEquals("Pending", profiles.outstanding().single().payload) }
            AndroidProfiles(context, "http://127.0.0.1:1", "other_user").use { other ->
                val otherSubject = UUID.randomUUID().toString().replace("-", "").repeat(2)
                other.access.forget()
                other.access.login({ SessionTokens(otherSubject, "d".repeat(64), "e".repeat(64)) }) {}
                other.withProfiles { profiles, _ -> profiles.enqueue("Keep") }
                assertTrue(next.clearLocalAccountData())
                assertTrue(!next.clearLocalAccountData())
                next.access.login({ SessionTokens(subject, "b".repeat(64), "c".repeat(64)) }) {}
                next.withProfiles { profiles, _ -> assertTrue(profiles.outstanding().isEmpty()) }
                next.access.forget()
                other.withProfiles { profiles, _ -> assertEquals("Keep", profiles.outstanding().single().payload) }
                assertTrue(other.clearLocalAccountData())
            }
        }
    }

    @Test
    fun startupRecoveryReusesWaitingWorkAndRollsBackFailedReplacement() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val endpoint = "https://example.invalid"
        val login = "recover_user"
        val subject = UUID.randomUUID().toString().replace("-", "").repeat(2)
        AndroidProfiles(context, endpoint, login).use { client ->
            client.clearLocalAccountData()
            client.access.login({ SessionTokens(subject, "b".repeat(64), "c".repeat(64)) }) {}
            assertNull(client.recoverBackgroundSync())

            client.withProfiles { profiles, _ -> profiles.enqueue("QueuedBeforeCrash") }
            val sessionId = checkNotNull(client.access.sessionId())
            val scope = syncScope(endpoint, login)
            val manager = WorkManager.getInstance(context)
            // 延迟前置任务，确保真实同步任务在模拟调度失败和取消前不会抢先执行完毕。
            val gate = OneTimeWorkRequestBuilder<ProfileSyncWorker>().setInitialDelay(1, TimeUnit.HOURS).build()
            val recovered = scheduleSync(context, scope, endpoint, login, sessionId) { request ->
                manager.beginUniqueWork(scope, ExistingWorkPolicy.REPLACE, gate).then(request).enqueue().await()
            }
            assertEquals(WorkInfo.State.BLOCKED, manager.getWorkInfoByIdFlow(recovered).first()?.state)
            assertEquals(recovered, client.recoverBackgroundSync())

            // 模拟新任务调度失败：不应破坏原有有效任务描述。
            val failed = runCatching {
                scheduleSync(context, scope, endpoint, login, sessionId) {
                    throw IllegalStateException("simulated enqueue failure")
                }
            }
            assertTrue(failed.isFailure)
            assertEquals(recovered, activeSyncId(context, scope, sessionId))

            client.clearLocalAccountData()
            assertEquals(WorkInfo.State.CANCELLED, awaitFinished(recovered).state)
            assertNull(client.access.sessionId())
        }
    }
}
