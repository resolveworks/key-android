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
import works.resolve.key.net.AgentOptions
import works.resolve.key.net.Frame
import works.resolve.key.net.KeyClient
import works.resolve.key.net.KeyClientException
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.ModelPreview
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
    /** The shared model and thinking sheet for whichever chat is open. */
    val agentPicker: AgentPickerState? = null,
    /** The host directory browser, absent while it is closed. */
    val directoryPicker: DirectoryPickerState? = null,
    /** The host settings dialog, absent while it is closed. */
    val hostSettings: HostSettingsState? = null,
    /** A failure the banner shows, absent when nothing failed. */
    val banner: Banner? = null
) {

    /** Conversations awaiting acknowledgment, in summaries list order. */
    internal val attentionRing: List<Summary>? get() = summaries?.filter { it.attention }

    internal val ringCount: Int? get() = attentionRing?.size

    /** The open conversation, only if the host says it has a result to acknowledge. */
    internal val acknowledgeableConversationId: Long?
        get() = transcript?.conversationId?.takeIf { id ->
            summaries?.any { it.id == id && it.attention } == true
        }

    internal val agent: KeyDocs.AgentDoc? get() = fresh?.agent ?: transcript?.agent

    internal val canPickAgent: Boolean
        get() = directoryPicker == null && hostSettings == null &&
            (fresh?.sending == false || transcript?.agent?.model != null)

    /** Page keys belong to the list and chat screens, not their pickers or dialogs. */
    internal val canCycleAttention: Boolean
        get() = hostUrl != null && directoryPicker == null && hostSettings == null &&
            agentPicker == null

    internal val canDictate: Boolean
        get() = directoryPicker == null && hostSettings == null && agentPicker == null &&
            (fresh?.sending == false || transcript?.transferringDraft == false)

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
    val transferringDraft: Boolean = false
) {
    internal val agent: KeyDocs.AgentDoc? get() = frame?.view?.let(KeyDocs::agent)
}

data class AgentPickerState(
    val options: AgentOptions? = null,
    val saving: Boolean = false,
    val error: String? = null
) {
    fun thinkingLevels(model: KeyDocs.AgentModel?): List<String>? =
        options?.catalog?.get(model)?.thinkingLevels
}

/** One local draft and the status of sending its first message. */
data class FreshComposerState(
    val cwd: String,
    val draft: String = "",
    val sending: Boolean = false,
    val defaults: ModelPreview? = null,
    val selection: FreshAgentSelection? = null
) {
    private val preview get() = selection?.preview ?: defaults
    internal val contextWindow: Long? get() = preview?.contextWindow
    internal val agent: KeyDocs.AgentDoc
        get() = KeyDocs.AgentDoc(
            cwd = cwd,
            model = preview?.model,
            thinkingLevel = selection?.thinkingLevel ?: preview?.thinkingLevel
        )
}

