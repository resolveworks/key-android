package works.resolve.key.net

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/**
 * One failed call to the host: the word for it, the host's own body text when it sent one, and the
 * IO failure beneath it when there was one.
 */
class KeyClientException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The host's client: the POSTs that ask it to act, and the SSE streams that watch it work. */
class KeyClient(baseUrl: String, private val http: OkHttpClient = OkHttpClient()) {

    /** The host's origin, one trailing slash stripped; an unusable URL refuses construction. */
    private val base: String = baseUrl.removeSuffix("/").also { it.toHttpUrl() }

    private val sse: EventSource.Factory = EventSources.createFactory(http)

    /**
     * Ask the host to resolve the directory and start a trajectory, and answer the id of the
     * conversation it minted: the caller opens that transcript at once, before the summaries
     * stream has heard of it.
     */
    suspend fun createConversation(
        prompt: String,
        cwd: String,
        model: KeyDocs.AgentModel? = null,
        thinkingLevel: String? = null
    ): Long {
        val request = CreateConversationRequest(prompt, cwd, model, thinkingLevel)
        val answer = post("/api/conversations", KeyJson.encodeToString(request))
        return KeyJson.decodeFromString<CreatedConversation>(answer).conversation
    }

    /** A draft uses root options; an existing chat gets the shortlist for its host-assigned role. */
    internal suspend fun agentOptions(conversationId: Long? = null): AgentOptions {
        val role = if (conversationId == null) {
            ConversationRole.ROOT
        } else {
            get<ConversationModels>("/api/conversations/$conversationId/models").role
        }
        return get<ModelCatalog>("/api/models").options(role)
    }

    /** Change only this conversation; the transcript stream publishes the new agent state. */
    internal suspend fun switchModel(conversationId: Long, model: KeyDocs.AgentModel) {
        post("/api/conversations/$conversationId/model", KeyJson.encodeToString(model))
    }

    internal suspend fun changeThinking(
        conversationId: Long,
        model: KeyDocs.AgentModel,
        level: String
    ) {
        post(
            "/api/conversations/$conversationId/thinking",
            KeyJson.encodeToString(ThinkingRequest(model, level))
        )
    }

    private suspend inline fun <reified T> get(path: String): T {
        val body = execute(Request.Builder().url("$base$path").build())
        return try {
            KeyJson.decodeFromString<T>(body)
        } catch (error: IllegalArgumentException) {
            throw KeyClientException("GET $path: invalid response", error)
        }
    }

    /** Request path completions as if Tab were pressed, even for an empty or absolute prefix. */
    internal suspend fun complete(cwd: String, text: String): Completion? {
        val answer = post("/api/complete", KeyJson.encodeToString(CompleteRequest(cwd, text, true)))
        return try {
            KeyJson.decodeFromString<Completion?>(answer)
        } catch (error: IllegalArgumentException) {
            throw KeyClientException("POST /api/complete: invalid completion", error)
        }
    }

    /** Message an existing conversation: steering it when busy, queueing otherwise. */
    suspend fun message(conversationId: Long, prompt: String) {
        post(
            "/api/conversations/$conversationId/messages",
            KeyJson.encodeToString(MessageRequest(prompt))
        )
    }

    /** Take back only the messages the host could still withdraw, without stopping the run. */
    internal suspend fun dequeue(conversationId: Long): List<String> {
        val path = "/api/conversations/$conversationId/dequeue"
        val body = post(path, "")
        return try {
            KeyJson.decodeFromString<DequeueReceipt>(body).messages
        } catch (error: IllegalArgumentException) {
            throw KeyClientException("POST $path: invalid dequeue receipt", error)
        }
    }

    /** Acknowledge results through this point without starting a run. */
    internal suspend fun acknowledge(conversationId: Long) {
        post("/api/conversations/$conversationId/ack")
    }

    /** Interrupt a conversation: abort its current run, and nothing else. */
    suspend fun abort(conversationId: Long) {
        post("/api/conversations/$conversationId/abort", "")
    }

    /** Every list event replaces the whole list. */
    fun summaries(): Flow<List<Summary>> = frames("/api/conversations") {
        { _, data -> KeyJson.decodeFromString<List<Summary>>(data) }
    }

    /** Read a page of settled history inside inclusive entry ID bounds, newest first. */
    internal suspend fun entries(id: Long, bounds: LongRange, limit: Int): EntryPage {
        val url = "$base/api/conversations/$id/entries".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("minEntryId", bounds.first.toString())
            .addQueryParameter("maxEntryId", bounds.last.toString())
            .addQueryParameter("order", "descending")
            .build()
        val body = execute(Request.Builder().url(url).build())
        return try {
            KeyJson.decodeFromString<EntryPage>(body)
        } catch (error: IllegalArgumentException) {
            throw KeyClientException("GET ${url.encodedPath}: invalid entry page", error)
        }
    }

    /**
     * One transcript's frames. A 404 before any frame means the conversation never existed, and
     * fails the flow; a 404 after frames means the host forgot it, and the transcript it was
     * serving is over, not missing — the flow then ends as completed.
     */
    fun conversation(id: Long): Flow<Frame> =
        frames("/api/conversations/$id", terminal404 = true) { TranscriptReplica()::read }

