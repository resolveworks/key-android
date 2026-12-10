package works.resolve.key.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import works.resolve.key.R
import works.resolve.key.net.KeyDocs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentPickerSheet(
    state: AgentPickerState,
    agent: KeyDocs.AgentDoc?,
    onSelectModel: (KeyDocs.AgentModel) -> Unit,
    onSelectThinking: (String) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = !state.saving,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !state.saving,
            shouldDismissOnClickOutside = !state.saving
        )
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            Text(
                text = stringResource(R.string.model_and_thinking),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    .semantics { heading() },
                style = MaterialTheme.typography.titleLarge
            )
            val options = state.options
            if (state.saving || (options == null && state.error == null)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.error?.let { error ->
                Text(
                    error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (options != null) {
                val current = agent?.model
                val levels = state.thinkingLevels(current)
                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    item { PickerHeading(stringResource(R.string.model_section)) }
                    if (current != null && current !in options.shortlist) {
                        item {
                            PickerRow(
                                title = options.catalog[current]?.name ?: current.modelId,
                                detail = current.provider,
                                selected = true,
                                enabled = false,
                                onClick = {}
                            )
                        }
                    }
                    items(options.shortlist) { model ->
                        PickerRow(
                            title = options.catalog[model]?.name ?: model.modelId,
                            detail = model.provider,
                            selected = model == current,
                            enabled = !state.saving,
                            onClick = { onSelectModel(model) }
                        )
                    }
                    if (options.shortlist.isEmpty()) {
                        item { PickerNote(stringResource(R.string.empty_model_shortlist)) }
                    }
                    item {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        PickerHeading(stringResource(R.string.thinking_section))
                    }
                    if (levels.isNullOrEmpty()) {
                        item { PickerNote(stringResource(R.string.thinking_not_available)) }
                    } else {
                        items(levels) { level ->
                            PickerRow(
                                title = level,
                                selected = level == agent?.thinkingLevel,
                                enabled = levels.size > 1 && !state.saving,
                                onClick = { onSelectThinking(level) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerHeading(title: String) {
    Text(
        title,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun PickerNote(message: String) {
    Text(
        message,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun PickerRow(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    detail: String? = null
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = detail?.let { { Text(it) } },
        trailingContent = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null) }
        } else {
            null
        },
        modifier = Modifier.selectable(
            selected,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onClick
        ),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
}
