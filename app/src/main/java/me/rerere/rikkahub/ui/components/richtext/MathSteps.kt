package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkahub.R

internal data class MathStep(val title: String, val body: String)

private val stepTitle = Regex("""^(?:\*\*(.+?)\*\*|__(.+?)__|#{1,6}\s+(.+))$""")
private val blankLines = Regex("""\n(?:[ \t]*\n)+""")

// Only re-interpret a sequence of labelled equations. Never enable media or links from quoted code.
internal fun mathSteps(language: String?, source: String): List<MathStep>? {
    if (language.orEmpty().lowercase() !in setOf("", "text", "plaintext", "txt") ||
        source.length > 32_768 || ("\\[" !in source && "$$" !in source) ||
        ('<' in source && '>' in source) || '`' in source
    ) return null
    val steps = mutableListOf<MathStep>()
    var title = ""
    val body = StringBuilder()
    fun finish(): Boolean {
        val content = body.toString().trim().replace(blankLines, "\n\n")
        if (content.isEmpty() || title.isEmpty() || steps.size >= 64) return false
        var equation = false
        for (block in parseMarkdown(content).blocks) {
            if (block !is MarkdownBlock.Paragraph) return false
            for (node in block.content) {
                when (node) {
                    is MarkdownInline.Math -> if (node.display && node.formula.isNotBlank()) equation = true
                    is MarkdownInline.Text -> Unit
                    else -> return false
                }
            }
        }
        if (!equation) return false
        steps.add(MathStep(title, content))
        body.clear()
        return true
    }
    for (line in source.lineSequence()) {
        val trimmed = line.trim()
        val match = stepTitle.matchEntire(trimmed)
        if (match != null) {
            if (title.isNotEmpty() && !finish()) return null
            title = match.groupValues.drop(1).first { it.isNotEmpty() }.trim()
            if (title.length !in 1..96 || title.contains("**") || title.contains("](")) return null
        } else {
            if (title.isEmpty() && trimmed.isNotEmpty()) return null
            body.appendLine(line)
        }
    }
    return if (finish()) steps else null
}

@Composable
internal fun SourceBlock(block: MarkdownBlock.CodeBlock) {
    HighlightCodeBlock(
        code = block.code,
        language = block.language ?: "plaintext",
        modifier = Modifier.fillMaxWidth(),
        completeCodeBlock = block.closed,
    )
}

@Composable
internal fun MathSteps(steps: List<MathStep>, block: MarkdownBlock.CodeBlock) {
    var source by remember(block.code) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val toggle = @Composable {
        IconButton(onClick = { source = !source }) {
            Icon(
                if (source) HugeIcons.View else HugeIcons.Code,
                stringResource(if (source) R.string.kuan_math_preview else R.string.kuan_math_source),
                modifier = Modifier.size(18.dp),
                tint = colors.onSurfaceVariant,
            )
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (source) {
            Box(Modifier.align(Alignment.End)) { toggle() }
            SourceBlock(block)
        } else steps.forEachIndexed { index, step ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (steps.size > 1) {
                        Box(
                            Modifier.size(26.dp).background(colors.secondaryContainer, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text((index + 1).toString(), style = MaterialTheme.typography.labelLarge,
                                color = colors.onSecondaryContainer)
                        }
                    }
                    Text(step.title, Modifier.weight(1f), style = LocalTextStyle.current, fontWeight = FontWeight.SemiBold)
                    if (index == 0 && block.closed) toggle()
                }
                MarkdownBlock(content = step.body, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
            }
        }
    }
}
