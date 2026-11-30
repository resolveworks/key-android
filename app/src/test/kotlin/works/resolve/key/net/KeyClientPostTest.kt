package works.resolve.key.net

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class KeyClientPostTest {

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
    fun `run posts the prompt and answers the conversation it minted`() {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"conversation": 12}"""))

        val conversation =
            runBlocking { client.run("fix the login bug", "/home/johan/Projects/key") }

        assertEquals(12L, conversation)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/run", request.path)
        assertEquals(
            """{"prompt":"fix the login bug","cwd":"/home/johan/Projects/key"}""",
            request.body.readUtf8()
        )
    }

    @Test
    fun `resolveCwd posts the path and answers the host's directory`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"cwd":"/home/johan/Projects/key"}""")
        )

        val cwd = runBlocking { client.resolveCwd("./key") }

        assertEquals("/home/johan/Projects/key", cwd)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/cwd", request.path)
        assertEquals("""{"path":"./key"}""", request.body.readUtf8())
    }

    @Test
    fun `resolveCwd carries the directory a relative path is relative to`() {
        server.enqueue(
            MockResponse().setResponseCode(
                200
            ).setBody("""{"cwd":"/home/johan/Projects/key/app"}""")
        )

        val cwd = runBlocking { client.resolveCwd("app", "/home/johan/Projects/key") }

        assertEquals("/home/johan/Projects/key/app", cwd)
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(
            """{"path":"app","cwd":"/home/johan/Projects/key"}""",
            request.body.readUtf8()
        )
    }

    @Test
    fun `a directory the host will not resolve fails with its own words`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("ENOENT: no such directory"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking { client.resolveCwd("/nowhere") }
        }

        assertTrue("ENOENT: no such directory" in error.message!!)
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
    fun `abort posts to the conversation with no body`() {
        server.enqueue(MockResponse().setResponseCode(202))

        runBlocking { client.abort(9) }

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/conversations/9/abort", request.path)
        assertEquals("", request.body.readUtf8())
    }

    @Test
    fun `a refused answer fails with the host's own body`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("task queue exploded"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking { client.run("prompt", "/tmp") }
        }

        assertTrue("500" in error.message!!)
        assertTrue("task queue exploded" in error.message!!)
    }

    @Test
    fun `a 4xx answer fails the same way`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))

        val error = assertFailsWith<KeyClientException> {
            runBlocking { client.message(3, "prompt") }
        }

        assertTrue("404" in error.message!!)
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
    fun `a base url with a trailing slash still posts one clean path`() {
        server.enqueue(MockResponse().setResponseCode(202))
        val slashed = KeyClient(server.url("/").toString())

        runBlocking { slashed.abort(1) }

        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/api/conversations/1/abort", request.path)
    }

    @Test
    fun `a base url that is not a url refuses construction`() {
        assertFailsWith<IllegalArgumentException> { KeyClient("key host on the wall") }
    }
}
