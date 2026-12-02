package works.resolve.key.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import works.resolve.key.snapshot
import works.resolve.key.ui.AssistantBlock
import works.resolve.key.ui.TranscriptRow
import works.resolve.key.ui.projectTranscript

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
        val frames = captures.getValue("tool-live-settlement").map { event ->
            replica.read(event.event, event.data)
        }
        val rows = frames.map { projectTranscript(it) }
        // Output is present on the wire, but the transcript only shows the call and its status.
        assertEquals("reading…", KeyDocs.live(frames[2].view)?.tools?.single()?.output)
        val progress = rows[2].flatMap { (it as? TranscriptRow.Assistant)?.blocks.orEmpty() }
            .filterIsInstance<AssistantBlock.RunningCall>().single()
        assertEquals("fixture_tool", progress.name)
        assertEquals("running", progress.status)
        assertEquals(1, rows[4].filterIsInstance<TranscriptRow.ToolResult>().size)
        assertTrue(
            rows[6].filterIsInstance<TranscriptRow.Assistant>().single {
                it.live
            }.blocks.isNotEmpty()
        )
        assertTrue(rows[7].filterIsInstance<TranscriptRow.Assistant>().none { it.live })
        assertEquals(1, rows[7].count { it.key == "13:0" })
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
        val replica = opened()
        val previous = replica.state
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
            assertFails("accepted $badOp") {
                replica.read("delta", """{"ops":[["s",["docs","array"],[0,1]],$badOp]}""")
            }
            assertSame(previous, replica.state)
        }
        assertFails { replica.read("snapshot", """{"view":{},"contextTokens":0}""") }
        assertFails { replica.read("delta", """{"ops":[],"stats":null}""") }
        assertFails { replica.read("other", "{}") }
        assertSame(previous, replica.state)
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
