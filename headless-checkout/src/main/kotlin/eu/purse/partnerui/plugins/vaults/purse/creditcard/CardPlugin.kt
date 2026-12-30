// Web: packages/partner-ui/src/plugins/vaults/purse/creditcard + generics/hostedfields
// Same: token from the vault into /validate with `partner_data.browser`; saved token + CVV-only token side by side;
// no /init (the bridge's `skipInit`), so /validate carries no step; the PSP's `external3DS.preValidate`
// (`/3ds/init` + device-data collection, `utils.ts` `handleExternal3ds`) on a session without Purse 3DS;
// on a Purse 3DS session the trans id Secure Fields versioned (`handleExternal3ds`, `withSavedCardThreeDS`).
// Differs: Purse 3DS sends the app channel's `partner_data.sdk` in place of `browser` (13 §5a).
// Differs: Cybersource's `skipInit: false` `/init` is sent at submit, not when the form mounts.
package eu.purse.partnerui.plugins.vaults.purse.creditcard

import eu.purse.core.payload.ItemPayload
import eu.purse.core.payload.ValidateItemPayload
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PartnerUiPlugin
import eu.purse.partnerui.plugins.generics.redirection.RedirectionMapper
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.External3DSRegistry
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.PurseThreeDS
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.ThreeDSRunner
import org.json.JSONObject

/**
 * The `purse`-vendor vault-backed card [PartnerUiPlugin] — the protocol half (pure, no
 * SecureFields types). There is no `/init`: SecureFields tokenizes without it and the Payment API
 * accepts a vault card's `/validate` without a step, so [preValidation] only builds the `/validate`
 * payload from the vault token [CardCoordinator] already collected via `PartnerUiContext.collected`.
 * This mirrors web's purse vault bridge `skipInit` (headless-checkout 3.73.0) — some PSPs refuse the
 * `/init` outright (Worldpay: "Session data doesn't meet the partner's requirements", SDK-12570).
 *
 * The interactive half (the SecureFields form, tokenization) lives in [CardCoordinator].
 */
class CardPlugin(override val partner: Partner) : PartnerUiPlugin {

    override val method: Method = Method.CreditCard

    /**
     * The headless half of web's `validateUi`: there, the plugin submits its form and reports the
     * per-field errors that block `preValidation`. Here the form lives in [CardCoordinator] (which
     * refuses to tokenize an invalid one and shows SecureFields' own field errors), so all this hook
     * can check is the outcome — a vault token means the form was submitted successfully. A saved
     * token ([PartnerUiContext.token]) that pays without a CVV needs no form at all; one that still
     * requires its CVV ([eu.purse.partnerui.PayToken.requiresCvv]) needs the CVV-only form's vault
     * token exactly like a fresh card needs the full form's.
     */
    override suspend fun validateUi(context: PartnerUiContext): Boolean {
        // Purse 3DS: nothing pays without the transaction the coordinator's submit() versioned —
        // Orchestration refuses the /validate — so its absence is the same "form never submitted"
        // refusal (a typed ValidateFailed), saved card with no CVV included.
        if (PurseThreeDS.isActive(context) &&
            !PurseThreeDS.hasTransaction(context.collected, COLLECTED_THREEDS_TRANS_ID, COLLECTED_THREEDS_SDK)
        ) {
            return false
        }
        return context.token?.requiresCvv == false || context.collected[COLLECTED_TOKEN] is String
    }

