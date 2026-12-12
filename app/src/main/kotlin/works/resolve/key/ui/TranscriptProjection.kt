package works.resolve.key.ui

import java.util.Locale
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import works.resolve.key.net.EntryRecord
import works.resolve.key.net.Frame
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.WireContent
import works.resolve.key.net.WireMessage
import works.resolve.key.net.contentText

/** One row of the settled history or the current live tail. */
sealed interface TranscriptRow {

    /** Stable identity: entries never repeat within one view. */
    val key: String

    /** The human's own words, in a bubble. */
    data class User(override val key: String, val text: String) : TranscriptRow

    /** One assistant message: its thinking, its words, its unfinished calls, its failure. */
    data class Assistant(
        override val key: String,
        val blocks: List<AssistantBlock>,
        /** The answer still being written, drawn as the live tail. */
        val live: Boolean = false
    ) : TranscriptRow {
        /** Copy the reply's Markdown source, not reasoning, tool lines, or UI status text. */
        internal val copyText: String
            get() = blocks.filterIsInstance<AssistantBlock.Text>().joinToString("\n") { it.text }
    }

    /** One answered call: show its name, identifying argument, and status; link any chat it opened. */
    data class ToolResult(
        override val key: String,
        val name: String,
        val detail: String?,
        val isError: Boolean,
        val targetConversationId: Long? = null
    ) : TranscriptRow

    /** Where the context was reset or compacted. */
    data class Note(override val key: String, val text: String) : TranscriptRow

    /** A bounded region of settled history the client hasn't read. */
    data class HistoryGap(val bounds: LongRange) : TranscriptRow {
        override val key: String get() = "history:${bounds.first}"
    }
}

/** One block of an assistant message, in the order the model wrote it. */
sealed interface AssistantBlock {

    data class Text(val text: String) : AssistantBlock

    data class Thinking(val text: String) : AssistantBlock

    /** A call whose result has not landed: still running on the host. */
    data class RunningCall(
        val name: String,
        val detail: String?,
        val status: String = "running",
        val targetConversationId: Long? = null
    ) : AssistantBlock

    /** The message ended in something other than an answer. */
    data class Failure(val text: String) : AssistantBlock

    /** The live row has no content yet. This isn't part of the reply. */
    data object Working : AssistantBlock
}

/** Both groups are oldest first. The lazy list can reverse each without copying the history. */
internal class TranscriptRows(val settled: List<TranscriptRow>, val live: List<TranscriptRow>)

/** One history revision. A result or a gap fill can change the rendering of earlier entries. */
internal class TranscriptProjector(
    private val entries: Collection<EntryRecord>,
    private val gaps: List<LongRange>
) {
    constructor(history: TranscriptHistory) : this(history.entries.values, history.gaps)

    private val index = callIndex(entries)
    private var cached: Settled? = null

    private class Settled(val calls: Calls, val rows: List<TranscriptRow>)

    fun project(live: KeyDocs.LiveDoc?): TranscriptRows {
        val calls = index.withSlots(live?.tools.orEmpty())
        val settled = cached?.takeIf { it.calls.live == calls.live }
            ?: Settled(calls, settledRows(calls)).also { cached = it }
        // Use the current slot order for unanchored tools even if the maps compare equal.
        return TranscriptRows(settled.rows, liveRows(live?.generation?.message, calls))
    }

    private fun settledRows(calls: Calls): List<TranscriptRow> = buildList {
        var next = 0
        for (entry in entries) {
            while (next < gaps.size && gaps[next].last < entry.id) {
                add(TranscriptRow.HistoryGap(gaps[next++]))
            }
            addAll(entryRows(entry, calls))
        }
        while (next < gaps.size) add(TranscriptRow.HistoryGap(gaps[next++]))
    }
}