    /**
     * One POST answered: the 2xx body text. A refusal carries the host's body in the exception; an
     * unreachable host carries the IO failure. Nothing retries — a failed POST is the caller's.
     */
    private suspend fun post(path: String, body: String? = null): String = execute(
        Request.Builder().url("$base$path")
            .post(body?.toRequestBody(jsonMediaType) ?: ByteArray(0).toRequestBody()).build()
    )

    private suspend fun execute(request: Request): String {
        val name = "${request.method} ${request.url.encodedPath}"
        return try {
            http.newCall(request).await { response ->
                val answer = response.body.string()
                if (!response.isSuccessful) {
                    throw KeyClientException(
                        "$name: HTTP ${response.code} $answer"
                    )
                }
                answer
            }
        } catch (failure: IOException) {
            throw KeyClientException("$name: ${failure.message}", failure)
        }
    }

    /** Reconnect transport drops with backoff and a fresh decoder; invalid events fail the watch. */
    private fun <T> frames(
        path: String,
        terminal404: Boolean = false,
        decoder: () -> (String?, String) -> T
    ): Flow<T> = callbackFlow {
        launch {
            var emitted = false
            var backoffMs = RECONNECT_BASE_MS
            while (true) {
                val end = connect(path, decoder()) { frame ->
                    emitted = true
                    trySendBlocking(frame)
                }
                if (terminal404 && end is StreamEnd.Dropped && end.http == 404) {
                    // The one HTTP answer that is a fact about the conversation, not a connection.
                    if (emitted) {
                        close()
                    } else {
                        close(KeyClientException("no such conversation: $path"))
                    }
                    return@launch
                }
                if (end is StreamEnd.Corrupt) {
                    close(
                        KeyClientException(
                            "stream $path: corrupt ${end.event ?: "unnamed"} event",
                            end.cause
                        )
                    )
                    return@launch
                }
                if (end is StreamEnd.Dropped && end.opened) backoffMs = RECONNECT_BASE_MS
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
            }
        }
        awaitClose { }
    }

    /**
     * One SSE connection, from its open to its end, delivering frames into [onFrame]. Returns when
     * the stream drops, the host refuses it, or a frame fails to decode; the caller's cancellation
     * cancels the EventSource, which is what closes the connection.
     */
    private suspend fun <T> connect(
        path: String,
        decode: (String?, String) -> T,
        onFrame: (T) -> Unit
    ): StreamEnd = suspendCancellableCoroutine { continuation ->
        var opened = false
        val source = sse.newEventSource(
            Request.Builder().url("$base$path").build(),
            object : EventSourceListener() {
                override fun onOpen(eventSource: EventSource, response: Response) {
                    opened = true
                }

                override fun onEvent(
                    eventSource: EventSource,
                    id: String?,
                    type: String?,
                    data: String
                ) {
                    if (!continuation.isActive) return
                    val frame = try {
                        decode(type, data)
                    } catch (error: Exception) {
                        // A frame that does not decode is invalid state; okhttp would swallow the
                        // throw into a plain onFailure and the flow would retry it forever, so it
                        // surfaces here, to fail the watch — and the connection with it.
                        if (continuation.isActive) {
                            continuation.resume(
                                StreamEnd.Corrupt(type, error)
                            )
                        }
                        eventSource.cancel()
                        return
                    }
                    onFrame(frame)
                }

                override fun onClosed(eventSource: EventSource) {
                    if (continuation.isActive) {
                        continuation.resume(StreamEnd.Dropped(null, opened))
                    }
                }

                override fun onFailure(
                    eventSource: EventSource,
                    t: Throwable?,
                    response: Response?
                ) {
                    if (continuation.isActive) {
                        continuation.resume(StreamEnd.Dropped(response?.code, opened))
                    }
                }
            }
        )
        continuation.invokeOnCancellation { source.cancel() }
    }
}

/** How one SSE connection ended. */
private sealed interface StreamEnd {

    /** The stream ended or never opened: the ordinary end, and the reconnect rule's to answer. */
    data class Dropped(val http: Int?, val opened: Boolean) : StreamEnd

    /** A frame failed to decode: invalid state fails the watch instead of retrying it. */
    data class Corrupt(val event: String?, val cause: Throwable) : StreamEnd
}

/** Read on OkHttp's dispatcher; cancellation closes the call even mid-body. */
private suspend fun <T> Call.await(read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use(read)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                        return
                    }
                    continuation.resume(result)
                }
            }
        )
        continuation.invokeOnCancellation { cancel() }
    }

@Serializable
private data class CreateConversationRequest(
    val prompt: String,
    val cwd: String,
    val model: KeyDocs.AgentModel? = null,
    val thinkingLevel: String? = null
)

@Serializable
private data class MessageRequest(val prompt: String)

@Serializable
private data class DequeueReceipt(val messages: List<String>)

@Serializable
private data class CompleteRequest(val cwd: String, val text: String, val force: Boolean)

@Serializable
private data class ThinkingRequest(val model: KeyDocs.AgentModel, val level: String)

@Serializable
private data class CreatedConversation(val conversation: Long)

private const val RECONNECT_BASE_MS = 250L
private const val RECONNECT_MAX_MS = 5_000L
private val jsonMediaType: MediaType = "application/json".toMediaType()
