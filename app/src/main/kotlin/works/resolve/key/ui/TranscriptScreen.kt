package works.resolve.key.ui

import android.content.ClipData
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import works.resolve.key.R
import works.resolve.key.net.KeyDocs

/** The transcript fills the space above its footer and composer; no separate screen chrome. */
@Composable
internal fun TranscriptScreen(
    transcript: TranscriptState?,
    fresh: FreshComposerState?,
    agent: KeyDocs.AgentDoc?,
    streaming: Boolean,
    ringCount: Int?,
    onAcknowledge: (() -> Unit)?,
    banner: Banner?,
    onOpenToolConversation: (Long) -> Unit,
    onLoadHistory: (LongRange) -> Unit,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onDequeue: () -> Unit,
    onAbort: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onNewConversationHere: () -> Unit,
    onChangeDirectory: (() -> Unit)?,
    onPickAgent: (() -> Unit)?
) {
    val frame = transcript?.frame
    val queued = remember(frame) { frame?.view?.let(KeyDocs::queuedMessages).orEmpty() }
    val history = transcript?.history
    val projector = remember(history) { history?.let(::TranscriptProjector) }
    val rows = remember(frame, projector) {
        if (frame != null) projector?.project(KeyDocs.live(frame.view)) else null
    }

    // safeDrawing already includes the IME; consume insets once for all transcript content.
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        banner?.let { ErrorBanner(it, onRetry, onDismissError) }
        key(transcript?.conversationId) {
            TranscriptList(
                settled = rows?.settled.orEmpty(),
                live = rows?.live.orEmpty(),
                emptyMessage = if (frame != null || fresh != null) {
                    R.string.empty_transcript
                } else {
                    R.string.connecting_transcript
                },
                loadingHistory = transcript?.loadingHistory == true,
                onOpenToolConversation = onOpenToolConversation,
                onLoadHistory = onLoadHistory,
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        }
        TranscriptFooter(
            agent = agent,
            branch = frame?.stats?.branch,
            contextWindow = frame?.stats?.contextWindow ?: fresh?.contextWindow ?: 0,
            contextTokens = frame?.contextTokens ?: 0,
            streaming = streaming,
            ringCount = ringCount,
            inRing = onAcknowledge != null,
            pathClickLabel = if (fresh != null) {
                R.string.change_directory
            } else {
                R.string.new_conversation_here
            },
            onPathClick = when {
                fresh != null -> onChangeDirectory
                !agent?.cwd.isNullOrBlank() -> onNewConversationHere
                else -> null
            },
            onAgentClick = onPickAgent
        )
        Composer(
            draft = transcript?.draft ?: fresh?.draft.orEmpty(),
            transferringDraft = transcript?.transferringDraft ?: (fresh?.sending == true),
            queued = queued,
            streaming = streaming,
            onDraftChange = onDraftChange,
            onSend = onSend,
            onDequeue = onDequeue,
            onAbort = onAbort,
            onAcknowledge = onAcknowledge,
            readOnly = fresh?.sending == true
        )
    }
}

