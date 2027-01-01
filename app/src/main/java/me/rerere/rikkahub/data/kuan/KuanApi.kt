package me.rerere.rikkahub.data.kuan

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val KUAN_ORIGIN = "https://kuanapi.kuankuan.de5.net"
internal const val KUAN_V1 = "$KUAN_ORIGIN/v1"
internal const val KUAN_API = "/api/v1"
internal val KuanJson = Json { ignoreUnknownKeys = true }

internal class KuanHttpError(val status: Int, val code: String? = null, val apiEnvelope: Boolean = false) :
    IOException(listOfNotNull("Kuan API HTTP $status", code).joinToString(" · "))

internal class KuanProtocolError(message: String) : IllegalStateException(message)

internal class KuanApi(
    val client: OkHttpClient = privateClient(),
    private val origin: HttpUrl = KUAN_ORIGIN.toHttpUrl(),
) {
    private val reads by lazy { client.newBuilder().retryOnConnectionFailure(true).build() }

    private fun url(path: String): HttpUrl {
        require(path.startsWith("/") && !path.startsWith("//"))
        val target = requireNotNull(origin.resolve(path))
        require(target.scheme == origin.scheme && target.host == origin.host && target.port == origin.port)
        return target
    }

    fun request(
        path: String,
        method: String = "GET",
        bearer: String? = null,
        body: RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
    ): Request {
        return Request.Builder()
            .url(url(path))
            .header("Accept", "application/json")
            .header("User-Agent", "KuanAPIAndroid/2.0 native-preview")
            .apply {
                headers.forEach { (name, value) -> header(name, value) }
                if (bearer != null) header("Authorization", "Bearer $bearer")
            }
            .method(method, body)
            .build()
    }

    suspend fun json(
        path: String,
        method: String = "GET",
        bearer: String? = null,
        body: JsonObject? = null,
        envelope: Boolean = true,
        limit: Long = 4L * 1024 * 1024,
        headers: Map<String, String> = emptyMap(),
        callTimeoutSeconds: Long? = null,
        freshConnection: Boolean = false,
    ): JsonElement = exchange(
        request(path, method, bearer, body?.toString()?.toRequestBody(JSON_TYPE), headers),
        envelope,
        limit,
        callTimeoutSeconds,
        freshConnection,
    )

    suspend fun exchange(
        request: Request,
        envelope: Boolean = true,
        limit: Long = 4L * 1024 * 1024,
        callTimeoutSeconds: Long? = null,
        freshConnection: Boolean = false,
    ): JsonElement = suspendCancellableCoroutine { continuation ->
        val base = if (request.method == "GET") reads else client
        val transport = if (freshConnection) {
            base.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
        } else base
        val call = transport.newCall(request)
        callTimeoutSeconds?.let { call.timeout().timeout(it, TimeUnit.SECONDS) }
        // Keep cancellation attached through body decoding, not just receipt of the headers.
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }

            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw it.kuanHttpError()
                        val payload = it.kuanPayload(limit)
                        val status = payload?.int("code")
                        if (envelope && status != null && status != 0) {
                            throw KuanHttpError(status.takeIf { it in 400..599 } ?: 502, payload.kuanErrorCode(), apiEnvelope = true)
                        }
                        if (payload == null) throw KuanProtocolError("Kuan API returned unreadable or oversized data")
                        if (envelope) {
                            if (status != 0 || !payload.containsKey("data")) throw KuanProtocolError("Invalid Kuan API envelope")
                            requireNotNull(payload["data"])
                        } else payload
                    }
                })
            }
        })
    }

    companion object {
        val JSON_TYPE = "application/json".toMediaType()

        fun privateClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(80, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()
    }
}

// A malformed or truncated error body must not mask a known HTTP status.
internal fun Response.kuanHttpError(): KuanHttpError {
    val payload = try {
        kuanPayload(8192L)
    } catch (_: IOException) {
        null
    }
    return KuanHttpError(
        code, payload.kuanErrorCode(),
        apiEnvelope = payload != null && payload.int("code") == code && payload.string("message") != null && "data" in payload,
    )
}

private fun Response.kuanPayload(limit: Long): JsonObject? {
    val source = body.source()
    if (source.request(limit + 1)) return null
    val value = source.readUtf8()
    return runCatching { KuanJson.parseToJsonElement(value) as? JsonObject }.getOrNull()
}

private val errorCodePattern = Regex("[a-zA-Z][a-zA-Z0-9_.-]{0,63}")

private fun JsonObject?.kuanErrorCode(): String? = this?.let { payload ->
    sequenceOf(payload.string("reason"), payload.obj("error")?.string("code"), payload.string("code"))
        .filterNotNull().firstOrNull(errorCodePattern::matches)
}

internal fun JsonObject.string(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.int(name: String) = (get(name) as? JsonPrimitive)?.intOrNull
internal fun JsonObject.long(name: String) = (get(name) as? JsonPrimitive)?.longOrNull
internal fun JsonObject.flag(name: String) = (get(name) as? JsonPrimitive)?.booleanOrNull == true
internal fun JsonObject.obj(name: String) = get(name) as? JsonObject
internal fun JsonObject.array(name: String) = get(name) as? JsonArray
internal fun JsonElement.asObject() = this as? JsonObject ?: throw KuanProtocolError("Expected a Kuan API object")
