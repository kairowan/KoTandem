package io.kotandem.core.lifecycle

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * Project Name: KoTandem
 * Class Name: ModulesTest
 * Description: 验证应用级依赖的预检、显式替换、隔离、启动回滚与取消清理。
 */
class ModulesTest {
    private val storage = ModuleKey<Any>("storage")
    private val service = ModuleKey<Any>("service")

    @Test
    fun planIsPureAndOverrideReplacesTheFactory() = runTest {
        val replacement = Any()
        var creations = 0
        val install: Modules.() -> Unit = {
            provide(service, storage) { this[storage] }
            provide(storage) { fail("Replaced factory ran") }
            provide(storage, replace = true) {
                creations++
                replacement
            }
        }
        assertEquals(listOf("storage", "service"), moduleOrder(install))
        assertEquals(0, creations)
        val expired = withModules(install) {
            assertSame(replacement, this[service])
            assertSame(this[service], this[storage])
            this
        }
        assertFailsWith<IllegalStateException> { expired[storage] }
        withModules(install) { assertSame(replacement, this[storage]) }
        assertEquals(2, creations)
    }

    @Test
    fun rejectsInvalidGraphsAndUndeclaredAccess() = runTest {
        val other = ModuleKey<String>("storage")
        assertFailsWith<IllegalArgumentException> {
            moduleOrder {
                provide(storage) { Any() }
                provide(other) { "wrong" }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            moduleOrder { provide(storage, replace = true) { Any() } }
        }
        assertFailsWith<IllegalArgumentException> {
            moduleOrder {
                provide(storage) { Any() }
                provide(service, other) { this[other] }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            withModules({
                provide(storage) { Any() }
                provide(service) { this[storage] }
            }) { fail() }
        }
    }

    @Test
    fun failedStartupKeepsPrimaryFailureAndAllCleanupErrors() = runTest {
        val failure = assertFailsWith<IllegalStateException> {
            withModules({
                provide(storage, close = { error("close storage") }) { Any() }
                provide(service, storage, close = { error("close service") }) { Any() }
                provide(ModuleKey<Any>("fault"), service) { error("factory") }
            }) { fail() }
        }
        assertEquals("factory", failure.message)
        assertEquals(listOf("close service", "close storage"), failure.suppressedExceptions.map { it.message })
    }

    @Test
    fun cancellationWaitsForSuspendingCleanup() = runTest {
        val ready = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val job = launch {
            withModules({
                provide(service, storage, close = {
                    delay(10)
                    order.add("service")
                }) { Any() }
                provide(storage, close = { order.add("storage") }) { Any() }
            }) {
                ready.complete(Unit)
                awaitCancellation()
            }
        }
        ready.await()
        job.cancelAndJoin()
        assertEquals(listOf("service", "storage"), order)
    }
}
