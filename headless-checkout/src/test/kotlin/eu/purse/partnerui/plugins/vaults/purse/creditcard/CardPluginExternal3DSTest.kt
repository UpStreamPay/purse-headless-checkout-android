package eu.purse.partnerui.plugins.vaults.purse.creditcard

import eu.purse.checkout.FakePaymentApi
import eu.purse.core.api.PaymentApiClient
import eu.purse.core.api.PaymentApiException
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import eu.purse.core.session.LegacyPaymentSession
import eu.purse.core.session.ThreeDsSettings
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PayToken
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.FrameMessage
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.HiddenFrameOutcome
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.HiddenFrameRequest
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.ThreeDSRunner
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The PSP's own 3-D Secure before `/validate` — web's `handleExternal3ds` with a `vaultExtras`
 * `external3DS.preValidate` (SDK-12710): `/3ds/init`, the device-data collection, then the item
 * `/validate` gets.
 */
class CardPluginExternal3DSTest {

    private fun session(vendor: String? = "PARTNER") = LegacyPaymentSession(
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
        threeDsSettings = vendor?.let { ThreeDsSettings(it) },
    )

    /** Answers every collection with the messages it was given, through the PSP's own extractor. */
    private class FakeRunner(private vararg val messages: FrameMessage) : ThreeDSRunner {
        val requests = mutableListOf<HiddenFrameRequest>()

        override suspend fun collectInHiddenFrame(request: HiddenFrameRequest, accept: (FrameMessage) -> String?): HiddenFrameOutcome {
            requests += request
            return messages.firstNotNullOfOrNull(accept)?.let { HiddenFrameOutcome.Accepted(it) } ?: HiddenFrameOutcome.TimedOut
        }
    }

    private val methodLogs = """
        {"step_id": 1, "plugin_result": {"logs": {
          "redirection_url": "https://3ds-acs.test.modirum.com/mdpayacs/3ds-method",
          "redirection_json": "{\"threeDSMethodData\":\"eyJ0aHJlZURTU2VydmVyVHJhbnNJRCI6IjEyMyJ9\"}"}}}
    """.trimIndent()

    private val notification = Base64.getEncoder().encodeToString("""{"threeDSServerTransID":"123"}""".toByteArray())

    private fun context(
        api: FakePaymentApi,
        partner: String,
        runner: ThreeDSRunner?,
        vendor: String? = "PARTNER",
        token: PayToken? = null,
    ) = PartnerUiContext(
        partner = Partner.fromWire(partner),
        method = Method.CreditCard,
        session = session(vendor),
        amount = BigDecimal("4.80"),
        api = PaymentApiClient("k", api.apiRoot, "e", "s-1"),
        collected = buildMap {
            put(CardPlugin.COLLECTED_TOKEN, "vft-1")
            put(CardPlugin.COLLECTED_BIN, "49701090")
            put(CardPlugin.COLLECTED_BROWSER, JSONObject().put("user_agent", "ua"))
            if (runner != null) put(CardPlugin.COLLECTED_THREEDS_RUNNER, runner)
            // What CardCoordinator collects on a Purse 3DS session: Secure Fields' versioned transaction.
            if (vendor == "NETCETERA") {
                put(CardPlugin.COLLECTED_THREEDS_TRANS_ID, "3ds-tx")
                put(CardPlugin.COLLECTED_THREEDS_SDK, JSONObject().put("app_id", "app-1"))
            }
        },
        token = token,
    )

    private suspend fun prevalidate(context: PartnerUiContext): JSONObject =
        CardPlugin(context.partner).preValidation(context).toJson()

    @Test
    fun `payline sends the item to 3ds init, then validates with the notification as session and no vault token`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", methodLogs)
            val runner = FakeRunner(FrameMessage("https://api.purse-test.com", notification))

            val item = prevalidate(context(api, "payline", runner))

