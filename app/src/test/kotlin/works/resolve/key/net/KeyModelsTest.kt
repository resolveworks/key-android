package works.resolve.key.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The host's wire spelling, pinned: the field names, roles and discriminators that a rename on
 * either side of the socket would break. Every case decodes what the host really sends.
 */
class KeyModelsTest {

    @Test
    fun `a summaries frame decodes into the snapshot list`() {
        val frame = """
            [{"id": 7, "title": "fix the login bug", "role": "root", "cwd": "/home/johan/Projects/key",
              "depth": 0, "streaming": true, "attention": true, "extra": 42},
             {"id": 9, "title": "run the tests", "role": "worker", "depth": 1,
              "streaming": false, "attention": false}]
        """.trimIndent()

        assertEquals(
            listOf(
                Summary(
                    7,
                    "fix the login bug",
                    "root",
                    "/home/johan/Projects/key",
                    0,
                    true,
                    true
                ),
                Summary(9, "run the tests", "worker", null, 1, false, false)
            ),
            KeyJson.decodeFromString<List<Summary>>(frame)
        )
    }

    @Test
    fun `a hidden main default is not replaced with a catalog or subagent model`() {
        val catalog = """
            {
              "selections": {
                "root": {"scope": [{"provider": "faux", "modelId": "flash"}]},
                "subagent": {"scope": [], "default": {"provider": "faux", "modelId": "flash"}}
              },
              "models": [{"provider": "faux", "id": "flash", "contextWindow": 100000}]
            }
        """.trimIndent()
        val options = KeyJson.decodeFromString<ModelCatalog>(catalog).options(ConversationRole.ROOT)
        assertNull(options.defaultPreview)
    }

    @Test
    fun `a transcript frame decodes the roles and the block types the host spells`() {
        val frame = KeyJson.decodeFromString<Frame>(frameJson)

        val assistant = frame.view.entries[0].model!!.single() as WireMessage.Assistant
        val content = assistant.content
        assertEquals("Where does login live?", (content[0] as WireContent.ThinkingBlock).thinking)
        assertEquals("Let me look at the routes.", (content[1] as WireContent.TextBlock).text)
        // pi-ai spells this type "toolCall"; the UI reads the arguments for the call label.
        val call = content[2] as WireContent.ToolCallBlock
        assertEquals("call_1", call.id)
        assertEquals("read", call.name)
        assertEquals(
            "src/routes/login.ts",
            call.arguments.jsonObject["path"]!!.jsonPrimitive.content
        )

        assertIs<WireContent.ImageBlock>(content[3])

        // ...and this role "toolResult": camelCase, unlike the entry kind's kebab case.
        val result = frame.view.entries[1].model!!.single() as WireMessage.ToolResult
        assertEquals("call_1", result.toolCallId)
        assertEquals("read", result.toolName)
        assertTrue(result.isError)
    }

    @Test
    fun `contentText joins the text blocks of an array and says nothing of anything else`() {
        val array = """
            [{"type": "text", "text": "one"},
             {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="},
             {"type": "text", "text": "two"}]
        """.trimIndent()

        assertEquals("one\ntwo", contentText(KeyJson.decodeFromString<JsonElement>(array)))
        assertEquals("", contentText(JsonPrimitive(3)))
        assertEquals("", contentText(JsonNull))
    }

    /** A frame as the host really sends one: the roles and block types. */
    private val frameJson = """
        {
          "view": {
            "conversation": {"id": 7},
            "entries": [
              {"id": 80, "conversationId": 7, "kind": "pi.assistant",
               "model": [{
                 "role": "assistant",
                 "content": [
                   {"type": "thinking", "thinking": "Where does login live?"},
                   {"type": "text", "text": "Let me look at the routes."},
                   {"type": "toolCall", "id": "call_1", "name": "read",
                    "arguments": {"path": "src/routes/login.ts"}},
                   {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="}],
                 "stopReason": "toolUse"}]},
              {"id": 81, "conversationId": 7, "kind": "pi.tool-result",
               "model": [{
                 "role": "toolResult", "toolCallId": "call_1", "toolName": "read",
                 "content": [{"type": "text", "text": "src/routes/login.ts: 120 lines"}],
                 "isError": true}]}
            ],
            "docs": {}
          },
          "stats": {"branch": "agent/wire", "contextWindow": 200000},
          "contextTokens": 12400
        }
    """.trimIndent()
}