/** One-shot projection in transcript order, without retaining a projector between frames. */
fun projectTranscript(frame: Frame, history: TranscriptHistory? = null): List<TranscriptRow> {
    val projector =
        TranscriptProjector(history?.entries?.values ?: frame.view.entries, history?.gaps.orEmpty())
    val rows = projector.project(KeyDocs.live(frame.view))
    return rows.settled + rows.live
}

private fun liveRows(draft: KeyDocs.PartialAssistant?, calls: Calls): List<TranscriptRow> =
    buildList {
        if (draft != null) {
            val blocks = blocksOf(draft.content, null, draft.errorMessage, calls, live = true)
            add(TranscriptRow.Assistant(LIVE_KEY, blocks, live = true))
        }
        if (calls.live.isEmpty()) return@buildList
        // The slot can outlive the window that contained its assistant message.
        val draftCalls = draft?.content.orEmpty().filterIsInstance<WireContent.ToolCallBlock>()
            .map { it.id }
        val unanchored = calls.live.filterKeys {
            it !in calls.details && it !in calls.answered && it !in draftCalls
        }
        if (unanchored.isNotEmpty()) {
            add(TranscriptRow.Assistant("live-tools", unanchored.values.toList(), live = true))
        }
    }

/** Compact token counts the footer writes: 812, 6.4k, 21k, 1.3M. */
fun tokens(count: Long): String = when {
    count < 1_000 -> count.toString()
    count < 10_000 -> "%.1fk".format(Locale.ROOT, count / 1_000.0)
    count < 1_000_000 -> "${count / 1_000}k"
    count < 10_000_000 -> "%.1fM".format(Locale.ROOT, count / 1_000_000.0)
    else -> "${count / 1_000_000}M"
}

/** `12.4%/200k`: the context the next request carries against the model's window. */
fun contextLabel(contextTokens: Long, contextWindow: Long): String = if (contextWindow <= 0) {
    "?"
} else {
    "%.1f%%/%s".format(
        Locale.ROOT,
        contextTokens.toDouble() / contextWindow * 100,
        tokens(contextWindow)
    )
}

private const val LIVE_KEY = "live"

private fun entryRows(entry: EntryRecord, calls: Calls): List<TranscriptRow> = when (entry.kind) {
    "pi.user" -> entry.model.orEmpty()
        .filterIsInstance<WireMessage.User>()
        .mapNotNull { contentText(it.content).takeIf(String::isNotBlank) }
        .mapIndexed { index, text -> TranscriptRow.User(key(entry.id, index), text) }

    "pi.assistant" -> entry.model.orEmpty()
        .filterIsInstance<WireMessage.Assistant>()
        .mapIndexedNotNull { index, message ->
            val blocks =
                blocksOf(
                    message.content,
                    message.stopReason,
                    message.errorMessage,
                    calls,
                    live = false
                )
            if (blocks.isEmpty()) null else TranscriptRow.Assistant(key(entry.id, index), blocks)
        }

    "pi.tool-result" -> entry.model.orEmpty()
        .filterIsInstance<WireMessage.ToolResult>()
        .mapIndexed { index, result ->
            TranscriptRow.ToolResult(
                key = key(entry.id, index),
                name = result.toolName,
                detail = calls.details[result.toolCallId],
                isError = result.isError,
                targetConversationId = toolConversationId(result.toolName, result.details)
            )
        }

    "pi.reset" -> listOf(TranscriptRow.Note(entry.id.toString(), "context reset"))

    "pi.compaction" -> listOf(TranscriptRow.Note(entry.id.toString(), "compacted"))

    else -> emptyList()
}

