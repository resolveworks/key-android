package works.resolve.key.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import works.resolve.key.R

/** An empty conversation surface and the same composer used by a live transcript. */
@Composable
internal fun FreshComposerScreen(
    fresh: FreshComposerState,
    banner: Banner?,
    onChangeDirectory: () -> Unit,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit
) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Text(
            stringResource(R.string.new_conversation),
            Modifier.padding(start = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.titleLarge
        )
        TextButton(onClick = onChangeDirectory, enabled = !fresh.sending) {
            Text(stringResource(R.string.change_directory, fresh.cwd))
        }
        banner?.let { ErrorBanner(it, onRetry = onRetry, onDismiss = onDismissError) }
        Spacer(Modifier.weight(1f))
        if (fresh.sending) {
            Text(
                stringResource(R.string.starting),
                Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
        Composer(
            draft = fresh.draft,
            sending = fresh.sending,
            streaming = false,
            onDraftChange = onDraftChange,
            onSend = onSend,
            onAbort = {},
            readOnly = fresh.sending
        )
    }
}
