package me.rerere.rikkahub.data.kuan

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.OpenAIWire
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import okhttp3.Dispatcher
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

private const val JOB_PATH = "$KUAN_API/kuan/chat-jobs"
private const val DELIVERY_CARD = "kuan.background"
private val terminalStatus = setOf("completed", "failed", "cancelled", "interrupted")
private val jobStatuses = terminalStatus + setOf("queued", "running")
private const val JOB_SNAPSHOT_LIMIT = 120L * 1024 * 1024

internal enum class KuanJobFailure {
    ACCESS_DENIED, NO_ACCOUNT, OVERLOADED, INPUT_TOO_LARGE, OUTPUT_LIMIT, INTERRUPTED,
    IMAGE_DENIED, IMAGE_EMPTY, IMAGE_UPLOAD, IMAGE_QUOTA
}

internal fun classifyKuanJobFailure(code: String?, description: String?): KuanJobFailure? {
    val message = description.orEmpty().take(1000).lowercase()
    return when {
        code in setOf("web_image_security_rejection", "web_image_unclassified_forbidden", "image_policy_denied") ||
            "upstream denied image generation" in message -> KuanJobFailure.IMAGE_DENIED
        code == "web_image_no_result" || "completed without an image" in message -> KuanJobFailure.IMAGE_EMPTY
        code == "web_image_reference_upload" || "reference upload failed" in message -> KuanJobFailure.IMAGE_UPLOAD
        code == "web_image_quota" -> KuanJobFailure.IMAGE_QUOTA
        code in setOf("length", "max_tokens", "max_output_tokens") || "未能完整生成回复：length" in message ->
            KuanJobFailure.OUTPUT_LIMIT
        code == "content_filter" || "未能完整生成回复：content_filter" in message -> KuanJobFailure.ACCESS_DENIED
        code in setOf("upstream_stream_break", "KUAN_STREAM_INCOMPLETE", "upstream_stream_closed", "chat_progress_timeout") ->
            KuanJobFailure.INTERRUPTED
        code in setOf("context_length_exceeded", "413") || "input size" in message || "context length" in message ->
            KuanJobFailure.INPUT_TOO_LARGE
        code in setOf("NO_AVAILABLE_ACCOUNT", "no_available_account") ||
            listOf("no available account", "no available original account", "no available webpage account", "no available upstream account",
                "no eligible free account", "no free image account")
                .any { it in message } -> KuanJobFailure.NO_ACCOUNT
        code in setOf("403", "access_denied", "permission_denied") || "access denied" in message || "forbidden" in message ->
            KuanJobFailure.ACCESS_DENIED
        code in setOf("429", "502", "503", "504", "overloaded", "rate_limit_exceeded") ||
            "overloaded" in message || "temporarily unavailable" in message -> KuanJobFailure.OVERLOADED
        else -> null
    }
}

internal class KuanJobEnded(val state: String, cause: Throwable? = null, val failure: KuanJobFailure? = null) :
    IOException("Server task $state", cause)
internal class KuanJobRecoveryNeeded(cause: Throwable? = null) : IOException("The original server task could not be recovered yet", cause)

@Serializable
internal data class KuanJobRecord(
    val id: String,
    val scope: String,
    val group: Long,
    val conversation: Uuid,
    val anchor: Uuid,
    val node: Uuid,
    val message: Uuid,
    val model: Uuid,
    val wireModel: String,
    val protocol: String,
    val cursor: Long? = null,
) {
    val route: KuanRoute
        get() {
            val web = KuanRoute(scope, group, KuanLane.WEB)
            return if (web.modelId(wireModel) == model) web else KuanRoute(scope, group, KuanLane.WORK)
        }
}

