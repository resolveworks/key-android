package works.resolve.key

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyDocs

/**
 * The one MockWebServer host the wire tests run against: a real socket, a real [KeyClient], and
 * the bodies as the host really sends them. The view model tests use the same event builders, with a dispatcher rather than a queue.
 */
abstract class WireTestHost {

    protected val server = MockWebServer()
    protected lateinit var client: KeyClient

    @BeforeTest
    fun startHost() {
        server.start()
        client = KeyClient(server.url("/").toString())
    }

    @AfterTest
    fun stopHost() {
        server.shutdown()
    }
}

internal fun RecordedRequest.assertJsonBody(expected: String) {
    assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(body.readUtf8()))
}

internal fun sse(vararg frames: String): MockResponse = sseResponse(
    frames.joinToString("") { "data: $it\n\n" }
)

internal fun transcriptSse(vararg events: Pair<String, String>): MockResponse = sseResponse(
    events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
)

private fun sseResponse(body: String): MockResponse = MockResponse()
    .setResponseCode(200)
    .setHeader("Content-Type", "text/event-stream")
    .setBody(body)

internal fun summaries(
    vararg ids: Long,
    streaming: Set<Long> = emptySet(),
    attention: Set<Long> = emptySet(),
    inRing: Set<Long> = emptySet()
): String = ids.joinToString(",", "[", "]") { id ->
    buildJsonObject {
        put("id", id)
        put("title", "title $id")
        put("role", "root")
        put("cwd", "/home/johan/Projects/key")
        put("depth", 0)
        put("streaming", id in streaming)
        put("attention", id in attention)
        put("inRing", id in inRing)
    }.toString()
}

internal fun userEntry(id: Long, text: String, conversationId: Long = 3): JsonObject =
    buildJsonObject {
        put("id", id)
        put("conversationId", conversationId)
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

internal fun snapshot(
    vararg entries: JsonObject,
    conversationId: Long = 3,
    before: Long? = null,
    contextTokens: Long = 12000,
    branch: String? = null,
    cwd: String? = null,
    model: KeyDocs.AgentModel? = null,
    thinkingLevel: String? = null
): Pair<String, String> = "snapshot" to buildJsonObject {
    put(
        "view",
        buildJsonObject {
            put("conversation", buildJsonObject { put("id", conversationId) })
            put("entries", JsonArray(entries.toList()))
            put(
                "docs",
                buildJsonObject {
                    if (cwd != null || model != null || thinkingLevel != null) {
                        put(
                            "pi.agent",
                            buildJsonObject {
                                cwd?.let { put("cwd", it) }
                                thinkingLevel?.let { put("thinkingLevel", it) }
                                model?.let {
                                    put(
                                        "model",
                                        buildJsonObject {
                                            put("provider", it.provider)
                                            put("modelId", it.modelId)
                                        }
                                    )
                                }
                            }
                        )
                    }
                }
            )
            before?.let { put("before", it) }
        }
    )
    put(
        "stats",
        buildJsonObject {
            put("contextWindow", 100000)
            branch?.let { put("branch", it) }
        }
    )
    put("contextTokens", contextTokens)
}.toString()
