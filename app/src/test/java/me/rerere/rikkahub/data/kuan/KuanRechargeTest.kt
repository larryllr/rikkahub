package me.rerere.rikkahub.data.kuan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class KuanRechargeTest {
    @Test fun checkoutOnlyOpensTrustedProviders() {
        for (link in listOf("https://qr.alipay.com/a", "https://pay.ai6666.com/pay", "alipays://platformapi/startapp")) {
            assertEquals(link, kuanCheckoutUrl(link))
        }
        for (bad in listOf(null, "intent://platformapi", "http://alipay.com", "https://alipay.com.attacker.test",
            "https://bad@qr.alipay.com", "alipays://other", "https://pay.ai6666.com:123/")) {
            assertNull(kuanCheckoutUrl(bad))
        }
    }

    @Test fun orderOnlySendsStableIntentAndQuote() {
        val offer = KuanOffer("sku", 12L, "7", "5", "25", "test", 5)
        val action = UUID.randomUUID()
        val request = offer.request(action)
        assertEquals(setOf("action", "sku", "version", "revision"), request.keys)
        assertEquals(request, offer.request(action))
        assertEquals(action.toString(), request.string("action"))
        assertEquals(12L, request.long("version"))
    }

    @Test fun keepCheckingUntilReceiptIsFinal() {
        val order = KuanPurchase(UUID.randomUUID(), "waiting", "5", "25", "")
        for (state in listOf("waiting", "opening", "consuming", "confirmed", "credited")) {
            assertTrue(order.copy(state = state).pending)
        }
        for (state in listOf("complete", "failed", "review", "refunded")) {
            assertFalse(order.copy(state = state).pending)
        }
    }
}
