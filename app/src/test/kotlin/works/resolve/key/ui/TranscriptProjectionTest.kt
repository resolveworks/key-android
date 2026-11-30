package works.resolve.key.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.key.net.ConversationRecord
import works.resolve.key.net.ConversationView
import works.resolve.key.net.EntryRecord
import works.resolve.key.net.Frame
import works.resolve.key.net.WireContent
import works.resolve.key.net.WireMessage

class TranscriptProjectionTest {

    @Test
    fun `the human's words become one bubble`() {
        val rows = projectTranscript(frame(listOf(user("e1", "fix the login bug"))))

        assertEquals(listOf(TranscriptRow.User("e1:0", "fix the login bug")), rows)
    }

    @Test
    fun `an assistant message keeps its thinking, its words, and the call still running`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        "e2",
                        thinking("Where does login live?"),
                        text("Let me look at the routes."),
                        call("call_1", "read", "src/routes/login.ts")
                    )
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.Assistant(
                    key = "e2:0",
                    blocks = listOf(
                        AssistantBlock.Thinking("Where does login live?"),
                        AssistantBlock.Text("Let me look at the routes."),
                        AssistantBlock.RunningCall("read", "src/routes/login.ts")
                    )
                )
            ),
            rows
        )
    }

    @Test
    fun `a call its result names is no longer running`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        "e2",
                        text("Looking."),
                        call("call_1", "read", "src/routes/login.ts")
                    ),
                    result("e3", "call_1", "read", "src/routes/login.ts: 120 lines")
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.Assistant("e2:0", listOf(AssistantBlock.Text("Looking."))),
                TranscriptRow.ToolResult(
                    key = "e3:0",
                    name = "read",
                    detail = "src/routes/login.ts",
                    text = "src/routes/login.ts: 120 lines",
                    isError = false
                )
            ),
            rows
        )
    }

    @Test
    fun `a failed tool result wears the error tint`() {
        val rows = projectTranscript(
            frame(listOf(result("e3", "call_2", "shell", "command failed", isError = true)))
        )

        val result = rows.single() as TranscriptRow.ToolResult
        assertTrue(result.isError)
        assertEquals("command failed", result.text)
        assertNull(result.detail)
    }

    @Test
    fun `a reset and a compaction are notes, not turns`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    EntryRecord("e4", "pi.reset"),
                    EntryRecord(
                        "e5",
                        "pi.compaction",
                        listOf(WireMessage.User(JsonPrimitive("so far")))
                    )
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.Note("e4", "context reset"),
                TranscriptRow.Note("e5", "compacted")
            ),
            rows
        )
    }

    @Test
    fun `the live partial is appended after the settled rows and a silent one still draws`() {
        val rows = projectTranscript(
            frame(
                entries = listOf(user("e1", "fix the login bug")),
                docs = mapOf("pi.live" to liveDoc("partial answer"))
            )
        )

        assertEquals(2, rows.size)
        val live = rows[1] as TranscriptRow.Assistant
        assertTrue(live.live)
        assertEquals(
            listOf(
                AssistantBlock.Thinking("still going"),
                AssistantBlock.Text("partial answer")
            ),
            live.blocks
        )

        // A generation that has written nothing yet is drawn as working, not left off the screen.
        assertEquals(
            listOf(TranscriptRow.Assistant("live", listOf(AssistantBlock.Text("…")), live = true)),
            projectTranscript(
                frame(
                    entries = emptyList(),
                    docs = mapOf("pi.live" to liveDoc(text = "", thinking = null))
                )
            )
        )
    }

    @Test
    fun `stop reasons that are not answers read as failures`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        "e1",
                        text("half a"),
                        stopReason = "error",
                        errorMessage = "overloaded"
                    ),
                    assistant("e2", text("half b"), stopReason = "aborted"),
                    assistant("e3", text("half c"), stopReason = "length")
                )
            )
        )

        assertEquals(
            listOf(
                AssistantBlock.Text("half a"),
                AssistantBlock.Failure("error: overloaded")
            ),
            (rows[0] as TranscriptRow.Assistant).blocks
        )
        assertEquals(
            listOf(AssistantBlock.Text("half b"), AssistantBlock.Failure("aborted")),
            (rows[1] as TranscriptRow.Assistant).blocks
        )
        assertEquals(
            listOf(AssistantBlock.Text("half c"), AssistantBlock.Failure("truncated")),
            (rows[2] as TranscriptRow.Assistant).blocks
        )
    }

    @Test
    fun `entries with nothing to draw are skipped`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    EntryRecord(
                        "e1",
                        "pi.system",
                        listOf(WireMessage.System(JsonPrimitive("prompt")))
                    ),
                    user("e2", "   "),
                    assistant("e3"),
                    EntryRecord("e4", "application.note")
                )
            )
        )

        assertEquals(emptyList<TranscriptRow>(), rows)
    }

    @Test
    fun `the footer's numbers are compact and against the window`() {
        assertEquals("812", tokens(812))
        assertEquals("6.4k", tokens(6_400))
        assertEquals("21k", tokens(21_000))
        assertEquals("1.3M", tokens(1_300_000))
        assertEquals("12.4%/200k", contextLabel(24_800, 200_000))
        assertEquals("?", contextLabel(1_000, 0))
    }

    private fun user(id: String, text: String): EntryRecord =
        EntryRecord(id, "pi.user", listOf(WireMessage.User(JsonPrimitive(text))))

    private fun assistant(
        id: String,
        vararg content: WireContent,
        stopReason: String? = null,
        errorMessage: String? = null
    ): EntryRecord = EntryRecord(
        id,
        "pi.assistant",
        listOf(WireMessage.Assistant(content.toList(), stopReason, errorMessage))
    )

    private fun result(
        id: String,
        callId: String,
        name: String,
        output: String,
        isError: Boolean = false
    ): EntryRecord = EntryRecord(
        id,
        "pi.tool-result",
        listOf(
            WireMessage.ToolResult(
                toolCallId = callId,
                toolName = name,
                content = JsonPrimitive(output),
                isError = isError
            )
        )
    )

    private fun text(value: String): WireContent = WireContent.TextBlock(value)

    private fun thinking(value: String): WireContent = WireContent.ThinkingBlock(value)

    private fun call(id: String, name: String, path: String): WireContent =
        WireContent.ToolCallBlock(id, name, buildJsonObject { put("path", path) })

    private fun frame(
        entries: List<EntryRecord>,
        docs: Map<String, JsonElement> = emptyMap()
    ): Frame = Frame(ConversationView(ConversationRecord(3), entries, docs), null, 0)

    private fun liveDoc(text: String, thinking: String? = "still going"): JsonElement =
        buildJsonObject {
            put(
                "generation",
                buildJsonObject {
                    put(
                        "message",
                        buildJsonObject {
                            put("role", "assistant")
                            put(
                                "content",
                                buildJsonArray {
                                    if (thinking != null) {
                                        add(
                                            buildJsonObject {
                                                put("type", "thinking")
                                                put("thinking", thinking)
                                            }
                                        )
                                    }
                                    if (text.isNotEmpty()) {
                                        add(
                                            buildJsonObject {
                                                put("type", "text")
                                                put("text", text)
                                            }
                                        )
                                    }
                                }
                            )
                        }
                    )
                }
            )
        }
}
