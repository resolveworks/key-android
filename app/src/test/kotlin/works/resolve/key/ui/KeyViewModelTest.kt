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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import works.resolve.key.data.SettingsRepository
import works.resolve.key.net.KeyClient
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

    @BeforeTest
    fun start() {
        Dispatchers.setMain(Dispatchers.Default)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return reply(request.path.orEmpty())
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
        viewModels.forEach { it.viewModelScope.cancel() }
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
    fun `a host is asked for until one is saved`() {
        val viewModel = newViewModel()

        val state = viewModel.await { it.hostSettings != null }
        assertNull(state.hostUrl)
        assertEquals(0, requests.size)

        viewModel.editHostUrl("not a url")
        viewModel.saveHost()
        val refused = viewModel.await { it.hostSettings?.error != null }
        assertTrue(refused.hostSettings!!.error!!.isNotEmpty())
        assertEquals(0, requests.size)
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
        assertFalse(state.transcript.sending)
    }

    @Test
    fun `a new conversation resolves its directory and opens what the host minted`() {
        reply = { path ->
            when {
                path == "/api/cwd" ->
                    MockResponse().setResponseCode(
                        200
                    ).setBody("""{"cwd":"/home/johan/Projects/key"}""")

                path == "/api/run" ->
                    MockResponse().setResponseCode(202).setBody("""{"conversation":42}""")

                path.startsWith(
                    "/api/conversations/"
                ) -> transcriptSse(snapshot(conversationId = 42, contextTokens = 0))

                else -> sse(summaries(7))
            }
        }
        runBlocking { settings.setHostUrl(server.url("/").toString()) }
        val viewModel = newViewModel()
        viewModel.await { it.summaries != null }

        viewModel.newConversation()
        viewModel.editNewCwd("./key")
        viewModel.editNewPrompt("fix the login bug")
        viewModel.startNew()

        val state = viewModel.await { it.transcript?.conversationId == 42L }
        assertNull(state.newConversation)
        assertEquals("/home/johan/Projects/key", state.lastCwd)
        val run = requests.single { it.path == "/api/run" }
        assertEquals(
            """{"prompt":"fix the login bug","cwd":"/home/johan/Projects/key"}""",
            run.body.readUtf8()
        )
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

    private fun missing(): MockResponse =
        MockResponse().setResponseCode(404).setBody("no such conversation")
}
