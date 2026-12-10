package works.resolve.key.net

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.double

/**
 * The one decoder every frame goes through. A transcript carries far more than this UI reads —
 * provider envelopes, edits, ownership edges — and `ignoreUnknownKeys` is what lets the unread
 * stay unread: a field the host adds must not break a client that never read it.
 */
val KeyJson: Json = Json { ignoreUnknownKeys = true }

/** The prompt completion response. A null result means no matches. */
@Serializable
internal data class Completion(val items: List<CompletionItem>)

@Serializable
internal data class CompletionItem(val value: String, val label: String)

/** A model and its startup metadata, before a conversation has an agent doc. */
data class ModelPreview(
    val model: KeyDocs.AgentModel,
    val contextWindow: Long? = null,
    val thinkingLevel: String? = null
)

data class AgentOptions(
    val shortlist: List<KeyDocs.AgentModel>,
    val catalog: Map<KeyDocs.AgentModel, CatalogModel>,
    private val defaultModel: KeyDocs.AgentModel?
) {
    val defaultPreview: ModelPreview? get() = defaultModel?.let(::preview)

    fun preview(model: KeyDocs.AgentModel): ModelPreview {
        val details = catalog[model]
        return ModelPreview(model, details?.contextWindow, details?.thinkingLevel)
    }
}

@Serializable
internal data class ModelCatalog(val selections: ModelSelections, val models: List<CatalogModel>) {
    fun options(role: ConversationRole): AgentOptions {
        // The host filters the shortlist to usable models, in its saved order.
        val selection = when (role) {
            ConversationRole.ROOT -> selections.root
            ConversationRole.WORKER, ConversationRole.RESEARCHER -> selections.subagent
        }
        return AgentOptions(
            shortlist = selection?.scope.orEmpty(),
            catalog = models.associateBy { KeyDocs.AgentModel(it.provider, it.id) },
            defaultModel = selection?.defaultModel
        )
    }
}

@Serializable
internal data class ModelSelections(
    val root: ModelSelection? = null,
    val subagent: ModelSelection? = null
)

@Serializable
internal data class ModelSelection(
    @SerialName("default") val defaultModel: KeyDocs.AgentModel? = null,
    val scope: List<KeyDocs.AgentModel> = emptyList()
)

@Serializable
internal data class ConversationModels(val role: ConversationRole)

@Serializable
internal enum class ConversationRole {
    @SerialName("root")
    ROOT,

    @SerialName("worker")
    WORKER,

    @SerialName("researcher")
    RESEARCHER
}

@Serializable
data class CatalogModel(
    val provider: String,
    val id: String,
    val contextWindow: Long,
    val thinkingLevel: String? = null,
    val name: String? = null,
    /** Null on hosts that do not advertise conversation-level thinking controls. */
    val thinkingLevels: List<String>? = null
)

/** One line in the transcript picker: a context's conversation, and where it stands. */
@Serializable
data class Summary(
    val id: Long,
    /** The opening prompt line or the delegation description. */
    val title: String,
    val role: String,
    /** The directory it runs in, unset until the conversation is configured. */
    val cwd: String? = null,
    /** Steps below the conversation whose task created it: 0 for a cascade's kickoff. */
    val depth: Int,
    /** This conversation's own run is in flight. */
    val streaming: Boolean,
    /** A result is awaiting explicit acknowledgment. */
    val attention: Boolean,
    /** The host includes this conversation in ring navigation, in summaries list order. */
    val inRing: Boolean
)

/** What a view cannot say: the branch, and the context window it spends. */
@Serializable
data class Stats(
    /** The branch the cwd is on; the host omits it outside a repository. */
    val branch: String? = null,
    val contextWindow: Long
)

/** The complete transcript state published after a snapshot or an applied delta. */
@Serializable
data class Frame(val view: ConversationView, val stats: Stats, val contextTokens: Long)

/** One conversation as the host mounts it: the record, the raw entries, the built-in docs. */
@Serializable
data class ConversationView(
    val conversation: ConversationRecord,
    val entries: List<EntryRecord>,
    val docs: Map<String, JsonElement>,
    /** The entry immediately preceding this window, absent at the start of history. */
    val before: Long? = null
)

/** Owner and creator edges are unread by the UI: the id is all of the record it reads. */
@Serializable
data class ConversationRecord(val id: Long)

/**
 * One transcript event. Kinds the UI draws: pi.user, pi.assistant, pi.tool-result, pi.reset,
 * pi.compaction — the rest (pi.system, application kinds) is bookkeeping that rides along.
 */
@Serializable
data class EntryRecord(
    val id: Long,
    val conversationId: Long,
    val kind: String,
    /** Messages contributed to model context; absent for bookkeeping entries, e.g. a plain reset. */
    val model: List<WireMessage>? = null
)

/** The route accepts ID bounds, not a cursor. Its `next` only signals that more entries exist. */
@Serializable
internal data class EntryPage(val items: List<EntryRecord>, val next: JsonObject? = null)

/**
 * One message of an entry's model payload, keyed by role. Only what the UI reads is mirrored; the
 * rest of the provider's envelope (usage, timestamps, model ids) stays JSON's business.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("role")
@Serializable
sealed class WireMessage {
    /** Human input: a plain string, or an array of content blocks. */
    @Serializable
    @SerialName("user")
    data class User(val content: JsonElement) : WireMessage()

    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val content: List<WireContent>,
        val stopReason: String? = null,
        val errorMessage: String? = null
    ) : WireMessage()

    /** pi-ai spells this role "toolResult" — camelCase, unlike the entry kind's kebab. */
    @Serializable
    @SerialName("toolResult")
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: JsonElement,
        val details: JsonElement? = null,
        val isError: Boolean = false
    ) : WireMessage()

    /** Positional prompt state: pi.system entries carry these; the transcript does not draw them. */
    @Serializable
    @SerialName("system")
    data class System(val content: JsonElement) : WireMessage()
}

