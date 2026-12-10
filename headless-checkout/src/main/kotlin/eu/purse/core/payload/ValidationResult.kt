// Web: packages/model /validate response
// Same: `global_status` + optional `redirection`.
// Differs: raw JSON kept for the redirect resolver.
package eu.purse.core.payload

import org.json.JSONObject

/**
 * The `/validate` response — the typed Kotlin analog of web's `ValidationResultData`
 * (`packages/sdk/src/API/types.ts`): the overall [globalStatus], an optional [redirection] the
 * merchant must follow (3-D Secure, PayPal approval, …), and the [raw] body for anything a plugin's
 * `postValidation` still needs to inspect. JSON stays at the edge.
 */
data class ValidationResult(
    val globalStatus: String,
    val redirection: Redirection?,
    val raw: JSONObject,
) {
    /** [globalStatus] as the typed [PaymentStatus]; `UNKNOWN` for a value this SDK does not know. */
    val status: PaymentStatus get() = PaymentStatus.fromWire(globalStatus)

    /** Web treats `global_status === SUCCESS` as the go-ahead for post-validation. */
    val isSuccess: Boolean get() = status == PaymentStatus.SUCCESS

    /**
     * `results[].plugin_result.logs` of the item for [partner] / [method], or `null` — where a PSP
     * leaves what the client's next step needs (a 3-D Secure challenge form, Lyra's
     * `authenticationUrl`). Web's `getPartnerMethodFromList(…).plugin_result.logs`.
     */
    internal fun pluginLogs(partner: String, method: String): JSONObject? {
        val results = raw.optJSONArray("results") ?: return null
        return (0 until results.length())
            .mapNotNull { results.optJSONObject(it) }
            .firstOrNull { it.optString("partner") == partner && it.optString("method") == method }
            ?.optJSONObject("plugin_result")
            ?.optJSONObject("logs")
    }

    data class Redirection(
        val shouldSubmitWidget: Boolean,
        val url: String?,
        val form: String?,
        val name: String?,
    )

    companion object {
        fun fromJson(json: JSONObject): ValidationResult {
            val redirection = json.optJSONObject("redirection")?.let {
                Redirection(
                    shouldSubmitWidget = it.optBoolean("should_submit_widget", false),
                    url = it.optString("url").takeIf(String::isNotBlank),
                    form = it.optString("form").takeIf(String::isNotBlank),
                    name = it.optString("name").takeIf(String::isNotBlank),
                )
            }
            return ValidationResult(
                globalStatus = json.optString("global_status"),
                redirection = redirection,
                raw = json,
            )
        }
    }
}