@Composable
private fun TranscriptList(
    settled: List<TranscriptRow>,
    live: List<TranscriptRow>,
    @StringRes emptyMessage: Int,
    loadingHistory: Boolean,
    onOpenToolConversation: (Long) -> Unit,
    onLoadHistory: (LongRange) -> Unit,
    modifier: Modifier
) {
    val listState = rememberLazyListState()
    val markdown = remember { TranscriptMarkdownParser() }
    val newestKey = (live.lastOrNull() ?: settled.lastOrNull())?.key

    // In reverse layout, (0, 0) anchors the bottom edge even for an oversized/growing row.
    // When the newest key changes, Compose would follow the old first visible key instead.
    // Override that anchor only if the previous layout was already at the bottom. Reading here
    // (before remeasure, not in composition) also leaves scroll itself free of recompositions.
    SideEffect(newestKey) {
        if (newestKey != null && listState.layoutInfo.totalItemsCount > 0 &&
            !listState.canScrollBackward
        ) {
            listState.requestScrollToItem(0)
        }
    }

    if (newestKey == null) {
        // Not a lazy item: don't replace the saved scroll anchor while connecting.
        Box(modifier.padding(16.dp), contentAlignment = Alignment.BottomStart) {
            Text(
                text = stringResource(emptyMessage),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)
        ) {
            // Newest first, without copying settled rows on each change to the live tail.
            for (group in listOf(live, settled)) {
                items(group.asReversed(), key = { it.key }) { row ->
                    TranscriptRowView(
                        row,
                        markdown,
                        loadingHistory,
                        onOpenToolConversation,
                        onLoadHistory
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptRowView(
    row: TranscriptRow,
    markdown: TranscriptMarkdownParser,
    loadingHistory: Boolean,
    onOpenToolConversation: (Long) -> Unit,
    onLoadHistory: (LongRange) -> Unit
) {
    when (row) {
        is TranscriptRow.User -> Row(
            modifier = Modifier.fillMaxWidth().padding(start = 32.dp),
            horizontalArrangement = Arrangement.End
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large
            ) {
                // User messages are literal text, including newlines and Markdown markers.
                CopyableMessage(row.text) {
                    Text(
                        text = row.text,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }

        is TranscriptRow.Assistant -> AssistantMessage(row, markdown, onOpenToolConversation)

        is TranscriptRow.ToolResult -> ToolCallLine(
            name = row.name,
            detail = row.detail,
            status = stringResource(
                if (row.isError) R.string.tool_failed else R.string.tool_succeeded
            ),
            targetConversationId = row.targetConversationId,
            onOpenToolConversation = onOpenToolConversation,
            color = colorResource(if (row.isError) R.color.tool_failure else R.color.tool_success)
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

@Composable
private fun AssistantMessage(
    row: TranscriptRow.Assistant,
    markdown: TranscriptMarkdownParser,
    onOpenToolConversation: (Long) -> Unit
) {
    val copyText = remember(row.blocks) { row.copyText }
    CopyableMessage(copyText, Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            row.blocks.forEachIndexed { index, block ->
                when (block) {
                    is AssistantBlock.Text -> TranscriptMarkdown(
                        block.text,
                        markdown,
                        row.key,
                        index
                    )

                    is AssistantBlock.Thinking ->
                        TranscriptMarkdown(block.text, markdown, row.key, index, muted = true)

                    is AssistantBlock.RunningCall -> ToolCallLine(
                        name = block.name,
                        detail = block.detail,
                        status = if (block.status == "running") {
                            stringResource(R.string.running)
                        } else {
                            block.status
                        },
                        targetConversationId = block.targetConversationId,
                        onOpenToolConversation = onOpenToolConversation
                    )

                    is AssistantBlock.Failure -> Text(
                        text = block.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    AssistantBlock.Working -> TranscriptMarkdown("…", markdown, row.key, index)
                }
            }
        }
    }
}

private object CopyMessageMenuKey

@Composable
private fun CopyableMessage(
    text: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val selection = rememberSelectionState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.copy_message)
    val latestText = rememberUpdatedState(text)
    SelectionContainer(
        state = selection,
        // Add to the native selection menu rather than intercepting its long press.
        modifier = if (text.isNotBlank()) {
            modifier.appendTextContextMenuComponents {
                item(key = CopyMessageMenuKey, label = label) {
                    // A live reply can grow while the toolbar is open.
                    val message = latestText.value
                    if (message.isNotBlank()) {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, message)))
                        }
                    }
                    selection.clear()
                    close()
                }
            }
        } else {
            modifier
        },
        content = content
    )
}

/** A call's name, argument and status, with a link if it opened another conversation. */
@Composable
private fun ToolCallLine(
    name: String,
    detail: String?,
    status: String,
    targetConversationId: Long?,
    onOpenToolConversation: (Long) -> Unit,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    val label = remember(name, detail) {
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(name) }
            if (!detail.isNullOrEmpty()) {
                append("  ")
                append(detail)
            }
        }
    }
    val action = if (targetConversationId != null) {
        Modifier.clickable(
            onClickLabel = stringResource(R.string.open_tool_conversation, targetConversationId),
            onClick = { onOpenToolConversation(targetConversationId) }
        )
    } else {
        Modifier
    }
    Row(
        modifier = Modifier.fillMaxWidth().then(action).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = status,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
        if (targetConversationId != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** Where the conversation runs, what it has spent, and what writes the next answer. */
@Composable
private fun TranscriptFooter(
    agent: KeyDocs.AgentDoc?,
    branch: String?,
    contextWindow: Long,
    contextTokens: Long,
    streaming: Boolean,
    ringCount: Int?,
    inRing: Boolean,
    @StringRes pathClickLabel: Int,
    onPathClick: (() -> Unit)?,
    onAgentClick: (() -> Unit)?
) {
    val place = buildString {
        append(agent?.cwd ?: "—")
        branch?.let { append(" ($it)") }
    }
    val model = agent?.model?.modelId ?: if (onAgentClick != null) {
        stringResource(R.string.model_and_thinking)
    } else {
        ""
    }
    val thinking = when (val level = agent?.thinkingLevel) {
        null -> ""
        "off" -> " • ${stringResource(R.string.thinking_off)}"
        else -> " • $level"
    }
    val placeModifier = if (onPathClick != null) {
        Modifier.clickable(
            role = Role.Button,
            onClickLabel = stringResource(pathClickLabel),
            onClick = onPathClick
        )
    } else {
        Modifier
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = place,
                modifier = Modifier.weight(1f).then(placeModifier),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (ringCount != null) {
                Text(
                    text = stringResource(
                        if (inRing) R.string.in_ring_total else R.string.ring_count,
                        ringCount
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (streaming) "●" else "○",
                style = MaterialTheme.typography.labelSmall,
                color = if (streaming) {
                    colorResource(R.color.conversation_streaming)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Text(
                text = contextLabel(contextTokens, contextWindow),
                modifier = Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                val modelModifier = if (onAgentClick != null) {
                    Modifier.defaultMinSize(minHeight = 32.dp).clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.model_and_thinking),
                        onClick = onAgentClick
                    )
                } else {
                    Modifier
                }
                val modelColor = if (onAgentClick != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(modelModifier, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = model,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.labelSmall,
                        color = modelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (thinking.isNotEmpty()) {
                        Text(
                            text = thinking,
                            style = MaterialTheme.typography.labelSmall,
                            color = modelColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** Multi-line draft and inline actions. Send remains available to steer an active run. */
@Composable
private fun Composer(
    draft: String,
    transferringDraft: Boolean,
    queued: List<String>,
    streaming: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onDequeue: () -> Unit,
    onAbort: () -> Unit,
    onAcknowledge: (() -> Unit)?,
    readOnly: Boolean = false
) {
    val hint = stringResource(R.string.composer_placeholder)
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodyLarge
    val draftFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        color = colors.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraLarge
    ) {
        Column {
            if (queued.isNotEmpty()) {
                ComposerQueue(queued, enabled = !transferringDraft) {
                    onDequeue()
                    if (draftFocus.requestFocus()) keyboard?.show()
                }
            }
            Row(
                modifier = Modifier.padding(end = 4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    readOnly = readOnly,
                    modifier = Modifier.weight(1f).focusRequester(draftFocus)
                        .semantics { contentDescription = hint },
                    textStyle = textStyle.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.onSurface),
                    maxLines = 6,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Default
                    ),
                    decorationBox = { innerTextField ->
                        Box(
                            Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)
                        ) {
                            if (draft.isEmpty()) {
                                Text(
                                    text = hint,
                                    modifier = Modifier.clearAndSetSemantics { },
                                    style = textStyle,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            innerTextField()
                        }
                    }
                )
                if (streaming) {
                    IconButton(onClick = onAbort) {
                        Icon(
                            painterResource(R.drawable.ic_stop),
                            contentDescription = stringResource(R.string.stop)
                        )
                    }
                } else if (onAcknowledge != null) {
                    IconButton(onClick = onAcknowledge) {
                        Icon(
                            painterResource(R.drawable.ic_check_circle),
                            contentDescription = stringResource(R.string.acknowledge)
                        )
                    }
                }
                IconButton(onClick = onSend, enabled = draft.isNotBlank() && !transferringDraft) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.send)
                    )
                }
            }
        }
    }
}

/** The queue is one action, even when it shows two separate previews. */
@Composable
private fun ComposerQueue(queued: List<String>, enabled: Boolean, onDequeue: () -> Unit) {
    val previews = if (queued.size > 2) {
        listOf(stringResource(R.string.queued_message_count, queued.size))
    } else {
        queued.map { it.trim().ifEmpty { stringResource(R.string.queued_message_without_text) } }
    }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = stringResource(R.string.edit_queued_messages),
                onClick = onDequeue
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center
    ) {
        for (preview in previews) {
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
}
