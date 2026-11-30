package works.resolve.key.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import works.resolve.key.WireTestHost

class KeyClientSseTest : WireTestHost() {

    @Test
    fun `a dropped stream reconnects and the later frames still arrive`() {
        server.enqueue(sse(summaries(1)))
        server.enqueue(sse(summaries(1)))
        server.enqueue(sse(summaries(1, 2)))

        val received = runBlocking {
            withTimeout(20_000) { client.summaries().take(3).toList() }
        }

        assertEquals(3, received.size)
        assertEquals(3, server.requestCount)
        assertEquals(listOf(1L, 2L), received[2].map { it.id })
    }

    @Test
    fun `conversation frames arrive in order and replace the view`() {
        val opening = frame(userEntry("e1", "hello"))
        val grown = frame(userEntry("e1", "hello"), userEntry("e2", "and more"), stats = false)
        server.enqueue(sse(opening, grown))

        val frames = runBlocking {
            withTimeout(20_000) { client.conversation(3).take(2).toList() }
        }

        assertEquals(1, frames[0].view.entries.size)
        assertEquals(2, frames[1].view.entries.size)
        val first = frames[0].view.entries[0].model!!.single() as WireMessage.User
        assertEquals("hello", contentText(first.content))
        // The host sends stats on the first frame only: the later frame carries the context alone.
        assertEquals(100000L, frames[0].stats?.contextWindow)
        assertNull(frames[1].stats)
        assertEquals(420L, frames[1].contextTokens)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `comment pings are not frames`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: ${summaries(1)}\n\n: keepalive ping\ndata: ${summaries(1, 2)}\n\n")
        )

        val received = runBlocking {
            withTimeout(20_000) { client.summaries().take(2).toList() }
        }

        assertEquals(listOf(1L, 2L), received[1].map { it.id })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a frame that does not decode fails the flow instead of reconnecting`() {
        server.enqueue(sse(summaries(1), "{not json"))
        server.enqueue(sse(summaries(1)))

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(20_000) { client.summaries().toList() }
            }
        }

        assertTrue("corrupt frame" in error.message!!)
        // A reconnect would have asked the host again within the first 250 ms backoff.
        Thread.sleep(300)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a conversation that is not there fails the flow`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("no such conversation"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(20_000) { client.conversation(99).toList() }
            }
        }

        assertTrue("no such conversation" in error.message!!)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a 404 after frames ends the flow as complete`() {
        server.enqueue(sse(frame(userEntry("e1", "hello"))))
        server.enqueue(MockResponse().setResponseCode(404).setBody("no such conversation"))

        val frames = runBlocking {
            withTimeout(20_000) { client.conversation(3).toList() }
        }

        assertEquals(1, frames.size)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `cancelling the collector closes the stream and the requests settle`() {
        server.enqueue(sse(summaries(1)))

        runBlocking {
            val watcher = launch {
                client.summaries().collect { }
            }
            while (server.requestCount < 1) delay(50)
            watcher.cancelAndJoin()

            // Let any reconnect already in flight land, then prove none follows: the first backoff
            // steps (250, 500 ms) would have re-asked the host inside this window.
            delay(300)
            val settled = server.requestCount
            delay(900)
            assertEquals(settled, server.requestCount)
        }
    }
}
