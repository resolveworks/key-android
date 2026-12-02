package works.resolve.key.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import works.resolve.key.data.SettingsRepository
import works.resolve.key.net.Frame
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyClientException
import works.resolve.key.net.Summary

/** Everything the app draws, immutable and moved only by the view model's intents. */
data class KeyUiState(
    /** The host the app watches; absent until one is saved. */
    val hostUrl: String? = null,
    /** The newest summaries frame; null until the first one arrives. */
    val summaries: List<Summary>? = null,
    /** The open transcript, absent while the list is the whole screen. */
    val transcript: TranscriptState? = null,
    /** The new-conversation sheet's fields, absent while it is closed. */
    val newConversation: NewConversationState? = null,
    /** The host settings dialog, absent while it is closed. */
    val hostSettings: HostSettingsState? = null,
    /** The directory the last trajectory ran in, offered when the sheet opens. */
    val lastCwd: String? = null,
    /** A failure the banner shows, absent when nothing failed. */
    val banner: Banner? = null
) {

    /** Whether this conversation's own run is in flight, as the host's summaries say. */
    fun streaming(conversationId: Long): Boolean =
        summaries?.any { it.id == conversationId && it.streaming } == true
}

/** A failure the banner shows, and whether the app can ask the host again for what failed. */
data class Banner(val message: String, val retryable: Boolean = false)

/** One open transcript: the current replica projection, settled history, and its composer. */
data class TranscriptState(
    val conversationId: Long,
    val frame: Frame? = null,
    val history: TranscriptHistory = TranscriptHistory(),
    val loadingHistory: Boolean = false,
    val draft: String = "",
    /** A message is on its way; the draft leaves only once the host takes it. */
    val sending: Boolean = false
)

/** The new-conversation sheet: its two fields, a start in flight, and that start's refusal. */
data class NewConversationState(
    val cwd: String = "",
    val prompt: String = "",
    val starting: Boolean = false,
    val error: String? = null
) {

    val canStart: Boolean get() = !starting && cwd.isNotBlank() && prompt.isNotBlank()
}

/** The host settings dialog: its field, and why a URL was refused. */
data class HostSettingsState(val url: String = "", val error: String? = null)

/**
 * The app's single controller: it owns the two watches, the open view, and every call to the
 * host, and publishes one immutable [KeyUiState]. A watch from a host or conversation the app
 * has left is cancelled, never allowed to write over what replaced it.
 */
