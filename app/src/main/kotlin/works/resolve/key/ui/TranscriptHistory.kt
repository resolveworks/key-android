package works.resolve.key.ui

import works.resolve.key.net.ConversationView
import works.resolve.key.net.EntryPage
import works.resolve.key.net.EntryRecord

/** Settled entries for the open conversation, separate from the host's patchable window. */
class TranscriptHistory internal constructor(
    internal val entries: Map<Long, EntryRecord> = emptyMap(),
    private val covered: List<LongRange> = emptyList(),
    private val through: Long = -1
) {
    // IDs can be sparse (and shared with a fork's ancestry). Only server coverage implies continuity.
    internal val gaps: List<LongRange> = buildList {
        var first = 0L
        for (range in covered) {
            if (first < range.first) add(first until range.first)
            first = range.last + 1
        }
        if (first <= through) add(first..through)
    }

    internal fun merge(view: ConversationView): TranscriptHistory {
        val first = view.before?.plus(1) ?: 0L
        val last = view.entries.lastOrNull()?.id ?: first - 1
        return cover(first..last, view.entries)
    }

    internal fun mergePage(gap: LongRange, page: EntryPage): TranscriptHistory {
        // Descending pages cover the top of the gap through the oldest returned item, inclusive.
        val oldest = page.items.lastOrNull()?.id
        val first = if (page.next != null && oldest != null) oldest else gap.first
        return cover(first..gap.last, page.items)
    }

    private fun cover(range: LongRange, added: List<EntryRecord>): TranscriptHistory {
        val alreadyCovered = range.isEmpty() || covered.any {
            range.first >= it.first && range.last <= it.last
        }
        if (range.last <= through && alreadyCovered) return this

        val ranges = mutableListOf<LongRange>()
        for (next in (covered + listOf(range)).filterNot { it.isEmpty() }.sortedBy { it.first }) {
            val last = ranges.lastOrNull()
            if (last != null && next.first <= last.last + 1) {
                ranges[ranges.lastIndex] = last.first..maxOf(last.last, next.last)
            } else {
                ranges += next
            }
        }
        val merged = if (added.isEmpty()) {
            entries
        } else {
            entries.toSortedMap().apply {
                for (entry in added) putIfAbsent(entry.id, entry)
            }
        }
        return TranscriptHistory(merged, ranges, maxOf(through, range.last))
    }
}
