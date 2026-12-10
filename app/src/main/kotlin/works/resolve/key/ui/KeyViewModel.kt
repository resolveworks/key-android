package works.resolve.key.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import works.resolve.key.data.SettingsRepository
import works.resolve.key.net.Frame
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyClientException
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.NewConversationDefaults
import works.resolve.key.net.Summary

/** Everything the app draws, immutable and moved only by the view model's intents. */
data class KeyUiState(
    /** The host the app watches; absent until one is saved. */
    val hostUrl: String? = null,
    /** The newest summaries frame; null until the first one arrives. */
    val summaries: List<Summary>? = null,
    /** The open transcript, absent while the list is the whole screen. */
    val transcript: TranscriptState? = null,
    /** The local composer, not a conversation until its first message is sent. */
    val fresh: FreshComposerState? = null,
    /** The host directory browser, absent while it is closed. */
    val directoryPicker: DirectoryPickerState? = null,
    /** The host settings dialog, absent while it is closed. */
    val hostSettings: HostSettingsState? = null,
    /** A failure the banner shows, absent when nothing failed. */
    val banner: Banner? = null
) {

    /** Chats the current host marks as needing attention. */
    val attentionCount: Int get() = summaries?.count { it.attention } ?: 0

    /** Page keys belong to the list and chat screens, not their pickers or dialogs. */
    internal val canCycleAttention: Boolean
        get() = hostUrl != null && directoryPicker == null && hostSettings == null &&
            transcript?.modelPicker == null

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
    /** Only one send or dequeue for this draft can be in flight. */
    val transferringDraft: Boolean = false,
    val modelPicker: ModelPickerState? = null
) {
    internal val agent: KeyDocs.AgentDoc? get() = frame?.view?.let(KeyDocs::agent)
}

/** The active chat's model picker. No choices yet means the initial read is pending or failed. */
data class ModelPickerState(
    val choices: List<KeyDocs.AgentModel>? = null,
    val switching: Boolean = false,
    val error: String? = null
)

