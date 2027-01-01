package me.rerere.rikkahub.ui.pages.setting

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.DashboardSpeed02
import me.rerere.hugeicons.stroke.MoneyBag02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.kuan.KUAN_ORIGIN
import me.rerere.rikkahub.data.kuan.KuanApi
import me.rerere.rikkahub.data.kuan.KuanHttpError
import me.rerere.rikkahub.data.kuan.KuanJson
import me.rerere.rikkahub.data.kuan.KuanOffer
import me.rerere.rikkahub.data.kuan.KuanPurchase
import me.rerere.rikkahub.data.kuan.KuanRecharge
import me.rerere.rikkahub.data.kuan.KuanSession
import me.rerere.rikkahub.data.kuan.asObject
import me.rerere.rikkahub.data.kuan.kuanCheckoutUrl
import me.rerere.rikkahub.data.kuan.string
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal fun CardGroupScope.kuanPortalLinks(context: Context, recharge: () -> Unit) {
    item(onClick = recharge, leadingContent = { CardGroupIcon(HugeIcons.MoneyBag02) }) {
        Text(stringResource(R.string.kuan_recharge))
    }
    item(onClick = { context.openUrl("$KUAN_ORIGIN/dashboard") },
        leadingContent = { CardGroupIcon(HugeIcons.DashboardSpeed02) }) {
        Text(stringResource(R.string.kuan_web_dashboard))
    }
}

@Composable
internal fun KuanRechargePage() {
    val session = koinInject<KuanSession>()
    val state by session.state.collectAsStateWithLifecycle()
    val owner = state.profile?.scope
    if (owner == null) {
        KuanAccountPage()
    } else key(owner, state.epoch) {
        RechargeContent(session, owner, state.epoch, state.profile?.balance)
    }
}

@Composable
private fun RechargeContent(session: KuanSession, owner: String, epoch: Long, balance: String?) {
    val context = LocalContext.current
    val api = koinInject<KuanApi>()
    val service = remember { KuanRecharge(session, api, owner) }
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("kuan-payment-intent", Context.MODE_PRIVATE) }
    var offers by remember { mutableStateOf(emptyList<KuanOffer>()) }
    var chosen by remember { mutableStateOf<KuanOffer?>(null) }
    var orders by remember { mutableStateOf(emptyList<KuanPurchase>()) }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var resumed by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<Int?>(null) }
    var uncertain by remember { mutableStateOf(prefs.contains(owner)) }

    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LaunchedEffect(resumed, refresh) {
        if (!resumed) return@LaunchedEffect
        var checkPlans = true
        while (true) {
            try {
                orders = service.history()
                session.profile()
                if (checkPlans) {
                    offers = service.catalog()
                    chosen = offers.firstOrNull { it == chosen } ?: offers.firstOrNull()
                    checkPlans = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.kuan_pay_load_error
            } finally {
                loading = false
            }
            if (orders.none { it.pending }) break
            delay(16000)
        }
    }

    fun checkout(offer: KuanOffer? = null, existing: UUID? = null) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val data = if (existing != null) service.order(existing) else {
                    // Persist the action before POST. A lost response must reuse the same order.
                    val request = withContext(Dispatchers.IO) {
                        val saved = prefs.getString(owner, null)
                        if (saved != null) KuanJson.parseToJsonElement(saved).asObject()
                        else requireNotNull(offer).request(UUID.randomUUID()).also {
                            check(prefs.edit().putString(owner, it.toString()).commit())
                        }
                    }
                    service.open(request).also { prefs.edit().remove(owner).apply() }
                }
                uncertain = false
                val link = kuanCheckoutUrl(data.string("link"))
                if (link != null && data.string("state") == "waiting" && resumed && session.isCurrent(owner, epoch)) {
                    val intent = Intent(Intent.ACTION_VIEW, link.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
                    if (link.startsWith("alipays:")) intent.setPackage("com.eg.android.AlipayGphone")
                    try {
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        error = R.string.kuan_pay_open_error
                    }
                } else if (data.string("state") == "waiting" && link == null) {
                    error = R.string.kuan_pay_expired
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (existing == null && e is KuanHttpError && e.status in listOf(400, 409)) {
                    prefs.edit().remove(owner).apply()
                }
                uncertain = prefs.contains(owner)
                error = if (uncertain) R.string.kuan_pay_retry else R.string.kuan_pay_load_error
            } finally {
                busy = false
                refresh++
            }
        }
    }

    Scaffold(
        containerColor = CustomColors.topBarColors.containerColor,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.kuan_recharge)) },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(onClick = { error = null; refresh++ }, enabled = !busy) {
                        Text(stringResource(R.string.kuan_refresh))
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(stringResource(R.string.kuan_balance), style = MaterialTheme.typography.labelLarge)
                Text(balance ?: "…", style = MaterialTheme.typography.headlineLarge)
            }
            if (busy || loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            error?.let { message -> item { Text(stringResource(message), color = MaterialTheme.colorScheme.error) } }
            if (!uncertain && offers.isNotEmpty()) item {
                CardGroup {
                    offers.forEach { offer ->
                        item(
                            onClick = if (busy || uncertain) null else ({ chosen = offer }),
                            leadingContent = { RadioButton(selected = offer == chosen, onClick = null) },
                            supportingContent = { Text(offer.title) },
                            trailingContent = { Text(stringResource(R.string.kuan_pay_credit, offer.usd)) },
                        ) { Text("¥${offer.price}") }
                    }
                }
            }
            if (chosen != null || uncertain) item {
                Button(onClick = { checkout(chosen) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (uncertain) stringResource(R.string.kuan_pay_restore)
                        else stringResource(R.string.kuan_pay_alipay, chosen?.price.orEmpty()))
                }
            }
            if (orders.isNotEmpty()) item {
                CardGroup(title = { Text(stringResource(R.string.kuan_pay_recent)) }) {
                    orders.forEach { order ->
                        item(
                            onClick = if (busy || order.state != "waiting") null else ({ checkout(existing = order.id) }),
                            supportingContent = { Text(order.localTime()) },
                            trailingContent = { Text(stringResource(order.label())) },
                        ) { Text("¥${order.price} · USD ${order.usd}") }
                    }
                }
            }
        }
    }
}

private fun KuanPurchase.localTime() = runCatching {
    Instant.parse(created).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}.getOrDefault(created)

private fun KuanPurchase.label() = when (state) {
    "complete", "credited" -> R.string.kuan_pay_success
    "waiting" -> R.string.kuan_pay_pending
    "refunded" -> R.string.kuan_pay_refunded
    "failed" -> R.string.kuan_pay_failed
    "opening", "consuming", "confirmed" -> R.string.kuan_pay_processing
    else -> R.string.kuan_pay_review
}
