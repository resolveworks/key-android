package works.resolve.key.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import works.resolve.key.R

/**
 * A fresh trajectory: the directory the host resolves, and the prompt that starts it. The
 * failure to start — an unknown directory, a host with no conversation model — stays here.
 */
@Composable
internal fun NewConversationSheet(
    state: NewConversationState,
    onCwdChange: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onStart: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.new_conversation)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = state.cwd,
                    onValueChange = onCwdChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.directory)) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = state.prompt,
                    onValueChange = onPromptChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.prompt)) },
                    maxLines = 5
                )
                state.error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onStart, enabled = state.canStart) {
                Text(stringResource(if (state.starting) R.string.starting else R.string.start))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
