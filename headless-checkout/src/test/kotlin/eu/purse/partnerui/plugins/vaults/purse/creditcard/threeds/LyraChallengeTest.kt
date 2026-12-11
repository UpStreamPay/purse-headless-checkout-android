package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.api.PaymentApiClient
import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.ValidationResult
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import eu.purse.core.session.LegacyPaymentSession
import eu.purse.core.session.ThreeDsSettings
import eu.purse.partnerui.PartnerUiContext
import java.math.BigDecimal
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web's `getLyraExternal3DS` and the headless `postValidation` gate, for the Lyra family (SDK-12710). */
class LyraChallengeTest {

    private val confirmation = "https://api.purse-test.com/payment/v2/client-sessions/s-1/redirection"
    private val authenticationUrl = "https://api.payzen.eu/api-payment/V4/Charge/Public/Authenticate/Payment/Session/abc"

    private fun validate(
        partner: String = "payzen",
        status: String = "SUCCESS",
        logs: String = """{"publicKey":"46159667:testpublickey_x","authenticationUrl":"$authenticationUrl"}""",
        redirection: String? = confirmation,
    ) = ValidationResult.fromJson(
        JSONObject(
            """
            {"global_status": "$status",
             ${redirection?.let { "\"redirection\": {\"url\": \"$it\"}," } ?: ""}
             "results": [{"partner": "$partner", "method": "creditcard", "plugin_result": {"logs": $logs}}]}
            """.trimIndent(),
        ),
    )

    private fun context(partner: String = "payzen", vendor: String? = "PARTNER") = PartnerUiContext(
        partner = Partner.fromWire(partner),
        method = Method.CreditCard,
        session = LegacyPaymentSession(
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
        ),
        amount = BigDecimal("4.80"),
        api = PaymentApiClient("k", "https://api.example", "e", "s-1"),
    )

    private fun after(result: ValidationResult, context: PartnerUiContext): AfterValidate? =
        runBlocking { External3DSRegistry.challengeAfter(result, context, runner = null, environment = PurseEnvironment.TEST) }

    private fun lyra(result: ValidationResult, context: PartnerUiContext): ThreeDSChallenge.Lyra =
        (after(result, context) as AfterValidate.Show).challenge as ThreeDSChallenge.Lyra

    @Test
    fun `a SUCCESS answer with an authenticationUrl opens the brand's KrAuthenticate, then the redirection`() {
        val challenge = lyra(validate(), context())

        assertEquals("https://static.payzen.eu/static/js/authenticate-client/V1.0/kr-authenticate.umd.js", challenge.scriptUrl)
        assertEquals("46159667:testpublickey_x", challenge.publicKey)
        assertEquals(authenticationUrl, challenge.operationUrl)
        assertEquals(confirmation, challenge.nextUrl)
    }

    @Test
    fun `every brand of the family gets its own static host`() {
        listOf("lyra", "payzen", "sogecommerce", "systempay", "scellius").forEach { brand ->
            val challenge = lyra(validate(partner = brand), context(partner = brand))
            assertEquals(LyraChallenge.endpoints.getValue(brand), challenge.scriptUrl.substringBefore("/static/js"))
        }
    }

    @Test
    fun `no step without an authenticationUrl, a SUCCESS, a redirection, or on Purse 3DS`() {
        assertNull("frictionless answer", after(validate(logs = "{}"), context()))
        assertNull("web's postValidation gate", after(validate(status = "FAILED"), context()))
        assertNull("nowhere to go on to", after(validate(redirection = null), context()))
        assertNull("Purse 3DS replaces it", after(validate(), context(vendor = "NETCETERA")))
        val dalenys = after(validate(partner = "dalenys"), context(partner = "dalenys"))
        assertNull("a PSP without the step", dalenys)
    }

    @Test
    fun `the page loads only the brand's script and keeps the API's values inside their strings`() {
        val page = LyraChallenge.page(
            ThreeDSChallenge.Lyra(
                scriptUrl = LyraChallenge.scriptUrl("payzen")!!,
                publicKey = "pk\"</script><script>alert(1)</script>",
                operationUrl = "https://api.payzen.eu/x'<!--",
                nextUrl = confirmation,
            ),
        )

        assertEquals(1, Regex("<script src=").findAll(page).count())
        assertTrue(page.contains("""<script src="https://static.payzen.eu/static/js/authenticate-client/V1.0/kr-authenticate.umd.js""""))
        assertEquals("the page's own three scripts only", 3, Regex("</script>").findAll(page).count())
        assertTrue("no markup the HTML parser acts on", !page.contains("<!--"))
    }

    @Test
    fun `the registry keys a PSP's step on partner and method, as web's vaultExtras`() {
        org.junit.Assert.assertNotNull(External3DSRegistry.forMethod("payzen", "creditcard"))
        org.junit.Assert.assertNull(External3DSRegistry.forMethod("payzen", "bancontact"))
        org.junit.Assert.assertNull(External3DSRegistry.forMethod("dalenys", "creditcard"))
    }
}
