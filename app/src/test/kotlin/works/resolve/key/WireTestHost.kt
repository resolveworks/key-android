package works.resolve.key

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyJson

/**
 * The one MockWebServer host the wire tests run against: a real socket, a real [KeyClient], and
 * the bodies as the host really sends them. The post and stream tests extend this; the view model
 * test keeps its own copy because it answers through a dispatcher rather than a queue.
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

    /** One SSE response carrying these frames, data-only framing, whose body then ends. */
    protected fun sse(vararg frames: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(frames.joinToString("") { "data: $it\n\n" })

    /** One summaries frame: the ids stand for whole snapshots. Single-line, as SSE data must be. */
    protected fun summaries(vararg ids: Long): String = ids.joinToString(",", "[", "]") { id ->
        buildJsonObject {
            put("id", id)
            put("label", "label $id")
            put("cwd", "/home/johan/Projects/key")
            put("depth", 0)
            put("streaming", false)
            put("attention", false)
        }.toString()
    }

    protected fun userEntry(id: String, text: String): JsonObject = buildJsonObject {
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
    protected fun frame(vararg entries: JsonObject, stats: Boolean = true): String =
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
