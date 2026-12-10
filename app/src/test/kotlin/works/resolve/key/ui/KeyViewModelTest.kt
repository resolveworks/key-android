package works.resolve.key.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import works.resolve.key.assertJsonBody
import works.resolve.key.data.SettingsRepository
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.ModelPreview
import works.resolve.key.snapshot
import works.resolve.key.sse
import works.resolve.key.summaries
import works.resolve.key.transcriptSse
import works.resolve.key.userEntry

/**
 * The view model over the real client and a real socket: what it does with the frames the host
 * sends, and what it refuses to do with the ones it does not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    /** Every view model a test built, so the teardown can end their watches with the server. */
    private val viewModels = CopyOnWriteArrayList<KeyViewModel>()
    private lateinit var settings: SettingsRepository

    /** One response per request, chosen by the test through [reply]. */
    @Volatile
    private var reply: (String) -> MockResponse = { MockResponse().setResponseCode(404) }

    @Volatile
    private var createReply: () -> MockResponse = { missing() }

    @BeforeTest
    fun start() {
        Dispatchers.setMain(Dispatchers.Default)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return if (request.isCreateConversation) {
                    createReply()
                } else {
                    reply(
                        request.path.orEmpty()
                    )
                }
            }
        }
        server.start()
        settings = SettingsRepository(
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tmp.root, "settings.preferences_pb") }
            )
        )
    }

    @AfterTest
    fun stop() {
        // A live view model would keep retrying the port this shutdown closes, for the rest of
        // the JVM run, and write over the next test's state with it.
        val jobs = viewModels.map { it.viewModelScope.coroutineContext[Job]!! }
        jobs.forEach { it.cancel() }
        runBlocking { withTimeout(5_000) { jobs.joinAll() } }
        server.shutdown()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun newViewModel(): KeyViewModel =
        KeyViewModel(settings, ::client).also { viewModels += it }

    @Test
    fun `a saved host lists the conversations its summaries frame carries`() {
        reply = { path -> if (path == "/api/conversations") sse(summaries(7)) else missing() }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }

        val viewModel = newViewModel()

        val state = viewModel.await { it.summaries != null }
        assertEquals(listOf(7L), state.summaries!!.map { it.id })
        assertNull(state.hostSettings)
    }

    @Test
    fun `tool links open unlisted conversations and Back retraces the jumps`() {
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))
                "/api/conversations/3" -> transcriptSse(snapshot())
                "/api/conversations/7" -> transcriptSse(snapshot(conversationId = 7))
                "/api/conversations/9" -> transcriptSse(snapshot(conversationId = 9))
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.await { it.summaries != null }

        fun awaitTranscript(id: Long): TranscriptState =
            viewModel.await { it.transcript?.frame?.view?.conversation?.id == id }.transcript!!

        viewModel.open(3)
        awaitTranscript(3)
        viewModel.editDraft("unfinished prompt")
        viewModel.openToolConversation(7)
        awaitTranscript(7)
        viewModel.openToolConversation(9)
        awaitTranscript(9)

        viewModel.goBack()
        awaitTranscript(7)
        viewModel.goBack()
        assertEquals("unfinished prompt", awaitTranscript(3).draft)
        viewModel.goBack()
        assertNull(viewModel.uiState.value.transcript)
    }

    @Test
    fun `only an explicit acknowledgment posts and summaries update the ring`() {
        val requested = CountDownLatch(1)
        fun respondWith(frame: String) {
            reply = { path ->
                when (path) {
                    "/api/conversations" -> sse(frame)

                    "/api/conversations/7" -> transcriptSse(snapshot(conversationId = 7))

                    "/api/conversations/3" -> transcriptSse(snapshot())

                    "/api/conversations/3/ack" -> {
                        requested.countDown()
                        MockResponse().setResponseCode(202)
                    }

                    else -> missing()
                }
            }
        }
        respondWith(summaries(7, 3, streaming = setOf(7L, 3L), attention = setOf(3L)))
        val viewModel = connectedViewModel()
        viewModel.await { it.ringCount == 1 }
        viewModel.open(7)
        assertNull(viewModel.uiState.value.acknowledgeableConversationId)
        viewModel.acknowledge(7)
        viewModel.cycleAttention(forward = true)
        viewModel.await { it.transcript?.frame != null && it.acknowledgeableConversationId == 3L }
        viewModel.editDraft("keep this draft")
        viewModel.cycleAttention(forward = true)
        assertEquals(3L, viewModel.uiState.value.transcript?.conversationId)
        assertTrue(requests.none { it.method == "POST" })

        viewModel.acknowledge(3)
        assertTrue(requested.await(5, TimeUnit.SECONDS))
        val ack = requests.single { it.method == "POST" }
        assertEquals("/api/conversations/3/ack", ack.path)
        assertEquals(0L, ack.bodySize)

        // Clearing attention removes even a running chat from the ring without closing it.
        respondWith(summaries(7, 3, streaming = setOf(7L, 3L)))
        val running = viewModel.await { it.ringCount == 0 }
        assertNull(running.acknowledgeableConversationId)
        assertTrue(running.streaming(3))
        assertEquals(3L, running.transcript?.conversationId)
        assertEquals("keep this draft", running.transcript?.draft)
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test
    fun `a refused acknowledgment leaves the action available and is not replayed`() {
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3, attention = setOf(3L)))

                "/api/conversations/3" -> transcriptSse(snapshot())

                "/api/conversations/3/ack" -> MockResponse().setResponseCode(
                    500
                ).setBody("not saved")

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.acknowledgeableConversationId == 3L }
        viewModel.acknowledge(3)

        val failed = viewModel.await { it.banner != null }
        assertTrue(failed.banner!!.message.contains("not saved"))
        assertFalse(failed.banner.retryable)
        assertEquals(3L, failed.acknowledgeableConversationId)
        assertEquals(1, failed.ringCount)
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test
    fun `cycling wraps in host list order using only attention`() {
        fun respondWith(vararg attention: Long) {
            reply = { path ->
                when (path) {
                    "/api/conversations" -> sse(
                        summaries(
                            7,
                            9,
                            3,
                            5,
                            8,
                            streaming = setOf(7L, 9L),
                            attention = attention.toSet()
                        )
                    )

                    else -> path.substringAfterLast('/').toLongOrNull()?.let { id ->
                        transcriptSse(snapshot(conversationId = id))
                    } ?: missing()
                }
            }
        }
        respondWith(9, 3, 8)
        val viewModel = connectedViewModel()
        viewModel.await { it.ringCount == 3 }

        fun step(forward: Boolean, id: Long) {
            viewModel.cycleAttention(forward)
            assertEquals(id, viewModel.uiState.value.transcript?.conversationId)
        }
        step(forward = false, id = 8)
        step(forward = true, id = 9)
        step(forward = true, id = 3)
        step(forward = false, id = 9)
        step(forward = false, id = 8)

        respondWith(9, 3)
        val updated = viewModel.await { it.ringCount == 2 }
        assertEquals(8L, updated.transcript?.conversationId)
        // From outside the ring, the next key still enters at the corresponding end.
        step(forward = true, id = 9)
        viewModel.open(7)
        step(forward = false, id = 3)
    }

    @Test
    fun `cycling skips new chat composers without discarding drafts`() {
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(7, 3, attention = setOf(7L, 3L)))
                "/api/conversations/7" -> transcriptSse(snapshot(conversationId = 7))
                "/api/conversations/3" -> transcriptSse(snapshot())
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.await { it.ringCount == 2 }
        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        viewModel.cycleAttention(forward = false)
        assertEquals(3L, viewModel.uiState.value.transcript?.conversationId)

        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        viewModel.editFreshDraft("start here")
        viewModel.cycleAttention(forward = true)
        assertEquals(7L, viewModel.uiState.value.transcript?.conversationId)
        viewModel.editDraft("reply here")
        viewModel.cycleAttention(forward = false)
        assertEquals(3L, viewModel.uiState.value.transcript?.conversationId)
        viewModel.cycleAttention(forward = true)
        assertEquals("reply here", viewModel.uiState.value.transcript?.draft)

        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        assertEquals("start here", viewModel.uiState.value.fresh?.draft)
        assertTrue(requests.none { it.method == "POST" && it.path != "/api/complete" })
    }

    @Test
    fun `cycling does not navigate while settings or the directory picker are open`() {
        reply = { path ->
            if (path == "/api/conversations") {
                sse(summaries(3, attention = setOf(3L)))
            } else {
                missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.await { it.ringCount == 1 }
        viewModel.openSettings()
        viewModel.cycleAttention(forward = true)
        assertTrue(viewModel.uiState.value.hostSettings != null)
        assertNull(viewModel.uiState.value.transcript)

        viewModel.dismissSettings()
        viewModel.newConversation()
        viewModel.cycleAttention(forward = true)
        assertTrue(viewModel.uiState.value.directoryPicker != null)
        assertNull(viewModel.uiState.value.transcript)
    }

    @Test
    fun `an empty ring stays empty even with an unsent draft`() {
        reply = { path ->
            if (path == "/api/conversations") {
                sse(summaries(7, streaming = setOf(7L)))
            } else {
                missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.await { it.ringCount == 0 }
        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        viewModel.editFreshDraft("a real draft")
        viewModel.cycleAttention(forward = true)
        assertEquals("a real draft", viewModel.uiState.value.fresh?.draft)

        viewModel.open(7)
        viewModel.cycleAttention(forward = false)
        assertEquals(7L, viewModel.uiState.value.transcript?.conversationId)
        assertNull(viewModel.uiState.value.fresh)
    }

    @Test
    fun `a host is asked for until one is saved`() {
        val viewModel = newViewModel()

        val state = viewModel.await { it.hostSettings != null }
        assertNull(state.hostUrl)

        viewModel.editHostUrl("not a url")
        viewModel.saveHost()
        val refused = viewModel.await { !it.hostSettings?.error.isNullOrEmpty() }
        assertNull(refused.hostUrl)
        assertNull(runBlocking { settings.currentSettings().hostUrl })
    }

    @Test
    fun `the transcript keeps the stats a later frame omits and follows the context`() {
        reply = { path ->
            when {
                path == "/api/conversations" -> sse(summaries(7))

                path == "/api/conversations/3" -> transcriptSse(
                    snapshot(contextTokens = 12000),
                    "delta" to """{"ops":[],"contextTokens":420}"""
                )

                else -> missing()
            }
        }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        val viewModel = newViewModel()
        viewModel.await { it.summaries != null }

        viewModel.open(3)

        val state = viewModel.await { it.transcript?.frame?.contextTokens == 420L }
        assertEquals(100000L, state.transcript!!.frame!!.stats.contextWindow)
    }

    @Test
    fun `paged history is displayed without changing the streamed window`() {
        val entry = userEntry(15, "earlier")
        reply = { path ->
            when {
                path == "/api/conversations" -> sse(summaries(3))

                path == "/api/conversations/3" -> transcriptSse(
                    snapshot(userEntry(20, "now"), before = 15)
                )

                path.startsWith("/api/conversations/3/entries?") ->
                    MockResponse().setBody("""{"items":[$entry]}""")

                else -> missing()
            }
        }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        val viewModel = newViewModel()
        viewModel.await { it.summaries != null }
        viewModel.open(3)
        val open = viewModel.await { it.transcript?.frame != null }.transcript!!
        assertEquals(listOf(0L..15L), open.history.gaps)

        viewModel.loadHistory(open.history.gaps.single())

        val loaded = viewModel.await {
            it.transcript?.history?.gaps?.isEmpty() == true
        }.transcript!!
        assertEquals(listOf(20L), loaded.frame!!.view.entries.map { it.id })
        assertEquals(listOf(15L, 20L), loaded.history.entries.keys.toList())
        val request = requests.single { it.path.orEmpty().contains("/entries?") }
        assertEquals("GET", request.method)
        assertEquals("0", request.requestUrl!!.queryParameter("minEntryId"))
        assertEquals("15", request.requestUrl!!.queryParameter("maxEntryId"))
        assertEquals("50", request.requestUrl!!.queryParameter("limit"))
        assertEquals("descending", request.requestUrl!!.queryParameter("order"))
    }

    @Test
    fun `a page from a closed transcript cannot update a new watch of the same ID`() {
        val requested = CountDownLatch(1)
        val reopened = AtomicBoolean()
        reply = { path ->
            when {
                path == "/api/conversations" -> sse(summaries(3))

                path == "/api/conversations/3" -> if (reopened.get()) {
                    transcriptSse(snapshot(userEntry(40, "reopened"), before = 30))
                } else {
                    transcriptSse(snapshot(userEntry(20, "opening"), before = 15))
                }

                path.startsWith("/api/conversations/3/entries?") -> {
                    requested.countDown()
                    MockResponse().setBody("""{"items":[${userEntry(15, "abandoned page")}]}""")
                        .setBodyDelay(500, TimeUnit.MILLISECONDS)
                }

                else -> missing()
            }
        }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        val viewModel = newViewModel()
        viewModel.await { it.summaries != null }
        viewModel.open(3)
        val first = viewModel.await { it.transcript?.frame?.view?.before == 15L }.transcript!!
        viewModel.loadHistory(first.history.gaps.single())
        assertTrue(requested.await(5, TimeUnit.SECONDS))

        viewModel.close()
        reopened.set(true)
        viewModel.open(3)
        viewModel.await { it.transcript?.frame?.view?.before == 30L }
        runBlocking { delay(600) }

        val latest = viewModel.uiState.value.transcript!!
        assertEquals(listOf(40L), latest.history.entries.keys.toList())
        assertEquals(listOf(0L..30L), latest.history.gaps)
        assertFalse(latest.loadingHistory)
    }

    @Test
    fun `a message the host refuses leaves the draft typed`() {
        reply = { path ->
            when {
                path == "/api/conversations" -> sse(summaries(7))
                path == "/api/conversations/3" -> transcriptSse(snapshot())
                else -> MockResponse().setResponseCode(500).setBody("no conversation model")
            }
        }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        val viewModel = newViewModel()
        // The watch starts under the saved host: opening before it is known opens nothing.
        viewModel.await { it.summaries != null }
        viewModel.open(3)
        viewModel.await { it.transcript?.frame != null }

        viewModel.editDraft("and another thing")
        viewModel.send()

        val state = viewModel.await { it.banner != null }
        assertTrue("no conversation model" in state.banner!!.message)
        assertEquals("and another thing", state.transcript!!.draft)
        assertFalse(state.transcript.transferringDraft)
    }

    @Test
    fun `dequeue restores only the host's withdrawn messages above the latest draft`() {
        val requested = CountDownLatch(1)
        val respond = CountDownLatch(1)
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))

                "/api/conversations/3" -> transcriptWithQueue()

                "/api/conversations/3/dequeue" -> {
                    requested.countDown()
                    respond.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"messages":["second","third"]}""")
                }

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.hasQueuedMessages() == true }
        viewModel.editDraft("draft")
        viewModel.dequeue()
        try {
            assertTrue(requested.await(5, TimeUnit.SECONDS))
            assertTrue(viewModel.uiState.value.transcript?.transferringDraft == true)
            viewModel.editDraft("draft with more typing")
            viewModel.send()
            viewModel.dequeue()
        } finally {
            respond.countDown()
        }

        val restored = viewModel.await { it.transcript?.transferringDraft == false }
        assertEquals("second\n\nthird\n\ndraft with more typing", restored.transcript?.draft)
        assertNull(restored.banner)
        assertEquals(
            listOf("/api/conversations/3/dequeue"),
            requests.filter {
                it.method == "POST"
            }.map { it.path }
        )
    }

    @Test
    fun `an empty dequeue does not copy stale previews into the draft`() {
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))
                "/api/conversations/3" -> transcriptWithQueue()
                "/api/conversations/3/dequeue" -> MockResponse().setBody("""{"messages":[]}""")
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.hasQueuedMessages() == true }
        viewModel.editDraft("keep this")
        viewModel.dequeue()

        val state = viewModel.await { it.transcript?.transferringDraft == false }
        assertEquals("keep this", state.transcript?.draft)
        assertNull(state.banner)
        assertEquals(1, requests.count { it.path == "/api/conversations/3/dequeue" })
    }

    @Test
    fun `a rejected dequeue leaves the draft and previews alone`() {
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))

                "/api/conversations/3" -> transcriptWithQueue()

                "/api/conversations/3/dequeue" ->
                    MockResponse().setResponseCode(500).setBody("cannot withdraw messages")

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.hasQueuedMessages() == true }
        viewModel.editDraft("keep this")
        viewModel.dequeue()

        val state = viewModel.await { it.banner != null }
        assertTrue("cannot withdraw messages" in state.banner!!.message)
        assertFalse(state.banner.retryable)
        assertEquals("keep this", state.transcript?.draft)
        assertTrue(state.transcript?.hasQueuedMessages() == true)
        assertFalse(state.transcript.transferringDraft)
    }

    @Test
    fun `one picker changes the model and its thinking and only the stream updates the footer`() {
        val current = KeyDocs.AgentModel("faux", "flash")
        val next = KeyDocs.AgentModel("faux", "chat")
        val publishModel = AtomicBoolean()
        val publishThinking = AtomicBoolean()
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))

                "/api/conversations/3" -> transcriptSse(
                    *buildList {
                        add(snapshot(model = current, thinkingLevel = "high"))
                        if (publishModel.get()) {
                            add(
                                "delta" to
                                    """{"ops":[["s",["docs","pi.agent","model"],{"provider":"faux","modelId":"chat"}],["s",["docs","pi.agent","thinkingLevel"],"medium"]]}"""
                            )
                        }
                        if (publishThinking.get()) {
                            add(
                                "delta" to
                                    """{"ops":[["s",["docs","pi.agent","thinkingLevel"],"xhigh"]]}"""
                            )
                        }
                    }.toTypedArray()
                )

                "/api/conversations/3/models" -> MockResponse().setBody(
                    """{"role":"worker","model":{"provider":"faux","modelId":"flash"}}"""
                )

                "/api/models" -> modelCatalog()

                "/api/conversations/3/model" -> MockResponse().setBody(
                    """{"model":{"provider":"faux","modelId":"chat"},"thinkingLevel":"medium"}"""
                )

                "/api/conversations/3/thinking" -> MockResponse().setResponseCode(202)

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.agent?.model == current }
        viewModel.editDraft("draft stays")

        viewModel.openAgentPicker()
        val picker = viewModel.await { it.agentPicker?.options != null }.agentPicker!!
        assertEquals(listOf(next, current), picker.options?.shortlist)
        assertEquals("Chat", picker.options?.catalog?.get(next)?.name)
        assertEquals(listOf("off", "high"), picker.thinkingLevels(current))
        viewModel.selectModel(KeyDocs.AgentModel("faux", "plain"))
        viewModel.selectModel(current)
        viewModel.selectThinking("xhigh")
        assertEquals(picker, viewModel.uiState.value.agentPicker)
        assertTrue(requests.none { it.method == "POST" })
        viewModel.selectModel(next)

        val switched = viewModel.await { it.agentPicker?.saving == false }
        assertEquals(current, switched.agent?.model)
        val post = requests.single { it.method == "POST" }
        assertEquals("/api/conversations/3/model", post.path)
        post.assertJsonBody("""{"provider":"faux","modelId":"chat"}""")
        publishModel.set(true)
        val updated = viewModel.await {
            it.transcript?.agent?.thinkingLevel == "medium"
        }
        assertEquals(next, updated.agent?.model)
        assertEquals(listOf("medium", "xhigh"), updated.agentPicker?.thinkingLevels(next))

        viewModel.selectThinking("xhigh")
        val changed = viewModel.await { it.agentPicker?.saving == false }
        assertEquals("medium", changed.agent?.thinkingLevel)
        val thinkingPost = requests.single { it.path == "/api/conversations/3/thinking" }
        assertEquals("POST", thinkingPost.method)
        thinkingPost.assertJsonBody(
            """{"model":{"provider":"faux","modelId":"chat"},"level":"xhigh"}"""
        )
        publishThinking.set(true)
        val final = viewModel.await { it.agent?.thinkingLevel == "xhigh" }
        assertEquals("draft stays", final.transcript?.draft)
        assertEquals(picker, final.agentPicker)
        assertTrue(requests.none { it.path == "/api/thinking" })
        viewModel.dismissAgentPicker()
        assertEquals("draft stays", viewModel.uiState.value.transcript?.draft)
        assertNull(viewModel.uiState.value.agentPicker)
    }

    @Test
    fun `a rejected model switch leaves the picker open and does not retry the write`() {
        val current = KeyDocs.AgentModel("faux", "flash")
        val next = KeyDocs.AgentModel("faux", "plain")
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))

                "/api/conversations/3" -> transcriptSse(snapshot(model = current))

                "/api/conversations/3/models" -> MockResponse().setBody("""{"role":"root"}""")

                "/api/models" -> modelCatalog()

                "/api/conversations/3/model" ->
                    MockResponse().setResponseCode(500).setBody("model is not available")

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.agent?.model == current }
        viewModel.openAgentPicker()
        viewModel.await { it.agentPicker?.options != null }
        viewModel.selectModel(next)

        val open = viewModel.await { it.agentPicker?.error != null }
        assertTrue("model is not available" in open.agentPicker!!.error!!)
        assertEquals(listOf(next), open.agentPicker.options?.shortlist)
        assertFalse(open.agentPicker.saving)
        assertEquals(current, open.agent?.model)
        viewModel.goBack()
        assertNull(viewModel.uiState.value.agentPicker)
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test
    fun `a shortlist read cannot reopen the picker after switching conversations`() {
        val current = KeyDocs.AgentModel("faux", "flash")
        val requested = CountDownLatch(1)
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3, 7))

                "/api/conversations/3" -> transcriptSse(snapshot(model = current))

                "/api/conversations/7" -> transcriptSse(
                    snapshot(conversationId = 7, model = current)
                )

                "/api/conversations/3/models" -> MockResponse().setBody("""{"role":"root"}""")

                "/api/models" -> {
                    requested.countDown()
                    modelCatalog().setBodyDelay(500, TimeUnit.MILLISECONDS)
                }

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.agent?.model == current }
        viewModel.openAgentPicker()
        assertTrue(requested.await(5, TimeUnit.SECONDS))

        viewModel.open(7)
        viewModel.await { it.transcript?.frame?.view?.conversation?.id == 7L }
        runBlocking { delay(600) }
        assertNull(viewModel.uiState.value.agentPicker)
    }

    @Test
    fun `the same picker stages the new chat model and thinking for the first message`() {
        val cwd = "~/Projects/key"
        val defaultModel = KeyDocs.AgentModel("faux", "flash")
        val next = KeyDocs.AgentModel("faux", "plain")
        createReply = ::createdConversation
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))

                "/api/models" -> modelCatalog()

                "/api/conversations/42" -> transcriptSse(
                    snapshot(conversationId = 42, cwd = cwd, model = next, thinkingLevel = "low")
                )

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.newConversation()
        viewModel.chooseDirectory(cwd)
        viewModel.editFreshDraft("first message")
        assertTrue(viewModel.uiState.value.canPickAgent)

        viewModel.openAgentPicker()
        val opened = viewModel.await { it.agentPicker?.options != null }
        assertEquals(defaultModel, opened.agent?.model)
        assertEquals(listOf(next), opened.agentPicker?.options?.shortlist)
        assertFalse(opened.canCycleAttention)
        viewModel.selectThinking("off")
        val pinned = viewModel.uiState.value.fresh?.selection
        assertEquals(defaultModel, pinned?.preview?.model)
        assertEquals("off", pinned?.thinkingLevel)

        viewModel.selectModel(next)
        val switched = viewModel.uiState.value
        assertEquals(next, switched.agent?.model)
        assertEquals(50000L, switched.fresh?.contextWindow)
        assertNull(switched.fresh?.selection?.thinkingLevel)
        viewModel.selectThinking("high")
        assertEquals("off", viewModel.uiState.value.agent?.thinkingLevel)
        viewModel.selectThinking("low")
        assertEquals("low", viewModel.uiState.value.agent?.thinkingLevel)
        assertTrue(requests.none { it.method == "POST" })

        viewModel.goBack()
        val draft = viewModel.uiState.value
        assertNull(draft.agentPicker)
        assertEquals("first message", draft.fresh?.draft)
        assertEquals("low", draft.agent?.thinkingLevel)
        viewModel.startNew()

        val openedTranscript = viewModel.await { it.transcript?.frame != null }
        assertNull(openedTranscript.fresh)
        assertEquals(next, openedTranscript.agent?.model)
        assertEquals("low", openedTranscript.agent?.thinkingLevel)
        val create = requests.single { it.method == "POST" }
        assertTrue(create.isCreateConversation)
        create.assertJsonBody(
            """{"prompt":"first message","cwd":"$cwd","model":{"provider":"faux","modelId":"plain"},"thinkingLevel":"low"}"""
        )
    }

    @Test
    fun `browsing filters just host folders and only Send creates a conversation`() {
        createReply = ::createdConversation
        reply = { path ->
            when (path) {
                "/api/complete" -> MockResponse().setBody(
                    """{"items":[{"value":"key/","label":"key/"},{"value":"README","label":"README"}]}"""
                )

                "/api/models" -> MockResponse().setBody(
                    """
                    {
                      "selections": {
                        "root": {"scope": [], "default": {"provider": "faux", "modelId": "flash"}},
                        "subagent": {"scope": [], "default": {"provider": "faux", "modelId": "chat"}}
                      },
                      "models": [
                        {"provider": "other", "id": "flash", "name": "Other", "contextWindow": 1000},
                        {"provider": "faux", "id": "flash", "name": "Flash", "contextWindow": 200000,
                         "thinkingLevel": "medium"}
                      ]
                    }
                    """.trimIndent()
                )

                "/api/conversations/42" -> transcriptSse(snapshot(conversationId = 42))

                "/api/conversations" -> sse(summaries(7))

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()

        viewModel.newConversation()
        val picker = viewModel.await { it.directoryPicker?.loading == false }.directoryPicker!!
        assertEquals("~/Projects", picker.cwd)
        assertEquals("~", picker.parent)
        val folder = picker.folders.single()
        assertEquals(HostFolder("key", "~/Projects/key"), folder)
        viewModel.browseDirectory(folder.path)
        val nested = viewModel.await { it.directoryPicker?.loading == false }.directoryPicker!!
        viewModel.browseDirectory(nested.parent!!)
        viewModel.filterDirectory("ke")
        val filtered = viewModel.await {
            it.directoryPicker?.loading == false && it.directoryPicker.query == "ke"
        }.directoryPicker!!
        assertEquals(picker.cwd, filtered.cwd)
        requests.last { it.path == "/api/complete" }.assertJsonBody(
            """{"cwd":"~/Projects","text":"\"ke","force":true}"""
        )
        viewModel.chooseDirectory(filtered.folders.single().path)
        viewModel.editFreshDraft("fix the login bug")
        val draft = viewModel.await { it.fresh?.defaults != null }
        assertNull(draft.transcript)
        assertEquals("fix the login bug", draft.fresh?.draft)
        assertEquals(
            ModelPreview(KeyDocs.AgentModel("faux", "flash"), 200000, "medium"),
            draft.fresh?.defaults
        )
        assertEquals("GET", requests.single { it.path == "/api/models" }.method)
        assertTrue(requests.none { it.isCreateConversation })

        viewModel.startNew()
        viewModel.startNew()

        val state = viewModel.await { it.transcript?.conversationId == 42L }
        assertNull(state.fresh)
        val create = requests.single { it.isCreateConversation }
        create.assertJsonBody(
            """{"prompt":"fix the login bug","cwd":"~/Projects/key"}"""
        )
        assertTrue(requests.none { it.path == "/api/cwd" })
        viewModel.goBack()
        assertNull(viewModel.uiState.value.transcript)
        assertNull(viewModel.uiState.value.directoryPicker)
        viewModel.newConversation()
        viewModel.chooseDirectory(folder.path)
        assertEquals("", viewModel.uiState.value.fresh?.draft)
    }

    @Test
    fun `dictation appends to the latest draft without sending and ignores a different composer`() {
        val cwd = "/tmp/current project"
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3, 7))
                "/api/conversations/3" -> transcriptSse(snapshot(cwd = cwd))
                "/api/conversations/7" -> transcriptSse(snapshot(conversationId = 7))
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        val transcript = viewModel.await { it.transcript?.frame != null }
        viewModel.editDraft("I typed this")
        viewModel.appendDictation(transcript, "  and said this  ")
        assertEquals("I typed this and said this", viewModel.uiState.value.transcript?.draft)

        viewModel.newConversationHere()
        val fresh = viewModel.uiState.value
        viewModel.editFreshDraft("Please:\n")
        viewModel.appendDictation(transcript, "ignore this")
        viewModel.appendDictation(fresh, "check the tests")
        assertEquals("Please:\ncheck the tests", viewModel.uiState.value.fresh?.draft)

        viewModel.open(7)
        viewModel.appendDictation(fresh, "ignore this too")
        assertEquals("", viewModel.uiState.value.transcript?.draft)
        assertTrue(requests.none { it.method == "POST" })
    }

    @Test
    fun `the transcript path opens a fresh composer there without the picker`() {
        createReply = ::createdConversation
        val cwd = "/tmp/current project"
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(3))
                "/api/conversations/3" -> transcriptSse(snapshot(branch = "main", cwd = cwd))
                "/api/conversations/42" -> transcriptSse(snapshot(conversationId = 42, cwd = cwd))
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(3)
        viewModel.await { it.transcript?.frame != null }
        viewModel.editDraft("original draft")

        viewModel.newConversationHere()
        val state = viewModel.uiState.value
        assertNull(state.transcript)
        assertNull(state.directoryPicker)
        assertEquals(cwd, state.fresh?.cwd)
        assertEquals("", state.fresh?.draft)
        viewModel.editFreshDraft("first message")
        assertTrue(requests.none { it.path == "/api/complete" || it.isCreateConversation })

        viewModel.goBack()
        val restored = viewModel.await { it.transcript?.frame != null }
        assertNull(restored.fresh)
        assertEquals(3L, restored.transcript?.conversationId)
        assertEquals("original draft", restored.transcript?.draft)

        viewModel.newConversationHere()
        assertEquals("first message", viewModel.uiState.value.fresh?.draft)
        viewModel.startNew()
        viewModel.await { it.transcript?.conversationId == 42L }
        val create = requests.single { it.isCreateConversation }
        create.assertJsonBody("""{"prompt":"first message","cwd":"$cwd"}""")
    }

    @Test
    fun `back retraces browsed folders and restores the picker behind an unsent composer`() {
        reply = { path ->
            when (path) {
                "/api/complete" -> MockResponse().setBody(
                    """{"items":[{"value":"key/","label":"key/"}]}"""
                )

                "/api/conversations" -> sse(summaries(7))

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        val summaries = viewModel.await { it.summaries != null }.summaries

        viewModel.newConversation()
        viewModel.filterDirectory("ke")
        val projects = viewModel.await {
            it.directoryPicker?.loading == false && it.directoryPicker.query == "ke"
        }.directoryPicker!!
        val key = projects.folders.single().path
        viewModel.browseDirectory(key)
        val nested = viewModel.await { it.directoryPicker?.loading == false }.directoryPicker!!
        viewModel.browseDirectory(nested.parent!!)
        viewModel.goBack()
        assertEquals(nested, viewModel.uiState.value.directoryPicker)

        viewModel.chooseDirectory(key)
        viewModel.editFreshDraft("keep this draft")
        viewModel.goBack()
        assertNull(viewModel.uiState.value.fresh)
        assertEquals(nested, viewModel.uiState.value.directoryPicker)
        viewModel.chooseDirectory(key)
        assertEquals("keep this draft", viewModel.uiState.value.fresh?.draft)
        viewModel.goBack()
        viewModel.goBack()
        assertEquals(projects, viewModel.uiState.value.directoryPicker)

        viewModel.goBack()
        val list = viewModel.uiState.value
        assertNull(list.directoryPicker)
        assertNull(list.fresh)
        assertNull(list.transcript)
        assertEquals(summaries, list.summaries)
        assertTrue(requests.none { it.isCreateConversation })
    }

    @Test
    fun `back out of changing folders returns to the composer and then its original picker`() {
        val viewModel = connectedViewModel()
        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        viewModel.editFreshDraft("keep this draft")
        val fresh = viewModel.uiState.value.fresh
        viewModel.changeFreshDirectory()
        viewModel.browseDirectory("~/Projects")
        viewModel.goBack()
        assertEquals("~/Projects/key", viewModel.uiState.value.directoryPicker?.cwd)

        viewModel.goBack()
        assertNull(viewModel.uiState.value.directoryPicker)
        assertEquals(fresh, viewModel.uiState.value.fresh)

        viewModel.changeFreshDirectory()
        viewModel.chooseDirectory("~/Projects/other", moveDraft = true)
        assertEquals("~/Projects/other", viewModel.uiState.value.fresh?.cwd)
        assertEquals("keep this draft", viewModel.uiState.value.fresh?.draft)
        viewModel.goBack()
        assertNull(viewModel.uiState.value.fresh)
        assertEquals("~/Projects", viewModel.uiState.value.directoryPicker?.cwd)
    }

    @Test
    fun `unsent drafts follow their folders and their conversations independently`() {
        val viewModel = connectedViewModel()
        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/key")
        viewModel.editFreshDraft("draft for key")
        viewModel.goBack()
        viewModel.open(7)
        viewModel.editDraft("draft for seven")
        viewModel.open(8)
        assertEquals("", viewModel.uiState.value.transcript?.draft)
        viewModel.editDraft("draft for eight")
        viewModel.close()
        viewModel.open(7)
        assertEquals("draft for seven", viewModel.uiState.value.transcript?.draft)
        viewModel.open(8)
        assertEquals("draft for eight", viewModel.uiState.value.transcript?.draft)
        viewModel.close()
        viewModel.newConversation()
        viewModel.chooseTypedDirectory(moveDraft = false)
        assertNull(viewModel.uiState.value.fresh)
        viewModel.filterDirectory("/tmp/sub/../other/")
        viewModel.chooseTypedDirectory(moveDraft = false)
        assertEquals("/tmp/other", viewModel.uiState.value.fresh?.cwd)
        assertEquals("", viewModel.uiState.value.fresh?.draft)
        viewModel.editFreshDraft("other draft")
        viewModel.changeFreshDirectory()
        viewModel.chooseDirectory("~/Projects/key", moveDraft = true)
        assertTrue(viewModel.uiState.value.directoryPicker?.moveConflict == true)
        viewModel.chooseDirectory("~/Projects/key")
        assertEquals("draft for key", viewModel.uiState.value.fresh?.draft)
        viewModel.changeFreshDirectory()
        viewModel.chooseDirectory("/tmp/other")
        assertEquals("other draft", viewModel.uiState.value.fresh?.draft)
        assertTrue(requests.none { it.isCreateConversation })
    }

    @Test
    fun `a rejected first send lets the draft and its agent choice move together`() {
        createReply = { MockResponse().setResponseCode(500).setBody("not a directory") }
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(7))
                "/api/models" -> modelCatalog()
                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.newConversation()
        viewModel.chooseDirectory("~/Projects/typo")
        viewModel.openAgentPicker()
        viewModel.await { it.agentPicker?.options != null }
        viewModel.selectThinking("off")
        val selected = viewModel.uiState.value.fresh?.selection
        assertEquals("off", selected?.thinkingLevel)
        viewModel.dismissAgentPicker()
        viewModel.editFreshDraft("my prompt")
        viewModel.startNew()
        val failed = viewModel.await { it.banner != null && it.fresh?.sending == false }
        assertTrue(failed.banner!!.message.contains("not a directory"))
        assertEquals("my prompt", failed.fresh?.draft)
        assertEquals(selected, failed.fresh?.selection)
        viewModel.changeFreshDirectory()
        viewModel.chooseDirectory("~/Projects/key", moveDraft = true)
        assertEquals("my prompt", viewModel.uiState.value.fresh?.draft)
        assertEquals(selected, viewModel.uiState.value.fresh?.selection)
        viewModel.changeFreshDirectory()
        viewModel.chooseDirectory("~/Projects/typo")
        assertEquals("", viewModel.uiState.value.fresh?.draft)
        assertNull(viewModel.uiState.value.fresh?.selection)
        assertEquals(1, requests.count { it.isCreateConversation })
    }

    @Test
    fun `a slow completion cannot replace another folder and is restarted on back`() {
        val firstRequested = CountDownLatch(1)
        val first = AtomicBoolean(true)
        reply = { path ->
            when {
                path == "/api/complete" && first.getAndSet(false) -> {
                    firstRequested.countDown()
                    MockResponse().setBody("""{"items":[{"value":"old/","label":"old/"}]}""")
                        .setBodyDelay(500, TimeUnit.MILLISECONDS)
                }

                path == "/api/complete" -> MockResponse().setBody(
                    """{"items":[{"value":"new/","label":"new/"}]}"""
                )

                else -> sse(summaries(7))
            }
        }
        val viewModel = connectedViewModel()
        viewModel.newConversation()
        assertTrue(firstRequested.await(5, TimeUnit.SECONDS))
        viewModel.browseDirectory("~")
        viewModel.await { it.directoryPicker?.loading == false }
        runBlocking { delay(600) }
        assertEquals(
            listOf(HostFolder("new", "~/new")),
            viewModel.uiState.value.directoryPicker?.folders
        )
        viewModel.goBack()
        val restored = viewModel.await { it.directoryPicker?.loading == false }.directoryPicker!!
        assertEquals("~/Projects", restored.cwd)
        assertEquals(listOf(HostFolder("new", "~/Projects/new")), restored.folders)
    }

    @Test
    fun `drafts are isolated when two hosts have the same paths and conversation IDs`() {
        val viewModel = connectedViewModel()
        val firstHost = viewModel.uiState.value.hostUrl!!
        fun switchHost(url: String) {
            viewModel.openSettings()
            viewModel.editHostUrl(url)
            viewModel.saveHost()
        }

        val cwd = "~/Projects/key"
        viewModel.open(7)
        viewModel.editDraft("first host's conversation")
        viewModel.close()
        viewModel.newConversation()
        viewModel.chooseDirectory(cwd)
        viewModel.editFreshDraft("first host's folder")
        viewModel.goBack()
        MockWebServer().use { otherHost ->
            otherHost.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = missing()
            }
            switchHost(otherHost.url("/").toString())
            viewModel.open(7)
            assertEquals("", viewModel.uiState.value.transcript?.draft)
            viewModel.close()
            viewModel.newConversation()
            viewModel.chooseDirectory(cwd)
            assertEquals("", viewModel.uiState.value.fresh?.draft)
            viewModel.goBack()
            switchHost(firstHost)
        }
        viewModel.open(7)
        assertEquals("first host's conversation", viewModel.uiState.value.transcript?.draft)
        viewModel.close()
        viewModel.newConversation()
        viewModel.chooseDirectory(cwd)
        assertEquals("first host's folder", viewModel.uiState.value.fresh?.draft)
    }

    @Test
    fun `typing after a send survives closing and reopening the conversation mid-request`() {
        val requested = CountDownLatch(1)
        reply = { path ->
            when (path) {
                "/api/conversations" -> sse(summaries(7))

                "/api/conversations/7" -> transcriptSse(snapshot(conversationId = 7))

                "/api/conversations/7/messages" -> {
                    requested.countDown()
                    MockResponse().setResponseCode(202).setHeadersDelay(500, TimeUnit.MILLISECONDS)
                }

                else -> missing()
            }
        }
        val viewModel = connectedViewModel()
        viewModel.open(7)
        viewModel.editDraft("sent words")
        viewModel.send()
        assertTrue(requested.await(5, TimeUnit.SECONDS))
        viewModel.close()
        viewModel.open(7)
        assertTrue(viewModel.uiState.value.transcript?.transferringDraft == true)
        viewModel.editDraft("new draft")
        viewModel.send()

        val finished = viewModel.await { it.transcript?.transferringDraft == false }
        assertEquals("new draft", finished.transcript?.draft)
        assertEquals(1, requests.count { it.path == "/api/conversations/7/messages" })
    }

    private fun modelCatalog(): MockResponse = MockResponse().setBody(
        """{
            "selections": {
                "root": {
                    "default": {"provider":"faux","modelId":"flash"},
                    "scope": [{"provider":"faux","modelId":"plain"}]
                },
                "subagent": {"scope": [
                    {"provider":"faux","modelId":"chat"},
                    {"provider":"faux","modelId":"flash"}
                ]}
            },
            "models": [
                {"provider":"faux","id":"flash","contextWindow":100000,"thinkingLevel":"high","thinkingLevels":["off","high"]},
                {"provider":"faux","id":"chat","contextWindow":100000,"name":"Chat","thinkingLevels":["medium","xhigh"]},
                {"provider":"faux","id":"plain","contextWindow":50000,"thinkingLevel":"off","thinkingLevels":["off","low"]}
            ]
        }
        """.trimIndent()
    )

    private fun transcriptWithQueue(): MockResponse = transcriptSse(
        snapshot(),
        "delta" to """{"ops":[["s",["docs","pi.inbox"],{"items":[
            {"id":1,"mode":"steer","content":"first"},
            {"id":2,"mode":"steer","content":"second"},
            {"id":3,"mode":"steer","content":"third"}]}]]}"""
            .lineSequence().joinToString("") { it.trim() }
    )

    private fun TranscriptState.hasQueuedMessages(): Boolean =
        frame?.view?.let(KeyDocs::queuedMessages).orEmpty().isNotEmpty()

    private fun connectedViewModel(): KeyViewModel {
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        return newViewModel().also { it.await { state -> state.hostUrl != null } }
    }

    /** Wait for the state an intent should produce, and fail at the timeout when it never comes. */
    private fun KeyViewModel.await(predicate: (KeyUiState) -> Boolean): KeyUiState = runBlocking {
        try {
            withTimeout(20_000) { uiState.first(predicate) }
        } catch (timeout: TimeoutCancellationException) {
            // A bare timeout says nothing about what the app was showing instead.
            throw AssertionError("state: ${uiState.value}", timeout)
        }
    }

    private fun client(baseUrl: String): KeyClient = KeyClient(baseUrl)

    private val RecordedRequest.isCreateConversation: Boolean
        get() = method == "POST" && path == "/api/conversations"

    private fun createdConversation(): MockResponse = MockResponse().setResponseCode(201)
        .setHeader("Location", "/api/conversations/42")
        .setBody(
            """{"conversation":42,"model":{"provider":"faux","modelId":"flash"},"thinkingLevel":"high"}"""
        )

    private fun missing(): MockResponse =
        MockResponse().setResponseCode(404).setBody("no such conversation")
}
