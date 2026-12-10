package works.resolve.key.ui

import com.mikepenz.markdown.model.State
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.junit.Test

class TranscriptMarkdownTest {
    @Test
    fun reusesRecentlyVisibleBlocksBySlotAndText() {
        val parser = TranscriptMarkdownParser(capacity = 2)
        val block = parser.parse("live", 0, "# Thinking")
        val reply = parser.parse("live", 1, "A reply")

        // The same content in the same slot can be reused after scrolling back to the row.
        assertSame(block, parser.parse("live", 0, "# Thinking"))
        parser.parse("old", 0, "Older text")
        assertSame(block, parser.parse("live", 0, "# Thinking"))
        assertNotSame(reply, parser.parse("live", 1, "A reply"))
    }

    @Test
    fun growthAndRewritesReplaceTheCurrentParse() {
        val parser = TranscriptMarkdownParser(capacity = 2)
        val settled = parser.parse("settled", 0, "An earlier reply")
        val draft = "A **draft**."
        val grown = "$draft\n\nA new paragraph."
        val rewritten = "A **reply**."

        parser.parse("live", 0, draft)
        assertEquals(grown, assertIs<State.Success>(parser.parse("live", 0, grown)).content)
        assertEquals(rewritten, assertIs<State.Success>(parser.parse("live", 0, rewritten)).content)
        // New versions of a live slot should not churn other entries out of the cache.
        assertSame(settled, parser.parse("settled", 0, "An earlier reply"))
    }
}
