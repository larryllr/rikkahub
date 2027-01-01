package me.rerere.rikkahub.data.kuan

import android.content.Context
import android.os.SystemClock
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val SOURCE = "kuan:form_source"
private const val GROUPS = "kuan:form_groups"
private const val STABLE_FORMS = "kuan:stable_forms"
private const val HISTORY = "kuan:form_history"
private const val PROJECTED = "kuan:presentation_v2"
private const val LAYOUT_PROJECTED = "kuan:layout_v2"
private const val SOURCES_PROJECTED = "kuan:sources_v2"
private const val INLINE_IMAGES = "kuan:inline_images"
internal const val KUAN_NATIVE_MARKDOWN = "kuan:native_markdown"
internal const val MAX_PRESENTATION = 256 * 1024
private const val MAX_RICH_SOURCE = 1024 * 1024
private val imageMarker = Regex("""<AsyncImage(?:Group)?(?=[\s/>]|$)|(?:\uE200|\\u(?:\{e200\}|e200))image_group""")
private val sourceHeading = Regex(
    """^[ \t]{0,3}(?:#{1,6}[ \t]+)?(?:\*\*|__)?(?:\u6765\u6e90|\u53c2\u8003(?:\u6765\u6e90|\u8d44\u6599|\u94fe\u63a5|\u6587\u732e)|\u5f15\u7528\u6765\u6e90|sources?|references?|citations?)(?=[:\uff1a*_\s]|$)""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)
private val scriptLock = Mutex()
@Volatile private var bundledScript: String? = null

internal class KuanPresentationPreview(private val context: Context) {
    private data class Projection(val source: String, val snapshot: JsonObject?, val visible: UIMessagePart.Text, val at: Long)

    private val projections = mutableMapOf<Int, Projection>()

    suspend fun render(message: UIMessage): UIMessage {
        if (message.role != MessageRole.ASSISTANT) return message
        val snapshots = message.parts.kuanRichSnapshots()
        return message.copy(parts = message.parts.joinSplitKuanPresentation(withImages = false).mapIndexedNotNull { index, part ->
            if (part !is UIMessagePart.Text) return@mapIndexedNotNull part
            if (part.text.isEmpty() && part.metadata?.obj(KUAN_WEB_PRESENTATION) != null) return@mapIndexedNotNull null
            val snapshot = part.metadata?.string(KUAN_WEB_MESSAGE_ID)?.let(snapshots::get)
            val rich = part.text.hasKuanMarkup(streaming = true)
            if (!rich && snapshot == null) return@mapIndexedNotNull part.withoutKuanWritingDelimiters(streaming = true)
            val now = SystemClock.elapsedRealtime()
            val previous = projections[index]?.takeIf { it.snapshot == snapshot && part.text.startsWith(it.source) }
            when {
                previous?.source == part.text -> previous.visible
                previous != null && now - previous.at < 200 -> previous.visible
                else -> {
                    val parsed = projectKuanPresentation(context, part.text, streaming = true, plain = !rich, presentation = snapshot)
                    val visible = part.copy(text = parsed?.string("text") ?: fallbackKuanProse(part.text),
                        metadata = part.withRichBlocks(parsed)).withoutKuanWritingDelimiters(streaming = true)
                    projections[index] = Projection(part.text, snapshot, visible, now)
                    visible
                }
            }
        })
    }
}

private fun String.hasKuanMarkup(streaming: Boolean = false) =
    (kuanPresentationTag.containsMatchIn(this) ||
        kuanPresentationControl.containsMatchIn(this) || streaming && kuanPresentationPartialTag.containsMatchIn(this))

private fun String.hasVisibleKuanToken(pattern: Regex): Boolean {
    var tag = pattern.find(this) ?: return false
    for (code in kuanPresentationCode.findAll(this)) {
        if (tag.range.first < code.range.first) return true
        if (tag.range.first <= code.range.last) tag = pattern.find(this, code.range.last + 1) ?: return false
    }
    return true
}

private fun String.hasVisibleKuanTag() = hasVisibleKuanToken(kuanPresentationTag)

private fun UIMessagePart.Text.needsProjection(): Boolean {
    if (text.hasKuanWriting()) return true
    val meta = metadata
    if (meta?.flag(PROJECTED) == true) {
        return legacyFormSource() != null || text.hasVisibleKuanToken(kuanPresentationControl) ||
            (meta.flag(LAYOUT_PROJECTED) != true && text.hasVisibleKuanTag()) ||
            (meta.flag(SOURCES_PROJECTED) != true && sequenceOf(text, meta.string(HISTORY)).any {
                it != null && it.length <= MAX_PRESENTATION && sourceHeading.containsMatchIn(it)
            })
    }
    return kuanFormSource() != null || nativeMarkdown() != null || meta?.obj(KUAN_WEB_PRESENTATION) != null || text.hasKuanMarkup() ||
        text.length <= MAX_PRESENTATION && sourceHeading.containsMatchIn(text)
}

internal fun UIMessage.needsKuanPresentation() =
    role == MessageRole.ASSISTANT && (
        parts.any { it is UIMessagePart.Text && it.needsProjection() } ||
            parts.joinSplitKuanPresentation(withImages = false) !== parts
        )

internal suspend fun finishKuanPresentation(context: Context, message: UIMessage): UIMessage {
    if (!message.needsKuanPresentation()) return message
    val citations = message.annotations.toMutableList()
    val images = JsonArray(message.parts.filterIsInstance<UIMessagePart.ServerTool>().flatMap { it.webCards() }
        .mapNotNull { card ->
            val query = card.query ?: return@mapNotNull null
            val first = card.images.firstOrNull() ?: return@mapNotNull null
            JsonObject(mapOf("query" to JsonPrimitive(query), "url" to JsonPrimitive(first.url)))
        }.distinct().take(16))
    val parts = message.parts.joinSplitKuanPresentation(withImages = images.isNotEmpty())
    val presentations = parts.kuanRichSnapshots()
    val textIndices = parts.indices.filter { parts[it] is UIMessagePart.Text }
    val snapshotIndex = textIndices.lastOrNull { index -> (parts[index] as UIMessagePart.Text).nativeMarkdown() != null }
    val regular = textIndices.filter { index -> (parts[index] as UIMessagePart.Text).text.isNotBlank() }
    val snapshot = snapshotIndex?.let { (parts[it] as UIMessagePart.Text).nativeMarkdown() }
    // A metadata-only terminal frame can arrive after the original text part closed.
    // Replace a single text part, never append a second copy of the answer.
    val target = when (regular.size) {
        0 -> snapshotIndex
        1 -> regular.single()
        else -> null
    }
    val projectedParts = parts.mapIndexedNotNull { index, part ->
        if (part !is UIMessagePart.Text) return@mapIndexedNotNull part
        val presentation = part.metadata?.string(KUAN_WEB_MESSAGE_ID)?.let(presentations::get)
        if (!part.needsProjection() && (index != target || snapshot == null) && presentation == null) {
            return@mapIndexedNotNull part
        }
        if (part.text.isEmpty() && part.metadata?.obj(KUAN_WEB_PRESENTATION) != null && part.nativeMarkdown() == null) {
            return@mapIndexedNotNull null
        }
        if (index == snapshotIndex && index != target && part.text.isEmpty()) return@mapIndexedNotNull null
        // Reproject stored display text without rebuilding existing interactions or image anchors.
        val previouslyProjected = part.metadata?.flag(PROJECTED) == true
        val raw = if (previouslyProjected) part.text else part.kuanFormSource() ?: part.text
        val native = snapshot.takeIf { index == target }
        var source = if (native != null && raw.length <= MAX_PRESENTATION && !raw.hasKuanMarkup() && !raw.hasKuanWriting() &&
            !(native.length < raw.length && raw.startsWith(native))) native else raw
        val rich = source.hasKuanMarkup()
        var display = if (rich || presentation != null || sourceHeading.containsMatchIn(source)) {
            projectKuanPresentation(context, source, plain = !rich, images = images, presentation = presentation)
        } else null
        if (source == native && source != raw && display != null) {
            val flattened = display.string("history")?.whitespaceNormalized()
            if (!flattened.isNullOrEmpty() && raw.whitespaceNormalized().let { original ->
                    original.length > flattened.length && original.startsWith(flattened)
                }) {
                // Media markup can make a shorter terminal snapshot longer than the complete streamed answer.
                source = raw
                display = if (sourceHeading.containsMatchIn(raw)) projectKuanPresentation(context, raw, plain = true) else null
            }
        }
        val text = display?.string("text") ?: if (rich) fallbackKuanProse(source) else source
        val groups = display?.array("groups").orEmpty()
        val storedHistory = part.metadata?.string(HISTORY)
        val history = (storedHistory?.takeUnless { it.hasVisibleKuanToken(kuanPresentationControl) }
            ?: display?.string("history"))?.kuanWritingBody()
        citations += display?.array("links").orEmpty().mapNotNull { readKuanCitation(it) }
        // A snapshot can omit the stream's source appendix. Old replies can retain it only in history.
        val alternateSources = listOfNotNull(raw, native, storedHistory).distinct().filter {
            it != source && it.length <= MAX_PRESENTATION && sourceHeading.containsMatchIn(it)
        }
        for (alternate in alternateSources) {
            citations += projectKuanPresentation(context, alternate, plain = true)
                ?.array("links").orEmpty().mapNotNull { readKuanCitation(it) }
        }
        val metadata = part.metadata.orEmpty().toMutableMap()
        metadata.remove(KUAN_NATIVE_MARKDOWN)
        metadata.remove(KUAN_WEB_PRESENTATION)
        metadata.remove(KUAN_WEB_MESSAGE_ID)
        metadata.remove(HISTORY)
        metadata[PROJECTED] = JsonPrimitive(true)
        metadata[LAYOUT_PROJECTED] = JsonPrimitive(true)
        metadata[SOURCES_PROJECTED] = JsonPrimitive(true)
        display?.array("inlineImages")?.takeIf { it.isNotEmpty() }?.let { inserted ->
            metadata[INLINE_IMAGES] = JsonArray((part.metadata?.array(INLINE_IMAGES).orEmpty() + inserted).distinct().take(16))
        }
        display?.array("blocks")?.takeIf { it.isNotEmpty() }?.let { metadata[KUAN_RICH_BLOCKS] = it }
        if (!previouslyProjected) {
            metadata.remove(SOURCE)
            metadata.remove(GROUPS)
            metadata.remove(STABLE_FORMS)
        }
        if (groups.isNotEmpty() && metadata[SOURCE] == null) {
            metadata[SOURCE] = JsonPrimitive(source)
            metadata[GROUPS] = JsonArray(groups)
            metadata[STABLE_FORMS] = JsonPrimitive(true)
        } else if (previouslyProjected) {
            val stored = part.legacyFormSource()?.let { projectKuanFormGroups(context, it) }
            if (!stored.isNullOrEmpty()) {
                metadata[GROUPS] = stored
                metadata[STABLE_FORMS] = JsonPrimitive(true)
            }
        }
        if (history != null && history != text) metadata[HISTORY] = JsonPrimitive(history)
        part.copy(text = text, metadata = JsonObject(metadata)).withoutKuanWritingDelimiters()
    }
    return message.copy(parts = projectedParts, annotations = citations.kuanCitations())
}

private val projectionWhitespace = Regex("\\s+")
private fun String.whitespaceNormalized() = trim().replace(projectionWhitespace, " ")

private fun UIMessagePart.Text.withRichBlocks(projection: JsonObject?): JsonObject? {
    val blocks = projection?.array("blocks")?.takeIf { it.isNotEmpty() } ?: return metadata
    return JsonObject(metadata.orEmpty() + (KUAN_RICH_BLOCKS to blocks))
}

// Search/reasoning frames can split one streamed Markdown document in the middle of a tag.
private fun List<UIMessagePart>.joinSplitKuanPresentation(withImages: Boolean): List<UIMessagePart> {
    if (any { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning &&
            it !is UIMessagePart.ServerTool && it !is UIMessagePart.Notice }) return this
    val text = filterIsInstance<UIMessagePart.Text>().filter { it.text.isNotEmpty() }
    if (text.size < 2 || text.any { part -> part.metadata.orEmpty().keys.any { it != KUAN_WEB_MESSAGE_ID } } ||
        text.map { it.metadata?.string(KUAN_WEB_MESSAGE_ID) }.distinct().size > 1) return this
    val joined = text.joinToString("") { it.text }
    val hasImageAnchor = imageMarker.containsMatchIn(joined) || withImages && any {
        it is UIMessagePart.Text && it.nativeMarkdown()?.let(imageMarker::containsMatchIn) == true
    }
    // Transport frames are not paragraphs. A single bound web reply must be
    // parsed as one Markdown document even when it contains no custom tags.
    if (text.first().metadata?.string(KUAN_WEB_MESSAGE_ID) == null &&
        !hasImageAnchor && !joined.hasVisibleKuanTag() && !joined.hasVisibleKuanToken(kuanPresentationControl) &&
        !joined.hasKuanWriting() && !sourceHeading.containsMatchIn(joined)) return this
    var replaced = false
    return mapNotNull { part ->
        if (part !is UIMessagePart.Text || part.text.isEmpty()) part
        else if (replaced) null
        else part.copy(text = joined).also { replaced = true }
    }
}

private fun UIMessagePart.Text.nativeMarkdown() = metadata?.string(KUAN_NATIVE_MARKDOWN)?.takeIf { it.length in 1..MAX_PRESENTATION }

// A failed projection or a very large reply must not expose raw wire packets.
private val fallbackPacket = Regex(
    """\uE000DIL\d{0,9}(?:\uE001|(?=\r?$))|\uE200[a-z_][\w.-]{0,63}\uE202(?:[\w.-]{1,128}(?:\uE202[\w.-]{1,128}){0,31}(?:\uE201|(?=\s|$))|[^\r\n\uE000\uE200\uE201]{0,8192}\uE201)?|\uE200[a-z_][\w.-]{0,63}(?:\uE201|(?=\r?$))|[\uE000-\uF8FF]""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)
