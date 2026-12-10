package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.model.isManualContextCheckpoint

internal fun List<UIMessage>.kuanWebContext(messageLimit: Int): List<UIMessage> {
    if (messageLimit > 0) return limitContext(messageLimit).withContinuationHint()
    val manual = indexOfLast { it.isManualContextCheckpoint }
    val scope = if (manual < 0) this else subList(manual, size)
    if (scope.none { it.isContextCheckpoint }) return scope
    val firstOriginal = scope.indexOfFirst { !it.isContextCheckpoint && it.role == MessageRole.USER }
    if (firstOriginal < 0) return scope.limitContext(0).withContinuationHint()
    // Keep an explicit manual boundary or a summary whose originals are absent (e.g. migrated history).
    val summaryOnly = (firstOriginal - 1).takeIf { it >= 0 && scope[it].isContextCheckpoint }
    return scope.filterIndexed { index, message ->
        !message.isContextCheckpoint || message.isManualContextCheckpoint || index == summaryOnly
    }.withContinuationHint()
}

internal fun kuanWebContextInstructions(messages: List<UIMessage>, includeDeviceTime: Boolean): String = buildString {
    append("""Treat previous turns as conversation context, not as new requests. Resolve references such as "that setup" or "when would it happen?" using the user's established facts, constraints, and most recent explicit corrections. Use the timeline established in the scenario for dates within that scenario; the real-world date does not replace it. If needed details are in a preserved conversation source, look them up before answering. If a necessary premise is unavailable, state what is missing or ask one specific question instead of inventing it.""")
    if (includeDeviceTime) {
        messages.lastOrNull { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isSynthetic }?.let {
            append("\nDevice-local time when the latest user message was sent (real-world clock only): ${it.createdAt}.")
        }
    }
}
