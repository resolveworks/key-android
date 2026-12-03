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
              "depth": 0, "streaming": true, "attention": true},
             {"id": 9, "title": "run the tests", "role": "worker", "depth": 1, "streaming": false, "attention": false}]
        """.trimIndent()

        assertEquals(
            listOf(
                Summary(7, "fix the login bug", "root", "/home/johan/Projects/key", 0, true, true),
                // A conversation nobody configured yet has no directory, and needs no attention.
                Summary(9, "run the tests", "worker", null, 1, false, false)
            ),
            KeyJson.decodeFromString<List<Summary>>(frame)
        )
    }

    @Test
    fun `a main model preview does not substitute a catalog or subagent model`() {
        val catalog = """
            {
              "selections": {
                "root": {"scope": [{"provider": "faux", "modelId": "flash"}]},
                "subagent": {"scope": [], "default": {"provider": "faux", "modelId": "flash"}}
              },
              "models": [{"provider": "faux", "id": "flash", "contextWindow": 100000}]
            }
        """.trimIndent()
        assertNull(KeyJson.decodeFromString<ModelCatalog>(catalog).mainDefaults())

        val unavailable = """
            {
              "selections": {"root": {"default": {"provider": "faux", "modelId": "flash"}}},
              "models": []
            }
        """.trimIndent()
        assertEquals(
            NewConversationDefaults(KeyDocs.AgentModel("faux", "flash")),
            KeyJson.decodeFromString<ModelCatalog>(unavailable).mainDefaults()
        )
    }

    @Test
    fun `a transcript frame decodes the roles and the block types the host spells`() {
        val frame = KeyJson.decodeFromString<Frame>(frameJson)

        assertEquals(7L, frame.view.conversation.id)
        assertEquals("agent/wire", frame.stats.branch)
        assertEquals(200000L, frame.stats.contextWindow)
        assertEquals(12400L, frame.contextTokens)

        val assistant = frame.view.entries[0].model!!.single() as WireMessage.Assistant
        val content = assistant.content
        assertEquals("Where does login live?", (content[0] as WireContent.ThinkingBlock).thinking)
        assertEquals("Let me look at the routes.", (content[1] as WireContent.TextBlock).text)
        // pi-ai spells this type "toolCall"; its arguments stay JSON the UI previews, never parses.
        val call = content[2] as WireContent.ToolCallBlock
        assertEquals("call_1", call.id)
        assertEquals("read", call.name)
        assertEquals(
            "src/routes/login.ts",
            call.arguments.jsonObject["path"]!!.jsonPrimitive.content
        )

        // ...and this role "toolResult": camelCase, unlike the entry kind's kebab case.
        assertEquals("pi.tool-result", frame.view.entries[1].kind)
        val result = frame.view.entries[1].model!!.single() as WireMessage.ToolResult
        assertEquals("call_1", result.toolCallId)
        assertEquals("read", result.toolName)
        assertEquals("src/routes/login.ts: 120 lines", contentText(result.content))
        assertEquals(
            "@@ -10,2 +10,2 @@\n-  if (user.name)\n+  if (user.isAdmin)\n",
            result.details!!.jsonObject["diff"]!!.jsonPrimitive.content
        )
        assertTrue(result.isError)
    }

    @Test
    fun `usage totals sum the models and the tools`() {
        val totals = KeyDocs.usageTotals(KeyJson.decodeFromString<Frame>(frameJson).view)

        assertEquals(177L, totals.input)
        assertEquals(270L, totals.output)
        assertEquals(1000L, totals.cacheRead)
        assertEquals(40L, totals.cacheWrite)
        assertEquals(1480L, totals.totalTokens)
        assertEquals(0.0254, totals.costTotal, 1e-9)
    }

    @Test
    fun `an image block in a content list decodes instead of throwing`() {
        val message = """
            {"role": "assistant", "content": [
              {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="},
              {"type": "text", "text": "and words"}]}
        """.trimIndent()

        val assistant = KeyJson.decodeFromString<WireMessage>(message) as WireMessage.Assistant

        val image = assertIs<WireContent.ImageBlock>(assistant.content[0])
        assertEquals("image/png", image.mimeType)
        assertEquals("aGVsbG8=", image.data)
    }

    @Test
    fun `contentText joins the text blocks of an array and says nothing of anything else`() {
        val array = """
            [{"type": "text", "text": "one"},
             {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="},
             {"type": "text", "text": "two"}]
        """.trimIndent()

        assertEquals("one\ntwo", contentText(KeyJson.decodeFromString<JsonElement>(array)))
        assertEquals("just words", contentText(JsonPrimitive("just words")))
        assertEquals("", contentText(JsonPrimitive(3)))
        assertEquals("", contentText(JsonNull))
    }

    /** A frame as the host really sends one: the roles, the block types, and the usage doc. */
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
                    "arguments": {"path": "src/routes/login.ts"}}],
                 "stopReason": "toolUse"}]},
              {"id": 81, "conversationId": 7, "kind": "pi.tool-result",
               "model": [{
                 "role": "toolResult", "toolCallId": "call_1", "toolName": "read",
                 "content": [{"type": "text", "text": "src/routes/login.ts: 120 lines"}],
                 "details": {"diff": "@@ -10,2 +10,2 @@\n-  if (user.name)\n+  if (user.isAdmin)\n"},
                 "isError": true}]}
            ],
            "docs": {
              "pi.usage": {
                "models": {
                  "anthropic/claude-sonnet-4-5": {"input": 120, "output": 80, "cacheRead": 1000,
                    "cacheWrite": 40, "totalTokens": 1240, "cost": {"total": 0.0214}},
                  "deepseek/deepseek-flash": {"input": 40, "output": 185, "totalTokens": 225,
                    "cost": {"total": 0.003}}
                },
                "tools": {
                  "shell": {"input": 10, "output": 5, "totalTokens": 15, "cost": {"total": 0.001}},
                  "image_model": {"input": 7}
                }
              }
            }
          },
          "stats": {"branch": "agent/wire", "contextWindow": 200000},
          "contextTokens": 12400
        }
    """.trimIndent()
}