/** The blocks one assistant message draws; a generation with nothing to show yet is still working. */
private fun blocksOf(
    content: List<WireContent>,
    stopReason: String?,
    errorMessage: String?,
    calls: Calls,
    live: Boolean
): List<AssistantBlock> = buildList {
    var index = 0
    while (index < content.size) {
        when (val block = content[index++]) {
            is WireContent.ThinkingBlock -> {
                // Show consecutive thinking parts as a single Markdown block, like Pathfinder.
                val thinking = buildString {
                    append(block.thinking)
                    while (content.getOrNull(index) is WireContent.ThinkingBlock) {
                        val next = content[index++] as WireContent.ThinkingBlock
                        append("\n\n").append(next.thinking)
                    }
                }.trim()
                if (thinking.isNotEmpty()) add(AssistantBlock.Thinking(thinking))
            }

            is WireContent.TextBlock -> if (block.text.isNotBlank()) {
                add(AssistantBlock.Text(block.text))
            }

            is WireContent.ToolCallBlock -> if (block.id !in calls.answered) {
                val slot = calls.live[block.id]
                val detail = block.labelDetail()
                add(slot?.copy(detail = detail) ?: AssistantBlock.RunningCall(block.name, detail))
            }

            is WireContent.ImageBlock -> Unit
        }
    }
    if (live && isEmpty()) add(AssistantBlock.Working)
    failure(stopReason, errorMessage)?.let { add(AssistantBlock.Failure(it)) }
}

/** These host tools publish the exact destination in their details, not their displayed output. */
private fun toolConversationId(name: String, details: JsonElement?): Long? {
    if (name != "delegate" && name != "start_conversation") return null
    val id = (details as? JsonObject)?.get("conversationId") as? JsonPrimitive ?: return null
    return if (id.isString) null else id.content.toLongOrNull()?.takeIf { it > 0 }
}

/** How a message that is not an answer ended. */
private fun failure(stopReason: String?, errorMessage: String?): String? = when (stopReason) {
    "error" -> "error: ${errorMessage ?: "unknown error"}"
    "aborted" -> errorMessage ?: "aborted"
    "length" -> "truncated"
    else -> null
}

/** What a tool call is known by: the argument naming it, and whether its result has landed. */
private data class Calls(
    val details: Map<String, String?>,
    val answered: Set<String>,
    val live: Map<String, AssistantBlock.RunningCall> = emptyMap()
) {
    // A live slot can change an already committed call, but its output is never displayed.
    fun withSlots(tools: List<KeyDocs.LiveTool>): Calls {
        if (tools.isEmpty()) return this
        val slots = tools.associate { tool ->
            tool.callId to AssistantBlock.RunningCall(
                tool.name,
                detail = null,
                status = tool.status,
                targetConversationId = toolConversationId(tool.name, tool.details)
            )
        }
        return copy(live = slots)
    }
}

private fun callIndex(entries: Collection<EntryRecord>): Calls {
    val details = mutableMapOf<String, String?>()
    val answered = mutableSetOf<String>()
    for (message in entries.flatMap { it.model.orEmpty() }) {
        when (message) {
            is WireMessage.Assistant ->
                message.content.filterIsInstance<WireContent.ToolCallBlock>()
                    .forEach { details[it.id] = it.labelDetail() }

            is WireMessage.ToolResult -> answered += message.toolCallId

            else -> Unit
        }
    }
    return Calls(details, answered)
}

/** Use known label fields only; argument order and unrelated values don't name the call. */
private fun WireContent.ToolCallBlock.labelDetail(): String? {
    val fields = arguments as? JsonObject ?: return null
    return when (name) {
        "delegate" -> listOfNotNull(fields.label("role"), fields.label("description"))
            .joinToString(": ").takeIf(String::isNotEmpty)

        "start_conversation" -> fields.label("cwd")

        else -> NAMING_ARGUMENTS.firstNotNullOfOrNull { fields.label(it) }
    }
}

private fun JsonObject.label(key: String): String? = (this[key] as? JsonPrimitive)
    ?.takeIf { it.isString }
    ?.content
    ?.replace(WHITESPACE, " ")
    ?.trim()
    ?.takeIf(String::isNotEmpty)

private fun key(entryId: Long, index: Int): String = "$entryId:$index"

private val NAMING_ARGUMENTS = listOf("command", "path", "pattern")
private val WHITESPACE = Regex("\\s+")