private val fallbackEscapes = Regex("""(?<!\\)\\u(?:\{(0{0,2}e(?:00[01]|20[0-9a-f]))\}|(e(?:00[01]|20[0-9a-f])))""", RegexOption.IGNORE_CASE)
private val fallbackTag = Regex(
    kuanPresentationTag.pattern + """(?:(?!&lt;)[^<>\r\n]){0,1024}?(?:>|&gt;)""",
    RegexOption.IGNORE_CASE,
)

private val fallbackSvelte = Regex(
    """^[ \t]*(?:提交答案|确认答案|查看结果|提交)[ \t]*\r?\n+(?=[ \t]*\{#if\b)|\{[#:@/][a-zA-Z][^}\r\n]{0,256}\}""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)

private fun fallbackKuanProse(source: String): String = buildString {
    var cursor = 0
    fun appendProse(prose: String) {
        val normalized = fallbackEscapes.replace(prose) { it.groupValues.drop(1).first(String::isNotEmpty).toInt(16).toChar().toString() }
        append(fallbackSvelte.replace(fallbackTag.replace(fallbackPacket.replace(normalized, ""), ""), ""))
    }
    for (code in kuanPresentationCode.findAll(source)) {
        appendProse(source.substring(cursor, code.range.first))
        append(code.value)
        cursor = code.range.last + 1
    }
    appendProse(source.substring(cursor))
}

internal fun UIMessagePart.Text.kuanFormSource() = metadata?.string(SOURCE)
private fun UIMessagePart.Text.legacyFormSource() = kuanFormSource()?.takeUnless { metadata?.flag(STABLE_FORMS) == true }
internal fun UIMessagePart.Text.kuanFormGroups() = metadata?.array(GROUPS).orEmpty().mapNotNull { it as? JsonObject }
internal fun UIMessagePart.Text.inlineKuanWebImages(): List<String> =
    metadata?.array(INLINE_IMAGES).orEmpty().asSequence().take(16)
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toList()

internal fun readKuanCitation(value: JsonElement, native: Boolean = false): UIMessageAnnotation.UrlCitation? {
    val row = value as? JsonObject ?: return null
    val raw = row.string("url")
    val url = (if (native) publicKuanPresentationUrl(raw)?.toHttpUrlOrNull() else kuanPresentationUrl(raw)) ?: return null
    val title = (row.string("title")?.takeUnless { it.isBlank() } ?: row.string("label")).citationTitle(url.host)
    return UIMessageAnnotation.UrlCitation(title = title, url = url.toString())
}

private fun String?.citationTitle(host: String) = orEmpty().filterNot(Char::isISOControl).trim().take(500)
    .takeIf { title -> title.any { !it.isWhitespace() && Character.getType(it) != Character.FORMAT.toInt() } } ?: host

internal fun Iterable<UIMessageAnnotation>.kuanCitations(): List<UIMessageAnnotation.UrlCitation> {
    val links = linkedMapOf<String, UIMessageAnnotation.UrlCitation>()
    for (citation in filterIsInstance<UIMessageAnnotation.UrlCitation>()) {
        val url = kuanPresentationUrl(citation.url) ?: continue
        val target = url.toString()
        val title = citation.title.citationTitle(url.host)
        if (links[target]?.title.let { it == null || it == url.host }) {
            links[target] = citation.copy(title = title, url = target)
        }
    }
    return links.values.toList()
}

private fun kuanPresentationUrl(raw: String?) =
    raw?.takeIf { it.length in 1..8192 && it.none { ch -> ch.isISOControl() || ch == '\\' } }
        ?.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }

internal fun publicKuanPresentationUrl(raw: String?): String? {
    val url = kuanPresentationUrl(raw) ?: return null
    if (!url.isHttps || url.port != 443 || '.' !in url.host || url.host.substringAfterLast('.').none(Char::isLetter) ||
            url.host.substringAfterLast('.') in setOf("local", "internal", "localhost") ||
            url.queryParameterNames.any { it.lowercase().let { name ->
                name in setOf("token", "access_token", "authorization", "signature", "sig", "key", "api_key") ||
                    name.startsWith("x-amz-") || name.startsWith("x-goog-")
            } }
    ) return null
    return url.toString()
}

internal fun UIMessage.withKuanQuestionHistory(): UIMessage {
    if (role != MessageRole.ASSISTANT) return this
    return copy(parts = parts.map { part ->
        val original = (part as? UIMessagePart.Text)?.metadata?.string(HISTORY)
        if (original == null) part else part.copy(text = original)
    })
}

internal suspend fun projectKuanPresentation(
    context: Context,
    source: String,
    selections: JsonObject = JsonObject(emptyMap()),
    streaming: Boolean = false,
    plain: Boolean = false,
    images: JsonArray = JsonArray(emptyList()),
    presentation: JsonObject? = null,
): JsonObject? = evaluateKuanPresentation(context, source) {
    "KuanPresentation.project($it, $selections, $streaming, $plain, $images, $presentation)"
} as? JsonObject

internal suspend fun projectKuanFormGroups(
    context: Context,
    source: String,
    selections: JsonObject = JsonObject(emptyMap()),
): JsonArray? = evaluateKuanPresentation(context, source) {
    "KuanPresentation.projectForms($it, $selections)"
} as? JsonArray

private suspend fun evaluateKuanPresentation(
    context: Context,
    source: String,
    expression: (JsonPrimitive) -> String,
): JsonElement? = withContext(Dispatchers.Default) {
    if (source.length > MAX_RICH_SOURCE) return@withContext null
    try {
        val script = bundledScript ?: scriptLock.withLock {
            bundledScript ?: withContext(Dispatchers.IO) {
                context.assets.open("kuan-presentation.js").bufferedReader().use { it.readText() }
            }.also { bundledScript = it }
        }
        quickJs(Dispatchers.Default) {
            memoryLimit = if (source.length > MAX_PRESENTATION) 64L * 1024 * 1024 else 32L * 1024 * 1024
            maxStackSize = 256L * 1024
            // Budget trusted engine startup separately from parsing model-supplied data.
            evaluationTimeoutMillis = 2_000L
            evaluate<Unit>(script)
            evaluationTimeoutMillis = 400L
            val result = evaluate<String>("JSON.stringify(${expression(JsonPrimitive(source))})")
            if (result.length <= MAX_RICH_SOURCE * 3) KuanJson.parseToJsonElement(result) else null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
