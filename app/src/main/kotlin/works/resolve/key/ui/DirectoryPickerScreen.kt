package works.resolve.key.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import works.resolve.key.R

/** A host folder browser in the same surface as the conversation list and composer. */
@Composable
internal fun DirectoryPickerScreen(
    state: DirectoryPickerState,
    hasDraftToMove: Boolean,
    onFilter: (String) -> Unit,
    onChoose: (String, Boolean) -> Unit,
    onBrowse: (String) -> Unit,
    onChooseTypedPath: (Boolean) -> Unit
) {
    var moveDraft by rememberSaveable { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    fun browse(path: String) {
        focusManager.clearFocus()
        onBrowse(path)
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Text(
            state.cwd,
            modifier = Modifier.fillMaxWidth()
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.open_folder_composer),
                    onClick = { onChoose(state.cwd, moveDraft) }
                )
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis
        )
        OutlinedTextField(
            value = state.query,
            onValueChange = onFilter,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            label = { Text(stringResource(R.string.folder_filter)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                imeAction = if (state.query.isBlank()) ImeAction.Done else ImeAction.Go
            ),
            keyboardActions = KeyboardActions(onGo = { onChooseTypedPath(moveDraft) })
        )
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        key(state.cwd, state.query) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                state.parent?.let { parent ->
                    item(key = "parent") {
                        FolderRow(
                            label = stringResource(R.string.parent_folder),
                            onChoose = { onChoose(parent, moveDraft) },
                            onBrowse = { browse(parent) }
                        )
                    }
                }
                items(state.folders, key = { it.path }) { folder ->
                    FolderRow(
                        label = folder.label,
                        onChoose = { onChoose(folder.path, moveDraft) },
                        onBrowse = { browse(folder.path) }
                    )
                }
                val error = state.error
                if (error != null || (!state.loading && state.folders.isEmpty())) {
                    item(key = "status") {
                        Text(
                            error ?: stringResource(R.string.no_folders),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (error != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
        if (hasDraftToMove) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(
                        value = moveDraft,
                        role = Role.Checkbox,
                        onValueChange = { moveDraft = it }
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = moveDraft, onCheckedChange = null)
                Text(
                    stringResource(R.string.move_draft),
                    modifier = Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (moveDraft && state.moveConflict) {
                Text(
                    stringResource(R.string.draft_exists),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun FolderRow(label: String, onChoose: () -> Unit, onBrowse: () -> Unit) {
    Text(
        label,
        modifier = Modifier.fillMaxWidth()
            .combinedClickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.open_folder_composer),
                onLongClickLabel = stringResource(R.string.browse_folder),
                onClick = onChoose,
                onLongClick = onBrowse
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        style = MaterialTheme.typography.bodyLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