class KeyViewModel(
    private val settings: SettingsRepository,
    private val clientFor: (String) -> KeyClient
) : ViewModel() {

    private val _uiState = MutableStateFlow(KeyUiState())

    val uiState: StateFlow<KeyUiState> = _uiState.asStateFlow()

    private var client: KeyClient? = null
    private var summariesJob: Job? = null
    private var transcriptJob: Job? = null
    private var historyJob: Job? = null
    private var transcriptOwner: Any? = null

    init {
        viewModelScope.launch {
            val saved = settings.currentSettings()
            val host = saved.hostUrl
            _uiState.update { it.copy(hostUrl = host, lastCwd = saved.lastCwd) }
            if (host == null) {
                _uiState.update { it.copy(hostSettings = HostSettingsState()) }
            } else {
                connect(host)
            }
        }
    }

    /** Point the app at a host: a fresh summaries watch, and nothing left open from the old one. */
    private fun connect(hostUrl: String, next: KeyClient = clientFor(hostUrl)) {
        summariesJob?.cancel()
        stopTranscript()
        client = next
        _uiState.update {
            it.copy(
                hostUrl = hostUrl,
                summaries = null,
                transcript = null,
                newConversation = null,
                banner = null
            )
        }
        startSummaries()
    }

    /** Watch the summaries: each frame is the whole list, and a failure is the banner's to show. */
    private fun startSummaries() {
        val watching = client ?: return
        summariesJob?.cancel()
        summariesJob = viewModelScope.launch {
            try {
                watching.summaries().collect { summaries ->
                    if (client === watching) _uiState.update { it.copy(summaries = summaries) }
                }
            } catch (error: KeyClientException) {
                if (client === watching) fail(error, retryable = true)
            }
        }
    }

    /** Open a conversation: its transcript streams in over the list. */
    fun open(conversationId: Long) {
        if (client == null) return
        stopTranscript()
        transcriptOwner = Any()
        _uiState.update { it.copy(transcript = TranscriptState(conversationId), banner = null) }
        startTranscript()
    }

    /** Back to the list: the transcript's watch and any page request end with it. */
    fun close() {
        stopTranscript()
        _uiState.update { it.copy(transcript = null, banner = null) }
    }

    private fun stopTranscript() {
        transcriptOwner = null
        transcriptJob?.cancel()
        historyJob?.cancel()
    }

    /** Reopen the streams without discarding the transcript already read or the draft. */
    fun retry() {
        _uiState.update { it.copy(banner = null) }
        startSummaries()
        startTranscript()
    }

    private fun startTranscript() {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val conversationId = _uiState.value.transcript?.conversationId ?: return
        transcriptJob?.cancel()
        transcriptJob = viewModelScope.launch {
            try {
                watching.conversation(conversationId).collect { frame ->
                    updateTranscript(owner) { open ->
                        open.copy(frame = frame, history = open.history.merge(frame.view))
                    }
                }
            } catch (error: KeyClientException) {
                if (transcriptOwner === owner) fail(error, retryable = true)
            }
        }
    }

    fun loadHistory(gap: LongRange) {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val open = _uiState.value.transcript ?: return
        if (open.loadingHistory || gap !in open.history.gaps) return
        updateTranscript(owner) { it.copy(loadingHistory = true) }
        _uiState.update { it.copy(banner = null) }
        historyJob = viewModelScope.launch {
            try {
                val page = watching.entries(open.conversationId, gap, limit = 50)
                updateTranscript(owner) { it.copy(history = it.history.mergePage(gap, page)) }
            } catch (error: KeyClientException) {
                if (transcriptOwner === owner) fail(error)
            } finally {
                updateTranscript(owner) { it.copy(loadingHistory = false) }
            }
        }
    }

    /** Queue or steer the open conversation; the draft leaves only once the host takes it. */
    fun send() {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val transcript = _uiState.value.transcript ?: return
        val text = transcript.draft.trim()
        if (text.isEmpty() || transcript.sending) return
        _uiState.update { it.copy(transcript = transcript.copy(sending = true), banner = null) }
        viewModelScope.launch {
            try {
                watching.message(transcript.conversationId, text)
                updateTranscript(owner) { open ->
                    // Typing done while the message flew stays; the sent words alone leave.
                    open.copy(
                        sending = false,
                        draft = if (open.draft == transcript.draft) "" else open.draft
                    )
                }
            } catch (error: KeyClientException) {
                updateTranscript(owner) { it.copy(sending = false) }
                if (transcriptOwner === owner) fail(error)
            }
        }
    }

    /** Interrupt the open conversation's run, and nothing else about it. */
    fun abort() {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val conversationId = _uiState.value.transcript?.conversationId ?: return
        viewModelScope.launch {
            try {
                watching.abort(conversationId)
            } catch (error: KeyClientException) {
                if (transcriptOwner === owner) fail(error)
            }
        }
    }

    fun editDraft(draft: String) {
        _uiState.update { state ->
            val open = state.transcript ?: return@update state
            state.copy(transcript = open.copy(draft = draft))
        }
    }

    /** Open the sheet where the list leads: the last directory used, else a conversation's own. */
    fun newConversation() {
        val state = _uiState.value
        val open = state.transcript?.conversationId
        val cwd = state.lastCwd
            ?: state.summaries?.firstOrNull { it.id == open }?.cwd
            ?: state.summaries?.firstNotNullOfOrNull { it.cwd }
            ?: ""
        _uiState.update {
            it.copy(newConversation = NewConversationState(cwd = cwd), banner = null)
        }
    }

    fun editNewCwd(cwd: String) {
        _uiState.update {
            it.copy(newConversation = it.newConversation?.copy(cwd = cwd, error = null))
        }
    }

    fun editNewPrompt(prompt: String) {
        _uiState.update {
            it.copy(newConversation = it.newConversation?.copy(prompt = prompt, error = null))
        }
    }

    fun dismissNewConversation() {
        _uiState.update { it.copy(newConversation = null) }
    }

    /**
     * Start a trajectory: the host resolves the directory, mints the conversation there, and the
     * app opens it. A host without a conversation model default refuses here, in the sheet's own
     * words.
     */
    fun startNew() {
        val watching = client ?: return
        val sheet = _uiState.value.newConversation ?: return
        if (!sheet.canStart) return
        _uiState.update { it.copy(newConversation = sheet.copy(starting = true, error = null)) }
        viewModelScope.launch {
            try {
                val cwd = watching.resolveCwd(sheet.cwd.trim())
                if (client !== watching) return@launch
                val conversation = watching.run(sheet.prompt.trim(), cwd)
                if (client !== watching) return@launch
                settings.setLastCwd(cwd)
                if (client !== watching) return@launch
                _uiState.update { it.copy(newConversation = null, lastCwd = cwd, banner = null) }
                open(conversation)
            } catch (error: KeyClientException) {
                if (client !== watching) return@launch
                _uiState.update { state ->
                    val open = state.newConversation
                    state.copy(
                        newConversation = open?.copy(starting = false, error = error.message)
                    )
                }
            }
        }
    }

    /** Open the settings dialog on the saved host, or empty on first launch. */
    fun openSettings() {
        _uiState.update { it.copy(hostSettings = HostSettingsState(url = it.hostUrl.orEmpty())) }
    }

    fun editHostUrl(url: String) {
        _uiState.update { it.copy(hostSettings = it.hostSettings?.copy(url = url, error = null)) }
    }

    fun dismissSettings() {
        _uiState.update { it.copy(hostSettings = null) }
    }

    /** Save the host: a URL the client accepts, or its refusal, still in the dialog. */
    fun saveHost() {
        val dialog = _uiState.value.hostSettings ?: return
        val url = dialog.url.trim()
        val validated = try {
            clientFor(url)
        } catch (error: IllegalArgumentException) {
            _uiState.update { it.copy(hostSettings = dialog.copy(error = error.message)) }
            return
        }
        viewModelScope.launch { settings.setHostUrl(url) }
        _uiState.update { it.copy(hostSettings = null) }
        connect(url, validated)
    }

    fun dismissError() {
        _uiState.update { it.copy(banner = null) }
    }

    private fun updateTranscript(owner: Any, change: (TranscriptState) -> TranscriptState) {
        _uiState.update { state ->
            val open = state.transcript
            if (transcriptOwner === owner &&
                open != null
            ) {
                state.copy(transcript = change(open))
            } else {
                state
            }
        }
    }

    private fun fail(error: Throwable, retryable: Boolean = false) {
        _uiState.update {
            it.copy(banner = Banner(error.message ?: error.toString(), retryable))
        }
    }
}
