package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderCategoryTest {
    @Test
    fun `every built-in and recommended provider has a category`() {
        val missing = (DEFAULT_PROVIDERS + RECOMMENDED_PROVIDERS)
            .filter { it.category == ProviderCategory.CUSTOM }
            .map { it.name }

        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun `removed sean ai provider is absent from defaults and purged on normalize`() {
        val removedId = Uuid.parse("d8a0f36a-4b57-4d6d-9952-cf63bd2fc4e7")
        assertTrue((DEFAULT_PROVIDERS + RECOMMENDED_PROVIDERS).none { it.id == removedId || it.name.contains("Sean", ignoreCase = true) })

        val normalized = Settings(
            providers = listOf(ProviderSetting.OpenAI(id = removedId, name = "Sean AI")),
        ).normalized()
        assertTrue(normalized.providers.none { it.id == removedId })
    }

    @Test
    fun `user added provider is custom even when named like a built-in one`() {
        assertEquals(ProviderCategory.CUSTOM, ProviderSetting.OpenAI(name = "OpenAI").category)
    }
}
