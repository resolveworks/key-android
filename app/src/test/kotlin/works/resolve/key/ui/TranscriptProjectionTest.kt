package works.resolve.key.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.key.net.ConversationRecord
import works.resolve.key.net.ConversationView
import works.resolve.key.net.EntryPage
import works.resolve.key.net.EntryRecord
import works.resolve.key.net.Frame
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.KeyJson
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
    fun `settled conversation tools link from their own result even without the call entry`() {
        val entries = KeyJson.decodeFromString<List<EntryRecord>>(
            """
            [
              {"id": 4, "conversationId": 3, "kind": "pi.tool-result", "model": [{
                "role": "toolResult", "toolName": "delegate", "toolCallId": "delegate_1",
                "content": [{"type": "text", "text": "The worker was interrupted."}],
                "details": {"conversationId": 72}, "isError": true
              }]},
              {"id": 5, "conversationId": 3, "kind": "pi.tool-result", "model": [{
                "role": "toolResult", "toolName": "start_conversation", "toolCallId": "start_1",
                "content": [{"type": "text", "text": "Started conversation #81."}],
                "details": {"conversationId": 81}, "isError": false
              }]}
            ]
            """.trimIndent()
        )

        assertEquals(
            listOf(
                TranscriptRow.ToolResult("4:0", "delegate", null, isError = true, 72L),
                TranscriptRow.ToolResult("5:0", "start_conversation", null, isError = false, 81L)
            ),
            projectTranscript(frame(entries))
        )
    }

    @Test
    fun `only conversation tools with a positive numeric ID get a link`() {
        val entries = listOf(
            result(
                1,
                "shell",
                "shell",
                "Started conversation #81.",
                details = target(JsonPrimitive(81))
            ),
            result(2, "start", "start_conversation", "Started conversation #81.")
        ) + listOf(JsonNull, JsonPrimitive("81"), JsonPrimitive(0), JsonPrimitive(81.5))
            .mapIndexed { index, invalid ->
                result(
                    (index + 3).toLong(),
                    "delegate_$index",
                    "delegate",
                    "",
                    details = target(invalid)
                )
            }

        val rows = projectTranscript(frame(entries)).filterIsInstance<TranscriptRow.ToolResult>()
        assertEquals(entries.size, rows.size)
        assertTrue(rows.all { it.targetConversationId == null })
    }

    @Test
    fun `a completed delegate shows the role before the assignment description`() {
        val rows = projectTranscript(
            frame(
                listOf(
                    assistant(2, delegateCall(description = "Fix reconnects", role = "worker")),
                    result(3, "call_1", "delegate", "Worker reconnects finished.")
                )
            )
        )

        assertEquals(
            listOf(
                TranscriptRow.ToolResult("3:0", "delegate", "worker: Fix reconnects", false)
            ),
            rows
        )
    }

    @Test
    fun `tool labels fall back to named fields but never arbitrary arguments`() {
        val calls = listOf(
            delegateCall(" \n "),
            WireContent.ToolCallBlock(
                "call_2",
                "start_conversation",
                buildJsonObject {
                    put("prompt", "Review the logs")
                    put("cwd", "/project")
                }
            ),
            WireContent.ToolCallBlock(
                "call_3",
                "bash",
                buildJsonObject {
                    put("path", "/project")
                    put("command", "git status")
                }
            ),
            WireContent.ToolCallBlock(
                "call_4",
                "custom_tool",
                buildJsonObject {
                    put("input", "Not a label")
                }
            ),
            WireContent.ToolCallBlock(
                "call_5",
                "delegate",
                buildJsonObject {
                    put("prompt", "Not a label either")
                }
            ),
            WireContent.ToolCallBlock(
                "call_6",
                "delegate",
                buildJsonObject { put("description", "Review reconnects") }
            )
        )
        val row = projectTranscript(frame(listOf(assistant(2, *calls.toTypedArray())))).single()

        assertEquals(
            TranscriptRow.Assistant(
                "2:0",
                listOf(
                    AssistantBlock.RunningCall("delegate", "researcher"),
                    AssistantBlock.RunningCall("start_conversation", "/project"),
                    AssistantBlock.RunningCall("bash", "git status"),
                    AssistantBlock.RunningCall("custom_tool", null),
                    AssistantBlock.RunningCall("delegate", null),
                    AssistantBlock.RunningCall("delegate", "Review reconnects")
                )
            ),
            row
        )
    }

    @Test
    fun `a live delegate links only after its matching slot reports a conversation`() {
        val entries = listOf(assistant(2, delegateCall()))
        fun project(entries: List<EntryRecord>, details: JsonElement? = null) = projectTranscript(
            frame(
                entries,
                mapOf(
                    "pi.live" to buildJsonObject {
                        put(
                            "tools",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("callId", "call_1")
                                        put("name", "delegate")
                                        put("status", "running")
                                        details?.let { put("details", it) }
                                    }
                                )
                            }
                        )
                    }
                )
            )
        ).single() as TranscriptRow.Assistant

        val running = AssistantBlock.RunningCall("delegate", "researcher: Investigate reconnects")
        val details = target(JsonPrimitive(72))
        assertEquals(listOf(running), project(entries).blocks)
        assertEquals(
            listOf(running.copy(targetConversationId = 72)),
            project(entries, details).blocks
        )
        assertEquals(
            listOf(running.copy(detail = null, targetConversationId = 72)),
            project(emptyList(), details).blocks
        )
    }

    @Test
    fun `generation changes reuse the settled list and replace only the live tail`() {
        val history = TranscriptHistory().merge(frame(listOf(user(1, "question"))).view)
        val projector = TranscriptProjector(history)
        fun partial(value: String) = projector.project(
            KeyDocs.LiveDoc(KeyDocs.LiveGeneration(KeyDocs.PartialAssistant(listOf(text(value)))))
        )

        val first = partial("partial")
        val next = partial("rewritten")
        val idle = projector.project(null)

        assertSame(first.settled, next.settled)
        assertSame(first.settled, idle.settled)
        assertEquals("partial", (first.live.single() as TranscriptRow.Assistant).copyText)
        assertEquals("rewritten", (next.live.single() as TranscriptRow.Assistant).copyText)
        assertTrue(idle.live.isEmpty())
    }

    @Test
    fun `settled calls ignore output but follow the live slot's link and status`() {
        val view = frame(listOf(assistant(2, delegateCall()))).view
        val projector = TranscriptProjector(TranscriptHistory().merge(view))
        val slot = KeyDocs.LiveTool("call_1", "delegate", "running", output = "line one")
        fun project(tool: KeyDocs.LiveTool) =
            projector.project(KeyDocs.LiveDoc(tools = listOf(tool)))
        fun call(rows: TranscriptRows): AssistantBlock.RunningCall {
            val row = rows.settled.single() as TranscriptRow.Assistant
            return row.blocks.single() as AssistantBlock.RunningCall
        }

        val first = project(slot)
        val next = project(slot.copy(output = "line one\nline two"))
        assertSame(first.settled, next.settled)
        assertNull(call(next).targetConversationId)
        val linked = slot.copy(details = target(JsonPrimitive(72)))
        assertEquals(72L, call(project(linked)).targetConversationId)
        assertEquals("waiting", call(project(linked.copy(status = "waiting"))).status)
        assertNull(call(projector.project(null)).targetConversationId)
    }

    @Test
    fun `unanchored tools follow slot order without duplicating a call in the draft`() {
        val projector = TranscriptProjector(TranscriptHistory())
        val read = KeyDocs.LiveTool("a", "read", "running")
        val edit = KeyDocs.LiveTool("b", "edit", "running")
        val live = KeyDocs.LiveDoc(tools = listOf(read, edit))
        fun names(rows: TranscriptRows) = rows.live.flatMap { row ->
            (row as TranscriptRow.Assistant).blocks.map { (it as AssistantBlock.RunningCall).name }
        }

        assertEquals(listOf("read", "edit"), names(projector.project(live)))
        val reordered = live.copy(tools = listOf(edit, read))
        assertEquals(listOf("edit", "read"), names(projector.project(reordered)))
        val message = KeyDocs.PartialAssistant(listOf(call("b", "edit", "file.txt")))
        val draft = projector.project(live.copy(generation = KeyDocs.LiveGeneration(message)))
        assertEquals(listOf("live", "live-tools"), draft.live.map { it.key })
        assertEquals(listOf("edit", "read"), names(draft))
    }

    @Test
    fun `a result replaces the running call even while its live slot remains`() {
        val call = assistant(2, call("call_1", "read", "file.txt"))
        val result = result(3, "call_1", "read", "contents")
        val live = KeyDocs.LiveDoc(tools = listOf(KeyDocs.LiveTool("call_1", "read", "running")))
        val history = TranscriptHistory().merge(frame(listOf(call)).view)
        val running = TranscriptProjector(history).project(live)
        assertTrue(running.settled.single() is TranscriptRow.Assistant)
        assertTrue(running.live.isEmpty())

        val updated = history.merge(frame(listOf(call, result)).view)
        val finished = TranscriptProjector(updated).project(live)
        assertEquals(
            listOf(TranscriptRow.ToolResult("3:0", "read", "file.txt", false)),
            finished.settled
        )
        assertTrue(finished.live.isEmpty())
    }

    @Test
    fun `filling a gap restores the label on a result without reviving the call`() {
        val view = frame(listOf(result(3, "call_1", "read", "contents"))).view.copy(before = 2L)
        val history = TranscriptHistory().merge(view)
        val before = TranscriptProjector(history).project(null)
        val result = TranscriptRow.ToolResult("3:0", "read", null, false)
        assertEquals(listOf(TranscriptRow.HistoryGap(0L..2L), result), before.settled)

        val page = EntryPage(listOf(assistant(2, call("call_1", "read", "file.txt"))))
        val filled = history.mergePage(0L..2L, page)
        val after = TranscriptProjector(filled).project(null)
        assertEquals(listOf(result.copy(detail = "file.txt")), after.settled)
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
        isError: Boolean = false,
        details: JsonElement? = null
    ): EntryRecord = EntryRecord(
        id,
        3,
        "pi.tool-result",
        listOf(
            WireMessage.ToolResult(
                toolCallId = callId,
                toolName = name,
                content = JsonPrimitive(output),
                details = details,
                isError = isError
            )
        )
    )

    private fun target(id: JsonElement): JsonElement = buildJsonObject { put("conversationId", id) }

    private fun text(value: String): WireContent = WireContent.TextBlock(value)

    private fun thinking(value: String): WireContent = WireContent.ThinkingBlock(value)

    private fun call(id: String, name: String, path: String): WireContent =
        WireContent.ToolCallBlock(id, name, buildJsonObject { put("path", path) })

    private fun delegateCall(
        description: String = "  Investigate\n reconnects  ",
        role: String = "researcher"
    ): WireContent = WireContent.ToolCallBlock(
        "call_1",
        "delegate",
        buildJsonObject {
            put("role", role)
            put("name", "reconnects")
            put("description", description)
            put("prompt", "Read the client and report findings.")
        }
    )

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
