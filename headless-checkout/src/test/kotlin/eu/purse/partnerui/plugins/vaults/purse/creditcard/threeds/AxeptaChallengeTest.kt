package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.ValidationResult
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web's `axeptaExternal3DS.get3DSRedirection` (SDK-12710): the 3DS Method, then a challenge when asked. */
class AxeptaChallengeTest {

    private val next = "https://api.purse-test.com/payment/v2/client-sessions/s-1/redirection"

    private val methodLogs = JSONObject()
        .put("redirection_url", "https://acs.axepta.example/3ds-method")
        .put("redirection_json", """{"threeDSMethodData":"md"}""")
        .toString()

    private fun validate(logs: String = methodLogs) =
        ValidationResult.fromJson(
            JSONObject(
                """{"global_status":"SUCCESS","redirection":{"url":"$next"},
                   "results":[{"partner":"axepta","method":"creditcard","plugin_result":{"logs":$logs}}]}""",
            ),
        )

    private fun b64(json: String) = Base64.getEncoder().encodeToString(json.toByteArray())

    /** Answers the 3DS Method with [messages] through the step's own extractor. */
    private class FakeRunner(private vararg val messages: FrameMessage) : ThreeDSRunner {
        val requests = mutableListOf<HiddenFrameRequest>()

        override suspend fun collectInHiddenFrame(request: HiddenFrameRequest, accept: (FrameMessage) -> String?): HiddenFrameOutcome {
            requests += request
            return messages.firstNotNullOfOrNull(accept)?.let { HiddenFrameOutcome.Accepted(it) } ?: HiddenFrameOutcome.TimedOut
        }
    }

    private fun prepare(runner: ThreeDSRunner?, result: ValidationResult = validate()) =
        runBlocking { AxeptaChallenge.prepare(result, "creditcard", next, runner, PurseEnvironment.TEST) }

    @Test
    fun `the 3DS Method posts threeDSMethodData, waits 45 s, and only for the frame's own answer`() {
        val runner = FakeRunner()

        prepare(runner)

        val request = runner.requests.single()
        assertEquals("https://acs.axepta.example/3ds-method", request.url)
        assertEquals("md", request.fields.getString("threeDSMethodData"))
        assertEquals(45_000L, request.timeoutMs)
        assertTrue(request.onlyFromFrame)
    }

    @Test
    fun `a challenge request opens the ACS frame with creq, ended by Axepta's answer, within 600 s`() {
        val runner = FakeRunner(
            FrameMessage("https://acs.axepta.example", "not base64"),
            FrameMessage(
                "https://acs.axepta.example",
                b64("""{"acsURL":"https://acs.bank.example/creq","base64EncodedChallengeRequest":"creq-1"}"""),
            ),
        )

        val frame = (prepare(runner) as AfterValidate.Show).challenge as ThreeDSChallenge.Frame

        assertEquals("https://acs.bank.example/creq", frame.url)
        assertEquals("creq-1", frame.fields.getString("creq"))
        assertEquals(600_000L, frame.timeoutMs)
        assertEquals(next, frame.nextUrl)
        assertTrue(frame.end.ends(FrameMessage("https://acs.bank.example", b64("""{"PayID":"p-1"}""")), frame))
        assertFalse(frame.end.ends(FrameMessage("https://acs.bank.example", b64("""{"other":1}""")), frame))
    }

    @Test
    fun `a frictionless answer, a silent method or no frame goes on to the redirection`() {
        val frictionless = FakeRunner(FrameMessage("https://acs.axepta.example", b64("""{"PayID":"p-1"}""")))
        assertEquals(AfterValidate.Continue(next), prepare(frictionless))
        assertEquals("method timed out", AfterValidate.Continue(next), prepare(FakeRunner()))
        assertEquals("no WebView to run it", AfterValidate.Continue(next), prepare(runner = null))
    }

    @Test
    fun `logs without the 3DS Method go on to the redirection without a frame`() {
        val runner = FakeRunner()

        assertEquals(AfterValidate.Continue(next), prepare(runner, validate(logs = "{}")))
        assertTrue(runner.requests.isEmpty())
        assertNull(AxeptaChallenge.methodRequest(JSONObject("""{"redirection_url":"https://x","redirection_json":"not json"}""")))
    }
}
