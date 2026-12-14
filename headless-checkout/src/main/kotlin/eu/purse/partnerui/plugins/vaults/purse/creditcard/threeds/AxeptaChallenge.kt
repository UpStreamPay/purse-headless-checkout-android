// Web: packages/partner-ui/src/plugins/partners/axepta-creditcard/external3DS.ts
// Same: after a SUCCESS /validate, the 3DS Method from the card item's logs in a hidden frame
//       (45 s), whose base64 answer carries the AReq outcome; a challenge (`acsURL` + `creq`) when
//       the issuer asks, waited for up to 600 s; then `redirection.url` in every case.
// Differs: the challenge shows full screen in ThreeDSChallengeActivity, not in a dialog or popup.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import android.util.Log
import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.ValidationResult
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/** Axepta's 3-D Secure after `/validate` (web's `axeptaExternal3DS.get3DSRedirection`). */
internal object AxeptaChallenge : Challenge {

    /** Web's `METHOD_TIMEOUT_MS`: Axepta answers the 3DS Method with the AReq outcome, slower than EMVCo's 10 s. */
    const val METHOD_TIMEOUT_MS = 45_000L

    /** Web's `CHALLENGE_TIMEOUT_MS`. */
    const val CHALLENGE_TIMEOUT_MS = 600_000L

    override suspend fun prepare(
        result: ValidationResult,
        method: String,
        nextUrl: String,
        runner: ThreeDSRunner?,
        environment: PurseEnvironment,
    ): AfterValidate {
        val request = methodRequest(result.pluginLogs("axepta", method)) ?: return AfterValidate.Continue(nextUrl)
        val outcome = runner?.collectInHiddenFrame(request) { threeDSResponse(it.data)?.toString() }
        if (outcome !is HiddenFrameOutcome.Accepted) {
            // Web reports `axeptaThreeDSTimeout` and lets the backend decide at the redirection.
            Log.w(TAG, "axepta 3DS Method ended without an answer: $outcome")
            return AfterValidate.Continue(nextUrl)
        }
        val response = JSONObject(outcome.value)
        val acsUrl = response.optString("acsURL")
        val creq = response.optString("base64EncodedChallengeRequest")
        if (acsUrl.isEmpty() || creq.isEmpty()) return AfterValidate.Continue(nextUrl)
        return AfterValidate.Show(
            ThreeDSChallenge.Frame(
                url = acsUrl,
                fields = JSONObject().put("creq", creq),
                end = ThreeDSChallenge.FrameEnd.AXEPTA,
                timeoutMs = CHALLENGE_TIMEOUT_MS,
                nextUrl = nextUrl,
            ),
        )
    }

    /**
     * The 3DS Method web's `createIframeAndInit3DSMethod` posts: `threeDSMethodData` (from
     * `logs.redirection_json`) to `logs.redirection_url`, answered by the frame itself. `null` when
     * the logs do not carry it.
     */
    fun methodRequest(logs: JSONObject?): HiddenFrameRequest? {
        val url = logs?.optString("redirection_url").orEmpty()
        val data = try {
            JSONObject(logs?.optString("redirection_json").orEmpty()).optString("threeDSMethodData")
        } catch (_: JSONException) {
            ""
        }
        if (url.isEmpty() || data.isEmpty()) return null
        return HiddenFrameRequest(
            url = url,
            fields = JSONObject().put("threeDSMethodData", data),
            onlyFromFrame = true,
            timeoutMs = METHOD_TIMEOUT_MS,
        )
    }

    /**
     * Web's `parseThreeDSMessage`: Axepta's base64 JSON answer, with a `PayID` or a
     * `base64EncodedChallengeRequest`; `null` for any other message.
     */
    fun threeDSResponse(data: String): JSONObject? {
        val decoded = try {
            JSONObject(String(Base64.getDecoder().decode(data), Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: JSONException) {
            return null
        }
        return decoded.takeIf { it.optString("PayID").isNotEmpty() || it.optString("base64EncodedChallengeRequest").isNotEmpty() }
    }

    private const val TAG = "PurseThreeDS"
}
