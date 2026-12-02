package works.resolve.key.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/** A connection's wire state, before projection or any merge with paged history. */
internal class TranscriptReplica {
    var state: JsonObject? = null
        private set

    fun read(event: String?, data: String): Frame {
        require(event == "snapshot" || event == "delta") { "expected snapshot or delta" }
        val payload = KeyJson.parseToJsonElement(data) as? JsonObject ?: error("expected an object")
        val next = if (event == "snapshot") payload else delta(payload)
        // Decode before committing, so a failed batch cannot publish either partial or invalid state.
        val frame = KeyJson.decodeFromJsonElement<Frame>(next)
        state = next
        return frame
    }

    private fun delta(payload: JsonObject): JsonObject {
        val previous = state ?: error("delta received before snapshot")
        val ops = payload["ops"] as? JsonArray ?: error("delta requires an ops array")
        val view = (previous.getValue("view") as JsonObject).applyChord(ops)
        return JsonObject(
            previous.toMutableMap().apply {
                put("view", view)
                payload["stats"]?.let { put("stats", it) }
                payload["contextTokens"]?.let { put("contextTokens", it) }
            }
        )
    }
}