            val init = api.requests.single { it.path.endsWith("/3ds/init") }.json
            assertEquals("the init carries the vault token", "vft-1", init.getJSONObject("payment_data").getString("vault_vendor_token_id"))
            assertEquals("ua", init.getJSONObject("partner_data").getJSONObject("browser").getString("user_agent"))
            assertEquals("https://3ds-acs.test.modirum.com/mdpayacs/3ds-method", runner.requests.single().url)
            assertEquals("eyJ0aHJlZURTU2VydmVyVHJhbnNJRCI6IjEyMyJ9", runner.requests.single().fields.getString("threeDSMethodData"))
            assertFalse("the validate does not repeat the token", item.getJSONObject("payment_data").has("vault_vendor_token_id"))
            assertEquals(notification, item.getJSONObject("partner_data").getString("session"))
            assertEquals("49701090", item.getJSONObject("payment_data").getJSONObject("card").getString("bin"))
        }
    }

    @Test
    fun `a 3ds init without a collection request validates with a null session`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", """{"step_id": 1, "plugin_result": {"status": "SUCCESS"}}""")
            val runner = FakeRunner()

            val item = prevalidate(context(api, "payline", runner))

            assertTrue("no frame to run", runner.requests.isEmpty())
            assertTrue(item.getJSONObject("partner_data").isNull("session"))
            assertFalse(item.getJSONObject("payment_data").has("vault_vendor_token_id"))
        }
    }

    @Test
    fun `without a runner the collection is skipped and the payment still goes on`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", methodLogs)

            val item = prevalidate(context(api, "payline", runner = null))

            assertEquals(1, api.requests.count { it.path.endsWith("/3ds/init") })
            assertTrue(item.getJSONObject("partner_data").isNull("session"))
        }
    }

    @Test
    fun `messages that are not the 3DS Method notification do not end the collection`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", methodLogs)
            val runner = FakeRunner(
                FrameMessage("https://api.purse-test.com", "not base64 at all"),
                FrameMessage("https://api.purse-test.com", Base64.getEncoder().encodeToString("""{"other":1}""".toByteArray())),
            )

            val item = prevalidate(context(api, "payline", runner))

            assertTrue(item.getJSONObject("partner_data").isNull("session"))
        }
    }

    @Test
    fun `centralpay waits for its 3DS Method and its navigation, then validates with a null session`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", methodLogs)
            val runner = FakeRunner(FrameMessage("https://api.purse-test.com", notification))

            val item = prevalidate(context(api, "centralpay", runner))

            assertTrue("web's listenForNavigation", runner.requests.single().listenForNavigation)
            assertTrue("web discards centralpay's result", item.getJSONObject("partner_data").isNull("session"))
            assertFalse(item.getJSONObject("payment_data").has("vault_vendor_token_id"))
        }
    }

    @Test
    fun `worldpay sends Cardinal's SessionId as the session`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond(
                "3ds/init",
                """{"step_id": 1, "plugin_result": {"logs": {
                  "redirection_url": "https://centinelapistag.cardinalcommerce.com/V1/Cruise/Collect",
                  "redirection_json": "{\"Bin\":\"400000\",\"JWT\":\"jwt\"}"}}}""",
            )
            val runner = FakeRunner(
                FrameMessage("https://centinelapistag.cardinalcommerce.com", """{"MessageType":"profile.started"}"""),
                FrameMessage(
                    "https://centinelapistag.cardinalcommerce.com",
                    """{"MessageType":"profile.completed","SessionId":"0_abc","Status":true}""",
                ),
            )

            val item = prevalidate(context(api, "worldpay", runner))

            assertEquals("jwt", runner.requests.single().fields.getString("JWT"))
            assertEquals("0_abc", item.getJSONObject("partner_data").getString("session"))
        }
    }

    @Test
    fun `a saved card's CVV-only token goes through 3ds init too`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", methodLogs)
            val runner = FakeRunner(FrameMessage("https://api.purse-test.com", notification))
            val saved = PayToken(value = "tok-1", requiresCvv = true)

            val item = prevalidate(context(api, "payline", runner, token = saved))

            assertEquals("vft-1", api.requests.single().json.getJSONObject("payment_data").getString("vault_vendor_token_id"))
            assertEquals("tok-1", item.getJSONObject("payment_data").getString("token"))
            assertFalse(item.getJSONObject("payment_data").has("vault_vendor_token_id"))
            assertEquals(notification, item.getJSONObject("partner_data").getString("session"))
        }
    }

    @Test
    fun `a saved card paid without a CVV has no vault token, so no 3ds init`() = runBlocking {
        FakePaymentApi().use { api ->
            val context = context(api, "payline", FakeRunner(), token = PayToken(value = "tok-1", requiresCvv = false))
                .let { it.copy(collected = it.collected - CardPlugin.COLLECTED_TOKEN) }

            prevalidate(context)

            assertTrue(api.requests.isEmpty())
        }
    }

    @Test
    fun `Purse 3DS replaces the PSP's step - no 3ds init, the token goes to validate`() = runBlocking {
        FakePaymentApi().use { api ->
            val item = prevalidate(context(api, "payline", FakeRunner(), vendor = "NETCETERA"))

            assertTrue(api.requests.isEmpty())
            assertEquals("vft-1", item.getJSONObject("payment_data").getString("vault_vendor_token_id"))
            assertEquals("3ds-tx", item.getJSONObject("payment_data").getString("three_ds_server_trans_id"))
            assertFalse(item.getJSONObject("partner_data").has("session"))
        }
    }

    @Test
    fun `a PSP without a 3DS step validates as before`() = runBlocking {
        FakePaymentApi().use { api ->
            val item = prevalidate(context(api, "dalenys", FakeRunner()))

            assertTrue(api.requests.isEmpty())
            assertEquals("vft-1", item.getJSONObject("payment_data").getString("vault_vendor_token_id"))
        }
    }

    @Test
    fun `a refused 3ds init fails the attempt before validate`() {
        FakePaymentApi().use { api ->
            api.on("3ds/init") { 400 to """{"error":"BAD_REQUEST"}""" }

            assertThrows(PaymentApiException::class.java) {
                runBlocking { prevalidate(context(api, "payline", FakeRunner())) }
            }
            assertTrue(api.requests.none { it.path.endsWith("/validate") })
        }
    }

    private val cardinalDdc = """{"step_id": 7, "plugin_result": {"logs": {
          "redirection_url": "https://centinelapistag.cardinalcommerce.com/V1/Cruise/Collect",
          "redirection_json": "{\"JWT\":\"ddc-jwt\"}"}}}"""

    private val profileCompleted = FrameMessage(
        "https://centinelapistag.cardinalcommerce.com",
        """{"MessageType":"profile.completed","SessionId":"0_cs","Status":true}""",
    )

    @Test
    fun `cybersource sends init, then 3ds init, and validates on the 3ds init step with Cardinal's SessionId`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("init", """{"step_id": 3, "status": {"state": "SUCCESS"}}""")
            api.respond("3ds/init", cardinalDdc)

            val item = prevalidate(context(api, "cybersource", FakeRunner(profileCompleted)))

            val paths = api.requests.map { it.path.substringAfter("/sessions/s-1/") }
            assertEquals("web's skipInit: false, then preValidate", listOf("init", "3ds/init"), paths)
            val init = api.requests.first().json
            assertEquals("purse", init.getJSONObject("payment_data").getString("vault_vendor"))
            assertFalse("the init carries no card", init.getJSONObject("payment_data").has("vault_vendor_token_id"))
            assertEquals("ua", init.getJSONObject("partner_data").getJSONObject("browser").getString("user_agent"))
            assertFalse("web's /3ds/init names no step", api.requests[1].json.has("step_id"))
            assertEquals("a step that is not /3ds/init's answers 412", 7, item.getInt("step_id"))
            assertEquals("0_cs", item.getJSONObject("partner_data").getString("session"))
            assertFalse(item.getJSONObject("payment_data").has("vault_vendor_token_id"))
        }
    }

    @Test
    fun `a cybersource Cardinal message other than a successful profile completion is not the session`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("init", """{"step_id": 3}""")
            api.respond("3ds/init", cardinalDdc)
            val failed =
                FrameMessage("https://centinelapistag.cardinalcommerce.com", """{"MessageType":"profile.completed","Status":false}""")

            val item = prevalidate(context(api, "cybersource", FakeRunner(failed)))

            assertTrue(item.getJSONObject("partner_data").isNull("session"))
        }
    }

    @Test
    fun `cybersource keeps its init under Purse 3DS, and a saved card without CVV still gets it`() = runBlocking {
        FakePaymentApi().use { api ->
            api.respond("init", """{"step_id": 3}""")

            val purse3ds = prevalidate(context(api, "cybersource", FakeRunner(), vendor = "NETCETERA"))
            assertEquals(3, purse3ds.getInt("step_id"))
            assertEquals("vft-1", purse3ds.getJSONObject("payment_data").getString("vault_vendor_token_id"))

            val noCvv = context(api, "cybersource", FakeRunner(), token = PayToken(value = "tok-9", requiresCvv = false))
                .let { it.copy(collected = it.collected - CardPlugin.COLLECTED_TOKEN) }
            assertEquals(3, prevalidate(noCvv).getInt("step_id"))
            assertEquals("tok-9", api.requests.last().json.getJSONObject("payment_data").getString("token"))
            assertTrue("no vault token, no 3ds init", api.requests.none { it.path.endsWith("/3ds/init") })
        }
    }
}
