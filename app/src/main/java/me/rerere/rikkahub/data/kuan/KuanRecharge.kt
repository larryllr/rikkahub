package me.rerere.rikkahub.data.kuan

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.util.UUID

internal data class KuanOffer(
    val sku: String, val version: Long, val revision: String, val price: String,
    val usd: String, val title: String, val points: Long,
) {
    fun request(action: UUID) = buildJsonObject {
        put("sku", sku)
        put("version", version)
        put("revision", revision)
        put("action", action.toString())
    }
}

internal data class KuanPurchase(
    val id: UUID, val state: String, val price: String, val usd: String, val created: String,
) {
    val pending get() = state in setOf("opening", "waiting", "consuming", "confirmed", "credited")
}

internal fun kuanCheckoutUrl(raw: String?): String? {
    if (raw.isNullOrBlank() || raw.length > 4096) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (uri.rawUserInfo != null || uri.port != -1) return null
    return when (uri.scheme) {
        "https" -> raw.takeIf { host == "alipay.com" || host.endsWith(".alipay.com") ||
            host == "pay.ai6666.com" || host == "ai6666.com" }
        "alipays" -> raw.takeIf { host == "platformapi" }
        else -> null
    }
}

internal class KuanRecharge(private val session: KuanSession, private val api: KuanApi, private val owner: String) {
    private suspend fun call(path: String, body: JsonObject? = null) =
        session.authorized(owner, replaySafe = true) { token ->
            api.json("$KUAN_API/kuan/pay/$path", if (body == null) "GET" else "POST",
                token, body, envelope = false).asObject()
        }

    suspend fun catalog(): List<KuanOffer> {
        val data = call("plans")
        val revision = requireNotNull(data.obj("rate")?.string("revision"))
        return requireNotNull(data.array("options")).map {
            val row = it.asObject()
            KuanOffer(requireNotNull(row.string("sku")), requireNotNull(row.long("version")), revision,
                requireNotNull(row.string("price")), row.dollars(), row.string("title").orEmpty(),
                requireNotNull(row.long("points")))
        }
    }

    suspend fun history(): List<KuanPurchase> = requireNotNull(call("account").array("orders")).map {
        val row = it.asObject()
        KuanPurchase(UUID.fromString(row.string("id")), requireNotNull(row.string("state")),
            requireNotNull(row.string("price")), row.dollars(), requireNotNull(row.string("created")))
    }

    suspend fun open(request: JsonObject) = call("orders", request)
    suspend fun order(id: UUID) = call("orders/$id")

    private fun JsonObject.dollars() = requireNotNull(string("usd")).toBigDecimal().stripTrailingZeros().toPlainString()
}
