package works.resolve.key.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import works.resolve.key.WireTestHost
import works.resolve.key.assertJsonBody

class KeyClientPostTest : WireTestHost() {

    @Test
    fun `create posts the prompt and returns the id from the created response`() {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"conversation":12,"thinkingLevel":"high"}"""
            )
        )

        val conversation = runBlocking {
            client.createConversation("fix the login bug", "/home/johan/Projects/key")
        }

        assertEquals(12L, conversation)
        takePost("/api/conversations").assertJsonBody(
            """{"prompt":"fix the login bug","cwd":"/home/johan/Projects/key"}"""
        )
    }

    @Test
    fun `completion forces a host path prefix and tolerates null and extra fields`() {
        server.enqueue(
            MockResponse().setBody(
                """{"prefix":"ke","items":[{"value":"key/","label":"key/","description":"folder"}]}"""
            )
        )
        server.enqueue(MockResponse().setBody("null"))

        val result = runBlocking { client.complete("~/Projects", "ke") }
        assertEquals(listOf(CompletionItem("key/", "key/")), result?.items)
        takePost("/api/complete").assertJsonBody(
            """{"cwd":"~/Projects","text":"ke","force":true}"""
        )
        assertNull(runBlocking { client.complete("~/Projects", "no match") })
    }

    @Test
    fun `message posts the prompt to the conversation`() {
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.message(7, "and another thing") }

        takePost("/api/conversations/7/messages").assertJsonBody(
            """{"prompt":"and another thing"}"""
        )
    }

    @Test
    fun `dequeue posts with no body and returns the withdrawn text in order`() {
        server.enqueue(MockResponse().setBody("""{"messages":["one","two"],"extra":true}"""))

        assertEquals(listOf("one", "two"), runBlocking { client.dequeue(7) })
        assertEquals(0L, takePost("/api/conversations/7/dequeue").bodySize)
    }

    @Test
    fun `an invalid dequeue receipt is surfaced as a host failure`() {
        server.enqueue(MockResponse().setBody("""{"messages":null}"""))

        val error = assertFailsWith<KeyClientException> { runBlocking { client.dequeue(7) } }

        assertTrue("invalid dequeue receipt" in error.message.orEmpty())
    }

    @Test
    fun `acknowledge posts to the conversation with no body`() {
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.acknowledge(7) }

        val ack = takePost("/api/conversations/7/ack")
        assertEquals(0L, ack.bodySize)
        assertNull(ack.getHeader("Content-Type"))
    }

    @Test
    fun `abort posts to the conversation with no body`() {
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.abort(9) }

        assertEquals(0L, takePost("/api/conversations/9/abort").bodySize)
    }

    @Test
    fun `a refused POST surfaces the host status and body without replay`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("task queue exploded"))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"conversation":12}"""))

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(5_000) { client.createConversation("prompt", "/tmp") }
            }
        }

        assertTrue("500" in error.message.orEmpty())
        assertTrue("task queue exploded" in error.message.orEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a truncated POST response surfaces an IO failure without replay`() {
        server.enqueue(
            MockResponse().setBody("response body")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(MockResponse().setResponseCode(202))

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(5_000) { client.message(1, "prompt") }
            }
        }

        // Coroutine stack-trace recovery can insert a copy of the exception above its cause.
        assertTrue(
            generateSequence<Throwable>(error) { it.cause }.any { it is IOException },
            "expected an IOException beneath: $error"
        )
        assertEquals(1, server.requestCount)
    }

    private fun takePost(path: String): RecordedRequest {
        val request = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals(path, request.path)
        return request
    }
}
