// Web: packages/partner-ui/src/plugins/vaults/purse/creditcard + generics/hostedfields
// Same: token from the vault into /validate with `partner_data.browser`; saved token + CVV-only token side by side;
// no /init (the bridge's `skipInit`), so /validate carries no step; the PSP's `external3DS.preValidate`
// (`/3ds/init` + device-data collection, `utils.ts` `handleExternal3ds`) on a session without Purse 3DS.
// Differs: no `vaultExtras.skipInit: false` opt-back-in (only Cybersource uses it on web).
package eu.purse.partnerui.plugins.vaults.purse.creditcard

import eu.purse.core.payload.ItemPayload
import eu.purse.core.payload.ValidateItemPayload
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PartnerUiPlugin
import eu.purse.partnerui.plugins.generics.redirection.RedirectionMapper
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.External3DSRegistry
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
    override suspend fun validateUi(context: PartnerUiContext): Boolean =
        context.token?.requiresCvv == false || context.collected[COLLECTED_TOKEN] is String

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
            val item = ItemPayload(
                partner = partner,
                method = method,
                amount = context.amount,
                paymentData = CardMapper.buildTokenPaymentData(token, cvvVaultToken),
                partnerData = RedirectionMapper.partnerDataFor(browser),
            )
            return if (cvvVaultToken != null) withExternal3DS(item, context) else item
        }

        val vaultVendorTokenId = context.collected[COLLECTED_TOKEN] as? String
            ?: error("card vault token missing — tokenize with SecureFields before submitting")
        val bin = context.collected[COLLECTED_BIN] as? String
        val selectedNetwork = context.collected[COLLECTED_NETWORK] as? String

        val item = ItemPayload(
            partner = partner,
            method = method,
            amount = context.amount,
            paymentData = CardMapper.buildValidatePaymentData(vaultVendorTokenId, bin, selectedNetwork),
            partnerData = RedirectionMapper.partnerDataFor(browser),
        )
        return withExternal3DS(item, context)
    }

    /**
     * Web's `handleExternal3ds`, for an item carrying a fresh vault token: when the PSP has a
     * device-data collection and the session leaves 3-D Secure to the PSP (not Purse, see
     * `ThreeDsSettings.isPurseHosted`), `POST /3ds/init` with the item, run the PSP's collection,
     * then send `/validate` with its result as `partner_data.session` and without
     * `vault_vendor_token_id` — `/3ds/init` already took the token. Without the call, payline
     * refuses the payment (`BAD_REQUEST`) and worldpay declines it (SDK-12584).
     *
     * A failed `/3ds/init` fails the attempt before `/validate`, as on web. A collection that finds
     * nothing — no frame to run it in, a timeout, no message — still sends `/validate`, with
     * `session: null`.
     */
    private suspend fun withExternal3DS(item: ItemPayload, context: PartnerUiContext): ItemPayload {
        val fingerprint = External3DSRegistry.forPartner(partner.wireValue)?.fingerprint ?: return item
        if (context.session.threeDsSettings?.isPurseHosted == true) return item
        val init = context.api.init3DS(item.toJson())
        val runner = context.collected[COLLECTED_THREEDS_RUNNER] as? ThreeDSRunner
        val session = fingerprint.collect(init, runner)
        item.paymentData.remove("vault_vendor_token_id")
        item.partnerData.put("session", session ?: JSONObject.NULL)
        return item
    }

    companion object {
        /** Keys [CardCoordinator] uses in `PurseHeadlessCheckout.setCollected`. */
        const val COLLECTED_TOKEN = "cardVaultToken"
        const val COLLECTED_BIN = "cardBin"
        const val COLLECTED_NETWORK = "selected_network"
        const val COLLECTED_BROWSER = "cardBrowser"

        /**
         * The [ThreeDSRunner] the card form lends `preValidation` for a PSP's device-data collection.
         * Not JSON, so the checkout's saved state drops it: after process death the collection is
         * skipped (`session: null`), the frame it needs being gone with the Activity anyway.
         */
        internal const val COLLECTED_THREEDS_RUNNER = "cardThreeDSRunner"
    }
}