/** Tracks a job independently of the network connection; never stores prompts, events, or keys here. */
internal class KuanJobs(context: Context, private val session: KuanSession, private val api: KuanApi) {
    private val wire = OpenAIWire(api.client)
    private val viewer = EventSources.createFactory(api.client.newBuilder()
        .dispatcher(Dispatcher())
        .readTimeout(22, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build())
    private val directory = File(context.noBackupFilesDir, "kuan-pending-jobs")
    private val lock = Mutex()
    private val reconnects = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val recoveryTriggers = merge(reconnects, session.state.map { state ->
        state.profile?.scope?.takeUnless { state.recovering }
    }.distinctUntilChanged().filterNotNull().map { Unit })

    fun onConnected() { reconnects.tryEmit(Unit) }

    private fun file(conversation: Uuid) = AtomicFile(File(directory, "$conversation.json"))
    private fun read(conversation: Uuid): KuanJobRecord? {
        val raw = try { file(conversation).readFully() } catch (_: FileNotFoundException) { return null }
        return KuanJson.decodeFromString<KuanJobRecord>(raw.decodeToString()).also {
            require(it.conversation == conversation && it.id.matches(Regex("job-[a-f0-9]{32}")))
        }
    }

    private fun write(record: KuanJobRecord) {
        directory.mkdirs()
        val target = file(record.conversation)
        val handle = target.startWrite()
        try {
            handle.write(KuanJson.encodeToString(record).encodeToByteArray())
            target.finishWrite(handle)
        } catch (error: Exception) {
            target.failWrite(handle)
            throw error
        }
    }

    suspend fun pending(conversation: Uuid): KuanJobRecord? = withContext(Dispatchers.IO) {
        val record = lock.withLock { read(conversation) } ?: return@withContext null
        record.takeIf { session.ownsLocalData(it.scope) }
    }

    private suspend fun remove(record: KuanJobRecord) {
        lock.withLock {
            if (read(record.conversation)?.id == record.id) file(record.conversation).delete()
        }
    }

    fun start(
        route: KuanRoute,
        key: String,
        protocol: String,
        params: TextGenerationParams,
        wireBody: JsonObject,
    ): Flow<StreamChunk> = flow {
        val target = checkNotNull(params.backgroundTarget)
        val conversation = Uuid.parse(checkNotNull(params.sessionId))
        val message = checkNotNull(target.messageId)
        val id = "job-" + message.toString().replace("-", "")
        val record = KuanJobRecord(
            id, route.scope, route.groupId, conversation, target.anchorId, target.nodeId,
            message, params.model.id, params.model.modelId, protocol,
        )
        lock.withLock {
            if (read(conversation) != null) throw KuanJobRecoveryNeeded()
            write(record)
        }
        val body = buildJsonObject {
            put("client_job_id", id)
            put("conversation_id", conversation.toString())
            put("assistant_message_id", message.toString())
            put("api_key", key)
            put("attempts", buildJsonArray {
                add(buildJsonObject {
                    put("protocol", protocol)
                    put("body", wireBody)
                })
            })
        }.toString().toRequestBody(KuanApi.JSON_TYPE)
        val confirmed = submit(record, body, freshConnection = false)
        // A broken pipe can hide a committed POST. Check the original ID
        // before retrying, and use that same idempotency key if it is absent.
        val existing = if (confirmed) null else lookup(record, waitMs = 0, freshConnection = true)
        val accepted = confirmed || existing != null || submit(record, body, freshConnection = true)
        emitAll(events(record, existing, accepted, showReceipt = accepted))
    }.flowOn(Dispatchers.IO)

    private suspend fun submit(record: KuanJobRecord, body: RequestBody, freshConnection: Boolean): Boolean {
        return try {
            val receipt = session.authorized(record.scope, replaySafe = true) { access ->
                api.exchange(
                    api.request(JOB_PATH, "POST", access, body, headers = mapOf("Idempotency-Key" to record.id)),
                    // The gateway persists the request before starting the model. A
                    // small POST does not need the generation or large upload timeout.
                    callTimeoutSeconds = 20L.takeIf { body.contentLength() <= 256 * 1024 },
                    freshConnection = freshConnection,
                ).asObject()
            }
            verify(receipt, record)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: KuanHttpError) {
            if (error.apiEnvelope && error.status in 400..499 && error.status !in setOf(408, 409, 425)) {
                remove(record)
                throw error
            }
            false
        } catch (_: IOException) {
            false
        } catch (_: KuanProtocolError) {
            false
        }
    }

    fun events(record: KuanJobRecord): Flow<StreamChunk> =
        events(record, null, accepted = true).metered(record.route.lane)

    private fun events(
        record: KuanJobRecord,
        initial: JsonObject?,
        accepted: Boolean,
        showReceipt: Boolean = false,
    ): Flow<StreamChunk> = flow {
        val epoch = session.state.value.epoch
        var cursor = 0L
        var receiptShown = false
        var failure: KuanJobFailure? = null
        var failedEvent = false
        var decoder = KuanStreamDecoder(wire, record.protocol == "responses")
        fun verifyOwner() {
            if (!session.isCurrent(record.scope, epoch)) throw KuanHttpError(401, "SIGN_IN_REQUIRED")
        }
        suspend fun showAccepted() {
            if (!receiptShown) {
                receiptShown = true
                emit(StreamChunk.ServerToolStart(DELIVERY_CARD, "kuan_background"))
            }
        }

        suspend fun consume(snapshot: JsonObject): Boolean {
            verifyOwner()
            verify(snapshot, record)
            showAccepted()
            val status = snapshot.string("status")
            val events = snapshot.array("events") ?: throw KuanProtocolError("Server task events are missing")
            events.forEach { raw ->
                verifyOwner()
                val wrapped = raw.asObject()
                val seq = wrapped.long("seq") ?: throw KuanProtocolError("Invalid server task cursor")
                if (seq <= cursor) return@forEach
                if (seq != cursor + 1 || wrapped.string("protocol") != record.protocol) {
                    throw KuanProtocolError("Server task event order or protocol changed")
                }
                val event = wrapped.obj("event") ?: throw KuanProtocolError("Invalid server task event")
                when {
                    event.string("type") == "kuan.response.reset" -> {
                        failure = null
                        failedEvent = false
                        decoder = KuanStreamDecoder(wire, record.protocol == "responses")
                        emit(StreamChunk.ResetAttempt)
                        emit(StreamChunk.ServerToolStart(DELIVERY_CARD, "kuan_background"))
                    }
                    event.string("type") in setOf("error", "response.failed", "response.incomplete", "response.cancelled") ||
                        event.obj("error") != null || event.string("error") != null -> {
                        failedEvent = true
                        // The gateway can publish this event before committing the terminal status.
                        val detail = event.obj("error") ?: event.obj("response")?.obj("error")
                        val reason = event.obj("response")?.obj("incomplete_details")?.string("reason")
                        failure = classifyKuanJobFailure(reason ?: detail?.string("code"), detail?.string("message") ?: event.string("error")) ?: failure
                    }
                    else -> decoder.accept(event.toString()).forEach { emit(it) }
                }
                cursor = seq
            }
            val count = snapshot.long("event_count") ?: throw KuanProtocolError("Missing server task event count")
            if (snapshot.long("cursor") != cursor || cursor > count) throw KuanProtocolError("Server task cursor was not confirmed")
            if (cursor == count && status == "completed") {
                if (failedEvent || decoder.terminalFailure != null || !decoder.hasFinish) {
                    remove(record)
                    throw KuanJobEnded("incomplete", failure = failure ?: decoder.terminalFailure ?: KuanJobFailure.INTERRUPTED)
                }
                decoder.accept("[DONE]").forEach { emit(it) }
                emit(StreamChunk.ServerToolEnd(DELIVERY_CARD, status = ServerToolStatus.COMPLETED))
                lock.withLock {
                    if (read(record.conversation)?.id == record.id) write(record.copy(cursor = cursor))
                }
                return true
            }
            if (cursor == count && status in terminalStatus) {
                remove(record)
                throw KuanJobEnded(checkNotNull(status), failure = failure ?: decoder.terminalFailure ?:
                    classifyKuanJobFailure(null, snapshot.string("error")))
            }
            return false
        }

        if (!session.isCurrent(record.scope, epoch)) {
            // A cold start can own the job before the saved login has published its profile.
            try {
                session.requireProfile(record.scope)
            } catch (error: IOException) {
                throw KuanJobRecoveryNeeded(error)
            } catch (error: KuanProtocolError) {
                throw KuanJobRecoveryNeeded(error)
            }
        }
        verifyOwner()
        if (showReceipt) showAccepted()
        if (initial != null && consume(initial)) return@flow
        var canStream = true
        var streamMisses = 0
        while (true) {
            if (canStream) {
                val before = cursor
                val started = TimeSource.Monotonic.markNow()
                var finished = false
                try {
                    session.authorized(record.scope, replaySafe = true) { access ->
                        snapshots(record, access, cursor).takeWhile { snapshot ->
                            finished = consume(snapshot)
                            !finished
                        }.collect {}
                    }
                    if (finished) return@flow
                    if (started.elapsedNow().inWholeSeconds >= 100) {
                        // The server intentionally rotates the viewer after two minutes.
                        streamMisses = 0
                        continue
                    }
                } catch (error: KuanJobEnded) {
                    throw error
                } catch (error: IOException) {
                    verifyOwner()
                    if (error is KuanHttpError && error.status in setOf(404, 405, 406, 415, 501)) canStream = false
                } catch (_: KuanProtocolError) {
                    // Same cursor, same job. The JSON endpoint remains authoritative for recovery.
                }
                streamMisses = if (cursor > before) 0 else streamMisses + 1
                if (streamMisses >= 2) canStream = false
            }

            var snapshot = lookup(record, cursor, waitMs = if (canStream) 1_000 else 20_000)
            if (snapshot == null) {
                // A short-lived missing response can precede a valid result on another connection.
                for (wait in listOf(300L, 1_000L, 2_000L)) {
                    delay(wait)
                    snapshot = lookup(record, cursor, waitMs = 0, freshConnection = true)
                    if (snapshot != null) break
                }
            }
            if (snapshot == null) {
                remove(record)
                throw KuanJobEnded(if (accepted || receiptShown) "missing" else "not_submitted")
            }
            try {
                if (consume(snapshot)) return@flow
            } catch (error: KuanProtocolError) {
                throw KuanJobRecoveryNeeded(error)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun snapshots(record: KuanJobRecord, access: String, cursor: Long): Flow<JsonObject> = callbackFlow {
        val request = api.request("$JOB_PATH/${record.id}/events?after=$cursor", bearer = access, headers = mapOf(
            "Accept" to "text/event-stream", "Accept-Encoding" to "identity", "Cache-Control" to "no-cache",
        ))
        val source = viewer.newEventSource(request, object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                if (type != "snapshot" || data.length > JOB_SNAPSHOT_LIMIT) {
                    close(KuanProtocolError("Invalid server task snapshot"))
                    return
                }
                val snapshot = runCatching { KuanJson.parseToJsonElement(data).asObject() }.getOrNull()
                if (snapshot == null) close(KuanProtocolError("Invalid server task snapshot"))
                else trySendBlocking(snapshot)
            }

            override fun onClosed(eventSource: EventSource) { close() }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                close(response?.takeUnless { it.isSuccessful }?.kuanHttpError() ?: IOException("Reply connection interrupted", t))
            }
        })
        awaitClose { source.cancel() }
    }.buffer(1)

    private suspend fun lookup(
        record: KuanJobRecord,
        cursor: Long = 0L,
        waitMs: Int = 20_000,
        freshConnection: Boolean = false,
    ): JsonObject? {
        var retries = 0
        while (true) {
            try {
                return session.json(
                    record.scope, "$JOB_PATH/${record.id}?after=$cursor&wait_ms=$waitMs",
                    limit = JOB_SNAPSHOT_LIMIT,
                    callTimeoutSeconds = if (waitMs <= 1_000) 12 else 55,
                    freshConnection = freshConnection || retries > 0,
                ).asObject().also { verify(it, record) }
            } catch (error: KuanProtocolError) {
                if (retries >= 2) throw KuanJobRecoveryNeeded(error)
            } catch (error: IOException) {
                val http = error as? KuanHttpError
                if (http?.status == 404 && http.apiEnvelope) return null
                val maxRetries = if (waitMs <= 1_000) 2 else 5
                if (retries >= maxRetries || http != null && http.status !in setOf(408, 425, 429, 500, 502, 503, 504)) {
                    throw KuanJobRecoveryNeeded(error)
                }
            }
            delay(600L shl retries++)
        }
    }

    suspend fun releaseDetachedIfEnded(record: KuanJobRecord): Boolean {
        val snapshot = lookup(record, waitMs = 0)
        if (snapshot != null && snapshot.string("status") !in terminalStatus) return false
        // Do not delete the server's copy when the original branch is no longer available.
        remove(record)
        return true
    }

    private fun verify(snapshot: JsonObject, record: KuanJobRecord) {
        if (!snapshot.flag("request_persisted") || snapshot.string("accepted_at").isNullOrBlank() ||
            snapshot.string("id") != record.id || snapshot.string("client_job_id") != record.id ||
            snapshot.string("conversation_id") != record.conversation.toString() ||
            snapshot.string("assistant_message_id") != record.message.toString() ||
            snapshot.string("protocol") != record.protocol || snapshot.string("status") !in jobStatuses
        ) throw KuanProtocolError("The server did not verify ownership and persistence of this task")
    }

    suspend fun acknowledge(conversation: Uuid, message: Uuid) = withContext(Dispatchers.IO) {
        val record = pending(conversation) ?: return@withContext
        val cursor = record.cursor ?: return@withContext
        if (record.message != message || cursor <= 0) return@withContext
        // The reply is already saved locally. Failure to acknowledge delivery
        // must not lock this conversation; server retention still applies.
        remove(record)
        try {
            session.json(record.scope, "$JOB_PATH/${record.id}?after=$cursor", "DELETE",
                replaySafe = true, callTimeoutSeconds = 8)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Best-effort receipt only, not part of local completion.
        }
    }

    suspend fun cancel(conversation: Uuid) = withContext(Dispatchers.IO) {
        val record = pending(conversation) ?: return@withContext
        try {
            val snapshot = session.json(
                record.scope, "$JOB_PATH/${record.id}/cancel", "POST", buildJsonObject {}, replaySafe = true,
            ).asObject()
            verify(snapshot, record)
            if (snapshot.string("status") in terminalStatus) remove(record) else throw KuanJobRecoveryNeeded()
        } catch (error: KuanHttpError) {
            if (error.status == 404 && error.apiEnvelope) remove(record) else throw KuanJobRecoveryNeeded(error)
        } catch (error: KuanProtocolError) {
            throw KuanJobRecoveryNeeded(error)
        } catch (error: IOException) {
            if (error is KuanJobRecoveryNeeded) throw error
            throw KuanJobRecoveryNeeded(error)
        }
    }
}
