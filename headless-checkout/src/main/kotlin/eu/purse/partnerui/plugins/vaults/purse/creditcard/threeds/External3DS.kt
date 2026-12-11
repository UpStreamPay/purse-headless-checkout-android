// Web: packages/partner-ui/src/plugins/vaults/vaultExtras.ts (`external3DS`) + types.ts
// Same: per-PSP 3-D Secure step of a Purse-vault card on a session without Purse 3DS — a device-data
//       collection between `/3ds/init` and `/validate` (`preValidate`), its result sent as
//       `partner_data.session`; a visible step after a SUCCESS `/validate` (`get3DSRedirection`).
// Differs: keyed on the wire values of partner and method, as web's partner → method mapping (every
//          PSP here is `Partner.Other`); the browser half runs through a [ThreeDSRunner].
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.Init3DSResult
import eu.purse.core.payload.ValidationResult
import eu.purse.partnerui.PartnerUiContext
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

/** What a PSP adds to the Purse-vault card flow for its own 3-D Secure. */
internal class External3DS(
    /** Web's `preValidate`: `/3ds/init`, then this collection, before `/validate`. */
    val fingerprint: Fingerprint? = null,
    /** Web's `get3DSRedirection`: a step after a SUCCESS `/validate`, before its redirection. */
    val challenge: Challenge? = null,
    /** Web's `skipInit: false`: the vault card's `/init` before anything else (Cybersource). */
    val needsInit: Boolean = false,
)

/**
 * A PSP's device-data collection. Gets the `/3ds/init` answer and a runner (absent when no card form
 * is mounted to lend one); returns what `/validate` carries as `partner_data.session`, or `null`.
 */
internal fun interface Fingerprint {
    suspend fun collect(init: Init3DSResult, runner: ThreeDSRunner?): String?
}

/**
 * A PSP's step after `/validate`, for the card item ([method]) of [result], with [nextUrl]
 * (`redirection.url`) to go on to, on the session's [environment]. May run a hidden part first
 * through [runner] (axepta's 3DS Method). Returns `null` when this answer needs no step — the
 * redirection is then followed as for any card.
 */
internal fun interface Challenge {
    suspend fun prepare(
        result: ValidationResult,
        method: String,
        nextUrl: String,
        runner: ThreeDSRunner?,
        environment: PurseEnvironment,
    ): AfterValidate?
}

/** What a PSP's step after `/validate` leads to. */
internal sealed interface AfterValidate {
    /** Show [challenge], then go on to its `nextUrl`. */
    data class Show(val challenge: ThreeDSChallenge) : AfterValidate

    /** The step ran without anything to show (a frictionless 3DS Method): go on to [nextUrl]. */
    data class Continue(val nextUrl: String) : AfterValidate
}

/** Web's `vaultExtras` mapping, reduced to the PSPs with an `external3DS`: each on its `creditcard` only. */
internal object External3DSRegistry {

    private const val CREDITCARD = "creditcard"

    private val byPartner: Map<String, Map<String, External3DS>> = (
        mapOf(
            "payline" to External3DS(fingerprint = Fingerprints.payline),
            "centralpay" to External3DS(fingerprint = Fingerprints.centralpay),
            "worldpay" to External3DS(fingerprint = Fingerprints.worldpay),
            "axepta" to External3DS(challenge = AxeptaChallenge),
            "cybersource" to External3DS(fingerprint = Fingerprints.cybersource, challenge = CybersourceChallenge, needsInit = true),
        ) + LyraChallenge.endpoints.keys.associateWith { External3DS(challenge = LyraChallenge.challengeFor(it)) }
        ).mapValues { (_, external) -> mapOf(CREDITCARD to external) }

    /** The 3DS step of [partnerWireValue]'s [methodWireValue] in the Purse vault, or `null` when it has none. */
    fun forMethod(partnerWireValue: String, methodWireValue: String): External3DS? =
        byPartner[partnerWireValue]?.get(methodWireValue)

