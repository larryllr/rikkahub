package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class KuanWebContextTest {
    @Test
    fun longFollowUpReceivesExactEarlierSettingsAndCorrectionsInsteadOfLegacySummary() {
        val premise = UIMessage.user("Atlas launch is 2084-09-11. The second inspection is exactly 18 days later.")
        val attachment = UIMessagePart.Document("file:///owned/plan.txt", "plan.txt", "text/plain")
        val history = listOf(premise.copy(parts = premise.parts + attachment)) + (1..180).flatMap { index ->
            listOf(UIMessage.user("Detail $index"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Noted $index"))))
        }
        val summary = UIMessage.user("We discussed a launch.").copy(isContextCheckpoint = true)
        val correction = UIMessage.user("Use 21 days for the second inspection, superseding 18.")
        val latest = UIMessage.user("In that setting, when would it be?")
        val original = history + listOf(summary, correction, latest)

        val projected = original.kuanWebContext(0)
        assertEquals(history + listOf(correction, latest), projected)
        assertEquals(attachment, projected.first().parts.last())
        assertSame(latest, projected.last())
        assertTrue(summary in original)
        assertTrue(original.limitContext(0).none { it.id == premise.id })
    }

    @Test
    fun manualBoundaryAndSummaryOnlyImportStayAvailable() {
        val first = MessageNode.of(UIMessage.user("Original before manual boundary"))
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(first))
        val withManual = checkNotNull(conversation.insertContextCheckpoint(first.id, "User-selected summary", manual = true))
        val manual = withManual.currentMessages.last()
        val auto = UIMessage.user("Later automatic summary").copy(isContextCheckpoint = true)
        val recent = UIMessage.user("Original after manual boundary")
        val latest = UIMessage.user("Continue the setting")
        assertEquals(listOf(manual, recent, latest), (withManual.currentMessages + listOf(recent, auto, latest)).kuanWebContext(0))
        assertEquals(listOf(auto, latest), listOf(auto, latest).kuanWebContext(0))
        assertEquals(listOf(auto, latest), listOf(first.currentMessage, auto, latest).kuanWebContext(1))
    }

    @Test
    fun deviceClockIsOptionalMetadataNotAConversationTurn() {
        val latest = UIMessage.user("When under the established schedule?").copy(createdAt = LocalDateTime(2026, 12, 10, 12, 15))
        val summary = UIMessage.user("Prior plan").copy(isContextCheckpoint = true, createdAt = LocalDateTime(2025, 1, 1, 0, 0))
        val attachmentMarker = UIMessage.user("Internal notice").copy(isSynthetic = true, createdAt = LocalDateTime(2027, 1, 1, 0, 0))
        val history = listOf(summary, latest, attachmentMarker)
        val normal = kuanWebContextInstructions(history, includeDeviceTime = false)
        val withClock = kuanWebContextInstructions(history, includeDeviceTime = true)
        assertFalse("2026" in normal)
        assertTrue("2026-12-10T12:15" in withClock)
        assertFalse("2025" in withClock || "2027" in withClock)
        assertTrue("real-world date does not replace it" in normal)
        assertEquals("When under the established schedule?", history[1].toText())
    }
}
