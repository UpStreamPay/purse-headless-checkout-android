// Web: packages/partner-ui/src/plugins/partners/cybersource-creditcard/external3DS.ts (`get3DSRedirection`)
// Same: no StepUp JWT in the card item's logs, frictionless: on to `redirection.url`; else the
//       StepUp form (`redirection_url` + the fields of `redirection_json`) in a frame, ended by the
//       Purse CDN return page's `purse-return` message or Cardinal's `stepUp.error`, or 600 s.
// Differs: full screen instead of a dialog sized by `iframe_size`.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.ValidationResult
import java.net.URI
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/** Cybersource's StepUp challenge after `/validate`. */
internal object CybersourceChallenge : Challenge {

    /** Web's `CHALLENGE_TIMEOUT_MS`. */
    const val CHALLENGE_TIMEOUT_MS = 600_000L

    /** Web's `RETURN_ORIGINS_BY_ENV`: the CDNs whose return page may end the StepUp, per environment. */
    fun returnOrigins(environment: PurseEnvironment): List<String> = when (environment) {
        PurseEnvironment.PRODUCTION -> listOf("https://cdn.purse-secure.com")
        PurseEnvironment.SANDBOX -> listOf("https://cdn.purse-sandbox.com")
        PurseEnvironment.TEST, PurseEnvironment.DEVELOPMENT -> listOf("https://cdn.purse-test.com", "https://cdn.purse-dev.com")
    }

    override suspend fun prepare(
        result: ValidationResult,
        method: String,
        nextUrl: String,
        runner: ThreeDSRunner?,
        environment: PurseEnvironment,
    ): AfterValidate {
        val logs = result.pluginLogs("cybersource", method)
        val json = logs?.optString("redirection_json").orEmpty()
        val url = logs?.optString("redirection_url").orEmpty()
        if (json.isEmpty() || url.isEmpty()) return AfterValidate.Continue(nextUrl)
        val fields = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return AfterValidate.Continue(nextUrl)
        }
        return AfterValidate.Show(
            ThreeDSChallenge.Frame(
                url = url,
                fields = fields,
                end = ThreeDSChallenge.FrameEnd.CYBERSOURCE,
                timeoutMs = CHALLENGE_TIMEOUT_MS,
                returnOrigins = returnOrigins(environment),
                nextUrl = nextUrl,
            ),
        )
    }

    /**
     * Web's `matchChallengeEnd`: Cardinal's `stepUp.error`, or the return page's message from one of
     * [returnOrigins], the session environment's CDNs.
     */
    fun ends(message: FrameMessage, returnOrigins: List<String>): Boolean {
        if (isCardinal(message.origin)) {
            return Fingerprints.cardinalMessage(message.data)?.optString("MessageType") == "stepUp.error"
        }
        return message.origin in returnOrigins && isReturnPageMessage(message.data)
    }

    private fun isCardinal(origin: String): Boolean {
        val host = runCatching { URI(origin).host }.getOrNull() ?: return false
        return host == "cardinalcommerce.com" || host.endsWith(".cardinalcommerce.com")
    }

    /** Web's `decodeReturnPageMessage`: base64 UTF-8 JSON `{source: "purse-return", params: {…}}`. */
    fun isReturnPageMessage(data: String): Boolean {
        val payload = try {
            JSONObject(String(Base64.getDecoder().decode(data), Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: JSONException) {
            return false
        }
        return payload.optString("source") == "purse-return" && payload.optJSONObject("params") != null
    }
}
