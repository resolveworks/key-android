package works.resolve.key.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import works.resolve.key.R

@Composable
internal fun DirectoryPicker(
    state: DirectoryPickerState,
    hasDraftToMove: Boolean,
    onFilter: (String) -> Unit,
    onChoose: (String, Boolean) -> Unit,
    onBrowse: (String) -> Unit,
    onConfirm: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var moveDraft by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.choose_directory)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(state.cwd, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = state.query,
                    onValueChange = onFilter,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.folder_filter)) },
                    singleLine = true
                )
                Text(
                    stringResource(R.string.folder_gestures),
                    style = MaterialTheme.typography.bodySmall
                )
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.parent?.let { parent ->
                    FolderRow(
                        stringResource(R.string.parent_folder),
                        { onChoose(parent, moveDraft) },
                        { onBrowse(parent) }
                    )
                }
                key(state.cwd, state.query) {
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = 220.dp).weight(1f, fill = false)
                    ) {
                        items(state.folders, key = { it.path }) { folder ->
                            FolderRow(
                                folder.label,
                                { onChoose(folder.path, moveDraft) },
                                { onBrowse(folder.path) }
                            )
                        }
                    }
                }
                val error = state.error
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                } else if (!state.loading && state.folders.isEmpty()) {
                    Text(stringResource(R.string.no_folders))
                }
                if (hasDraftToMove) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = moveDraft, onCheckedChange = { moveDraft = it })
                        Text(stringResource(R.string.move_draft))
                    }
                    if (moveDraft && state.moveConflict) {
                        Text(
                            stringResource(R.string.draft_exists),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(moveDraft) }) {
                Text(
                    stringResource(
                        if (state.query.isBlank()) R.string.use_this_folder else R.string.use_path
                    )
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun FolderRow(label: String, onChoose: () -> Unit, onBrowse: () -> Unit) {
    Text(
        label,
        modifier = Modifier.fillMaxWidth().combinedClickable(
            onClickLabel = stringResource(R.string.open_folder_composer),
            onLongClickLabel = stringResource(R.string.browse_folder),
            onClick = onChoose,
            onLongClick = onBrowse
        ).padding(vertical = 14.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
