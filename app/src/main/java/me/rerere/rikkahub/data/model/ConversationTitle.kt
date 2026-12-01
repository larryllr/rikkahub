package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart
import java.text.BreakIterator
import java.util.Locale

private const val MAX_TITLE_CODE_POINTS = 48

internal fun Conversation.withInitialTitle(
    parts: List<UIMessagePart>,
    attachmentTitle: () -> String,
): Conversation {
    if (title.isNotBlank()) return this
    val initialTitle = parts.filterIsInstance<UIMessagePart.Text>()
        .firstNotNullOfOrNull { it.text.firstSentence() }
        ?: parts.filterIsInstance<UIMessagePart.Document>().firstNotNullOfOrNull { document ->
            document.fileName.substringAfterLast('/').substringAfterLast('\\').firstTitleLine()
        }
        ?: attachmentTitle().firstTitleLine()
        ?: return this
    return copy(title = initialTitle.limitTitleLength(), provisionalTitle = true)
}

internal fun Conversation.withGeneratedTitleIfUnchanged(start: Conversation, generatedTitle: String): Conversation? {
    if (generatedTitle.isBlank() || title != start.title || provisionalTitle != start.provisionalTitle) return null
    return copy(title = generatedTitle, provisionalTitle = false)
}

private fun String.firstTitleLine(): String? =
    lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }

private fun String.firstSentence(): String? {
    val line = firstTitleLine() ?: return null
    val sentences = BreakIterator.getSentenceInstance(Locale.ROOT)
    sentences.setText(line)
    val end = sentences.next()
    return if (end == BreakIterator.DONE) line else line.substring(0, end).trimEnd()
}

private fun String.limitTitleLength(): String =
    if (codePointCount(0, length) <= MAX_TITLE_CODE_POINTS) this
    else substring(0, offsetByCodePoints(0, MAX_TITLE_CODE_POINTS - 1)).trimEnd() + "\u2026"
