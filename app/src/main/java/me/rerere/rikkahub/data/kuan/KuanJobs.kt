package me.rerere.rikkahub.data.kuan

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

private const val JOB_PATH = "$KUAN_API/kuan/chat-jobs"
private const val DELIVERY_CARD = "kuan.background"
private val terminalStatus = setOf("completed", "failed", "cancelled", "interrupted")
private val jobStatuses = terminalStatus + setOf("queued", "running")

internal class KuanJobEnded(val state: String, cause: Throwable? = null) : IOException("Server task $state", cause)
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
)

/** Tracks a job independently of the network connection; never stores prompts, events, or keys here. */
internal class KuanJobs(context: Context, private val session: KuanSession, private val api: KuanApi) {
    private val wire = OpenAIWire(api.client)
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
        emitAll(events(record, existing, accepted))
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

    fun events(record: KuanJobRecord): Flow<StreamChunk> = events(record, null, accepted = true)

    private fun events(record: KuanJobRecord, initial: JsonObject?, accepted: Boolean): Flow<StreamChunk> = flow {
        var cursor = 0L
        var first = true
        var decoder = KuanStreamDecoder(wire, record.protocol == "responses")
        while (true) {
            val snapshot = (if (first) initial else null) ?: lookup(record, cursor) ?: run {
                delay(800)
                lookup(record, cursor, waitMs = 0)
            } ?: run {
                remove(record)
                throw KuanJobEnded(if (accepted) "missing" else "not_submitted")
            }
            if (first) {
                first = false
                emit(StreamChunk.ServerToolStart(DELIVERY_CARD, "kuan_background"))
            }
            val status = snapshot.string("status")
            try {
                val events = snapshot.array("events") ?: throw KuanProtocolError("Server task events are missing")
                events.forEach { raw ->
                    val wrapped = raw.asObject()
                    val seq = wrapped.long("seq") ?: throw KuanProtocolError("Invalid server task cursor")
                    if (seq <= cursor) return@forEach
                    if (seq != cursor + 1 || wrapped.string("protocol") != record.protocol) {
                        throw KuanProtocolError("Server task event order or protocol changed")
                    }
                    val event = wrapped.obj("event") ?: throw KuanProtocolError("Invalid server task event")
                    if (event.string("type") == "kuan.response.reset") {
                        decoder = KuanStreamDecoder(wire, record.protocol == "responses")
                        emit(StreamChunk.ResetAttempt)
                        emit(StreamChunk.ServerToolStart(DELIVERY_CARD, "kuan_background"))
                    } else {
                        decoder.accept(event.toString()).forEach { emit(it) }
                    }
                    cursor = seq
                }
                val count = snapshot.long("event_count") ?: throw KuanProtocolError("Missing server task event count")
                if (snapshot.long("cursor") != cursor || cursor > count) throw KuanProtocolError("Server task cursor was not confirmed")
                if (cursor == count && status == "completed") {
                    decoder.accept("[DONE]").forEach { emit(it) }
                    emit(StreamChunk.ServerToolEnd(DELIVERY_CARD, status = ServerToolStatus.COMPLETED))
                    lock.withLock {
                        if (read(record.conversation)?.id == record.id) write(record.copy(cursor = cursor))
                    }
                    break
                }
                if (cursor == count && status in terminalStatus) {
                    remove(record)
                    throw KuanJobEnded(checkNotNull(status))
                }
            } catch (error: KuanProtocolError) {
                if (status !in terminalStatus) throw KuanJobRecoveryNeeded(error)
                remove(record)
                throw KuanJobEnded(if (status == "completed") "unreadable" else checkNotNull(status), error)
            }
        }
    }.flowOn(Dispatchers.IO)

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
                    limit = 120L * 1024 * 1024,
                    callTimeoutSeconds = if (waitMs == 0) 12 else 55,
                    freshConnection = freshConnection || retries > 0,
                ).asObject().also { verify(it, record) }
            } catch (error: KuanProtocolError) {
                if (retries >= 2) throw KuanJobRecoveryNeeded(error)
            } catch (error: IOException) {
                val http = error as? KuanHttpError
                if (http?.status == 404 && http.apiEnvelope) return null
                val maxRetries = if (waitMs == 0) 2 else 5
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