/** An explicit model for the first prompt, with an optional override of its thinking default. */
data class FreshAgentSelection(val preview: ModelPreview, val thinkingLevel: String?)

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
    private var agentPickerJob: Job? = null
    private var transcriptOwner: Any? = null
    private var directoryJob: Job? = null
    private var modelPreviewJob: Job? = null

    // Earlier folders in the open picker, and where Back goes from an unsent composer.
    private var directoryTrail = emptyList<DirectoryPickerState>()
    private var composerReturnTrail = emptyList<DirectoryPickerState>()
    private var composerReturnConversation: Long? = null

    // Only jumps through transcript tool links add Back destinations.
    private val toolReturnTrail = ArrayDeque<Long>()

    private sealed interface Destination {
        data class Folder(val path: String) : Destination
        data class Conversation(val id: Long) : Destination
    }

    private data class DraftKey(val host: String, val destination: Destination)
    private data class Draft(val text: String, val selection: FreshAgentSelection?)

    private val drafts = mutableMapOf<DraftKey, Draft>()
    private val draftTransfers = mutableSetOf<DraftKey>()

    private fun draftKey(destination: Destination): DraftKey? =
        _uiState.value.hostUrl?.let { DraftKey(it.trimEnd('/'), destination) }

    private fun saveDraft(
        key: DraftKey,
        text: String,
        selection: FreshAgentSelection? = drafts[key]?.selection
    ) {
        if (text.isNotEmpty() || selection != null) {
            drafts[key] = Draft(text, selection)
        } else {
            drafts.remove(key)
        }
    }

    private fun spendDraft(key: DraftKey, text: String) {
        if (drafts[key]?.text == text) drafts.remove(key)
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
        stopChat()
        resetComposerNavigation()
        toolReturnTrail.clear()
        client = next
        _uiState.update {
            it.copy(
                hostUrl = hostUrl,
                summaries = null,
                transcript = null,
                fresh = null,
                agentPicker = null,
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

    /** Open a conversation directly, with the list behind it. */
    fun open(conversationId: Long) {
        toolReturnTrail.clear()
        openTranscript(conversationId)
    }

    /** Follow a tool's link on this host without waiting for its target to appear in the list. */
    internal fun openToolConversation(conversationId: Long) {
        val current = _uiState.value.transcript?.conversationId ?: return
        if (conversationId == current) return
        toolReturnTrail.addLast(current)
        openTranscript(conversationId)
    }

    private fun openTranscript(conversationId: Long) {
        if (client == null) return
        val key = draftKey(Destination.Conversation(conversationId)) ?: return
        stopChat()
        resetComposerNavigation()
        transcriptOwner = Any()
        _uiState.update {
            it.copy(
                transcript = TranscriptState(
                    conversationId,
                    draft = drafts[key]?.text.orEmpty(),
                    transferringDraft = key in draftTransfers
                ),
                fresh = null,
                agentPicker = null,
                directoryPicker = null,
                banner = null
            )
        }
        startTranscript()
    }

    /** Cycle through conversations awaiting acknowledgment, entering at either end from outside. */
    internal fun cycleAttention(forward: Boolean) {
        val state = _uiState.value
        if (!state.canCycleAttention) return
        val ring = state.attentionRing ?: return
        if (ring.isEmpty()) return
        val current = state.transcript?.conversationId
        val at = ring.indexOfFirst { it.id == current }
        val next = if (at == -1) {
            if (forward) ring.first() else ring.last()
        } else {
            val step = if (forward) 1 else -1
            ring[(at + step + ring.size) % ring.size]
        }
        if (next.id != current) open(next.id)
    }

    /** Pop the last folder or screen; a change-folder picker sits above its composer. */
    fun goBack() {
        val state = _uiState.value
        when {
            state.agentPicker != null -> dismissAgentPicker()

            state.directoryPicker != null -> backFromDirectoryPicker()

            state.fresh != null -> closeFresh()

            state.transcript != null -> {
                val previous = toolReturnTrail.removeLastOrNull()
                if (previous != null) openTranscript(previous) else close()
            }
        }
    }

    /** Back to the list: the transcript's watch and any page request end with it. */
    fun close() {
        toolReturnTrail.clear()
        stopChat()
        _uiState.update { it.copy(transcript = null, agentPicker = null, banner = null) }
    }

    private fun stopChat() {
        transcriptOwner = null
        transcriptJob?.cancel()
        historyJob?.cancel()
        agentPickerJob?.cancel()
        modelPreviewJob?.cancel()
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
                saveDraft(key, (messages + listOfNotNull(drafts[key]?.text)).joinToString("\n\n"))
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
                                draft = drafts[key]?.text.orEmpty(),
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

    /** Both chats use the same picker; only the source of the shortlist differs. */
    fun openAgentPicker() {
        val watching = client ?: return
        val state = _uiState.value
        if (!state.canPickAgent || state.agentPicker != null) return
        val loading = AgentPickerState()
        _uiState.update { it.copy(agentPicker = loading) }
        agentPickerJob = viewModelScope.launch {
            val picker = try {
                AgentPickerState(options = watching.agentOptions(state.transcript?.conversationId))
            } catch (error: KeyClientException) {
                AgentPickerState(error = error.message.orEmpty())
            }
            ensureActive()
            val options = picker.options
            if (state.fresh != null && options != null) modelPreviewJob?.cancel()
            _uiState.update {
                if (it.agentPicker !== loading) return@update it
                val fresh = if (options != null) {
                    it.fresh?.copy(defaults = options.defaultPreview)
                } else {
                    it.fresh
                }
                it.copy(agentPicker = picker, fresh = fresh)
            }
        }
    }

    fun dismissAgentPicker() {
        val picker = _uiState.value.agentPicker ?: return
        if (picker.saving) return
        agentPickerJob?.cancel()
        _uiState.update { it.copy(agentPicker = null) }
    }

    fun selectModel(model: KeyDocs.AgentModel) {
        val state = _uiState.value
        if (state.agent?.model == model ||
            state.agentPicker?.options?.shortlist?.contains(model) != true
        ) {
            return
        }
        changeAgent(state, model)
    }

    fun selectThinking(level: String) {
        val state = _uiState.value
        val agent = state.agent ?: return
        val model = agent.model ?: return
        if (agent.thinkingLevel == level ||
            state.agentPicker?.thinkingLevels(model)?.contains(level) != true
        ) {
            return
        }
        changeAgent(state, model, level)
    }

    /** Stage a first-run choice locally, or apply it to a conversation that already exists. */
    private fun changeAgent(state: KeyUiState, model: KeyDocs.AgentModel, level: String? = null) {
        val picker = state.agentPicker ?: return
        val options = picker.options ?: return
        if (picker.saving || !state.canPickAgent) return
        val fresh = state.fresh
        if (fresh != null) {
            val key = draftKey(Destination.Folder(fresh.cwd)) ?: return
            // Pin the model when choosing a level even if it is currently the host default.
            val selection = FreshAgentSelection(options.preview(model), level)
            saveDraft(key, fresh.draft, selection)
            _uiState.update { it.copy(fresh = it.fresh?.copy(selection = selection)) }
            return
        }
        val id = state.transcript?.conversationId ?: return
        val watching = client ?: return
        val saving = picker.copy(saving = true, error = null)
        _uiState.update { it.copy(agentPicker = saving) }
        agentPickerJob = viewModelScope.launch {
            val error = try {
                if (level == null) {
                    watching.switchModel(id, model)
                } else {
                    watching.changeThinking(id, model, level)
                }
                null
            } catch (error: KeyClientException) {
                error.message.orEmpty()
            }
            ensureActive()
            // Only the transcript stream sets the displayed configuration.
            _uiState.update {
                if (it.agentPicker ===
                    saving
                ) {
                    it.copy(agentPicker = picker.copy(error = error))
                } else {
                    it
                }
            }
        }
    }

    /** Acknowledge the open conversation, letting summaries reflect any change. */
    internal fun acknowledge(conversationId: Long) {
        val watching = client ?: return
        val owner = transcriptOwner ?: return
        if (_uiState.value.acknowledgeableConversationId != conversationId) return
        viewModelScope.launch {
            try {
                watching.acknowledge(conversationId)
            } catch (error: KeyClientException) {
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
        val open = _uiState.value.transcript ?: return
        val key = draftKey(Destination.Conversation(open.conversationId)) ?: return
        saveDraft(key, draft)
        _uiState.update { it.copy(transcript = it.transcript?.copy(draft = draft)) }
    }

    /** Append a final result to the latest draft, but never to a different composer. */
    internal fun appendDictation(origin: KeyUiState, result: String) {
        val state = _uiState.value
        if (!state.canDictate || state.hostUrl != origin.hostUrl ||
            state.transcript?.conversationId != origin.transcript?.conversationId ||
            state.fresh?.cwd != origin.fresh?.cwd
        ) {
            return
        }
        val text = result.trim()
        if (text.isEmpty()) return
        val draft = state.fresh?.draft ?: state.transcript?.draft.orEmpty()
        val separator = if (draft.isNotEmpty() && !draft.last().isWhitespace()) " " else ""
        val updated = draft + separator + text
        if (state.fresh != null) editFreshDraft(updated) else editDraft(updated)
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
        if (!fresh.sending && _uiState.value.directoryPicker == null &&
            _uiState.value.agentPicker == null
        ) {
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
            if (!drafts[key]?.text.isNullOrEmpty() || key in draftTransfers) {
                _uiState.update {
                    it.copy(directoryPicker = it.directoryPicker?.copy(moveConflict = true))
                }
                return
            }
            drafts.remove(key.copy(destination = Destination.Folder(fresh.cwd)))
            saveDraft(key, fresh.draft, fresh.selection)
        }
        // Changing the folder updates the existing composer rather than stacking a second one.
        if (fresh == null) composerReturnTrail = directoryTrail + picker
        openFreshComposer(cwd, key)
    }

    private fun openFreshComposer(cwd: String, key: DraftKey) {
        val draft = drafts[key]
        directoryTrail = emptyList()
        directoryJob?.cancel()
        stopChat()
        _uiState.update {
            it.copy(
                directoryPicker = null,
                transcript = null,
                agentPicker = null,
                fresh = FreshComposerState(
                    cwd = cwd,
                    draft = draft?.text.orEmpty(),
                    sending = key in draftTransfers,
                    defaults = it.fresh?.defaults,
                    selection = draft?.selection
                ),
                banner = null
            )
        }
        loadModelPreview(cwd)
    }

    private fun loadModelPreview(cwd: String) {
        val watching = client ?: return
        modelPreviewJob = viewModelScope.launch {
            val defaults = try {
                watching.agentOptions().defaultPreview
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
            openTranscript(conversation)
            return
        }
        stopChat()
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
        val state = _uiState.value
        val fresh = state.fresh ?: return
        if (state.agentPicker != null) return
        val key = draftKey(Destination.Folder(fresh.cwd)) ?: return
        val text = fresh.draft.trim()
        if (text.isEmpty() || !draftTransfers.add(key)) return
        _uiState.update { it.copy(fresh = fresh.copy(sending = true), banner = null) }
        viewModelScope.launch {
            var failure: KeyClientException? = null
            val conversation = try {
                val selection = fresh.selection
                watching.createConversation(
                    prompt = text,
                    cwd = fresh.cwd,
                    model = selection?.preview?.model,
                    thinkingLevel = selection?.thinkingLevel
                ).also { spendDraft(key, fresh.draft) }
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
                            fresh = open.copy(draft = drafts[key]?.text.orEmpty(), sending = false),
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
