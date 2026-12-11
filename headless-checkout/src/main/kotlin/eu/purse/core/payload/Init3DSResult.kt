// Web: packages/sdk/src/API/types.ts `Init3DSData` (same shape as `InitData`)
// Same: `step_id` and `plugin_result.logs`, the PSP's device-data collection request.
// Differs: raw JSON kept; only what the card plugin reads is typed.
package eu.purse.core.payload

import org.json.JSONObject

/**
 * The `POST /3ds/init` answer: the transaction [stepId] and the PSP's [logs] — for a fingerprint
 * PSP the 3DS Method / device-data collection request (`redirection_url` + `redirection_json`) the
 * client posts in a hidden frame before `/validate`. Logs are absent when the PSP needs no
 * collection (payline's frictionless test card).
 */
internal data class Init3DSResult(
    val stepId: Int?,
    val logs: JSONObject?,
    val raw: JSONObject,
) {
    companion object {
        fun fromJson(json: JSONObject): Init3DSResult = Init3DSResult(
            stepId = json.opt("step_id").let { it as? Number }?.toInt(),
            logs = json.optJSONObject("plugin_result")?.optJSONObject("logs"),
            raw = json,
        )
    }
}
