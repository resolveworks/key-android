package works.resolve.key.net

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
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
     * Start a trajectory. The answered number is a TASK id, not a conversation id: the run mints
     * the conversation, and its id first shows up in the summaries stream — the client that opens
     * the new transcript finds it there by the prompt it sent.
     */
    suspend fun run(prompt: String, cwd: String): Long {
        val answer = post("/api/run", KeyJson.encodeToString(RunRequest(prompt, cwd)))
        return KeyJson.decodeFromString<RunReceipt>(answer).task
    }

    /** Message an existing conversation: steering it when busy, queueing otherwise. */
    suspend fun message(conversationId: Long, prompt: String) {
        post(
            "/api/conversations/$conversationId/messages",
            KeyJson.encodeToString(MessageRequest(prompt)),
        )
    }

    /** Interrupt a conversation: abort its current run, and nothing else. */
    suspend fun abort(conversationId: Long) {
        post("/api/conversations/$conversationId/abort", "")
    }

    /** Every transcript list snapshot: the first frame is the whole list, every later frame replaces it. */
    fun summaries(): Flow<List<Summary>> =
        frames("/api/conversations") { text -> KeyJson.decodeFromString<List<Summary>>(text) }

    /**
     * One transcript's frames. A 404 before any frame means the conversation never existed, and
     * fails the flow; a 404 after frames means the host forgot it, and the transcript it was
     * serving is over, not missing — the flow then ends as completed.
     */
    fun conversation(id: Long): Flow<Frame> =
        frames("/api/conversations/$id", terminal404 = true) { text ->
            KeyJson.decodeFromString<Frame>(text)
        }

    /**
     * One POST answered: the 2xx body text. A refusal carries the host's body in the exception; an
     * unreachable host carries the IO failure. Nothing retries — a failed POST is the caller's.
     */
    private suspend fun post(path: String, body: String): String {
        val request = Request.Builder()
            .url("$base$path")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        val response = try {
            http.newCall(request).await()
        } catch (failure: IOException) {
            throw KeyClientException("POST $path: ${failure.message}", failure)
        }
        response.use {
            val answer = it.body.string()
            if (!it.isSuccessful) throw KeyClientException("POST $path: HTTP ${it.code} $answer")
            return answer
        }
    }

    /**
     * One SSE endpoint as a flow of its frames. The host's SSE is data-only — no event names, no
     * ids, and no keepalive data lines — so every `data:` line is one whole JSON frame, and comment
     * pings are the reader's to skip. A dropped connection is the ordinary case (the host restarts
     * on its own schedule, mid-stream included), so the flow never dies of it: it resubscribes,
     * 250 ms doubling to a 5 s cap — a down host is asked politely, not hammered — with the pause
     * reset by every connection that got as far as opening. Only collection's cancellation ends
     * the watch, closing the EventSource with it.
     */
    private fun <T> frames(
        path: String,
        terminal404: Boolean = false,
        decode: (String) -> T,
    ): Flow<T> = callbackFlow {
        launch {
            var emitted = false
            var backoffMs = RECONNECT_BASE_MS
            while (true) {
                val end = connect(path, decode) { frame ->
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
        decode: (String) -> T,
        onFrame: (T) -> Unit,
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
                    data: String,
                ) {
                    val frame = try {
                        decode(data)
                    } catch (error: Exception) {
                        // A frame that does not decode is invalid state; okhttp would swallow the
                        // throw into a plain onFailure and the flow would retry it forever, so it
                        // surfaces here instead, to fail the watch.
                        if (continuation.isActive) continuation.resume(StreamEnd.Corrupt(error))
                        return
                    }
                    onFrame(frame)
                }

                override fun onClosed(eventSource: EventSource) {
                    if (continuation.isActive) {
                        continuation.resume(StreamEnd.Dropped(null, null, opened))
                    }
                }

                override fun onFailure(
                    eventSource: EventSource,
                    t: Throwable?,
                    response: Response?,
                ) {
                    if (continuation.isActive) {
                        continuation.resume(StreamEnd.Dropped(response?.code, t, opened))
                    }
                }
            },
        )
        continuation.invokeOnCancellation { source.cancel() }
    }
}

/** How one SSE connection ended. */
private sealed interface StreamEnd {

    /** The stream ended or never opened: the ordinary end, and the reconnect rule's to answer. */
    data class Dropped(val http: Int?, val cause: Throwable?, val opened: Boolean) : StreamEnd

    /** A frame failed to decode: invalid state fails the watch instead of retrying it. */
    data class Corrupt(val cause: Throwable) : StreamEnd
}

/** One call, awaited; the caller's cancellation cancels it. */
private suspend fun Call.await(): Response =
    suspendCancellableCoroutine { continuation ->
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response)
                }
            },
        )
        continuation.invokeOnCancellation { cancel() }
    }

@Serializable
private data class RunRequest(val prompt: String, val cwd: String)

@Serializable
private data class MessageRequest(val prompt: String)

@Serializable
private data class RunReceipt(val task: Long)

private const val RECONNECT_BASE_MS = 250L
private const val RECONNECT_MAX_MS = 5_000L
private val jsonMediaType: MediaType = "application/json".toMediaType()
