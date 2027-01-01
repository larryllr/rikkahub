package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationTitleTest {
    private val conversation = Conversation.ofId(Uuid.random())

    @Test
    fun `first nonempty sentence becomes the provisional title`() {
        val titled = conversation.withInitialTitle(
            listOf(UIMessagePart.Text("  \nHelp me sort these files. Keep the latest version.\nNext step.")),
        ) { "" }

        assertEquals("Help me sort these files.", titled.title)
        assertTrue(titled.provisionalTitle)

        val firstSentence = "\u6574\u7406\u9879\u76ee\u3002"
        assertEquals(firstSentence, conversation.withInitialTitle(
            listOf(UIMessagePart.Text(firstSentence + "\u4fdd\u7559\u6b63\u5f0f\u7248\u3002")),
        ) { "" }.title)
    }

    @Test
    fun `long titles do not split surrogate pairs`() {
        val glyph = "\uD83D\uDE00"
        val titled = conversation.withInitialTitle(listOf(UIMessagePart.Text(glyph.repeat(80)))) { "" }

        assertEquals(glyph.repeat(47) + "\u2026", titled.title)
    }

    @Test
    fun `attachment titles use a file name or label rather than a path`() {
        val document = UIMessagePart.Document("file:///private/upload", "C:\\private\\report.v2.pdf")
        val image = UIMessagePart.Image("file:///private/photo.png")
        assertEquals("report.v2.pdf", conversation.withInitialTitle(listOf(document)) { "File" }.title)
        assertEquals("Image", conversation.withInitialTitle(listOf(image)) { "Image" }.title)
        assertEquals("Describe this", conversation.withInitialTitle(
            listOf(image, UIMessagePart.Text("Describe this")),
        ) { error("The caption takes precedence") }.title)
    }

    @Test
    fun `blank input never creates a title and follow-up messages do not rename a chat`() {
        assertSame(conversation, conversation.withInitialTitle(listOf(UIMessagePart.Text(" \n\t "))) { "" })
        val titled = conversation.withInitialTitle(listOf(UIMessagePart.Text("First prompt"))) { "" }
        assertSame(titled, titled.withInitialTitle(listOf(UIMessagePart.Text("Second prompt"))) { "" })
    }

    @Test
    fun `only usable generated titles replace the unchanged initial title`() {
        val titled = conversation.withInitialTitle(listOf(UIMessagePart.Text("First prompt"))) { "" }
        assertNull(titled.withGeneratedTitleIfUnchanged(titled, "  "))
        val updated = titled.copy(isPinned = true).withGeneratedTitleIfUnchanged(titled, "Generated title")!!
        assertEquals("Generated title", updated.title)
        assertFalse(updated.provisionalTitle)
        assertTrue(updated.isPinned)
    }
}