/** One local draft and the status of sending its first message. */
data class FreshComposerState(
    val cwd: String,
    val draft: String = "",
    val sending: Boolean = false,
    val defaults: NewConversationDefaults? = null
)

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
    private var modelPickerJob: Job? = null
    private var transcriptOwner: Any? = null
    private var directoryJob: Job? = null
    private var newConversationDefaultsJob: Job? = null

    // Earlier folders in the open picker, and where Back goes from an unsent composer.
    private var directoryTrail = emptyList<DirectoryPickerState>()
    private var composerReturnTrail = emptyList<DirectoryPickerState>()
    private var composerReturnConversation: Long? = null

    private sealed interface Destination {
        data class Folder(val path: String) : Destination
        data class Conversation(val id: Long) : Destination
    }

    private data class DraftKey(val host: String, val destination: Destination)

    private val drafts = mutableMapOf<DraftKey, String>()
    private val draftTransfers = mutableSetOf<DraftKey>()

    private fun draftKey(destination: Destination): DraftKey? =
        _uiState.value.hostUrl?.let { DraftKey(it.trimEnd('/'), destination) }

    private fun saveDraft(key: DraftKey, text: String) {
        // Keep drafts in order of last use, including when a folder draft is reopened.
        drafts.remove(key)
        if (text.isNotEmpty()) drafts[key] = text
    }

    private fun spendDraft(key: DraftKey, text: String) {
        if (drafts[key] == text) drafts.remove(key)
    }

    init {
        viewModelScope.launch {
            val saved = settings.currentSettings()
            val host = saved.hostUrl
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
        resetComposerNavigation()
        newConversationDefaultsJob?.cancel()
        client = next
        _uiState.update {
            it.copy(
                hostUrl = hostUrl,
                summaries = null,
                transcript = null,
                fresh = null,
                directoryPicker = null,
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
        val key = draftKey(Destination.Conversation(conversationId)) ?: return
        stopTranscript()
        resetComposerNavigation()
        newConversationDefaultsJob?.cancel()
        transcriptOwner = Any()
        _uiState.update {
            it.copy(
                transcript = TranscriptState(
                    conversationId,
                    draft = drafts[key].orEmpty(),
                    transferringDraft = key in draftTransfers
                ),
                fresh = null,
                directoryPicker = null,
                banner = null
            )
        }
        startTranscript()
    }

    /** Like the terminal's attention ring: a drafted composer, then flagged chats in list order. */
    internal fun cycleAttention(forward: Boolean) {
        val state = _uiState.value
        if (!state.canCycleAttention) return
        val host = state.hostUrl?.trimEnd('/') ?: return
        val fresh = state.fresh
        val current = if (fresh != null) {
            Destination.Folder(fresh.cwd)
        } else {
            state.transcript?.let { Destination.Conversation(it.conversationId) }
        }
        // Android can keep drafts in many folders. The last used nonblank folder draft
        // stands in for the terminal's single new-chat composer.
        val composer = drafts.entries.lastOrNull { (key, text) ->
            key.host == host && key.destination is Destination.Folder && text.isNotBlank()
        }?.key?.destination
        val attention = state.summaries.orEmpty().filter { it.attention }
            .map { Destination.Conversation(it.id) }
        val ring = listOfNotNull(composer) + attention
        if (ring.isEmpty()) return
        val at = ring.indexOf(current)
        val next = if (at == -1) {
            (if (forward) attention.firstOrNull() else attention.lastOrNull()) ?: composer ?: return
        } else {
            val step = if (forward) 1 else -1
            ring[(at + step + ring.size) % ring.size]
        }
        if (next == current) return
        when (next) {
            is Destination.Conversation -> open(next.id)

            is Destination.Folder -> {
                resetComposerNavigation()
                openFreshComposer(next.path, DraftKey(host, next))
            }
        }
    }

    /** Pop the last folder or screen; a change-folder picker sits above its composer. */
    fun goBack() {
        val state = _uiState.value
        when {
            state.directoryPicker != null -> backFromDirectoryPicker()
            state.fresh != null -> closeFresh()
            state.transcript?.modelPicker != null -> dismissModelPicker()
            state.transcript != null -> close()
        }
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
        modelPickerJob?.cancel()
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
        val open = _uiState.value.transcript ?: return
        val text = open.draft.trim()
        if (text.isEmpty()) return
        transferTranscriptDraft(open.conversationId) { key ->
            message(open.conversationId, text)
            spendDraft(key, open.draft)
        }
    }

    /** Take back the host's pending queue without interrupting or replacing the current draft. */
    fun dequeue() {
        val open = _uiState.value.transcript ?: return
        val view = open.frame?.view ?: return
        if (KeyDocs.queuedMessages(view).isEmpty()) return
        transferTranscriptDraft(open.conversationId) { key ->
            val messages = dequeue(open.conversationId).filter(String::isNotBlank)
            if (messages.isNotEmpty()) {
                // The previews may have changed, and the user may have typed during the POST.
                saveDraft(key, (messages + listOfNotNull(drafts[key])).joinToString("\n\n"))
            }
        }
    }

    private fun transferTranscriptDraft(
        conversationId: Long,
        transfer: suspend KeyClient.(DraftKey) -> Unit
    ) {
        val watching = client ?: return
        val key = draftKey(Destination.Conversation(conversationId)) ?: return
        if (!draftTransfers.add(key)) return
        _uiState.update {
            it.copy(transcript = it.transcript?.copy(transferringDraft = true), banner = null)
        }
        viewModelScope.launch {
            var failure: KeyClientException? = null
            try {
                watching.transfer(key)
            } catch (error: KeyClientException) {
                failure = error
            } finally {
                draftTransfers.remove(key)
                // A POST can change the host's state even after we leave. Save its result to that
                // conversation's draft, but publish it only if that draft is the one now open.
                _uiState.update { state ->
                    val open = state.transcript
                    if (open?.conversationId == conversationId &&
                        state.hostUrl?.trimEnd('/') == key.host
                    ) {
                        state.copy(
                            transcript = open.copy(
                                draft = drafts[key].orEmpty(),
                                transferringDraft = false
                            ),
                            banner = failure?.let { Banner(it.message.orEmpty()) } ?: state.banner
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    /** Read the shortlist afresh each time the model label is tapped. */
    fun openModelPicker() {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val open = _uiState.value.transcript ?: return
        if (open.agent?.model == null || open.modelPicker != null) return
        updateTranscript(owner) { it.copy(modelPicker = ModelPickerState()) }
        modelPickerJob = viewModelScope.launch {
            val picker = try {
                ModelPickerState(choices = watching.scopedModels(open.conversationId))
            } catch (error: KeyClientException) {
                ModelPickerState(error = error.message.orEmpty())
            }
            ensureActive()
            updateTranscript(owner) { it.copy(modelPicker = picker) }
        }
    }

    fun dismissModelPicker() {
        val owner = transcriptOwner ?: return
        val picker = _uiState.value.transcript?.modelPicker ?: return
        if (picker.switching) return
        modelPickerJob?.cancel()
        updateTranscript(owner) { it.copy(modelPicker = null) }
    }

    fun selectModel(model: KeyDocs.AgentModel) {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        val open = _uiState.value.transcript ?: return
        val picker = open.modelPicker ?: return
        if (picker.switching || picker.choices?.contains(model) != true) return
        if (model == open.agent?.model) {
            dismissModelPicker()
            return
        }
        updateTranscript(owner) {
            it.copy(modelPicker = picker.copy(switching = true, error = null))
        }
        modelPickerJob = viewModelScope.launch {
            val failure = try {
                watching.switchModel(open.conversationId, model)
                null
            } catch (error: KeyClientException) {
                picker.copy(error = error.message.orEmpty())
            }
            ensureActive()
            // Keep the frame untouched: only the transcript stream sets the displayed model.
            updateTranscript(owner) { it.copy(modelPicker = failure) }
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
        val open = _uiState.value.transcript ?: return
        val key = draftKey(Destination.Conversation(open.conversationId)) ?: return
        saveDraft(key, draft)
        _uiState.update { it.copy(transcript = it.transcript?.copy(draft = draft)) }
    }

    fun newConversation() {
        resetComposerNavigation()
        completeDirectory(DirectoryPickerState(HostDirectory.PROJECTS))
    }

    /** Skip the folder picker and use the working directory shown in the transcript. */
    fun newConversationHere() {
        val state = _uiState.value
        val transcript = state.transcript ?: return
        if (state.directoryPicker != null) return
        val cwd = transcript.agent?.cwd
        if (cwd.isNullOrBlank()) return
        val key = draftKey(Destination.Folder(cwd)) ?: return
        resetComposerNavigation()
        composerReturnConversation = transcript.conversationId
        openFreshComposer(cwd, key)
    }

    fun changeFreshDirectory() {
        val fresh = _uiState.value.fresh ?: return
        if (!fresh.sending && _uiState.value.directoryPicker == null) {
            completeDirectory(DirectoryPickerState(fresh.cwd))
        }
    }

    fun browseDirectory(cwd: String) {
        val current = _uiState.value.directoryPicker ?: return
        if (cwd == current.cwd) return
        directoryTrail = directoryTrail + current
        completeDirectory(DirectoryPickerState(cwd))
    }

    fun filterDirectory(query: String) {
        val picker = _uiState.value.directoryPicker ?: return
        completeDirectory(DirectoryPickerState(cwd = picker.cwd, query = query), debounce = true)
    }

    private fun completeDirectory(picker: DirectoryPickerState, debounce: Boolean = false) {
        val watching = client ?: return
        directoryJob?.cancel()
        _uiState.update { it.copy(directoryPicker = picker) }
        directoryJob = viewModelScope.launch {
            if (debounce) delay(150)
            val result = try {
                val completion = watching.complete(
                    picker.cwd,
                    HostDirectory.completionText(picker.query)
                )
                val folders = completion?.items.orEmpty()
                    .filter { it.label.endsWith('/') }
                    .map {
                        HostFolder(
                            it.label.removeSuffix("/"),
                            HostDirectory.resolve(picker.cwd, it.value.removeSurrounding("\""))
                        )
                    }
                    .distinctBy { it.path }
                picker.copy(folders = folders, loading = false)
            } catch (error: KeyClientException) {
                picker.copy(loading = false, error = error.message)
            }
            ensureActive()
            if (client === watching) {
                _uiState.update {
                    it.copy(
                        directoryPicker = result.copy(
                            moveConflict =
                                it.directoryPicker?.moveConflict == true
                        )
                    )
                }
            }
        }
    }

    private fun resetComposerNavigation() {
        directoryJob?.cancel()
        directoryTrail = emptyList()
        composerReturnTrail = emptyList()
        composerReturnConversation = null
    }

    private fun backFromDirectoryPicker() {
        val previous = directoryTrail.lastOrNull()
        directoryTrail = directoryTrail.dropLast(1)
        restoreDirectoryPicker(previous)
    }

    private fun restoreDirectoryPicker(
        picker: DirectoryPickerState?,
        leavingComposer: Boolean = false
    ) {
        directoryJob?.cancel()
        _uiState.update {
            it.copy(
                directoryPicker = picker,
                fresh = if (leavingComposer) null else it.fresh,
                banner = if (leavingComposer) null else it.banner
            )
        }
        // A request cancelled when we left this folder won't finish by itself.
        if (picker?.loading == true) completeDirectory(picker)
    }

    fun chooseTypedDirectory(moveDraft: Boolean) {
        val picker = _uiState.value.directoryPicker ?: return
        if (picker.query.isNotBlank()) {
            chooseDirectory(HostDirectory.resolve(picker.cwd, picker.query), moveDraft)
        }
    }

    fun chooseDirectory(cwd: String, moveDraft: Boolean = false) {
        val state = _uiState.value
        val picker = state.directoryPicker ?: return
        val key = draftKey(Destination.Folder(cwd)) ?: return
        val fresh = state.fresh
        if (moveDraft && fresh != null && fresh.cwd != cwd && fresh.draft.isNotEmpty()) {
            if (drafts.containsKey(key) || key in draftTransfers) {
                _uiState.update {
                    it.copy(directoryPicker = it.directoryPicker?.copy(moveConflict = true))
                }
                return
            }
            draftKey(Destination.Folder(fresh.cwd))?.let { drafts.remove(it) }
            saveDraft(key, fresh.draft)
        }
        // Changing the folder updates the existing composer rather than stacking a second one.
        if (fresh == null) composerReturnTrail = directoryTrail + picker
        openFreshComposer(cwd, key)
    }

    private fun openFreshComposer(cwd: String, key: DraftKey) {
        val draft = drafts[key].orEmpty()
        saveDraft(key, draft)
        directoryTrail = emptyList()
        directoryJob?.cancel()
        newConversationDefaultsJob?.cancel()
        stopTranscript()
        _uiState.update {
            it.copy(
                directoryPicker = null,
                transcript = null,
                fresh = FreshComposerState(
                    cwd = cwd,
                    draft = draft,
                    sending = key in draftTransfers,
                    defaults = it.fresh?.defaults
                ),
                banner = null
            )
        }
        loadNewConversationDefaults(cwd)
    }

    private fun loadNewConversationDefaults(cwd: String) {
        val watching = client ?: return
        newConversationDefaultsJob = viewModelScope.launch {
            val defaults = try {
                watching.newConversationDefaults()
            } catch (_: KeyClientException) {
                // A model preview is optional; the host still chooses its default on Send.
                return@launch
            }
            ensureActive()
            _uiState.update {
                if (client === watching && it.fresh?.cwd == cwd) {
                    it.copy(fresh = it.fresh.copy(defaults = defaults))
                } else {
                    it
                }
            }
        }
    }

    private fun closeFresh() {
        if (_uiState.value.fresh?.sending != false) return
        val conversation = composerReturnConversation
        if (conversation != null) {
            open(conversation)
            return
        }
        newConversationDefaultsJob?.cancel()
        val picker = composerReturnTrail.lastOrNull()
        directoryTrail = composerReturnTrail.dropLast(1)
        composerReturnTrail = emptyList()
        restoreDirectoryPicker(picker, leavingComposer = true)
    }

    fun editFreshDraft(draft: String) {
        val fresh = _uiState.value.fresh ?: return
        val key = draftKey(Destination.Folder(fresh.cwd)) ?: return
        if (fresh.sending) return
        saveDraft(key, draft)
        _uiState.update { it.copy(fresh = it.fresh?.copy(draft = draft)) }
    }

    /** The first send is the only request that creates a conversation. */
    fun startNew() {
        val watching = client ?: return
        val fresh = _uiState.value.fresh ?: return
        val key = draftKey(Destination.Folder(fresh.cwd)) ?: return
        val text = fresh.draft.trim()
        if (text.isEmpty() || !draftTransfers.add(key)) return
        _uiState.update { it.copy(fresh = fresh.copy(sending = true), banner = null) }
        viewModelScope.launch {
            var failure: KeyClientException? = null
            val conversation = try {
                watching.run(text, fresh.cwd).also { spendDraft(key, fresh.draft) }
            } catch (error: KeyClientException) {
                failure = error
                null
            } finally {
                draftTransfers.remove(key)
            }
            if (client === watching && conversation != null) {
                open(conversation)
            } else {
                _uiState.update {
                    val open = it.fresh
                    if (draftKey(key.destination) == key && open?.cwd == fresh.cwd) {
                        it.copy(
                            fresh = open.copy(draft = drafts[key].orEmpty(), sending = false),
                            banner = failure?.let { error -> Banner(error.message.orEmpty()) }
                                ?: it.banner
                        )
                    } else {
                        it
                    }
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
