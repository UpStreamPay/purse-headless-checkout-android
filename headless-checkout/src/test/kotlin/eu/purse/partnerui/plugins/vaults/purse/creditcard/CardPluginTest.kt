package eu.purse.partnerui.plugins.vaults.purse.creditcard

import eu.purse.checkout.FakePaymentApi
import eu.purse.core.api.PaymentApiClient
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import eu.purse.core.session.LegacyPaymentSession
import eu.purse.core.session.ThreeDsSettings
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PayToken
import eu.purse.partnerui.PluginOptions
import java.math.BigDecimal
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CardPluginTest {

    private val session = LegacyPaymentSession(
        id = "s-1",
        amount = BigDecimal("4.80"),
        informationRequest = false,
        currencyCode = "EUR",
        expirationDate = Instant.parse("2999-01-01T00:00:00Z"),
        success = null,
        failure = null,
        redirection = null,
        protocols = emptyMap(),
        vault = null,
    )

    private fun context(
        collected: Map<String, Any?>,
        token: PayToken? = null,
        apiRoot: String = "https://api.example",
        threeDsVendor: String? = null,
    ) = PartnerUiContext(
        partner = Partner.Purse,
        method = Method.CreditCard,
        session = session.copy(threeDsSettings = threeDsVendor?.let { ThreeDsSettings(it) }),
        amount = BigDecimal("4.80"),
        api = PaymentApiClient("k", apiRoot, "e", "s-1"),
        collected = collected,
        token = token,
    )

    private val browser = JSONObject().put("user_agent", "ua").put("accept_header", "text/html")

    @Test
    fun `validateUi refuses an item whose form never produced a vault token`() = runBlocking {
        val plugin = CardPlugin(Partner.Purse)

        assertFalse(plugin.validateUi(context(emptyMap())))
        assertTrue(plugin.validateUi(context(mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1"))))
    }

    @Test
    fun `validateUi passes a saved token that pays without a CVV, form or not`() = runBlocking {
        val plugin = CardPlugin(Partner.Purse)
        val noCvv = PayToken(value = "tok-1", requiresCvv = false)

        assertTrue(plugin.validateUi(context(emptyMap(), token = noCvv)))
    }

    @Test
    fun `validateUi requires the CVV-only vault token for a saved token the PSP wants a CVV for`() = runBlocking {
        val plugin = CardPlugin(Partner.Purse)
        val needsCvv = PayToken(value = "tok-1", requiresCvv = true)

        assertFalse(plugin.validateUi(context(emptyMap(), token = needsCvv)))
        assertTrue(plugin.validateUi(context(mapOf(CardPlugin.COLLECTED_TOKEN to "cvv-vft"), token = needsCvv)))
    }

    // SDK-12569: dalenys refuses a token, and 3-D Secure PSPs open no challenge, without it.
    @Test
    fun `a fresh card sends partner_data browser on validate`() = runBlocking {
        FakePaymentApi().use { api ->
            val collected = mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1", CardPlugin.COLLECTED_BROWSER to browser)

            val item = CardPlugin(Partner.Purse).preValidation(context(collected, apiRoot = api.apiRoot))

            val sent = item.toJson().getJSONObject("partner_data").getJSONObject("browser")
            assertEquals("ua", sent.getString("user_agent"))
            assertEquals("text/html", sent.getString("accept_header"))
        }
    }

    @Test
    fun `a saved token sends partner_data browser on validate`() = runBlocking {
        FakePaymentApi().use { api ->
            val noCvv = PayToken(value = "tok-1", requiresCvv = false)

            val item = CardPlugin(Partner.Purse).preValidation(
                context(mapOf(CardPlugin.COLLECTED_BROWSER to browser), token = noCvv, apiRoot = api.apiRoot),
            )

            assertEquals("tok-1", item.paymentData.getString("token"))
            assertEquals("ua", item.toJson().getJSONObject("partner_data").getJSONObject("browser").getString("user_agent"))
        }
    }

    // SDK-12707, orchestration-api doc/3DS/13 §5a: on a NETCETERA session the app channel's block.
    private val sdkBlock = JSONObject()
        .put("app_id", "app-1").put("transaction_id", "tx-1").put("reference_number", "ref-1")
        .put("encrypted_data", "jwe").put("ephemeral_public_key", JSONObject().put("kty", "EC"))

    @Test
    fun `a fresh card on a Purse 3DS session sends the trans id and partner_data sdk, never browser`() = runBlocking {
        FakePaymentApi().use { api ->
            val collected = mapOf(
                CardPlugin.COLLECTED_TOKEN to "vft-1",
                CardPlugin.COLLECTED_BIN to "492925",
                CardPlugin.COLLECTED_NETWORK to "VISA",
                CardPlugin.COLLECTED_BROWSER to browser,
                CardPlugin.COLLECTED_THREEDS_TRANS_ID to "3ds-tx",
                CardPlugin.COLLECTED_THREEDS_SDK to sdkBlock,
            )

            val item = CardPlugin(Partner.Purse)
                .preValidation(context(collected, apiRoot = api.apiRoot, threeDsVendor = "NETCETERA")).toJson()

            val paymentData = item.getJSONObject("payment_data")
            assertEquals("vft-1", paymentData.getString("vault_vendor_token_id"))
            assertEquals("3ds-tx", paymentData.getString("three_ds_server_trans_id"))
            assertEquals("492925", paymentData.getJSONObject("card").getString("bin"))
            val partnerData = item.getJSONObject("partner_data")
            assertFalse("browser is refused on an app transaction (400)", partnerData.has("browser"))
            assertEquals("tx-1", partnerData.getJSONObject("sdk").getString("transaction_id"))
            assertEquals("EC", partnerData.getJSONObject("sdk").getJSONObject("ephemeral_public_key").getString("kty"))
            assertTrue("no /3ds/init, no /init", api.requests.isEmpty())
        }
    }

    @Test
    fun `a saved card on a Purse 3DS session pays with its wallet id and the trans id`() = runBlocking {
        FakePaymentApi().use { api ->
            val needsCvv = PayToken(value = "tok-value", requiresCvv = true, walletTokenId = "wallet-id")
            val collected = mapOf(
                CardPlugin.COLLECTED_TOKEN to "cvv-vft",
                CardPlugin.COLLECTED_THREEDS_TRANS_ID to "3ds-tx",
                CardPlugin.COLLECTED_THREEDS_SDK to sdkBlock,
            )

            val item = CardPlugin(Partner.Purse)
                .preValidation(context(collected, token = needsCvv, apiRoot = api.apiRoot, threeDsVendor = "NETCETERA"))
                .toJson()

            val paymentData = item.getJSONObject("payment_data")
            assertEquals("the oneWallet id, not the value", "wallet-id", paymentData.getString("token"))
            assertEquals("cvv-vft", paymentData.getString("vault_vendor_token_id"))
            assertEquals("3ds-tx", paymentData.getString("three_ds_server_trans_id"))
            assertFalse(item.getJSONObject("partner_data").has("browser"))
            assertEquals("app-1", item.getJSONObject("partner_data").getJSONObject("sdk").getString("app_id"))
        }
    }

    @Test
    fun `validateUi refuses a Purse 3DS item the coordinator never versioned, saved card without CVV included`() = runBlocking {
        val plugin = CardPlugin(Partner.Purse)
        val noCvv = PayToken(value = "tok-1", requiresCvv = false, walletTokenId = "wallet-id")
        val versioned = mapOf(
            CardPlugin.COLLECTED_TOKEN to "vft-1",
            CardPlugin.COLLECTED_THREEDS_TRANS_ID to "3ds-tx",
            CardPlugin.COLLECTED_THREEDS_SDK to sdkBlock,
        )

        assertFalse(plugin.validateUi(context(emptyMap(), token = noCvv, threeDsVendor = "NETCETERA")))
        assertFalse(plugin.validateUi(context(mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1"), threeDsVendor = "NETCETERA")))
        assertTrue(plugin.validateUi(context(versioned, threeDsVendor = "NETCETERA")))
        assertTrue(plugin.validateUi(context(versioned - CardPlugin.COLLECTED_TOKEN, token = noCvv, threeDsVendor = "NETCETERA")))
        assertTrue("unchanged elsewhere", plugin.validateUi(context(emptyMap(), token = noCvv, threeDsVendor = "PARTNER")))
    }

    @Test
    fun `a Purse 3DS session without a versioned transaction stops before validate`() {
        FakePaymentApi().use { api ->
            val collected = mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1", CardPlugin.COLLECTED_BROWSER to browser)

            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    CardPlugin(Partner.Purse).preValidation(context(collected, apiRoot = api.apiRoot, threeDsVendor = "NETCETERA"))
                }
            }
        }
    }

    @Test
    fun `a PARTNER 3DS session keeps partner_data browser and sends no trans id`() = runBlocking {
        FakePaymentApi().use { api ->
            val collected = mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1", CardPlugin.COLLECTED_BROWSER to browser)

            val item = CardPlugin(Partner.Purse)
                .preValidation(context(collected, apiRoot = api.apiRoot, threeDsVendor = "PARTNER")).toJson()

            assertFalse(item.getJSONObject("payment_data").has("three_ds_server_trans_id"))
            assertEquals("ua", item.getJSONObject("partner_data").getJSONObject("browser").getString("user_agent"))
            assertFalse(item.getJSONObject("partner_data").has("sdk"))
        }
    }

    // SDK-12570: Worldpay refuses the vault card's /init ("Session data doesn't meet the partner's
    // requirements"); web skips it since headless-checkout 3.73.0, and so must we. Played on dalenys:
    // worldpay's own 3DS step now sends `/3ds/init` first (CardPluginExternal3DSTest).
    @Test
    fun `a fresh card validates straight away, with no init and no step`() = runBlocking {
        FakePaymentApi().use { api ->
            val collected = mapOf(CardPlugin.COLLECTED_TOKEN to "vft-1", CardPlugin.COLLECTED_BIN to "411111")

            val item = CardPlugin(Partner.Other("dalenys")).preValidation(context(collected, apiRoot = api.apiRoot)).toJson()

            assertTrue("no /init for a purse vault card", api.requests.isEmpty())
            assertFalse(item.has("step_id"))
            assertEquals("dalenys", item.getString("partner"))
            assertEquals("vft-1", item.getJSONObject("payment_data").getString("vault_vendor_token_id"))
        }
    }

    @Test
    fun `a saved card validates straight away too, CVV token or not`() = runBlocking {
        FakePaymentApi().use { api ->
            val plugin = CardPlugin(Partner.Other("dalenys"))
            val needsCvv = PayToken(value = "tok-1", requiresCvv = true)
            val noCvv = PayToken(value = "tok-2", requiresCvv = false)

            val withCvv = plugin.preValidation(
                context(mapOf(CardPlugin.COLLECTED_TOKEN to "cvv-vft"), token = needsCvv, apiRoot = api.apiRoot),
            )
            val withoutCvv = plugin.preValidation(context(emptyMap(), token = noCvv, apiRoot = api.apiRoot))

            assertTrue("no /init for a saved purse vault card", api.requests.isEmpty())
            assertNull(withCvv.stepId)
            assertNull(withoutCvv.stepId)
            assertEquals("tok-1", withCvv.paymentData.getString("token"))
            assertEquals("cvv-vft", withCvv.paymentData.getString("vault_vendor_token_id"))
            assertEquals("tok-2", withoutCvv.paymentData.getString("token"))
        }
    }

    @Test
    fun `a saved token paid without the card coordinator still sends a browser block`() = runBlocking {
        FakePaymentApi().use { api ->
            val noCvv = PayToken(value = "tok-1", requiresCvv = false)
            val ctx = context(emptyMap(), token = noCvv, apiRoot = api.apiRoot)
                .copy(options = PluginOptions(locale = "fr-FR"))

            val item = CardPlugin(Partner.Purse).preValidation(ctx)

            val sent = item.toJson().getJSONObject("partner_data").getJSONObject("browser")
            assertEquals("MOBILE", sent.getString("user_agent"))
            assertEquals("fr-FR", sent.getString("locale"))
            assertFalse("no Context, so no package name to refer from", sent.has("referrer"))
        }
    }
}
