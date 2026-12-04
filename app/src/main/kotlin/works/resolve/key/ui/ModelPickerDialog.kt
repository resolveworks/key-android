package works.resolve.key.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import works.resolve.key.R
import works.resolve.key.net.KeyDocs

/** Choose from the open conversation's usable shortlist without editing it. */
@Composable
internal fun ModelPickerDialog(
    state: ModelPickerState,
    current: KeyDocs.AgentModel?,
    onSelect: (KeyDocs.AgentModel) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = !state.switching,
            dismissOnClickOutside = !state.switching
        ),
        title = { Text(stringResource(R.string.change_model)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val choices = state.choices
                if (state.switching || (choices == null && state.error == null)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (choices?.isEmpty() == true) {
                    Text(stringResource(R.string.empty_model_shortlist))
                } else if (choices != null) {
                    LazyColumn(
                        Modifier.weight(1f, fill = false).heightIn(max = 320.dp).selectableGroup()
                    ) {
                        items(choices) { model ->
                            val selected = model == current
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                                    selected = selected,
                                    enabled = !state.switching,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(model) }
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                    enabled = !state.switching
                                )
                                Text(
                                    "${model.provider}/${model.modelId}",
                                    modifier = Modifier.padding(
                                        start = 12.dp,
                                        top = 8.dp,
                                        bottom = 8.dp
                                    )
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !state.switching) {
                Text(stringResource(R.string.dismiss))
            }
        }
    )
}
