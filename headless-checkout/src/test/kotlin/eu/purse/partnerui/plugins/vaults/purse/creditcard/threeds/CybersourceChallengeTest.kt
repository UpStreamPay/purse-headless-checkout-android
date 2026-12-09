package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.payload.ValidationResult
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web's `cybersourceExternal3DS.get3DSRedirection` and `matchChallengeEnd` (SDK-12710). */
class CybersourceChallengeTest {

    private val next = "https://api.purse-test.com/payment/v2/client-sessions/s-1/redirection"

    private fun validate(logs: JSONObject) = ValidationResult.fromJson(
        JSONObject()
            .put("global_status", "SUCCESS")
            .put("redirection", JSONObject().put("url", next))
            .put(
                "results",
                org.json.JSONArray().put(
                    JSONObject().put("partner", "cybersource").put("method", "creditcard")
                        .put("plugin_result", JSONObject().put("logs", logs)),
                ),
            ),
    )

    private fun prepare(logs: JSONObject) = runBlocking { CybersourceChallenge.prepare(validate(logs), "creditcard", next, null) }

    private fun returnPage(json: String) = Base64.getEncoder().encodeToString(json.toByteArray())

    private val cardinal = "https://centinelapistag.cardinalcommerce.com"
    private val testCdn = "https://cdn.purse-test.com"

    private fun ends(origin: String, data: String) = CybersourceChallenge.ends(FrameMessage(origin, data))

    @Test
    fun `a StepUp JWT opens the StepUp form in a frame for up to 600 s`() {
        val stepUp = JSONObject()
            .put("redirection_url", "https://centinelapistag.cardinalcommerce.com/V2/Cruise/StepUp")
            .put("redirection_json", """{"JWT":"step-up-jwt"}""")
            .put("iframe_size", "02")

        val frame = (prepare(stepUp) as AfterValidate.Show).challenge as ThreeDSChallenge.Frame

        assertEquals("https://centinelapistag.cardinalcommerce.com/V2/Cruise/StepUp", frame.url)
        assertEquals("step-up-jwt", frame.fields.getString("JWT"))
        assertEquals(ThreeDSChallenge.FrameEnd.CYBERSOURCE, frame.end)
        assertEquals(600_000L, frame.timeoutMs)
        assertEquals(next, frame.nextUrl)
    }

    @Test
    fun `no StepUp JWT is frictionless - on to the redirection`() {
        assertEquals(AfterValidate.Continue(next), prepare(JSONObject()))
        assertEquals(AfterValidate.Continue(next), prepare(JSONObject().put("redirection_json", """{"JWT":"j"}""")))
    }

    @Test
    fun `the Purse CDN return page or Cardinal's stepUp error ends the challenge`() {
        val back = returnPage("""{"source":"purse-return","params":{"status":"ok"}}""")
        assertTrue(ends(testCdn, back))
        assertTrue(ends("https://cdn.purse-secure.com", back))
        assertTrue(ends(cardinal, """{"MessageType":"stepUp.error"}"""))
    }

    @Test
    fun `anything else keeps the challenge open`() {
        val back = returnPage("""{"source":"purse-return","params":{}}""")
        assertFalse("not a Purse CDN", ends("https://evil.example", back))
        assertFalse("no params", ends(testCdn, returnPage("""{"source":"purse-return"}""")))
        assertFalse("another source", ends(testCdn, returnPage("""{"source":"x","params":{}}""")))
        assertFalse(ends(cardinal, """{"MessageType":"stepUp.started"}"""))
        assertFalse("look-alike host", ends("https://evilcardinalcommerce.com", """{"MessageType":"stepUp.error"}"""))
    }
}
