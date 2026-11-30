package works.resolve.key.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class KeyModelsTest {

    @Test
    fun `a summaries frame decodes into the snapshot list`() {
        val frame = """
            [
              {"id": 7, "label": "fix the login bug", "cwd": "/home/johan/Projects/key",
               "depth": 0, "streaming": true, "attention": true},
              {"id": 9, "label": "run the tests", "depth": 1, "streaming": false, "attention": false}
            ]
        """.trimIndent()

        val summaries = KeyJson.decodeFromString<List<Summary>>(frame)

        assertEquals(2, summaries.size)
        assertEquals(
            Summary(7, "fix the login bug", "/home/johan/Projects/key", 0, true, true),
            summaries[0]
        )
        // A conversation nobody configured yet has no directory, and needs no attention.
        assertEquals(Summary(9, "run the tests", null, 1, false, false), summaries[1])
    }

    @Test
    fun `stats are the branch and the window alone`() {
        val stats = """{"branch": "agent/wire", "contextWindow": 131072}"""

        assertEquals(
            Stats(branch = "agent/wire", contextWindow = 131072),
            KeyJson.decodeFromString<Stats>(stats)
        )
        assertEquals(
            Stats(contextWindow = 131072),
            KeyJson.decodeFromString<Stats>("""{"contextWindow": 131072}""")
        )
    }

    @Test
    fun `a transcript frame decodes entry by entry and doc by doc`() {
        val frame = KeyJson.decodeFromString<Frame>(frameJson)

        assertEquals(7L, frame.view.conversation.id)
        assertEquals("agent/wire", frame.stats?.branch)
        assertEquals(200000L, frame.stats?.contextWindow)
        assertEquals(12400L, frame.contextTokens)

        assertEquals(
            listOf(
                "pi.system",
                "pi.user",
                "pi.assistant",
                "pi.tool-result",
                "pi.user",
                "pi.tool-result",
                "pi.reset",
                "pi.compaction"
            ),
            frame.view.entries.map { it.kind }
        )

        val system = frame.view.entries[0].model!!.single() as WireMessage.System
        assertEquals("You are the key agent.", contentText(system.content))

        val user = frame.view.entries[1].model!!.single() as WireMessage.User
        assertEquals("fix the login bug", contentText(user.content))

        val assistant = frame.view.entries[2].model!!.single() as WireMessage.Assistant
        val thinking = assistant.content[0] as WireContent.ThinkingBlock
        assertEquals("Where does login live?", thinking.thinking)
        val answer = assistant.content[1] as WireContent.TextBlock
        assertEquals("Let me look at the routes.", answer.text)
        val call = assistant.content[2] as WireContent.ToolCallBlock
        assertEquals("call_1", call.id)
        assertEquals("read", call.name)
        assertEquals(
            "src/routes/login.ts",
            call.arguments.jsonObject["path"]!!.jsonPrimitive.content
        )
        assertEquals("toolUse", assistant.stopReason)
        assertNull(assistant.errorMessage)

        val result = frame.view.entries[3].model!!.single() as WireMessage.ToolResult
        assertEquals("call_1", result.toolCallId)
        assertEquals("read", result.toolName)
        assertEquals("src/routes/login.ts: 120 lines", contentText(result.content))
        assertEquals(
            "@@ -10,2 +10,2 @@\n-  if (user.name)\n+  if (user.isAdmin)\n",
            result.details!!.jsonObject["diff"]!!.jsonPrimitive.content
        )
        assertFalse(result.isError)

        val arrayUser = frame.view.entries[4].model!!.single() as WireMessage.User
        assertEquals("the first line", contentText(arrayUser.content))

        val failed = frame.view.entries[5].model!!.single() as WireMessage.ToolResult
        assertTrue(failed.isError)

        assertNull(frame.view.entries[6].model)

        val agent = KeyDocs.agent(frame.view) ?: fail("the agent doc is there")
        assertEquals("/home/johan/Projects/key", agent.cwd)
        assertEquals(KeyDocs.AgentModel("anthropic", "claude-sonnet-4-5"), agent.model)
        assertEquals("high", agent.thinkingLevel)

        val partial =
            KeyDocs.live(frame.view)?.generation?.message ?: fail("the live doc carries no partial")
        val partialThinking = partial.content[0] as WireContent.ThinkingBlock
        assertEquals("partial thinking", partialThinking.thinking)
        assertEquals("partial answer", (partial.content[1] as WireContent.TextBlock).text)
        assertNull(partial.errorMessage)
    }

    @Test
    fun `a frame without stats still decodes with its context tokens`() {
        val frame = """
            {
              "view": {"conversation": {"id": 3}, "entries": [], "docs": {}},
              "contextTokens": 812
            }
        """.trimIndent()

        val decoded = KeyJson.decodeFromString<Frame>(frame)

        assertNull(decoded.stats)
        assertEquals(812L, decoded.contextTokens)
    }

    @Test
    fun `an agent doc without a model or thinking level reads them as absent`() {
        val doc = KeyJson.decodeFromString<KeyDocs.AgentDoc>("""{"cwd": "/tmp"}""")

        assertNull(doc.model)
        assertNull(doc.thinkingLevel)
    }

    @Test
    fun `usage totals sum the models and the tools`() {
        val frame = KeyJson.decodeFromString<Frame>(frameJson)

        val totals = KeyDocs.usageTotals(frame.view)

        assertEquals(177L, totals.input)
        assertEquals(270L, totals.output)
        assertEquals(1000L, totals.cacheRead)
        assertEquals(40L, totals.cacheWrite)
        assertEquals(1480L, totals.totalTokens)
        assertEquals(0.0254, totals.costTotal, 1e-9)
    }

    @Test
    fun `a view without the usage doc totals to nothing`() {
        val view = ConversationView(ConversationRecord(1), emptyList(), emptyMap())

        val totals = KeyDocs.usageTotals(view)

        assertEquals(UsageTotals(0, 0, 0, 0, 0, 0.0), totals)
    }

    @Test
    fun `a view without the agent or live docs reads them as absent`() {
        val view = ConversationView(ConversationRecord(1), emptyList(), emptyMap())

        assertNull(KeyDocs.agent(view))
        assertNull(KeyDocs.live(view))
    }

    @Test
    fun `an image block in a content list decodes instead of throwing`() {
        val message = """
            {"role": "assistant", "content": [
              {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="},
              {"type": "text", "text": "and words"}
            ]}
        """.trimIndent()

        val assistant = KeyJson.decodeFromString<WireMessage>(message) as WireMessage.Assistant

        val image = assertIs<WireContent.ImageBlock>(assistant.content[0])
        assertEquals("image/png", image.mimeType)
        assertEquals("aGVsbG8=", image.data)
    }

    @Test
    fun `contentText joins the text blocks of array content`() {
        val array = """
            [
              {"type": "text", "text": "one"},
              {"type": "image", "mimeType": "image/png", "data": "aGVsbG8="},
              {"type": "text", "text": "two"}
            ]
        """.trimIndent()

        assertEquals("one\ntwo", contentText(KeyJson.decodeFromString<JsonElement>(array)))
    }

    @Test
    fun `contentText passes a plain string through and nothing else says anything`() {
        assertEquals("just words", contentText(JsonPrimitive("just words")))
        assertEquals("", contentText(JsonPrimitive(3)))
        assertEquals("", contentText(JsonNull))
    }

    /** A frame as the host really sends one: every entry kind the UI draws, and the docs it reads. */
    private val frameJson = """
        {
          "view": {
            "conversation": {"id": 7, "owner": {"taskId": 40, "conversationId": 2}},
            "entries": [
              {
                "id": "e0", "conversationId": 7, "kind": "pi.system",
                "model": [{"role": "system", "content": "You are the key agent.", "timestamp": 0}]
              },
              {
                "id": "e1", "conversationId": 7, "kind": "pi.user",
                "model": [{"role": "user", "content": "fix the login bug", "timestamp": 1}]
              },
              {
                "id": "e2", "conversationId": 7, "kind": "pi.assistant",
                "model": [{
                  "role": "assistant",
                  "content": [
                    {"type": "thinking", "thinking": "Where does login live?"},
                    {"type": "text", "text": "Let me look at the routes."},
                    {"type": "toolCall", "id": "call_1", "name": "read",
                     "arguments": {"path": "src/routes/login.ts"}}
                  ],
                  "api": "anthropic-messages", "provider": "anthropic", "model": "claude-sonnet-4-5",
                  "usage": {"input": 100, "output": 50, "cacheRead": 0, "cacheWrite": 0,
                            "totalTokens": 150,
                            "cost": {"input": 0.001, "output": 0.0005, "cacheRead": 0,
                                     "cacheWrite": 0, "total": 0.0015}},
                  "stopReason": "toolUse", "timestamp": 2
                }]
              },
              {
                "id": "e3", "conversationId": 7, "kind": "pi.tool-result",
                "model": [{
                  "role": "toolResult", "toolCallId": "call_1", "toolName": "read",
                  "content": [{"type": "text", "text": "src/routes/login.ts: 120 lines"}],
                  "details": {"diff": "@@ -10,2 +10,2 @@\n-  if (user.name)\n+  if (user.isAdmin)\n"},
                  "isError": false, "timestamp": 3
                }],
                "data": {"diagnostics": []}
              },
              {
                "id": "e4", "conversationId": 7, "kind": "pi.user",
                "model": [{
                  "role": "user",
                  "content": [
                    {"type": "text", "text": "the first line"},
                    {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"}
                  ],
                  "timestamp": 4
                }]
              },
              {
                "id": "e5", "conversationId": 7, "kind": "pi.tool-result",
                "model": [{
                  "role": "toolResult", "toolCallId": "call_2", "toolName": "shell",
                  "content": [{"type": "text", "text": "command failed"}],
                  "details": {"exitCode": 1},
                  "isError": true, "timestamp": 5
                }]
              },
              {"id": "e6", "conversationId": 7, "kind": "pi.reset"},
              {
                "id": "e7", "conversationId": 7, "kind": "pi.compaction",
                "model": [{"role": "user", "content": [{"type": "text", "text": "<summary>so far</summary>"}],
                           "timestamp": 6}],
                "data": {"reason": "threshold"}
              }
            ],
            "docs": {
              "pi.agent": {
                "cwd": "/home/johan/Projects/key",
                "model": {"provider": "anthropic", "modelId": "claude-sonnet-4-5"},
                "thinkingLevel": "high"
              },
              "pi.live": {
                "run": {"taskId": 41, "inputs": [3]},
                "generation": {
                  "attempt": 1,
                  "message": {
                    "role": "assistant",
                    "content": [
                      {"type": "thinking", "thinking": "partial thinking"},
                      {"type": "text", "text": "partial answer"}
                    ],
                    "stopReason": "pending", "timestamp": 7
                  }
                }
              },
              "pi.usage": {
                "models": {
                  "anthropic/claude-sonnet-4-5": {
                    "input": 120, "output": 80, "cacheRead": 1000, "cacheWrite": 40,
                    "cacheWrite1h": 40, "reasoning": 12, "totalTokens": 1240,
                    "cost": {"input": 0.012, "output": 0.008, "cacheRead": 0.001,
                             "cacheWrite": 0.0004, "total": 0.0214}
                  },
                  "deepseek/deepseek-flash": {
                    "input": 40, "output": 185, "totalTokens": 225,
                    "cost": {"total": 0.003}
                  }
                },
                "tools": {
                  "shell": {"input": 10, "output": 5, "totalTokens": 15,
                            "cost": {"total": 0.001}},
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
