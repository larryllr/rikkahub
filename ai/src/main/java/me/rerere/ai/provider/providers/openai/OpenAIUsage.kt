package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.TokenUsage

// Missing usage and an explicit cold cache are different measurements.
internal fun JsonObject.openAIUsage(responses: Boolean): TokenUsage {
    fun JsonObject.count(key: String) = (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
    val estimated = (get("estimated") as? JsonPrimitive)?.booleanOrNull == true ||
        (get("usage_source") as? JsonPrimitive)?.content == "adapter_estimate"
    val first = if (responses) "input_tokens" else "prompt_tokens"
    val second = if (responses) "prompt_tokens" else "input_tokens"
    val read = (get(first + "_details") as? JsonObject)?.count("cached_tokens")
        ?: (get(second + "_details") as? JsonObject)?.count("cached_tokens")
        ?: count("cached_tokens") ?: count("prompt_cache_hit_tokens")
    val prompt = count(first) ?: count(second) ?: 0
    val output = count(if (responses) "output_tokens" else "completion_tokens")
        ?: count(if (responses) "completion_tokens" else "output_tokens") ?: 0
    return TokenUsage(
        promptTokens = prompt,
        completionTokens = output,
        totalTokens = count("total_tokens") ?: (prompt + output),
        cachedTokens = if (estimated) 0 else read ?: 0,
        cacheReported = read != null && !estimated,
        estimated = estimated,
    )
}
