// Web: packages/model `LegacyPaymentSession`
// Same: same fields.
// Differs: typed `Partner` / `Method` keys; `app_sdk_configuration` (native only) kept opaque.
package eu.purse.core.session

import eu.purse.core.payment.IntegratedToken
import eu.purse.core.payment.Method
import eu.purse.core.payment.MethodConfiguration
import eu.purse.core.payment.Partner
import eu.purse.core.vault.SessionVault
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64
import org.json.JSONObject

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
    /**
     * `widget.data`'s `app_sdk_configuration` — the launch configuration of Purse's native SDKs,
     * present only on a client session created with `device_channel: APP` that has Purse 3DS
     * (ORC-2965). `null` otherwise. Carries the 3DS Mobile SDK's API key: see [AppSdkConfiguration].
     */
    val appSdkConfiguration: AppSdkConfiguration? = null,
)

/**
 * The app SDK configuration, kept opaque: [encoded] is the base64 of the JSON document, the shape
 * `GET /v2/entities/{entityId}/app-sdk-configuration` serves and Secure Fields'
 * `appSdkConfiguration` reads (`{"three_ds": {"vendor": "NETCETERA", "sdk_api_key": "…"}}`).
 * `widget.data` carries the same document as a plain object; [SessionCodec] encodes it.
 *
 * It holds a secret (the 3DS Mobile SDK's API key): [toString] never shows it, and nothing here
 * logs it.
 */
class AppSdkConfiguration(val encoded: String) {
    override fun equals(other: Any?): Boolean = other is AppSdkConfiguration && other.encoded == encoded
    override fun hashCode(): Int = encoded.hashCode()
    override fun toString(): String = "AppSdkConfiguration(<redacted>)"

    companion object {
        /** From `widget.data`'s plain `app_sdk_configuration` object; `null` when it is empty. */
        internal fun fromWidgetData(json: JSONObject): AppSdkConfiguration? =
            json.takeIf { it.length() > 0 }?.let {
                AppSdkConfiguration(Base64.getEncoder().encodeToString(it.toString().toByteArray(Charsets.UTF_8)))
            }
    }
}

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
