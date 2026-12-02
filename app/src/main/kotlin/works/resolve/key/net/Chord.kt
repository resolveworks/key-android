package works.resolve.key.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** Plain Chord tuples. Copy only the containers on the edited path; no batch mutates its input. */
internal fun JsonObject.applyChord(ops: JsonArray): JsonObject {
    var view: JsonElement = this
    for (op in ops) view = applyOp(view, op as? JsonArray ?: error("expected a tuple"))
    return view as JsonObject
}

private fun applyOp(root: JsonElement, op: JsonArray): JsonElement {
    val verb = op.firstOrNull()?.string() ?: error("expected a verb")
    val arity = when (verb) {
        "s", "a", "t", "m" -> 3
        "d" -> 2
        "p" -> 5
        "r" -> error("root replacement requires a snapshot")
        else -> error("unknown Chord verb")
    }
    require(op.size == arity) { "invalid $verb tuple arity" }
    val path = (op[1] as? JsonArray ?: error("expected an inline path")).map(Segment::read)
    if (verb == "p" || verb == "m") {
        return root.editAt(path) { target ->
            val array = target as? JsonArray ?: error("$verb needs an array")
            if (verb == "p") {
                val start = op[2].index().toInt().coerceAtMost(array.size)
                val count = op[3].index().toInt().coerceAtMost(array.size - start)
                val items = op[4] as? JsonArray ?: error("splice items must be an array")
                JsonArray(array.take(start) + items + array.drop(start + count))
            } else {
                val order = op[2] as? JsonArray ?: error("expected a permutation")
                require(order.size == array.size) { "permutation size does not match array" }
                val seen = BooleanArray(array.size)
                JsonArray(
                    order.map {
                        val i = it.index().toInt()
                        require(i < array.size && !seen[i]) { "invalid permutation" }
                        seen[i] = true
                        array[i]
                    }
                )
            }
        }
    }

    require(path.isNotEmpty()) { "$verb needs a nonempty path" }
    val key = path.last()
    return root.editAt(path, end = path.lastIndex) { parent ->
        when (verb) {
            "s" -> parent.replace(key, op[2])

            "d" -> parent.replace(key, null)

            "a" -> parent.replace(key, JsonPrimitive(parent.child(key).string() + op[2].string()))

            "t" -> parent.replace(
                key,
                JsonPrimitive(parent.child(key).string().drop(op[2].index().toInt()))
            )

            else -> error("unknown Chord verb")
        }
    }
}

private fun JsonElement.editAt(
    path: List<Segment>,
    end: Int = path.size,
    depth: Int = 0,
    edit: (JsonElement) -> JsonElement
): JsonElement {
    if (depth == end) return edit(this)
    val key = path[depth]
    return replace(key, child(key).editAt(path, end, depth + 1, edit))
}

private fun JsonElement.child(key: Segment): JsonElement = when (this) {
    is JsonObject -> get(key.property)
    is JsonArray -> getOrNull(key.arrayIndex)
    else -> null
} ?: error("unresolvable Chord path")

// Kotlin null is deletion. JsonNull is an ordinary stored JSON value.
private fun JsonElement.replace(key: Segment, value: JsonElement?): JsonElement = when (this) {
    is JsonObject -> JsonObject(
        toMutableMap().apply {
            if (value == null) remove(key.property) else put(key.property, value)
        }
    )

    is JsonArray -> JsonArray(
        toMutableList().apply {
            val index = key.arrayIndex
            when {
                index < size && value == null -> removeAt(index)
                index < size && value != null -> set(index, value)
                index == size && value != null -> add(value)
                else -> error("Chord array index out of bounds")
            }
        }
    )

    else -> error("Chord path needs a container")
}

private data class Segment(val key: String?, val number: Double? = null) {
    val property: String get() = key ?: checkNotNull(number).let {
        val decimal = it.toBigDecimal().stripTrailingZeros()
        if (it < 1e21) decimal.toPlainString() else decimal.toString().lowercase()
    }
    val arrayIndex: Int get() = number?.toInt() ?: error("array path segment must be numeric")

    companion object {
        fun read(value: JsonElement): Segment = if (value is JsonPrimitive && value.isString) {
            val key = value.content
            require(key !in reserved) { "reserved Chord path segment" }
            Segment(key)
        } else {
            Segment(key = null, number = value.index())
        }
    }
}

private val reserved = setOf("__proto__", "constructor", "prototype")

private fun JsonElement.string(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("expected a string")

private fun JsonElement.index(): Double = (this as? JsonPrimitive)?.takeUnless { it.isString }
    ?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 && it % 1 == 0.0 }
    ?: error("expected a nonnegative integer")