    /**
     * The step to run after [result] for the card of [context], or `null` to follow the answer as
     * usual. Web runs a PSP's `get3DSRedirection` only after a SUCCESS `/validate` (the headless
     * `postValidation` gate), never on a Purse 3DS session, and only with a `redirection.url` to go
     * on to.
     */
    suspend fun challengeAfter(
        result: ValidationResult,
        context: PartnerUiContext,
        runner: ThreeDSRunner?,
        environment: PurseEnvironment,
    ): AfterValidate? {
        if (!result.isSuccess) return null
        if (context.session.threeDsSettings?.isPurseHosted == true) return null
        val step = forMethod(context.partner.wireValue, context.method.wireValue)?.challenge ?: return null
        val nextUrl = result.redirection?.url ?: return null
        return step.prepare(result, context.method.wireValue, nextUrl, runner, environment)
    }
}

/** The fingerprint PSPs of web's `vaultExtras`, each its `external3DS.preValidate`. */
internal object Fingerprints {

    /**
     * Web's `paylineExternal3DS`: the 3DS Method in a hidden frame; the notification page's
     * base64 message carrying `threeDSServerTransID` is the session, sent as received.
     */
    val payline = Fingerprint { init, runner ->
        val request = methodCollection(init) ?: return@Fingerprint null
        (runner?.collectInHiddenFrame(request, ::threeDSMethodNotification) as? HiddenFrameOutcome.Accepted)?.value
    }

    /**
     * Web's `centralPayExternal3DS`: the same 3DS Method, waited for — message, the frame leaving its
     * blank page (centralpay's notification answers 204, so no `load` follows), or the timeout — and
     * its result discarded: `/validate` carries `session: null`.
     */
    val centralpay = Fingerprint { init, runner ->
        val request = methodCollection(init)?.copy(listenForNavigation = true) ?: return@Fingerprint null
        runner?.collectInHiddenFrame(request, ::threeDSMethodNotification)
        null
    }

    /**
     * Web's `worldpayExternal3DS`: Cardinal's device-data collection (`V1/Cruise/Collect`, a JWT);
     * its message's `SessionId` is the session.
     */
    val worldpay = Fingerprint { init, runner ->
        val request = methodCollection(init) ?: return@Fingerprint null
        val outcome = runner?.collectInHiddenFrame(request) { cardinalMessage(it.data)?.optString("SessionId")?.ifEmpty { null } }
        (outcome as? HiddenFrameOutcome.Accepted)?.value
    }

    /**
     * Web's `cybersourceExternal3DS.preValidate`: Cardinal's device-data collection; a successful
     * `profile.completed` message gives the session — its `SessionId`, or `profile.completed`.
     */
    val cybersource = Fingerprint { init, runner ->
        val request = methodCollection(init) ?: return@Fingerprint null
        val outcome = runner?.collectInHiddenFrame(request) { message ->
            cardinalMessage(message.data)
                ?.takeIf { it.optString("MessageType") == "profile.completed" && it.optBoolean("Status") }
                ?.let { it.optString("SessionId").ifEmpty { "profile.completed" } }
        }
        (outcome as? HiddenFrameOutcome.Accepted)?.value
    }

    /**
     * The collection `/3ds/init` asked for: `logs.redirection_url` and the fields of
     * `logs.redirection_json`. `null` — no collection, as web — when either is missing or the JSON
     * does not parse.
     */
    fun methodCollection(init: Init3DSResult): HiddenFrameRequest? {
        val url = init.logs?.optString("redirection_url").orEmpty()
        val json = init.logs?.optString("redirection_json").orEmpty()
        if (url.isEmpty() || json.isEmpty()) return null
        val fields = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return null
        }
        return HiddenFrameRequest(url = url, fields = fields)
    }

    /**
     * Web's default fingerprint extractor: a base64 JSON message with a `threeDSServerTransID` —
     * the 3DS Method notification — is returned as is.
     */
    fun threeDSMethodNotification(message: FrameMessage): String? {
        val decoded = try {
            JSONObject(String(Base64.getDecoder().decode(message.data), Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: JSONException) {
            return null
        }
        return message.data.takeIf { decoded.has("threeDSServerTransID") }
    }

    /** Web's `parseCardinalMessage`: Cardinal posts JSON (the host page stringifies an object). */
    fun cardinalMessage(data: String): JSONObject? = try {
        JSONObject(data)
    } catch (_: JSONException) {
        null
    }
}