    /**
     * `partner_data.browser` ([COLLECTED_BROWSER]) rides on `/validate`, fresh card and saved token
     * alike — web's hostedfields `getItemBasePayloadFromFields`. Without it dalenys
     * refuses a token (`Missing parameter`) and a 3-D Secure PSP never opens its challenge. A saved
     * token paid with no [CardCoordinator] collected nothing, so it gets
     * [RedirectionMapper.fallbackBrowserData] instead.
     */
    override suspend fun preValidation(context: PartnerUiContext): ValidateItemPayload {
        val browser = context.collected[COLLECTED_BROWSER] as? JSONObject
            ?: RedirectionMapper.fallbackBrowserData(context.options.locale)
        val purseThreeDS = purseThreeDS(context)
        val partnerData = purseThreeDS?.partnerData ?: RedirectionMapper.partnerDataFor(browser)

        // Saved token (card-on-file): the opaque token value plus the card metadata travels straight
        // into payment_data (web's patchItemPayloadWithToken). When the token still needs its CVV,
        // the CVV-only SecureFields tokenization rides along as `vault_vendor_token_id` — the same
        // key a fresh card uses, but paired with `token` here (web's submitForResult over a token).
        context.token?.let { token ->
            val cvvVaultToken = if (token.requiresCvv) {
                context.collected[COLLECTED_TOKEN] as? String
                    ?: error("CVV vault token missing — collect the CVV with SecureFields before submitting")
            } else {
                null
            }
            val paymentData = CardMapper.buildTokenPaymentData(token, cvvVaultToken)
            purseThreeDS?.let {
                // Orchestration keys a Purse 3DS saved card on its oneWallet id, not its value (web's
                // withSavedCardThreeDS): the id is what submitSavedCard versioned.
                paymentData.put("token", token.walletTokenId ?: error("saved card without its wallet id"))
                paymentData.put("three_ds_server_trans_id", it.transId)
            }
            val item = ItemPayload(
                partner = partner,
                method = method,
                amount = context.amount,
                paymentData = paymentData,
                partnerData = partnerData,
            )
            return withExternal3DS(item, context, hasVaultToken = cvvVaultToken != null)
        }

        val vaultVendorTokenId = context.collected[COLLECTED_TOKEN] as? String
            ?: error("card vault token missing — tokenize with SecureFields before submitting")
        val bin = context.collected[COLLECTED_BIN] as? String
        val selectedNetwork = context.collected[COLLECTED_NETWORK] as? String

        val paymentData = CardMapper.buildValidatePaymentData(vaultVendorTokenId, bin, selectedNetwork)
        purseThreeDS?.let { paymentData.put("three_ds_server_trans_id", it.transId) }
        val item = ItemPayload(
            partner = partner,
            method = method,
            amount = context.amount,
            paymentData = paymentData,
            partnerData = partnerData,
        )
        return withExternal3DS(item, context, hasVaultToken = true)
    }

    /** What Secure Fields' Purse 3DS chain produced for this payment ([CardCoordinator] collects it). */
    private class PurseThreeDSData(val transId: String, sdk: JSONObject) {
        /** The app channel's block, in place of `browser`: Orchestration refuses `browser` on an app transaction. */
        val partnerData: JSONObject = JSONObject().put("sdk", sdk)
    }

    /**
     * The Purse 3DS transaction collected for this payment, on a session where Purse runs 3-D
     * Secure — `null` on any other session, which keeps `partner_data.browser` as before. A Purse
     * 3DS session without a transaction cannot pay: Orchestration refuses the `/validate`
     * (`three_ds_server_trans_id` required), so the attempt stops here.
     */
    private fun purseThreeDS(context: PartnerUiContext): PurseThreeDSData? {
        if (!PurseThreeDS.isActive(context)) return null
        val transId = context.collected[COLLECTED_THREEDS_TRANS_ID] as? String
        val sdk = context.collected[COLLECTED_THREEDS_SDK] as? JSONObject
        check(transId != null && sdk != null) { "Purse 3DS transaction missing — version the card with Secure Fields before submitting" }
        return PurseThreeDSData(transId, sdk)
    }

