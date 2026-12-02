package works.resolve.key.ui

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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import works.resolve.key.R

/** The app: the list, the transcript over it, and the two small dialogs on top. */
@Composable
fun KeyApp(viewModel: KeyViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val transcript = state.transcript
        if (transcript == null) {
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
                summary = state.summaries?.firstOrNull { it.id == transcript.conversationId },
                streaming = state.streaming(transcript.conversationId),
                banner = state.banner,
                onBack = viewModel::close,
                onLoadHistory = viewModel::loadHistory,
                onDraftChange = viewModel::editDraft,
                onSend = viewModel::send,
                onAbort = viewModel::abort,
                onRetry = viewModel::retry,
                onDismissError = viewModel::dismissError
            )
        }

        state.newConversation?.let { sheet ->
            NewConversationSheet(
                state = sheet,
                onCwdChange = viewModel::editNewCwd,
                onPromptChange = viewModel::editNewPrompt,
                onStart = viewModel::startNew,
                onDismiss = viewModel::dismissNewConversation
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
                style = MaterialTheme.typography.bodySmall,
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
