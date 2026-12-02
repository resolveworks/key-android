package works.resolve.key.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.key.net.ConversationRecord
import works.resolve.key.net.ConversationView
import works.resolve.key.net.EntryPage
import works.resolve.key.net.EntryRecord
import works.resolve.key.net.Frame
import works.resolve.key.net.Stats

class TranscriptHistoryTest {

    @Test
    fun `window trims keep earlier entries without inventing gaps for sparse IDs`() {
        val opening = TranscriptHistory().merge(view(10, 30, 42))
        val trimmed = opening.merge(view(42, 75, before = 30))

        assertEquals(listOf(10L, 30L, 42L, 75L), trimmed.entries.keys.toList())
        assertEquals(emptyList(), trimmed.gaps)
        assertSame(trimmed, trimmed.merge(view(42, 75, before = 30)))
    }

    @Test
    fun `history pages fill earlier and disconnected ranges without changing the live window`() {
        val oldWindow = view(30, 42, before = 22)
        val live = view(95, 98, before = 81)
        val opened = TranscriptHistory().merge(oldWindow).merge(live)
        assertEquals(listOf(0L..22L, 43L..81L), opened.gaps)
        assertEquals(listOf(0L..22L, 43L..81L), gapRows(live, opened))

        val next = buildJsonObject { put("opaque", true) }
        val partlyFilled = opened.mergePage(43L..81L, EntryPage(listOf(entry(81), entry(60)), next))
        assertEquals(listOf(0L..22L, 43L..59L), partlyFilled.gaps)
        val filled = partlyFilled.mergePage(43L..59L, EntryPage(emptyList()))
            .mergePage(0L..22L, EntryPage(listOf(entry(22), entry(8))))

        assertEquals(emptyList(), filled.gaps)
        assertEquals(listOf(8L, 22L, 30L, 42L, 60L, 81L, 95L, 98L), filled.entries.keys.toList())
        assertEquals(listOf(95L, 98L), live.entries.map { it.id })
    }

    @Test
    fun `later coverage and a pending page can overlap without duplicating entries`() {
        val first = TranscriptHistory().merge(view(30, before = 22))
        val refreshed = first.merge(view(15, 22, 30, 35, before = 10))
        val merged = refreshed.mergePage(
            0L..22L,
            EntryPage(listOf(entry(22), entry(15), entry(10)))
        )

        assertEquals(listOf(10L, 15L, 22L, 30L, 35L), merged.entries.keys.toList())
        assertEquals(emptyList(), merged.gaps)
    }

    private fun entry(id: Long) = EntryRecord(id, 1, "application.note")

    private fun view(vararg ids: Long, before: Long? = null) =
        ConversationView(ConversationRecord(1), ids.map(::entry), emptyMap(), before)

    private fun gapRows(view: ConversationView, history: TranscriptHistory): List<LongRange> =
        projectTranscript(Frame(view, Stats(contextWindow = 0), 0), history)
            .filterIsInstance<TranscriptRow.HistoryGap>().map { it.bounds }
}
