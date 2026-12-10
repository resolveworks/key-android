package works.resolve.key.net

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import works.resolve.key.WireTestHost
import works.resolve.key.snapshot
import works.resolve.key.sse
import works.resolve.key.summaries
import works.resolve.key.transcriptSse
import works.resolve.key.userEntry

class KeyClientSseTest : WireTestHost() {

    @Test
    fun `summaries replace the list both before and after a reconnect`() {
        server.enqueue(sse(summaries(1, 2), summaries(2)))
        server.enqueue(sse(summaries(3)))

        val received = runBlocking {
            withTimeout(5_000) { client.summaries().take(3).toList() }
        }

        assertEquals(
            listOf(listOf(1L, 2L), listOf(2L), listOf(3L)),
            received.map { list -> list.map { it.id } }
        )
        assertEquals(2, server.requestCount)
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
    fun `a frame that does not decode fails the flow instead of reconnecting`() {
        server.enqueue(sse(summaries(1), "{not json"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(5_000) { client.summaries().toList() }
            }
        }

        assertTrue("corrupt unnamed event" in error.message.orEmpty())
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
    fun `cancelling the collector cancels the pending SSE call`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val cancelled = CompletableDeferred<Unit>()
        val http = OkHttpClient.Builder().eventListener(
            object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.complete(Unit)
                }
            }
        ).build()
        val watching = KeyClient(server.url("/").toString(), http)

        runBlocking {
            withTimeout(5_000) {
                val watcher = launch { watching.summaries().collect { } }
                val request = withContext(Dispatchers.IO) {
                    server.takeRequest(5, TimeUnit.SECONDS)
                }
                assertNotNull(request)
                watcher.cancelAndJoin()
                cancelled.await()
            }
        }
    }
}
