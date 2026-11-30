package works.resolve.key.net

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class KeyClientSseTest {

    private val server = MockWebServer()
    private lateinit var client: KeyClient

    @BeforeTest
    fun start() {
        server.start()
        client = KeyClient(server.url("/").toString())
    }

    @AfterTest
    fun stop() {
        server.shutdown()
    }

    @Test
    fun `summaries parse data-only frames and a later frame replaces the snapshot`() {
        server.enqueue(sse(summaries(1)))
        server.enqueue(sse(summaries(1, 2)))

        val received = runBlocking {
            withTimeout(20_000) { client.summaries().take(2).toList() }
        }

        assertEquals(
            listOf(listOf(1L), listOf(1L, 2L)),
            received.map { list ->
                list.map { it.id }
            }
        )
        assertEquals(2, server.requestCount)
    }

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
        val grown = frame(userEntry("e1", "hello"), userEntry("e2", "and more"))
        server.enqueue(sse(opening, grown))

        val frames = runBlocking {
            withTimeout(20_000) { client.conversation(3).take(2).toList() }
        }

        assertEquals(1, frames[0].view.entries.size)
        assertEquals(2, frames[1].view.entries.size)
        val first = frames[0].view.entries[0].model!!.single() as WireMessage.User
        assertEquals("hello", contentText(first.content))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `stats arrive on the first frame and the later frame still carries its context`() {
        server.enqueue(
            sse(frame(userEntry("e1", "hello")), frame(userEntry("e1", "hello"), stats = false))
        )

        val frames = runBlocking {
            withTimeout(20_000) { client.conversation(3).take(2).toList() }
        }

        assertEquals(100000L, frames[0].stats?.contextWindow)
        assertNull(frames[1].stats)
        assertEquals(420L, frames[1].contextTokens)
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

    /** One SSE response carrying these frames, data-only framing, whose body then ends. */
    private fun sse(vararg frames: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(frames.joinToString("") { "data: $it\n\n" })

    /** One summaries frame: the ids stand for whole snapshots. */
    private fun summaries(vararg ids: Long): String = KeyJson.encodeToString(
        buildJsonArray {
            for (id in ids) {
                add(
                    buildJsonObject {
                        put("id", id)
                        put("label", "label $id")
                        put("cwd", "/home/johan/Projects/key")
                        put("depth", 0)
                        put("streaming", false)
                        put("attention", false)
                    }
                )
            }
        }
    )

    private fun userEntry(id: String, text: String): JsonObject = buildJsonObject {
        put("id", id)
        put("kind", "pi.user")
        put(
            "model",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", text)
                    }
                )
            }
        )
    }

    /** One transcript frame; the host omits the stats on frames where place and model held. */
    private fun frame(vararg entries: JsonObject, stats: Boolean = true): String =
        KeyJson.encodeToString(
            buildJsonObject {
                put(
                    "view",
                    buildJsonObject {
                        put("conversation", buildJsonObject { put("id", 3) })
                        put("entries", JsonArray(entries.toList()))
                        put("docs", buildJsonObject { })
                    }
                )
                if (stats) {
                    put("stats", buildJsonObject { put("contextWindow", 100000) })
                }
                put("contextTokens", if (stats) 12000 else 420)
            }
        )
}
