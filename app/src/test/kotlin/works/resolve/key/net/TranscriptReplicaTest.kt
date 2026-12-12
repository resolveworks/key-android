package works.resolve.key.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import works.resolve.key.snapshot
import works.resolve.key.ui.AssistantBlock
import works.resolve.key.ui.TranscriptHistory
import works.resolve.key.ui.TranscriptProjector
import works.resolve.key.ui.TranscriptRow

class TranscriptReplicaTest {

    @Test
    fun `host captures converge after every event on every connection`() {
        for ((scenario, events) in captures) {
            val replica = TranscriptReplica()
            events.forEachIndexed { index, event ->
                replica.read(event.event, event.data)
                assertEquals(event.expected, replica.state, "$scenario event $index")
            }
        }
    }

    @Test
    fun `captured live call and draft are replaced by their settled entries`() {
        val replica = TranscriptReplica()
        val rows = captures.getValue("tool-live-settlement").map { event ->
            val view = replica.read(event.event, event.data).view
            TranscriptProjector(TranscriptHistory().merge(view)).project(KeyDocs.live(view))
        }
        // The next event adds tool output, which does not change the transcript rows.
        assertEquals(rows[1].settled, rows[2].settled)
        assertTrue(rows[1].live.isEmpty())
        assertTrue(rows[2].live.isEmpty())
        val progress = rows[2].settled.filterIsInstance<TranscriptRow.Assistant>()
            .flatMap { it.blocks }.filterIsInstance<AssistantBlock.RunningCall>().single()
        assertEquals("fixture_tool", progress.name)
        assertEquals("running", progress.status)
        assertEquals(1, rows[4].settled.filterIsInstance<TranscriptRow.ToolResult>().size)
        val draft = rows[6].live.single() as TranscriptRow.Assistant
        assertEquals("It's clean.\nNo edits needed.", draft.copyText)
        assertTrue(rows[7].live.isEmpty())
        assertEquals(1, rows[7].settled.count { it.key == "13:0" })
    }

    @Test
    fun `trim counts UTF-16 units and reorder reads from the previous array`() {
        val replica = opened()
        replica.read(
            "delta",
            """{"ops":[
            ["s",["docs","opaque"],{"text":"😀xyz","array":[1,null,3]}],
            ["a",["docs","opaque","text"],"!"],
            ["t",["docs","opaque","text"],2],
            ["m",["docs","opaque","array"],[2,0,1]],
            ["d",["docs","opaque","array",1]],
            ["s",["docs","opaque","array",2],4],
            ["p",["docs","opaque","array"],9,10,[5]]
        ]}"""
        )

        val opaque = replica.state!!.getValue(
            "view"
        ).jsonObject.getValue("docs").jsonObject.getValue("opaque")
        assertEquals(KeyJson.parseToJsonElement("""{"text":"xyz!","array":[3,null,4,5]}"""), opaque)
    }

    @Test
    fun `invalid event shapes and bad batches cannot change the prior state`() {
        val (snapshotEvent, snapshotData) = snapshot()
        val replica = TranscriptReplica()
        replica.read(snapshotEvent, snapshotData)
        val previous = KeyJson.parseToJsonElement(snapshotData).jsonObject

        fun reject(event: String, data: String) {
            assertFails("accepted $event $data") { replica.read(event, data) }
            assertEquals(previous, replica.state)
        }

        val badOps = listOf(
            """["x",["docs"]]""",
            """["r",{}]""",
            """["s",["docs","__proto__"],true]""",
            """["s",["entries",2],true]""",
            """["s",["entries","0"],true]""",
            """["d",["entries",0]]""",
            """["m",["docs","array"],[1,1]]""",
            """["s",["entries"],null]"""
        )
        for (badOp in badOps) {
            reject("delta", """{"ops":[["s",["docs","array"],[0,1]],$badOp]}""")
        }
        reject("snapshot", """{"view":{},"contextTokens":0}""")
        reject("delta", """{"ops":[],"stats":null}""")
        reject("other", "{}")
    }

    private fun opened(): TranscriptReplica = TranscriptReplica().apply {
        val (event, data) = snapshot()
        read(event, data)
    }

    @Serializable
    private data class Capture(val event: String, val data: String, val expected: JsonObject)

    private val captures: Map<String, List<Capture>> by lazy {
        val text = checkNotNull(javaClass.getResourceAsStream("/transcript-v1/streams.json"))
            .bufferedReader().use { it.readText() }
        KeyJson.decodeFromString(text)
    }
}
