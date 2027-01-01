package me.rerere.rikkahub.data.kuan

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.provider.providers.openai.OpenAIWire
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

internal class KuanProvider(
    private val api: KuanApi,
    private val session: KuanSession,
    private val catalog: KuanCatalog,
    private val assets: KuanAssets,
    private val jobs: KuanJobs,
) : Provider<ProviderSetting.OpenAI> {
    private val wire = OpenAIWire(api.client)
    private val standard = OpenAIProvider(api.client)

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> = providerSetting.models

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val (route, resolved) = catalog.resolve(providerSetting, params.model)
        val epoch = session.state.value.epoch
        val canonical = resolved.models.first { it.id == params.model.id }
        val image = messages.lastOrNull()?.kuanChatImage()
        if (image != null && (image.group != route.groupId ||
                catalog.imageModels(route.scope, route.groupId).none { it.modelId == image.model })) {
            throw KuanProtocolError("The selected image model is no longer available in this group")
        }
        val updated = params.copy(
            model = canonical.copy(tools = canonical.tools.intersect(params.model.tools) - BuiltInTools.ImageGeneration),
            customHeaders = emptyList(),
            customBody = emptyList(),
            reasoningLevel = ReasoningLevel.AUTO,
            tools = if (route.lane == KuanLane.WEB) emptyList() else params.tools,
        )
        val cleanMessages = messages.map { message ->
            message.copy(parts = message.parts.filterNot { it is UIMessagePart.Reasoning || it is UIMessagePart.ServerTool })
        }
        val prepared = assets.attach(route.scope, cleanMessages)
        if (!session.isCurrent(route.scope, epoch)) throw KuanHttpError(401)
        val body = wire.streamingBody(resolved, prepared, updated).toMutableMap()
        val effort = params.providerReasoningEffort?.takeIf { it in canonical.serverReasoningLevels.orEmpty() }
        if (resolved.useResponseApi) {
            val existingReasoning = (body["reasoning"] as? JsonObject)?.minus("effort").orEmpty()
            val reasoning = if (effort == null) existingReasoning else existingReasoning + ("effort" to JsonPrimitive(effort))
            if (reasoning.isEmpty()) body.remove("reasoning") else body["reasoning"] = JsonObject(reasoning)
        } else if (effort == null) body.remove("reasoning_effort") else body["reasoning_effort"] = JsonPrimitive(effort)
        body.remove("include")
        body["store"] = JsonPrimitive(false)
        body["x_kuanapi_chat"] = buildJsonObject {
            put("version", 1)
            put("web_only", route.lane == KuanLane.WEB)
            if (route.lane == KuanLane.WORK) {
                updated.sessionId?.takeIf { it.isNotBlank() }?.let { put("conversation_id", it) }
            }
            if (route.lane == KuanLane.WEB) put("allow_web_downgrade", true)
            if (image != null) {
                put("image_model", image.model)
                put("force_image", true)
            }
        }
        val url = if (resolved.useResponseApi) "/v1/responses" else "/v1/chat/completions"
        if (updated.backgroundTarget?.messageId != null) {
            val protocol = if (resolved.useResponseApi) "responses" else "chat_completions"
            emitAll(jobs.start(route, resolved.apiKey, protocol, updated, JsonObject(body)).metered(route.lane))
        } else {
            val payload = JsonObject(body).toString().toRequestBody(KuanApi.JSON_TYPE)
            catalog.withGroupKey(route.scope, route.groupId, resolved.apiKey) { key ->
                if (!session.isCurrent(route.scope, epoch)) throw KuanProtocolError("Sign-in changed before starting this reply")
                val request = api.request(url, "POST", key, payload, headers = mapOf("Accept" to "text/event-stream"))
                emitAll(directEvents(request, KuanStreamDecoder(wire, resolved.useResponseApi), route.scope, epoch)
                    .metered(route.lane))
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun directEvents(request: Request, decoder: KuanStreamDecoder, scope: String, epoch: Long): Flow<StreamChunk> = callbackFlow {
        val listener = object : EventSourceListener() {
            private var opened = false

            override fun onOpen(eventSource: EventSource, response: Response) {
                opened = true
            }

            override fun onEvent(source: EventSource, id: String?, type: String?, data: String) {
                try {
                    if (!session.isCurrent(scope, epoch)) throw KuanProtocolError("Sign-in changed during this reply")
                    decoder.accept(data, id, type).forEach { chunk -> trySend(chunk) }
                    if (decoder.terminated) close()
                } catch (error: Exception) {
                    close(error)
                }
            }

            override fun onClosed(source: EventSource) {
                try {
                    decoder.closeFrames().forEach { trySend(it) }
                    close()
                } catch (error: Exception) {
                    close(error)
                }
            }

            override fun onFailure(source: EventSource, error: Throwable?, response: Response?) {
                close(response?.takeUnless { opened || it.isSuccessful }?.kuanHttpError()
                    ?: IOException("Kuan API stream connection failed", error))
            }
        }
        val source = EventSources.createFactory(api.client).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }.buffer(Channel.UNLIMITED)

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var handler = StreamChunkHandler(params.model)
        var message = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect { chunk ->
            if (chunk == StreamChunk.ResetAttempt) {
                message = message.copy(parts = emptyList(), annotations = emptyList(), usage = null)
                handler = StreamChunkHandler(params.model)
                finish = null
                return@collect
            }
            message = handler.handle(listOf(message), chunk).single()
            if (chunk is StreamChunk.Finish) finish = chunk
        }
        return TextGenerationResult(
            finish?.responseId.orEmpty(), finish?.model ?: params.model.modelId,
            message.finishReasoning(), finish?.finishReason, message.usage,
        )
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult = standard.generateEmbedding(
        catalog.resolve(providerSetting, params.model).second,
        params.copy(customHeaders = emptyList(), customBody = emptyList()),
    )

    override suspend fun generateImage(providerSetting: ProviderSetting, params: ImageGenerationParams): Flow<ImageGenerationItem> =
        standard.generateImage(
            catalog.resolve(providerSetting as ProviderSetting.OpenAI, params.model).second,
            params.copy(customHeaders = emptyList(), customBody = emptyList()),
        )

    override suspend fun editImage(providerSetting: ProviderSetting, params: ImageEditParams): Flow<ImageGenerationItem> =
        standard.editImage(
            catalog.resolve(providerSetting as ProviderSetting.OpenAI, params.model).second,
            params.copy(customHeaders = emptyList(), customBody = emptyList()),
        )
}

internal class KuanStreamDecoder(wire: OpenAIWire, private val responses: Boolean) {
    private val parser = wire.streamDecoder(responses)
    private val nativeReply = KuanNativeReply()
    private val webStages = KuanWebToolStages()
    private val generatedImages = KuanGeneratedImages()
    var hasFinish = false
        private set
    var terminalFailure: KuanJobFailure? = null
        private set
    var terminated = false
        private set

    fun closeFrames(): List<StreamChunk> = when {
        terminated -> emptyList()
        responses && hasFinish -> accept("[DONE]")
        else -> throw KuanProtocolError("The reply stream closed before completion")
    }

    fun accept(data: String, id: String? = null, type: String? = null): List<StreamChunk> {
        if (terminated) return emptyList()
        if (data == "[DONE]") {
            terminalFailure?.let { throw KuanJobEnded("incomplete", failure = it) }
            if (!hasFinish) throw KuanProtocolError("The response ended without a completion reason")
            terminated = true
            val finalChunks = parser.accept(SseEvent(id = id, event = type, data = data)).chunks
            return generatedImages.finish() + webStages.endUnconfirmed() + nativeReply.finish(finalChunks)
        }
        val row = runCatching { KuanJson.parseToJsonElement(data) as? JsonObject }.getOrNull()
            ?: throw KuanProtocolError("Invalid event in the Kuan API stream")
        val event = row.string("type")
        if (event in setOf("response.failed", "error", "response.cancelled") || row.obj("error") != null || row.string("error") != null) {
            val code = (row.obj("error") ?: row.obj("response")?.obj("error"))?.string("code")
            throw KuanProtocolError("The provider could not complete this reply" +
                (code?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,64}")) }?.let { ": $it" } ?: ""))
        }
        if (event == "response.image_generation_call.in_progress" && row.string("stage") != null) {
            return listOf(StreamChunk.ServerToolStart("kuan-image-progress", "image_generation", metadata = row))
        }
        if (event == "kuan.image_tool.failed") {
            return listOf(StreamChunk.ServerToolEnd("kuan-image-progress", status = ServerToolStatus.FAILED))
        }
        generatedImages.accept(event, row)?.let { return it }
        if (event == "kuan.web_tool.in_progress" || event == "kuan.web_tool.completed") {
            return webStages.accept(event, row)
        }
        if (event == "kuan.web_presentation") return nativeReply.accept(row.string("message_id"), row)
        if (event?.startsWith("kuan.") == true) return emptyList()
        if (responses && event == "response.done") {
            return accept(JsonObject(row + ("type" to JsonPrimitive("response.completed"))).toString(), id, type)
        }
        val responseTerminal = responses && event in setOf("response.completed", "response.incomplete")
        val choice = if (responses) null else row.array("choices")?.firstOrNull() as? JsonObject
        val reason = choice?.string("finish_reason")
        if (reason != null || responseTerminal) hasFinish = true
        if (event == "response.incomplete" || responseTerminal && row.obj("response")?.string("status") in
            setOf("incomplete", "failed", "cancelled")) {
            terminalFailure = classifyKuanJobFailure(row.obj("response")?.obj("incomplete_details")?.string("reason"), null)
                ?: KuanJobFailure.INTERRUPTED
            return emptyList()
        }
        if (reason != null) classifyKuanJobFailure(reason, null)?.let { terminalFailure = it }
        val messageId = row.string("message_id") ?: row.string("item_id").takeIf { responses }
        val updates = nativeReply.accept(messageId, choice?.obj("delta") ?: row)
        // The generic Completions decoder also supports newline-delimited
        // records. OkHttp can deliver a single JSON object split over data lines.
        val wireData = if ('\n' in data || '\r' in data) row.toString() else data
        val chunks = parser.accept(SseEvent(id = id, event = type, data = wireData)).chunks
        val images = if (responseTerminal) generatedImages.terminal(row.obj("response")) else emptyList()
        return images + nativeReply.bindText(messageId, chunks) + updates
    }
}

internal fun Flow<StreamChunk>.metered(lane: KuanLane): Flow<StreamChunk> {
    if (lane != KuanLane.WEB) return this
    // Older webpage servers did not tag estimated usage. This lane has no cache telemetry.
    return flow {
        this@metered.collect { chunk ->
            if (chunk is StreamChunk.Usage) {
                emit(StreamChunk.Usage(chunk.usage.copy(cachedTokens = 0, cacheReported = false, estimated = true)))
            } else emit(chunk)
        }
    }
}

private class KuanNativeReply {
    private var messageId: String? = null
    private var markdown: Pair<String, String>? = null
    private var sources: Pair<String, List<UIMessageAnnotation.UrlCitation>>? = null
    private var cards: Pair<String, List<KuanWebCard>>? = null
    private val revisions = mutableMapOf<String, Long>()
    private val textBindings = mutableMapOf<String, String>()

    fun bindText(id: String?, chunks: List<StreamChunk>): List<StreamChunk> = buildList {
        val incoming = id?.kuanWebMessageId()
        for (chunk in chunks) when (chunk) {
            is StreamChunk.TextStart -> if (incoming == null) add(chunk) else {
                textBindings[chunk.id] = incoming
                add(chunk.copy(id = streamId(chunk.id, incoming)))
            }
            is StreamChunk.TextDelta -> {
                val previous = textBindings[chunk.id]
                val key = incoming ?: previous
                if (key == null) add(chunk) else {
                    if (previous != null && previous != key) add(StreamChunk.TextEnd(streamId(chunk.id, previous)))
                    textBindings[chunk.id] = key
                    if (chunk.text.isNotEmpty()) messageId = key
                    add(chunk.copy(id = streamId(chunk.id, key), metadata = JsonObject(
                        chunk.metadata.orEmpty() + (KUAN_WEB_MESSAGE_ID to JsonPrimitive(key))
                    )))
                }
            }
            is StreamChunk.TextEnd -> {
                val previous = textBindings.remove(chunk.id)
                add(if (previous == null) chunk else chunk.copy(id = streamId(chunk.id, previous)))
            }
            else -> add(chunk)
        }
    }

    private fun streamId(id: String, message: String) = "$id:kuan:$message"

    fun accept(id: String?, delta: JsonObject): List<StreamChunk> {
        delta.obj("kuan_native_markdown")?.let { snapshot ->
            if (snapshot.string("source") != "chatgpt" || snapshot.string("format") != "text/markdown") return@let
            val key = snapshot.replyId() ?: return@let
            if (id != null && id != key) return@let
            val text = snapshot.string("text")?.takeIf { it.length in 1..MAX_PRESENTATION } ?: return@let
            markdown = key to text
        }
        delta.obj("kuan_native_presentation")?.let { snapshot ->
            if (snapshot.string("source") != "chatgpt" || snapshot.int("version") != 1) return@let
            val key = snapshot.replyId() ?: return@let
            if (id != null && id != key) return@let
            if (snapshot.toString().length > MAX_RICH_SNAPSHOT) return emptyList()
            val revision = snapshot.long("revision")
            if (revision != null) {
                if (revision < 0 || revision <= (revisions[key] ?: -1) || key !in revisions && revisions.size >= 8) return emptyList()
                revisions[key] = revision
                if (sources?.first == key) sources = null
                // Old query-tag snapshots can coexist with the revisioned
                // envelope. They never participate in binding DIL slots.
                if (snapshot.array("anchors").isNullOrEmpty()) {
                    cards = key to snapshot.nativeWebCards().filter { it.images.isNotEmpty() }
                } else if (cards?.first == key) cards = null
                return listOf(StreamChunk.TextDelta("kuan-rich:$key", "", buildJsonObject {
                    put(KUAN_WEB_MESSAGE_ID, key)
                    put(KUAN_WEB_PRESENTATION, JsonObject(snapshot.filterKeys {
                        it in setOf("version", "source", "message_id", "revision", "anchors", "components", "references")
                    }))
                }))
            }
            if (key in revisions) return emptyList()
            val components = snapshot.array("components").orEmpty().asSequence().take(96)
                .filterIsInstance<JsonObject>()
                .filter { it.string("kind") in legacyCitationKinds }
            val rows = snapshot.array("references").orEmpty().asSequence().take(128) + components.flatMap {
                sequenceOf(it) + it.array("sources").orEmpty().asSequence().take(32) +
                    it.array("links").orEmpty().asSequence().take(32)
            }
            val references = rows.mapNotNull { readKuanCitation(it, native = true) }.toList().kuanCitations().take(128)
            sources = key to references
            cards = key to snapshot.nativeWebCards()
        }
        return emptyList()
    }

    fun finish(chunks: List<StreamChunk>): List<StreamChunk> = buildList {
        val snapshot = markdown?.takeIf { messageId == null || it.first == messageId }?.second
        if (snapshot != null) {
            // Use a metadata-only event so the regular text stream is never concatenated with a snapshot.
            val id = "kuan-terminal-presentation"
            add(StreamChunk.TextStart(id, buildJsonObject {
                put(KUAN_NATIVE_MARKDOWN, snapshot)
                markdown?.first?.let { put(KUAN_WEB_MESSAGE_ID, it) }
            }))
            add(StreamChunk.TextEnd(id))
        }
        sources?.takeIf { messageId == null || it.first == messageId }?.second?.takeIf { it.isNotEmpty() }?.let {
            add(StreamChunk.Annotations(it))
        }
        cards?.takeIf { messageId == null || it.first == messageId }?.let { (id, results) ->
            addAll(results.toWebCardChunks(id))
        }
        addAll(bindText(null, chunks))
    }

    private fun JsonObject.replyId() = string("message_id")?.kuanWebMessageId()
}

private val legacyCitationKinds = setOf("Cite", "Link", "sources_footnote", "citations", "title_citation", "grouped_webpages",
    "webpage", "webpage_extended", "mcp_source")
