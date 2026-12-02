package works.resolve.key.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.m3.Markdown
import works.resolve.key.R
import works.resolve.key.net.ConversationView
import works.resolve.key.net.KeyDocs
import works.resolve.key.net.Stats
import works.resolve.key.net.Summary

/**
 * One conversation: its transcript growing downward, the footer over it, and the composer
 * beneath both. The composer is content, not scaffold chrome, and rises with the keyboard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TranscriptScreen(
    transcript: TranscriptState,
    summary: Summary?,
    streaming: Boolean,
    banner: Banner?,
    onBack: () -> Unit,
    onLoadHistory: (LongRange) -> Unit,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onAbort: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit
) {
    val frame = transcript.frame
    val rows = remember(frame, transcript.history) {
        frame?.let { projectTranscript(it, transcript.history) }.orEmpty()
    }
    val listState = rememberLazyListState()
    val cwd = frame?.view?.let(KeyDocs::agent)?.cwd ?: summary?.cwd

    // Follow the live tail, not insertions above it from paged history.
    LaunchedEffect(rows.lastOrNull()) {
        if (rows.isNotEmpty() && listState.atEnd()) listState.scrollToItem(rows.lastIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back)
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = summary?.title
                                ?: stringResource(R.string.conversation, transcript.conversationId),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        cwd?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
            banner?.let { ErrorBanner(it, onRetry, onDismissError) }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (rows.isEmpty()) {
                    item(key = "status") {
                        Text(
                            text = stringResource(
                                if (frame ==
                                    null
                                ) {
                                    R.string.connecting_transcript
                                } else {
                                    R.string.empty_transcript
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                items(rows, key = { it.key }) { row ->
                    TranscriptRowView(row, transcript.loadingHistory, onLoadHistory)
                }
            }
            TranscriptFooter(
                view = frame?.view,
                stats = frame?.stats,
                contextTokens = frame?.contextTokens,
                streaming = streaming
            )
            Composer(
                draft = transcript.draft,
                sending = transcript.sending,
                streaming = streaming,
                onDraftChange = onDraftChange,
                onSend = onSend,
                onAbort = onAbort
            )
        }
    }
}

@Composable
private fun TranscriptRowView(
    row: TranscriptRow,
    loadingHistory: Boolean,
    onLoadHistory: (LongRange) -> Unit
) {
    when (row) {
        is TranscriptRow.User -> Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                text = row.text,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                style = MaterialTheme.typography.bodyLarge
            )
        }

        is TranscriptRow.Assistant -> Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            row.blocks.forEach { block ->
                when (block) {
                    is AssistantBlock.Text ->
                        Markdown(content = block.text, modifier = Modifier.fillMaxWidth())

                    is AssistantBlock.Thinking -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    is AssistantBlock.RunningCall ->
                        ToolBox(
                            name = block.name,
                            detail = block.detail,
                            output = block.output,
                            status = block.status
                        )

                    is AssistantBlock.Failure -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        is TranscriptRow.ToolResult -> ToolBox(
            name = row.name,
            detail = row.detail,
            output = row.text,
            isError = row.isError
        )

        is TranscriptRow.Note -> Text(
            text = row.text,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        is TranscriptRow.HistoryGap -> TextButton(
            onClick = { onLoadHistory(row.bounds) },
            enabled = !loadingHistory,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                stringResource(
                    if (row.bounds.first ==
                        0L
                    ) {
                        R.string.load_older
                    } else {
                        R.string.load_missing
                    }
                )
            )
        }
    }
}

/** Show live output as it arrives, or the result and its error tint once settled. */
@Composable
private fun ToolBox(
    name: String,
    detail: String?,
    output: String?,
    isError: Boolean = false,
    status: String? = null
) {
    Surface(
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(8.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                if (detail == null) {
                    Spacer(Modifier.weight(1f))
                } else {
                    Text(
                        text = detail,
                        modifier = Modifier.padding(start = 6.dp).weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (status != null) {
                    Text(
                        text = if (status ==
                            "running"
                        ) {
                            stringResource(R.string.running)
                        } else {
                            status
                        },
                        modifier = Modifier.padding(start = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            output?.takeIf(String::isNotEmpty)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = TOOL_PREVIEW_LINES,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Where the conversation runs, what it has spent, and what writes the next answer. */
@Composable
private fun TranscriptFooter(
    view: ConversationView?,
    stats: Stats?,
    contextTokens: Long?,
    streaming: Boolean
) {
    val agent = view?.let(KeyDocs::agent)
    val place = buildString {
        append(agent?.cwd ?: "—")
        stats?.branch?.let { append(" ($it)") }
    }
    val model = agent?.model?.modelId.orEmpty()
    val thinking = agent?.thinkingLevel?.let { " • $it" }.orEmpty()

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Text(
            text = place,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (streaming) "●" else "○",
                style = MaterialTheme.typography.labelSmall,
                color = if (streaming) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Text(
                text = contextLabel(contextTokens ?: 0, stats?.contextWindow ?: 0),
                modifier = Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "$model$thinking",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** The draft, and the two things a message can do: go, or stop what is going. */
@Composable
private fun Composer(
    draft: String,
    sending: Boolean,
    streaming: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onAbort: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = onDraftChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.composer_placeholder)) },
            maxLines = 6
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (streaming) {
                TextButton(onClick = onAbort) { Text(stringResource(R.string.stop)) }
                Spacer(Modifier.width(8.dp))
            }
            Button(onClick = onSend, enabled = draft.isNotBlank() && !sending) {
                Text(stringResource(R.string.send))
            }
        }
    }
}

/**
 * Whether the list stood at its last item before this frame's layout: effects run ahead of
 * measurement, so this answers for the content the reader was looking at.
 */
private fun LazyListState.atEnd(): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    return last.index == info.totalItemsCount - 1 &&
        last.offset + last.size <= info.viewportEndOffset
}

/** Tool output longer than this is cut: the transcript is for reading, not for scrollback. */
private const val TOOL_PREVIEW_LINES = 20
