package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.payload.PaymentStatus
import eu.purse.core.payload.ValidationResult
import eu.purse.partnerui.PaymentOutcome
import eu.purse.securefields.threeds.ThreeDSChallengeResult
import eu.purse.securefields.threeds.ThreeDSChallengeResult.Outcome
import eu.purse.securefields.threeds.ThreeDSChallengeStatus
import eu.purse.securefields.threeds.ThreeDSError
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SDK-12707 — orchestration-api doc/3DS/13 §5a (verdict table) and §7 (challenge-result). */
class PurseThreeDSTest {

    private fun answer(json: String) = ValidationResult.fromJson(JSONObject(json))

    /** A `C`: no results, no redirection, the challenge blob under `authentication`. */
    private val challengeAnswer = answer(
        """{"global_status":"WAITING","results":[],
           "authentication":{"status":"IN_PROGRESS","challenge_data":"eyJkZXZpY2VDaGFubmVsIjoiMDEifQ"}}""",
    )

    private fun challenge(
        result: Outcome,
        authentication: String? = null,
        authorization: String? = null,
    ) = ThreeDSChallengeResult(
        result = result,
        paymentId = "pay-1".takeIf { result != Outcome.REJECTED },
        authenticationStatus = authentication,
        authorizationStatus = authorization,
        reason = "UNKNOWN_TRANSACTION".takeIf { result == Outcome.REJECTED },
        challengeStatus = ThreeDSChallengeStatus.Completed("Y"),
    )

    @Test
    fun `a C carries its challenge data, verbatim`() {
        assertEquals("eyJkZXZpY2VDaGFubmVsIjoiMDEifQ", PurseThreeDS.challengeData(challengeAnswer))
    }

    @Test
    fun `a frictionless or refused verdict carries none`() {
        // Y / A: OnePay results, authentication SUCCESS.
        assertNull(PurseThreeDS.challengeData(answer("""{"global_status":"SUCCESS","authentication":{"status":"SUCCESS"}}""")))
        // N / U / R: authentication FAILURE, global_status FAILED, no results.
        assertNull(PurseThreeDS.challengeData(answer("""{"global_status":"FAILED","results":[],"authentication":{"status":"FAILURE"}}""")))
        // A partner 3DS answer has no authentication node at all.
        assertNull(PurseThreeDS.challengeData(answer("""{"global_status":"SUCCESS"}""")))
    }

    @Test
    fun `SETTLED and authorized completes as a payment`() {
        val outcome = PurseThreeDS.outcomeOf(challengeAnswer, challenge(Outcome.SETTLED, "SUCCESS", "AUTHORIZED"))

        val completed = outcome as PaymentOutcome.Completed
        assertEquals(PaymentStatus.SUCCESS, completed.status)
        assertEquals("pay-1", completed.result.raw.getString("payment_id"))
        assertEquals("SUCCESS", completed.result.raw.getJSONObject("authentication").getString("status"))
        assertFalse("the blob is not echoed back", completed.result.raw.getJSONObject("authentication").has("challenge_data"))
    }

    @Test
    fun `SETTLED with a failed authentication or a refusal completes as a refusal, like any other`() {
        listOf(
            challenge(Outcome.SETTLED, authentication = "FAILURE"),
            challenge(Outcome.SETTLED, authentication = "FAILURE", authorization = "REFUSED"),
            challenge(Outcome.SETTLED, authentication = "SUCCESS", authorization = "REFUSED"),
            challenge(Outcome.SETTLED, authentication = "SUCCESS", authorization = "ABORTED"),
        ).forEach {
            val outcome = PurseThreeDS.outcomeOf(challengeAnswer, it)
            assertEquals(it.toString(), PaymentStatus.FAILED, (outcome as PaymentOutcome.Completed).status)
        }
        val error = PurseThreeDS.outcomeOf(challengeAnswer, challenge(Outcome.SETTLED, "SUCCESS", "ERROR"))
        assertEquals(PaymentStatus.ERROR, (error as PaymentOutcome.Completed).status)
    }

    @Test
    fun `PENDING, REJECTED and an authorization still in flight hand over to the merchant backend`() {
        listOf(
            challenge(Outcome.PENDING, authentication = "IN_PROGRESS", authorization = "PENDING"),
            challenge(Outcome.REJECTED),
            challenge(Outcome.SETTLED, authentication = "SUCCESS"),
            challenge(Outcome.SETTLED, authentication = "SUCCESS", authorization = "PENDING"),
            challenge(Outcome.SETTLED, authentication = "SUCCESS", authorization = "UNCERTAIN"),
        ).forEach {
            assertEquals(it.toString(), PaymentOutcome.ReturnedFromRedirect(null), PurseThreeDS.outcomeOf(challengeAnswer, it))
        }
    }

    @Test
    fun `only an integration that cannot run Purse 3DS retires the card form`() {
        assertTrue(PurseThreeDS.isIntegrationError(ThreeDSError.ProviderUnavailable))
        assertTrue(PurseThreeDS.isIntegrationError(ThreeDSError.ConfigurationMissing))
        assertTrue(PurseThreeDS.isIntegrationError(ThreeDSError.ApiKeyMissing))
        assertTrue("Purse's side, do not retry", PurseThreeDS.isIntegrationError(ThreeDSError.NotConfigured))
        assertFalse(PurseThreeDS.isIntegrationError(ThreeDSError.CardNotEligible))
        assertFalse(PurseThreeDS.isIntegrationError(ThreeDSError.NetworkError))
        assertFalse(
            "can time out offline, retried on submit",
            PurseThreeDS.isIntegrationError(ThreeDSError.InitializationFailed("initialize timed out")),
        )
        assertFalse(PurseThreeDS.isIntegrationError(ThreeDSError.VersioningFailed(502, "urn:eu.purse:threeds:partner-error")))
    }

    @Test
    fun `a failed 3DS SDK start is retried once, the second in a row retires the method`() {
        val initFailed = ThreeDSError.InitializationFailed("initialize timed out")

        assertFalse("may be a timeout offline", PurseThreeDS.retiresMethod(initFailed, consecutiveInitFailures = 1))
        assertTrue("a bad or expired key fails every time", PurseThreeDS.retiresMethod(initFailed, consecutiveInitFailures = 2))
        assertTrue(PurseThreeDS.retiresMethod(ThreeDSError.NotConfigured, consecutiveInitFailures = 0))
        assertFalse(PurseThreeDS.retiresMethod(ThreeDSError.NetworkError, consecutiveInitFailures = 5))
    }
}
