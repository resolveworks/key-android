package works.resolve.key.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.DefaultMarkdownAnimation
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.markdownAlertColors
import com.mikepenz.markdown.model.parseMarkdown
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

/**
 * Keep recently visible parses across lazy row recycling. One entry per block slot, so a
 * growing block replaces its old parse rather than adding an entry on every token. Key can
 * rewrite/truncate a block (including on reconnect), so don't feed it to an append-only parser.
 */
internal class TranscriptMarkdownParser(private val capacity: Int = 64) {
    private val flavour = GFMFlavourDescriptor()
    private val parser =
        MarkdownParser(flavour, cancellationToken = CancellationToken.NonCancellable)
    private val recent = LinkedHashMap<Pair<String, Int>, Parsed>(16, 0.75f, true)

    fun parse(rowKey: String, blockIndex: Int, text: String): State {
        val slot = rowKey to blockIndex
        recent[slot]?.takeIf { it.text == text }?.let { return it.state }
        val state = parseMarkdown(text, flavour = flavour, parser = parser)
        recent[slot] = Parsed(text, state)
        if (recent.size > capacity) recent.remove(recent.keys.first())
        return state
    }

    private data class Parsed(val text: String, val state: State)
}

@Composable
internal fun TranscriptMarkdown(
    text: String,
    parser: TranscriptMarkdownParser,
    rowKey: String,
    blockIndex: Int,
    muted: Boolean = false
) {
    // Render immediately instead of showing an empty Loading frame when lazy rows re-enter.
    val state =
        remember(parser, rowKey, blockIndex, text) { parser.parse(rowKey, blockIndex, text) }
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val ink = if (muted) colors.onSurfaceVariant else colors.onSurface
    Markdown(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        colors = markdownColor(
            text = ink,
            alert = markdownAlertColors(
                note = ink,
                tip = ink,
                important = ink,
                warning = ink,
                caution = ink
            )
        ),
        typography = markdownTypography(
            h1 = type.titleLarge.copy(fontWeight = FontWeight.Bold),
            h2 = type.titleMedium.copy(fontWeight = FontWeight.Bold),
            h3 = type.titleMedium,
            h4 = type.titleSmall.copy(fontWeight = FontWeight.Bold),
            h5 = type.titleSmall,
            h6 = type.bodyMedium
        ),
        animations = noTextSizeAnimation,
        components = transcriptComponents,
        error = { Text(text, it, color = ink, style = type.bodyLarge) }
    )
}

private val noTextSizeAnimation = DefaultMarkdownAnimation(animateTextSize = { this })

// The library's horizontally scrolling columns have a fixed width. Wrap their text rather
// than ellipsizing it: panning the table can reveal other columns, but cannot reveal cut text.
private val wrappingTableCells: MarkdownComponent = { model ->
    val annotator = annotatorSettings()
    MarkdownTable(
        content = model.content,
        node = model.node,
        style = model.typography.table,
        annotatorSettings = annotator,
        headerBlock = { content, header, tableWidth, style ->
            MarkdownTableHeader(
                content = content,
                header = header,
                tableWidth = tableWidth,
                style = style,
                maxLines = Int.MAX_VALUE,
                annotatorSettings = annotator
            )
        },
        rowBlock = { content, row, tableWidth, style ->
            MarkdownTableRow(
                content = content,
                header = row,
                tableWidth = tableWidth,
                style = style,
                maxLines = Int.MAX_VALUE,
                annotatorSettings = annotator
            )
        }
    )
}

private val transcriptComponents = markdownComponents(
    checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) },
    table = wrappingTableCells
)
