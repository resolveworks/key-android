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
import works.resolve.key.snapshot
import works.resolve.key.sse
import works.resolve.key.summaries
import works.resolve.key.transcriptSse
import works.resolve.key.userEntry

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
    fun `named events apply in order and a later snapshot replaces the replica`() {
        server.enqueue(
            transcriptSse(
                snapshot(userEntry(1, "hello"), branch = "main"),
                "delta" to
                    """{"ops":[["p",["entries"],1,0,[${userEntry(
                        2,
                        "and more"
                    )}]]],"contextTokens":420}""",
                "delta" to """{"ops":[],"stats":{"contextWindow":200000}}""",
                snapshot(userEntry(7, "later"), before = 6, contextTokens = 55)
            )
        )

        val frames = runBlocking {
            withTimeout(5_000) { client.conversation(3).take(4).toList() }
        }

        assertEquals(listOf(1L), frames[0].view.entries.map { it.id })
        assertEquals(listOf(1L, 2L), frames[1].view.entries.map { it.id })
        assertEquals(frames[0].stats, frames[1].stats)
        assertEquals("main", frames[1].stats.branch)
        assertEquals(420L, frames[2].contextTokens)
        assertEquals(200000L, frames[2].stats.contextWindow)
        assertNull(frames[2].stats.branch)
        assertEquals(listOf(7L), frames[3].view.entries.map { it.id })
        assertEquals(6L, frames[3].view.before)
        assertEquals(55L, frames[3].contextTokens)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `queued text comes and goes with inbox deltas rather than transcript entries`() {
        server.enqueue(
            transcriptSse(
                snapshot(),
                "delta" to """{"ops":[["s",["docs","pi.inbox"],{"items":[
                    {"id":1,"mode":"steer","content":"first"},
                    {"id":2,"mode":"write","entry":{}},
                    {"id":3,"mode":"followUp","content":[{"type":"text","text":"next"}]}]}]]}"""
                    .lineSequence().joinToString("") { it.trim() },
                "delta" to """{"ops":[["p",["docs","pi.inbox","items"],0,1,[]],
                    ["p",["entries"],0,0,[${userEntry(4, "first")}]]]}"""
                    .lineSequence().joinToString("") { it.trim() }
            )
        )

        val frames = runBlocking {
            withTimeout(5_000) { client.conversation(3).take(3).toList() }
        }

        assertEquals(
            listOf(emptyList(), listOf("first", "next"), listOf("next")),
            frames.map { KeyDocs.queuedMessages(it.view) }
        )
        assertTrue(frames[1].view.entries.isEmpty())
        assertEquals(listOf(4L), frames[2].view.entries.map { it.id })
    }

    @Test
    fun `a reconnect starts with a new snapshot that need not overlap`() {
        server.enqueue(transcriptSse(snapshot(userEntry(1, "first"), branch = "main")))
        server.enqueue(transcriptSse(snapshot(userEntry(9, "after reconnect"), before = 4)))

        val frames = runBlocking {
            withTimeout(5_000) { client.conversation(3).take(2).toList() }
        }

        assertEquals(
            listOf(listOf(1L), listOf(9L)),
            frames.map { frame ->
                frame.view.entries.map { it.id }
            }
        )
        assertNull(frames.last().stats.branch)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a delta before the reconnect snapshot fails instead of editing the old replica`() {
        server.enqueue(transcriptSse(snapshot()))
        server.enqueue(transcriptSse("delta" to """{"ops":[],"contextTokens":20}"""))
        val frames = mutableListOf<Frame>()

        val error = assertFailsWith<KeyClientException> {
            runBlocking { withTimeout(5_000) { client.conversation(3).toList(frames) } }
        }

        assertTrue("corrupt delta event" in error.message.orEmpty())
        assertTrue(
            generateSequence<Throwable>(error) { it.cause }.any {
                "before snapshot" in it.message.orEmpty()
            }
        )
        assertEquals(1, frames.size)
        assertEquals(2, server.requestCount)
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

        assertTrue("corrupt unnamed event" in error.message!!)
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
        server.enqueue(transcriptSse(snapshot(userEntry(1, "hello"))))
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
