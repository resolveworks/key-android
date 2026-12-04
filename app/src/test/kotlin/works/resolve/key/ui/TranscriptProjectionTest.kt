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
import works.resolve.key.net.Stats
import works.resolve.key.net.WireContent
import works.resolve.key.net.WireMessage

class TranscriptProjectionTest {

    @Test
    fun `the human's words become one bubble without changing the text`() {
        val message = "    echo hello\n**keep Markdown literal**\n"
        val rows = projectTranscript(frame(listOf(user(1, message))))

        assertEquals(listOf(TranscriptRow.User("1:0", message)), rows)
    }

    @Test
    fun `an assistant message keeps its thinking, its words, and the call still running`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        2,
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
                    key = "2:0",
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
    fun `consecutive thinking parts share one block but stay in transcript order`() {
        val row = projectTranscript(
            frame(
                listOf(
                    assistant(
                        1,
                        thinking("## First"),
                        thinking("A **detail**."),
                        text("A reply."),
                        thinking("A follow-up.")
                    )
                )
            )
        ).single() as TranscriptRow.Assistant

        assertEquals(
            listOf(
                AssistantBlock.Thinking("## First\n\nA **detail**."),
                AssistantBlock.Text("A reply."),
                AssistantBlock.Thinking("A follow-up.")
            ),
            row.blocks
        )
    }

    @Test
    fun `assistant text keeps indentation for Markdown code blocks`() {
        val code = "    echo hello"
        val row = projectTranscript(frame(listOf(assistant(1, text(code))))).single()

        assertEquals(TranscriptRow.Assistant("1:0", listOf(AssistantBlock.Text(code))), row)
    }

    @Test
    fun `whole reply copy keeps all Markdown text parts but excludes reasoning and status`() {
        val first = "**First**"
        val last = "    echo hello\n    echo world"
        val row = projectTranscript(
            frame(
                listOf(
                    assistant(
                        1,
                        thinking("not part of the reply"),
                        text(first),
                        call("call_1", "shell", "/project"),
                        text(last),
                        stopReason = "length"
                    )
                )
            )
        ).single() as TranscriptRow.Assistant

        assertEquals("$first\n$last", row.copyText)
    }

    @Test
    fun `a completed tool shows the call detail instead of its output`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        2,
                        text("Looking."),
                        call("call_1", "read", "src/routes/login.ts")
                    ),
                    result(3, "call_1", "read", "src/routes/login.ts: 120 lines")
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.Assistant("2:0", listOf(AssistantBlock.Text("Looking."))),
                TranscriptRow.ToolResult(
                    key = "3:0",
                    name = "read",
                    detail = "src/routes/login.ts",
                    isError = false
                )
            ),
            rows
        )
    }

    @Test
    fun `a failed tool shows that it failed even if the call is outside the window`() {
        val rows = projectTranscript(
            frame(listOf(result(3, "call_2", "shell", "command failed", isError = true)))
        )

        val result = rows.single() as TranscriptRow.ToolResult
        assertTrue(result.isError)
        assertNull(result.detail)
    }

    @Test
    fun `streaming tool output does not change the projected call row`() {
        fun liveTool(output: String) = buildJsonObject {
            put(
                "tools",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("callId", "call_1")
                            put("name", "shell")
                            put("status", "running")
                            put("output", output)
                        }
                    )
                }
            )
        }
        val entries = listOf(assistant(2, call("call_1", "shell", "/project")))
        val first = projectTranscript(frame(entries, mapOf("pi.live" to liveTool("line one"))))
        val next =
            projectTranscript(frame(entries, mapOf("pi.live" to liveTool("line one\nline two"))))

        assertEquals(
            listOf(
                TranscriptRow.Assistant(
                    "2:0",
                    listOf(AssistantBlock.RunningCall("shell", "/project"))
                )
            ),
            first
        )
        assertEquals(first, next)
    }

    @Test
    fun `a reset and a compaction are notes, not turns`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    EntryRecord(4, 3, "pi.reset"),
                    EntryRecord(
                        5,
                        3,
                        "pi.compaction",
                        listOf(WireMessage.User(JsonPrimitive("so far")))
                    )
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.Note("4", "context reset"),
                TranscriptRow.Note("5", "compacted")
            ),
            rows
        )
    }

    @Test
    fun `the live partial is appended after the settled rows and a silent one still draws`() {
        val rows = projectTranscript(
            frame(
                entries = listOf(user(1, "fix the login bug")),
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

        assertEquals("partial answer", live.copyText)

        // A silent generation is drawn as working, but the placeholder isn't reply text.
        val working = projectTranscript(
            frame(
                entries = emptyList(),
                docs = mapOf("pi.live" to liveDoc(text = "", thinking = null))
            )
        ).single() as TranscriptRow.Assistant
        assertEquals(listOf(AssistantBlock.Working), working.blocks)
        assertEquals("", working.copyText)
    }

    @Test
    fun `stop reasons that are not answers read as failures`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(
                        1,
                        text("half a"),
                        stopReason = "error",
                        errorMessage = "overloaded"
                    ),
                    assistant(2, text("half b"), stopReason = "aborted"),
                    assistant(3, text("half c"), stopReason = "length")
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
                        1,
                        3,
                        "pi.system",
                        listOf(WireMessage.System(JsonPrimitive("prompt")))
                    ),
                    user(2, "   "),
                    assistant(3),
                    EntryRecord(4, 3, "application.note")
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

    private fun user(id: Long, text: String): EntryRecord =
        EntryRecord(id, 3, "pi.user", listOf(WireMessage.User(JsonPrimitive(text))))

    private fun assistant(
        id: Long,
        vararg content: WireContent,
        stopReason: String? = null,
        errorMessage: String? = null
    ): EntryRecord = EntryRecord(
        id,
        3,
        "pi.assistant",
        listOf(WireMessage.Assistant(content.toList(), stopReason, errorMessage))
    )

    private fun result(
        id: Long,
        callId: String,
        name: String,
        output: String,
        isError: Boolean = false
    ): EntryRecord = EntryRecord(
        id,
        3,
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
    ): Frame =
        Frame(ConversationView(ConversationRecord(3), entries, docs), Stats(contextWindow = 0), 0)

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
