package works.resolve.key.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import works.resolve.key.WireTestHost

class KeyClientPostTest : WireTestHost() {

    @Test
    fun `create posts the prompt and returns the id from the created response`() {
        server.enqueue(
            MockResponse().setResponseCode(201).setHeader("Location", "/api/conversations/12")
                .setBody(
                    """{"conversation":12,"model":{"provider":"faux","modelId":"flash"},"thinkingLevel":"high"}"""
                )
        )

        val conversation = runBlocking {
            client.createConversation("fix the login bug", "/home/johan/Projects/key")
        }

        assertEquals(12L, conversation)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations", request.path)
        assertEquals(
            """{"prompt":"fix the login bug","cwd":"/home/johan/Projects/key"}""",
            request.body.readUtf8()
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
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/complete", request.path)
        assertEquals("""{"cwd":"~/Projects","text":"ke","force":true}""", request.body.readUtf8())
        assertEquals(null, runBlocking { client.complete("~/Projects", "no match") })
    }

    @Test
    fun `message posts the prompt to the conversation`() {
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.message(7, "and another thing") }

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations/7/messages", request.path)
        assertEquals("""{"prompt":"and another thing"}""", request.body.readUtf8())
    }

    @Test
    fun `dequeue posts with no body and returns the withdrawn text in order`() {
        server.enqueue(MockResponse().setBody("""{"messages":["one","two"],"extra":true}"""))
        server.enqueue(MockResponse().setBody("""{"messages":[]}"""))

        assertEquals(listOf("one", "two"), runBlocking { client.dequeue(7) })
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations/7/dequeue", request.path)
        assertEquals("", request.body.readUtf8())
        assertEquals(emptyList(), runBlocking { client.dequeue(7) })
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

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations/7/ack", request.path)
        assertEquals(0L, request.bodySize)
        assertEquals(null, request.getHeader("Content-Type"))
    }

    @Test
    fun `abort posts to the conversation with no body`() {
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.abort(9) }

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations/9/abort", request.path)
        assertEquals("", request.body.readUtf8())

        // A fresh client off a slash-terminated base url still posts one clean path.
        runBlocking { KeyClient(server.url("/").toString()).abort(1) }
        assertEquals("/api/conversations/1/abort", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `a refused answer fails with the host's own body`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("task queue exploded"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking { client.createConversation("prompt", "/tmp") }
        }

        assertTrue("500" in error.message!!)
        assertTrue("task queue exploded" in error.message!!)
    }

    @Test
    fun `a host that will not connect fails as its own exception`() {
        val unreachable = KeyClient("http://127.0.0.1:1")

        val error = assertFailsWith<KeyClientException> {
            runBlocking {
                withTimeout(10_000) { unreachable.message(1, "prompt") }
            }
        }

        // Coroutines' stack-trace recovery may copy a cross-thread failure through this
        // exception's own (message, cause) constructor before the test sees it, so the IO
        // failure can sit beneath the copy rather than directly as the cause.
        assertTrue(
            generateSequence<Throwable>(error) { it.cause }.any { it is IOException },
            "expected an IOException beneath: $error"
        )
    }

    @Test
    fun `a base url that is not a url refuses construction`() {
        assertFailsWith<IllegalArgumentException> { KeyClient("key host on the wall") }
    }
}