/** One block of message content, keyed by type. */
@Serializable
sealed class WireContent {
    @Serializable
    @SerialName("text")
    data class TextBlock(val text: String) : WireContent()

    @Serializable
    @SerialName("thinking")
    data class ThinkingBlock(val thinking: String) : WireContent()

    /** pi-ai spells this type "toolCall". Arguments stay JSON: the UI previews, never parses them. */
    @Serializable
    @SerialName("toolCall")
    data class ToolCallBlock(val id: String, val name: String, val arguments: JsonElement) :
        WireContent()

    /** Decoded so transcripts with images don't throw; the UI has nothing to say about them. */
    @Serializable
    @SerialName("image")
    data class ImageBlock(val mimeType: String? = null, val data: String? = null) : WireContent()
}

/**
 * The text of a content payload: a plain string is itself; an array joins its text blocks with
 * newlines; anything else has nothing to say. Mirrors pi-ai's contentText for what this UI reads.
 */
fun contentText(content: JsonElement): String = when (content) {
    is JsonPrimitive -> if (content.isString) content.content else ""

    is JsonArray ->
        content
            .filterIsInstance<JsonObject>()
            .filter { it.stringField("type") == "text" }
            .mapNotNull { it.stringField("text") }
            .joinToString("\n")

    else -> ""
}

/** A conversation's spend, summed from pi.usage: the counts the footer shows, plus total cost. */
data class UsageTotals(
    val input: Long,
    val output: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
    val totalTokens: Long,
    val costTotal: Double
)

/** Accessors for the built-in docs a view carries: the pieces of pi state the UI reads. */
object KeyDocs {

    /** pi.agent: where and how the conversation runs. Unread fields (extensions, tools) stay unread. */
    @Serializable
    data class AgentDoc(
        val cwd: String? = null,
        val model: AgentModel? = null,
        val thinkingLevel: String? = null
    )

    /** The model the conversation runs: a provider's name for it. */
    @Serializable
    data class AgentModel(val provider: String, val modelId: String)

    /** pi.live: the run in flight — the run, its tool round, and the answer still being written. */
    @Serializable
    data class LiveDoc(
        val generation: LiveGeneration? = null,
        val tools: List<LiveTool> = emptyList()
    )

    @Serializable
    data class LiveTool(
        val callId: String,
        val name: String,
        val status: String,
        val output: String? = null
    )

    @Serializable
    data class LiveGeneration(val message: PartialAssistant? = null)

    /**
     * The in-flight answer as committed so far. Mid-stream an assistant message may not yet have a
     * stop reason — hence a partial type that decodes only what a live frame carries for the UI.
     */
    @Serializable
    data class PartialAssistant(
        val content: List<WireContent> = emptyList(),
        val errorMessage: String? = null
    )

    /** The agent doc, when the conversation has one: absent doc, no agent. */
    fun agent(view: ConversationView): AgentDoc? =
        view.docs["pi.agent"]?.let { KeyJson.decodeFromJsonElement<AgentDoc>(it) }

    /** pi.inbox: pending user input in host order, not the queued internal writes. */
    internal fun queuedMessages(view: ConversationView): List<String> {
        val inbox = view.docs["pi.inbox"] as? JsonObject ?: return emptyList()
        val items = inbox["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { item ->
            val record = item as? JsonObject ?: return@mapNotNull null
            when (record.stringField("mode")) {
                "steer", "followUp" -> record["content"]?.let(::contentText)
                else -> null
            }
        }
    }

    /** The live doc, when the conversation is running one. */
    fun live(view: ConversationView): LiveDoc? =
        view.docs["pi.live"]?.let { KeyJson.decodeFromJsonElement<LiveDoc>(it) }

    /**
     * The conversation's spend: every model's and tool's usage summed, as the footer's totals()
     * does. The doc is walked as JSON — pi.usage carries more than the five counts, and a field
     * that is missing counts as nothing.
     */
    fun usageTotals(view: ConversationView): UsageTotals {
        val doc = view.docs["pi.usage"] as? JsonObject ?: return UsageTotals(0, 0, 0, 0, 0, 0.0)
        var input = 0L
        var output = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var totalTokens = 0L
        var costTotal = 0.0
        for (bucket in listOf("models", "tools")) {
            val records = doc[bucket] as? JsonObject ?: continue
            for (usage in records.values) {
                val record = usage as? JsonObject ?: continue
                input += record.count("input")
                output += record.count("output")
                cacheRead += record.count("cacheRead")
                cacheWrite += record.count("cacheWrite")
                totalTokens += record.count("totalTokens")
                costTotal += record.costTotal()
            }
        }
        return UsageTotals(input, output, cacheRead, cacheWrite, totalTokens, costTotal)
    }
}

private fun JsonObject.stringField(key: String): String? {
    val value = this[key] as? JsonPrimitive ?: return null
    return if (value.isString) value.content else null
}

private fun JsonObject.count(field: String): Long = this[field].asNumber()?.toLong() ?: 0L

private fun JsonObject.costTotal(): Double =
    (this["cost"] as? JsonObject)?.get("total").asNumber() ?: 0.0

private fun JsonElement?.asNumber(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString || primitive is JsonNull) return null
    return primitive.double
}
