package io.kotandem.client.transport

import io.ktor.websocket.Frame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: SubscriptionFrameTest
 * Description: 区分 WebSocket 对端关闭引起的通道取消和订阅收集者主动取消。
 */
class SubscriptionFrameTest {
    @Test
    fun cancelledTransportIsRecoverableOnlyWhileCollecting() = runTest {
        val channel = Channel<Frame>()
        channel.cancel()
        assertFailsWith<IOException> { channel.receiveSubscriptionFrame() }
        assertFailsWith<CancellationException> {
            coroutineScope {
                cancel()
                channel.receiveSubscriptionFrame()
            }
        }
    }
}