    /**
     * Web's `handleExternal3ds` with the PSP's `vaultExtras` (SDK-12710), for an item carrying a
     * fresh vault token ([hasVaultToken]): when the PSP has a device-data collection and the session
     * leaves 3-D Secure to the PSP (not Purse, see `ThreeDsSettings.isPurseHosted`), `POST /3ds/init`
     * with the item, run the PSP's collection, then send `/validate` with its result as
     * `partner_data.session` and without `vault_vendor_token_id` — `/3ds/init` already took the
     * token. Without the call, payline refuses the payment (`BAD_REQUEST`) and worldpay declines it
     * (SDK-12584).
     *
     * A PSP that needs `/init` (Cybersource, web's `skipInit: false`) gets it first, every time:
     * `/validate` then names a step — `/3ds/init`'s once it ran, since naming `/init`'s answers 412.
     *
     * A failed `/init` or `/3ds/init` fails the attempt before `/validate`, as on web. A collection
     * that finds nothing — no frame to run it in, a timeout, no message — still sends `/validate`,
     * with `session: null`.
     */
    private suspend fun withExternal3DS(item: ItemPayload, context: PartnerUiContext, hasVaultToken: Boolean): ItemPayload {
        val external = External3DSRegistry.forMethod(partner.wireValue, method.wireValue) ?: return item
        val initStepId = if (external.needsInit) initStep(item, context) else null
        val fingerprint = external.fingerprint
        if (fingerprint == null || !hasVaultToken || context.session.threeDsSettings?.isPurseHosted == true) {
            return item.copy(stepId = initStepId)
        }
        // Like web, `/3ds/init` gets the item without a step; only `/validate` names one.
        val init = context.api.init3DS(item.toJson())
        val runner = context.collected[COLLECTED_THREEDS_RUNNER] as? ThreeDSRunner
        val session = fingerprint.collect(init, runner)
        item.paymentData.remove("vault_vendor_token_id")
        item.partnerData.put("session", session ?: JSONObject.NULL)
        return item.copy(stepId = if (initStepId != null) init.stepId ?: initStepId else null)
    }

    /**
     * Web's hosted-fields `/init` for a bridge without `skipInit` — sent here at submit rather than
     * when the form mounts. Its `step_id`, or `null` when the answer names none.
     */
    private fun initStep(item: ItemPayload, context: PartnerUiContext): Int? {
        val paymentData = JSONObject().put("vault_vendor", "purse")
        context.token?.let { paymentData.put("token", it.value) }
        val body = JSONObject()
            .put("partner", partner.wireValue)
            .put("method", method.wireValue)
            .put("amount", context.amount)
            .put("partner_data", JSONObject().put("browser", item.partnerData.optJSONObject("browser") ?: JSONObject()))
            .put("payment_data", paymentData)
            .put("payment_preferences", JSONObject())
        return (context.api.init(body).opt("step_id") as? Number)?.toInt()
    }

    companion object {
        /** Keys [CardCoordinator] uses in `PurseHeadlessCheckout.setCollected`. */
        const val COLLECTED_TOKEN = "cardVaultToken"
        const val COLLECTED_BIN = "cardBin"
        const val COLLECTED_NETWORK = "selected_network"
        const val COLLECTED_BROWSER = "cardBrowser"

        /** Purse 3DS: Secure Fields' `threeDSServerTransID`, sent as `payment_data.three_ds_server_trans_id`. */
        internal const val COLLECTED_THREEDS_TRANS_ID = "cardThreeDSServerTransId"

        /** Purse 3DS: Secure Fields' `sdk` block (`ThreeDSSdkBlock.toJson()`), sent as `partner_data.sdk`. */
        internal const val COLLECTED_THREEDS_SDK = "cardThreeDSSdk"

        /**
         * Purse 3DS: a native challenge is on screen for the session whose id is the value. Kept in
         * the checkout so a coordinator rebuilt under it (Activity recreated) ends the attempt
         * instead of leaving it hanging.
         */
        internal const val COLLECTED_THREEDS_CHALLENGE_PENDING = "cardThreeDSChallengePending"

        /**
         * The [ThreeDSRunner] the card form lends `preValidation` for a PSP's device-data collection.
         * Not JSON, so the checkout's saved state drops it: after process death the collection is
         * skipped (`session: null`), the frame it needs being gone with the Activity anyway.
         */
        internal const val COLLECTED_THREEDS_RUNNER = "cardThreeDSRunner"
    }
}
