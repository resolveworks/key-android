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

/** One row of the transcript, projected from a frame and from nothing else. */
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
    ) : TranscriptRow

    /** One answered call: the tool, the argument that names it, and what came back. */
    data class ToolResult(
        override val key: String,
        val name: String,
        val detail: String?,
        val text: String,
        val isError: Boolean
    ) : TranscriptRow

    /** Where the context was reset or compacted. */
    data class Note(override val key: String, val text: String) : TranscriptRow
}

/** One block of an assistant message, in the order the model wrote it. */
sealed interface AssistantBlock {

    data class Text(val text: String) : AssistantBlock

    data class Thinking(val text: String) : AssistantBlock

    /** A call whose result has not landed: still running on the host. */
    data class RunningCall(val name: String, val detail: String?) : AssistantBlock

    /** The message ended in something other than an answer. */
    data class Failure(val text: String) : AssistantBlock
}

/**
 * The rows one frame draws: the settled entries in host order, then the answer still being
 * written. A kind the transcript does not draw — pi.system, application kinds — draws nothing.
 */
fun projectTranscript(frame: Frame): List<TranscriptRow> {
    val calls = callIndex(frame.view.entries)
    val rows = frame.view.entries.flatMap { entry -> entryRows(entry, calls) }.toMutableList()
    val live = KeyDocs.live(frame.view)?.generation?.message
    if (live != null) {
        val blocks = blocksOf(live.content, null, live.errorMessage, calls, live = true)
        if (blocks.isNotEmpty()) rows += TranscriptRow.Assistant(LIVE_KEY, blocks, live = true)
    }
    return rows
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
        .mapNotNull { contentText(it.content).trim().takeIf(String::isNotEmpty) }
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
                text = contentText(result.content).trimEnd(),
                isError = result.isError
            )
        }

    "pi.reset" -> listOf(TranscriptRow.Note(entry.id, "context reset"))

    "pi.compaction" -> listOf(TranscriptRow.Note(entry.id, "compacted"))

    else -> emptyList()
}

/** The blocks one assistant message draws; a generation with nothing to show yet is still working. */
private fun blocksOf(
    content: List<WireContent>,
    stopReason: String?,
    errorMessage: String?,
    calls: Calls,
    live: Boolean
): List<AssistantBlock> {
    val blocks = content.mapNotNull { block ->
        when (block) {
            is WireContent.ThinkingBlock ->
                block.thinking.trim().takeIf(String::isNotEmpty)?.let(AssistantBlock::Thinking)

            is WireContent.TextBlock ->
                block.text.trim().takeIf(String::isNotEmpty)?.let(AssistantBlock::Text)

            is WireContent.ToolCallBlock -> if (block.id in calls.answered) {
                null
            } else {
                AssistantBlock.RunningCall(block.name, detail(block.arguments))
            }

            is WireContent.ImageBlock -> null
        }
    }.toMutableList()
    if (live && blocks.isEmpty()) blocks += AssistantBlock.Text("…")
    failure(stopReason, errorMessage)?.let { blocks += AssistantBlock.Failure(it) }
    return blocks
}

/** How a message that is not an answer ended. */
private fun failure(stopReason: String?, errorMessage: String?): String? = when (stopReason) {
    "error" -> "error: ${errorMessage ?: "unknown error"}"
    "aborted" -> errorMessage ?: "aborted"
    "length" -> "truncated"
    else -> null
}

/** What a tool call is known by: the argument naming it, and whether its result has landed. */
private class Calls(val details: Map<String, String?>, val answered: Set<String>)

private fun callIndex(entries: List<EntryRecord>): Calls {
    val details = mutableMapOf<String, String?>()
    val answered = mutableSetOf<String>()
    for (message in entries.flatMap { it.model.orEmpty() }) {
        when (message) {
            is WireMessage.Assistant ->
                message.content.filterIsInstance<WireContent.ToolCallBlock>()
                    .forEach { details[it.id] = detail(it.arguments) }

            is WireMessage.ToolResult -> answered += message.toolCallId

            else -> Unit
        }
    }
    return Calls(details, answered)
}

/** The argument a call is best named by: its command, its path, its pattern, else its first string. */
private fun detail(arguments: JsonElement): String? {
    val fields = arguments as? JsonObject ?: return null
    val named = NAMING_ARGUMENTS.firstNotNullOfOrNull { fields.string(it) }
    val first = named ?: fields.values
        .filterIsInstance<JsonPrimitive>()
        .firstOrNull { it.isString && it.content.isNotEmpty() }
        ?.content
    return first?.replace(WHITESPACE, " ")?.trim()?.takeIf(String::isNotEmpty)
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotEmpty)

private fun key(entryId: String, index: Int): String = "$entryId:$index"

private val NAMING_ARGUMENTS = listOf("command", "path", "pattern")
private val WHITESPACE = Regex("\\s+")
