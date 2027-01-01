package me.rerere.rikkahub.data.kuan

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart

private val fenceLine = Regex("""^ {0,3}(:{3,})([^\r\n]*)(?=\r?$)""", RegexOption.MULTILINE)
private val directive = Regex("""([a-zA-Z][\w-]*)(?:[ \t]*\{.*\})?""")
private val writingAttributes = Regex("""^writing[ \t]*\{""")

private fun String.writingDelimiters(streaming: Boolean) = sequence {
    if (":::" !in this@writingDelimiters) return@sequence
    val code = kuanPresentationCode.findAll(this@writingDelimiters).iterator()
    var codeRange = if (code.hasNext()) code.next().range else null
    val containers = ArrayDeque<Pair<Int, Boolean>>()
    for (line in fenceLine.findAll(this@writingDelimiters)) {
        while (codeRange?.let { it.last < line.range.first } == true) {
            codeRange = if (code.hasNext()) code.next().range else null
        }
        if (codeRange?.contains(line.range.first) == true) continue
        val width = line.groupValues[1].length
        val tail = line.groupValues[2].trim(' ', '\t')
        val name = directive.matchEntire(tail)?.groupValues?.get(1)
        val open = containers.lastOrNull()
        val atEnd = line.range.last == this@writingDelimiters.lastIndex
        when {
            // Until the next characters arrive, do not interpret a partial name as another directive.
            streaming && atEnd && tail != "writing" && "writing".startsWith(tail) &&
                (tail.isNotEmpty() || open == null) -> yield(line.range)
            name != null -> {
                val writing = name == "writing"
                containers.addLast(width to writing)
                if (writing) yield(line.range)
            }
            tail.isEmpty() && open != null -> if (width >= open.first) {
                if (containers.removeLast().second) yield(line.range)
            }
            atEnd && '}' !in tail && writingAttributes.containsMatchIn(tail) -> yield(line.range)
        }
    }
}

internal fun String.hasKuanWriting() = writingDelimiters(streaming = false).any()

private fun String.withoutDelimiters(ranges: List<IntRange>): String = if (ranges.isEmpty()) this else buildString {
    var cursor = 0
    for (range in ranges) {
        append(this@withoutDelimiters, cursor, range.first)
        cursor = range.last + 1
    }
    append(this@withoutDelimiters, cursor, this@withoutDelimiters.length)
}

internal fun String.kuanWritingBody() = withoutDelimiters(writingDelimiters(streaming = false).toList())

internal fun UIMessagePart.Text.withoutKuanWritingDelimiters(streaming: Boolean = false): UIMessagePart.Text {
    val ranges = text.writingDelimiters(streaming).toList()
    if (ranges.isEmpty()) return this
    val meta = metadata
    val blocks = meta?.array(KUAN_RICH_BLOCKS) ?: return copy(text = text.withoutDelimiters(ranges))
    // The rich cards are anchored to UTF-16 offsets in the same display text.
    val mapped = blocks.map { value ->
        val block = value as? JsonObject ?: return@map value
        val offset = block.int("offset")?.takeIf { it in 0..text.length } ?: return@map value
        val removed = ranges.sumOf { (offset - it.first).coerceIn(0, it.last - it.first + 1) }
        JsonObject(block + ("offset" to JsonPrimitive(offset - removed)))
    }
    return copy(text = text.withoutDelimiters(ranges), metadata = JsonObject(meta + (KUAN_RICH_BLOCKS to JsonArray(mapped))))
}
