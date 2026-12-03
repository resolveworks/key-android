package works.resolve.key.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import works.resolve.key.R
import works.resolve.key.net.Summary

/** The start screen: the host's conversations in its own order, the list itself is the navigation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationListScreen(
    listState: LazyListState,
    hostUrl: String?,
    summaries: List<Summary>?,
    banner: Banner?,
    onOpen: (Long) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name), maxLines = 1) },
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.host_settings)
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onNew) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.new_conversation)
                )
            }
        }
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            banner?.let { ErrorBanner(it, onRetry, onDismissError) }
            when {
                summaries == null -> Placeholder(
                    if (hostUrl == null) {
                        stringResource(R.string.host_missing)
                    } else {
                        stringResource(R.string.connecting, hostUrl)
                    }
                )

                summaries.isEmpty() -> Placeholder(stringResource(R.string.no_conversations))

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    // Let the last row scroll clear of the 56 dp FAB and its 16 dp offset.
                    contentPadding = PaddingValues(bottom = 72.dp)
                ) {
                    items(summaries, key = { it.id }) { summary -> SummaryRow(summary, onOpen) }
                }
            }
        }
    }
}

internal enum class ConversationListStatus(val prefix: String, @StringRes val description: Int?) {
    Idle("", null),
    Streaming("● ", R.string.conversation_streaming),
    Attention("! ", R.string.conversation_attention)
}

internal data class ConversationListLabel(val name: String?, val status: ConversationListStatus)

internal fun Summary.listLabel(): ConversationListLabel {
    val name = if (role == "root") {
        cwd?.takeIf { it.isNotEmpty() }?.trimEnd('/')?.substringAfterLast('/')?.ifEmpty { "/" }
    } else {
        role
    }
    val status = when {
        attention -> ConversationListStatus.Attention
        streaming -> ConversationListStatus.Streaming
        else -> ConversationListStatus.Idle
    }
    return ConversationListLabel(name, status)
}

/** A title with a quiet directory or role label that carries the conversation's status. */
@Composable
private fun SummaryRow(summary: Summary, onOpen: (Long) -> Unit) {
    val label = summary.listLabel()
    val status = label.status.description?.let { stringResource(it) }
    val statusSemantics = if (status != null) {
        Modifier.semantics { stateDescription = status }
    } else {
        Modifier
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { onOpen(summary.id) }
            .then(statusSemantics)
            .heightIn(min = 48.dp)
            // The host's forest is flat here: a child sits one step in from the conversation
            // whose task created it.
            .padding(
                start = 16.dp + INDENT * summary.depth,
                end = 16.dp,
                top = 8.dp,
                bottom = 8.dp
            ),
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = summary.title,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        val name = label.name ?: status
        if (name != null) {
            Text(
                text = label.status.prefix + name,
                // The row already announces the status; read only the directory or role here.
                modifier = Modifier.clearAndSetSemantics {
                    label.name?.let { text = AnnotatedString(it) }
                },
                style = MaterialTheme.typography.labelMedium,
                color = when (label.status) {
                    ConversationListStatus.Attention -> colorResource(
                        R.color.conversation_attention
                    )

                    ConversationListStatus.Streaming -> colorResource(
                        R.color.conversation_streaming
                    )

                    ConversationListStatus.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun Placeholder(text: String) {
    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

private val INDENT = 16.dp
