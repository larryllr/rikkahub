package me.rerere.rikkahub.ui.components.richtext

import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MathStepsTest {
    private val sample = """**抛物线参数设点**
\[
A(a^2,2a),\ B(b^2,2b)
\]







**利用 A、B、F 共线**
\[
ab=-1
\]







**利用 A、P、D 共线**
\[
am=-2
\]
同理 \(bn=-2\)"""

    @Test fun rendersOriginalFencedReplyAndKeepsSource() {
        for (language in listOf("plaintext", "text", "")) {
            val fence = "```"
            val code = parseMarkdown("$fence$language\n$sample\n$fence").blocks.single() as MarkdownBlock.CodeBlock
            val steps = requireNotNull(mathSteps(code.language, code.code))
            assertEquals(3, steps.size)
            assertEquals("抛物线参数设点", steps.first().title)
            assertTrue(steps.none { "\n\n\n" in it.body })
            val math = parseMarkdown(steps.last().body).blocks
                .flatMap { (it as MarkdownBlock.Paragraph).content }.filterIsInstance<MarkdownInline.Math>()
            assertEquals(listOf(true, false), math.map { it.display })
            assertEquals(sample, code.code.trimEnd())
        }
    }

    @Test fun protectsCodeAndLiteralExamples() {
        for (language in listOf("kotlin", "python", "md", "markdown", "latex")) assertNull(mathSteps(language, sample))
        for (text in listOf("log\n$sample", "**Heading**\nplain text", "**A**\n\\[x", "$sample\n![a](https://example.com)",
            "$sample\n<iframe>", "$sample\n`code`", "    print('hello')", "\\[a=1\\]")) {
            assertNull(mathSteps(null, text))
        }
    }

    @Test fun dollarDisplayAndCrLf() {
        val steps = mathSteps("TEXT", "### Step\r\n$$\r\nx=1\r\n$$\r\n")
        assertEquals("Step", steps?.single()?.title)
    }
}
