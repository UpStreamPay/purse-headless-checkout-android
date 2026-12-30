// Web: packages/partner-ui/src/plugins/vaults/purse/creditcard/threeDS.ts (+ bridge.ts `postValidate`)
// Same: the gate on `three_ds_settings.vendor`; `authentication.challenge_data` read before any
//       redirection; a challenge's outcome taken from what Orchestration reads back, never the device.
// Differs: the challenge is native (Netcetera Mobile SDK, through Secure Fields' `challenge()`), not
//          an iframe; its outcome is mapped to a `PaymentOutcome` instead of a success / failure URL.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.payload.PaymentStatus
import eu.purse.core.payload.ValidationResult
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PaymentOutcome
import eu.purse.securefields.threeds.ThreeDSChallengeResult
import eu.purse.securefields.threeds.ThreeDSError
import org.json.JSONObject

/**
 * Purse's own 3-D Secure in the app channel (Netcetera, `deviceChannel 01`), as the card plugin runs
 * it on a session whose `three_ds_settings.vendor` Purse hosts — orchestration-api
 * `doc/3DS/13-3DS-app-sdk-integration.md` §5a. Secure Fields does the 3DS work (versioning, the
 * EMVCo transaction, the native challenge, `POST /v2/3ds/challenge-result`); this object holds the
 * card plugin's rules around it, free of Android and SDK state so they can be tested on the JVM.
 */
internal object PurseThreeDS {

    /** Web's `isPurseThreeDS`: Purse, not the PSP, authenticates this session's cards. */
    fun isActive(context: PartnerUiContext): Boolean = context.session.threeDsSettings?.isPurseHosted == true

    /**
     * `authentication.challenge_data` of a `C` verdict, verbatim (base64url, opaque) — or `null` for
     * any other answer. Orchestration never sends `"challenge_data": null`, only an absent key.
     */
    fun challengeData(answer: ValidationResult): String? =
        answer.raw.optJSONObject("authentication")
            ?.takeIf { it.has("challenge_data") }
            ?.optString("challenge_data")
            ?.takeIf { it.isNotBlank() }

    /**
     * The outcome of a challenge, from what `POST /v2/3ds/challenge-result` read back on the server
     * (never the device-side callback). [answer] is the `/validate` answer the challenge followed:
     * the session's one validation is spent, so nothing here ends as a failed attempt.
     *
     * - `SETTLED` with a terminal authorization — or a failed authentication — is the payment's
     *   verdict: [PaymentOutcome.Completed], `SUCCESS` when authorized, a refusal otherwise, as every
     *   other `/validate` refusal (SDK-12920).
     * - `SETTLED` still waiting on the authorization, `PENDING` (the results push lost its race) and
     *   `REJECTED` (no usable correlation) are normal endings with no verdict on the device:
     *   [PaymentOutcome.ReturnedFromRedirect], which the merchant confirms from its backend. Nothing
     *   on the device polls for more.
     */
    fun outcomeOf(answer: ValidationResult, challenge: ThreeDSChallengeResult): PaymentOutcome {
        if (challenge.result != ThreeDSChallengeResult.Outcome.SETTLED) return PaymentOutcome.ReturnedFromRedirect(null)
        val status = when {
            challenge.authorizationStatus == AUTHORIZED -> PaymentStatus.SUCCESS
            challenge.authorizationStatus == ERROR -> PaymentStatus.ERROR
            challenge.authorizationStatus in REFUSALS -> PaymentStatus.FAILED
            challenge.authenticationStatus == AUTHENTICATION_FAILURE -> PaymentStatus.FAILED
            else -> return PaymentOutcome.ReturnedFromRedirect(null)
        }
        val raw = JSONObject(answer.raw.toString()).put("global_status", status.wireValue)
        challenge.authenticationStatus?.let { raw.put("authentication", JSONObject().put("status", it)) }
        challenge.authorizationStatus?.let { raw.put("authorization", JSONObject().put("status", it)) }
        challenge.paymentId?.let { raw.put("payment_id", it) }
        return PaymentOutcome.Completed(ValidationResult.fromJson(raw))
    }

    /**
     * Whether a Secure Fields 3DS error says Purse 3DS cannot run at all for this checkout — no 3DS
     * artifact, no app SDK configuration or gateway key, the entity's 3DS configuration incomplete on
     * Purse's side ("do not retry"): a card form that will never pay on this session. A card the
     * issuer does not enrol, a network blip, or the 3DS SDK failing to start (it can time out
     * offline; Secure Fields retries it on every submit) is not: the shopper may retry the form.
     */
    fun isIntegrationError(error: ThreeDSError): Boolean =
        error is ThreeDSError.ProviderUnavailable ||
            error is ThreeDSError.ConfigurationMissing ||
            error is ThreeDSError.ApiKeyMissing ||
            error is ThreeDSError.NotConfigured

    /**
     * Whether [error] retires the card method for the session: an [isIntegrationError], or the 3DS
     * SDK failing to start [INIT_FAILURES_BEFORE_RETIRING] times in a row. One failed start may be a
     * timeout offline, which a retry fixes; a bad or expired SDK key fails every time, and the form
     * must not offer an endless retry. [consecutiveInitFailures] includes this one.
     */
    fun retiresMethod(error: ThreeDSError, consecutiveInitFailures: Int): Boolean =
        isIntegrationError(error) ||
            (error is ThreeDSError.InitializationFailed && consecutiveInitFailures >= INIT_FAILURES_BEFORE_RETIRING)

    /** Failed 3DS SDK starts in a row after which the card method is retired. */
    const val INIT_FAILURES_BEFORE_RETIRING = 2

    /**
     * Whether a Purse 3DS item carries what `/validate` needs — the transaction Secure Fields
     * versioned, collected by the card coordinator's `submit()`.
     */
    fun hasTransaction(collected: Map<String, Any?>, transIdKey: String, sdkKey: String): Boolean =
        collected[transIdKey] is String && collected[sdkKey] is JSONObject

    private const val AUTHORIZED = "AUTHORIZED"
    private const val ERROR = "ERROR"
    private val REFUSALS = setOf("REFUSED", "ABORTED")
    private const val AUTHENTICATION_FAILURE = "FAILURE"
}
