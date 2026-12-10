package works.resolve.key.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import works.resolve.key.R

/** The app's screens and their dialogs share one surface. */
@Composable
fun KeyApp(viewModel: KeyViewModel) {
    val state = viewModel.uiState.collectAsStateWithLifecycle().value
    val transcript = state.transcript
    val fresh = state.fresh
    val picker = state.directoryPicker

    BackHandler(
        enabled = state.hostSettings == null && state.agentPicker == null &&
            (picker != null || fresh != null || transcript != null),
        onBack = viewModel::goBack
    )

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (picker != null) {
            DirectoryPickerScreen(
                state = picker,
                hasDraftToMove = !fresh?.draft.isNullOrEmpty(),
                onFilter = viewModel::filterDirectory,
                onChoose = viewModel::chooseDirectory,
                onBrowse = viewModel::browseDirectory,
                onChooseTypedPath = viewModel::chooseTypedDirectory
            )
        } else if (transcript == null && fresh == null) {
            ConversationListScreen(
                hostUrl = state.hostUrl,
                summaries = state.summaries,
                banner = state.banner,
                onOpen = viewModel::open,
                onNew = viewModel::newConversation,
                onSettings = viewModel::openSettings,
                onRetry = viewModel::retry,
                onDismissError = viewModel::dismissError
            )
        } else {
            TranscriptScreen(
                transcript = transcript,
                fresh = fresh,
                agent = state.agent,
                streaming = transcript?.let { state.streaming(it.conversationId) } == true,
                ringCount = state.ringCount,
                onAcknowledge = state.acknowledgeableConversationId?.let { id ->
                    { viewModel.acknowledge(id) }
                },
                banner = state.banner,
                onOpenToolConversation = viewModel::openToolConversation,
                onLoadHistory = viewModel::loadHistory,
                onDraftChange = if (fresh !=
                    null
                ) {
                    viewModel::editFreshDraft
                } else {
                    viewModel::editDraft
                },
                dictation = {
                    key(state.hostUrl, transcript?.conversationId, fresh?.cwd) {
                        DictationButton(enabled = state.canDictate) {
                            viewModel.appendDictation(state, it)
                        }
                    }
                },
                onSend = if (fresh != null) viewModel::startNew else viewModel::send,
                onDequeue = viewModel::dequeue,
                onAbort = viewModel::abort,
                onRetry = viewModel::retry,
                onDismissError = viewModel::dismissError,
                onNewConversationHere = viewModel::newConversationHere,
                onChangeDirectory = if (fresh?.sending == false) {
                    viewModel::changeFreshDirectory
                } else {
                    null
                },
                onPickAgent = (viewModel::openAgentPicker).takeIf { state.canPickAgent }
            )
        }

        state.agentPicker?.let { agentPicker ->
            AgentPickerSheet(
                state = agentPicker,
                agent = state.agent,
                onSelectModel = viewModel::selectModel,
                onSelectThinking = viewModel::selectThinking,
                onDismiss = viewModel::dismissAgentPicker
            )
        }

        state.hostSettings?.let { dialog ->
            HostSettingsDialog(
                state = dialog,
                canDismiss = state.hostUrl != null,
                onUrlChange = viewModel::editHostUrl,
                onSave = viewModel::saveHost,
                onDismiss = viewModel::dismissSettings
            )
        }
    }
}

/** One failed stream or call, dismissible, with a retry when re-asking the host can help. */
@Composable
internal fun ErrorBanner(banner: Banner, onRetry: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = banner.message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (banner.retryable) {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.dismiss)
                )
            }
        }
    }
}
