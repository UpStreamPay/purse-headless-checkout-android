// Web: packages/model `LegacyPaymentSession`
// Same: same fields.
// Differs: typed `Partner` / `Method` keys.
package eu.purse.core.session

import eu.purse.core.payment.IntegratedToken
import eu.purse.core.payment.Method
import eu.purse.core.payment.MethodConfiguration
import eu.purse.core.payment.Partner
import eu.purse.core.vault.SessionVault
import java.math.BigDecimal
import java.time.Instant

/**
 * The `payment_session` object decoded from `widget.data` — see
 * docs/architecture/headless-checkout.md.
 */
data class LegacyPaymentSession(
    val id: String,
    val amount: BigDecimal?,
    val informationRequest: Boolean?,
    val currencyCode: String,
    val expirationDate: Instant,
    val success: String?,
    val failure: String?,
    val redirection: String?,
    val protocols: Map<Partner, Map<Method, MethodEntry>>,
    val vault: SessionVault?,
    /**
     * `widget.data`'s `three_ds_settings`, carried next to `payment_session` and merged in by
     * [SessionCodec] as web's `session-utils` does. `null` when the session has none.
     */
    val threeDsSettings: ThreeDsSettings? = null,
)

/**
 * Who runs 3-D Secure for the session's cards: Purse itself ([isPurseHosted], e.g. `NETCETERA`) or
 * the PSP (`PARTNER`). Web's `three_ds_settings`; read by the card plugin to choose between Purse
 * 3DS and the PSP's own 3DS step (`vaultExtras.external3DS`).
 */
data class ThreeDsSettings(val vendor: String?) {
    /** Web's `isPurseThreeDS`: the vendor is one Purse hosts, so the PSP's 3DS step must not run. */
    val isPurseHosted: Boolean get() = vendor in PURSE_HOSTED_VENDORS

    private companion object {
        /** Web's `PURSE_HOSTED_3DS_VENDORS` (`partner-ui/src/plugins/vaults/purse/creditcard/threeDS.ts`). */
        val PURSE_HOSTED_VENDORS = setOf("NETCETERA")
    }
}

data class MethodEntry(
    val configurations: MethodConfiguration,
    /** Saved instruments (card-on-file) this method carries — web's `integrated_tokens`. */
    val integratedTokens: List<IntegratedToken> = emptyList(),
)
