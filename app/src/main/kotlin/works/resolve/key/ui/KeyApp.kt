package works.resolve.key.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import works.resolve.key.R

/** The app: a list, local composer, or transcript, with dialogs in their own windows. */
@Composable
fun KeyApp(viewModel: KeyViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val transcript = state.transcript
    val fresh = state.fresh
    // Keep the saveable scroll position even while the list isn't composed.
    val listState = key(state.hostUrl) { rememberLazyListState() }

    BackHandler(
        enabled = (transcript != null || fresh != null) &&
            state.directoryPicker == null && state.hostSettings == null,
        onBack = if (fresh != null) viewModel::closeFresh else viewModel::close
    )

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (fresh != null) {
            key(fresh.cwd) {
                FreshComposerScreen(
                    fresh = fresh,
                    banner = state.banner,
                    onChangeDirectory = viewModel::changeFreshDirectory,
                    onDraftChange = viewModel::editFreshDraft,
                    onSend = viewModel::startNew,
                    onRetry = viewModel::retry,
                    onDismissError = viewModel::dismissError
                )
            }
        } else if (transcript == null) {
            ConversationListScreen(
                listState = listState,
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
                streaming = state.streaming(transcript.conversationId),
                banner = state.banner,
                onLoadHistory = viewModel::loadHistory,
                onDraftChange = viewModel::editDraft,
                onSend = viewModel::send,
                onAbort = viewModel::abort,
                onRetry = viewModel::retry,
                onDismissError = viewModel::dismissError
            )
        }

        state.directoryPicker?.let { picker ->
            DirectoryPicker(
                state = picker,
                hasDraftToMove = !fresh?.draft.isNullOrEmpty(),
                onFilter = viewModel::filterDirectory,
                onChoose = viewModel::chooseDirectory,
                onBrowse = viewModel::browseDirectory,
                onConfirm = viewModel::confirmDirectory,
                onDismiss = viewModel::dismissDirectoryPicker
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
