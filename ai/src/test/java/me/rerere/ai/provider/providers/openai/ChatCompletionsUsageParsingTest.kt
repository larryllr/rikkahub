package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.core.sum
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for ChatCompletionsAPI token usage parsing.
 */
class ChatCompletionsUsageParsingTest {

    private lateinit var api: ChatCompletionsAPI

    @Before
    fun setUp() {
        api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    }

    // Helper to invoke private parseTokenUsage via reflection
    private fun parseTokenUsage(usage: JsonObject): TokenUsage? {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "parseTokenUsage",
            JsonObject::class.java
        )
        method.isAccessible = true
        return method.invoke(api, usage) as TokenUsage?
    }

    @Test
    fun estimatesAndCacheMissesAreNotInterchangeable() {
        fun reading(payload: String) = Json.parseToJsonElement(payload).jsonObject.openAIUsage(responses = true)
        val hit = reading("""{"input_tokens":2000,"input_tokens_details":{"cached_tokens":1500}}""")
        val miss = reading("""{"input_tokens":2048,"prompt_tokens_details":{"cached_tokens":0}}""")
        val unknown = reading("""{"input_tokens":2000}""")
        val estimate = reading("""{"usage_source":"adapter_estimate","prompt_tokens":1400,"cached_tokens":20}""")
        assertEquals(1500, hit.cachedTokens)
        assertEquals(true, hit.cacheReported)
        assertEquals(true, miss.cacheReported)
        assertEquals(false, unknown.cacheReported)
        assertEquals(0, hit.merge(miss).cachedTokens)
        assertEquals(1500, hit.merge(unknown).cachedTokens)
        assertEquals(false, hit.sum(unknown)?.cacheReported)
        assertEquals(false, estimate.cacheReported)
        assertEquals(0, estimate.cachedTokens)
        assertEquals(true, estimate.estimated)
    }

    // #1576: cached tokens 按 provider 方言兜底解析
    @Test
    fun `cached tokens fall back across provider dialects`() {
        fun usage(jsonStr: String) = parseTokenUsage(Json.parseToJsonElement(jsonStr).jsonObject)

        // OpenAI 官方嵌套格式
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12}}""")?.cachedTokens
        )
        // Moonshot 顶层 cached_tokens
        assertEquals(
            7,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"cached_tokens":7}""")?.cachedTokens
        )
        // DeepSeek 顶层 prompt_cache_hit_tokens
        assertEquals(
            5,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_cache_hit_tokens":5,"prompt_cache_miss_tokens":3}""")?.cachedTokens
        )
        // 嵌套字段优先于顶层兜底
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12},"cached_tokens":7}""")?.cachedTokens
        )
        // 都没有时为 0
        assertEquals(
            0,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}""")?.cachedTokens
        )
    }
}
