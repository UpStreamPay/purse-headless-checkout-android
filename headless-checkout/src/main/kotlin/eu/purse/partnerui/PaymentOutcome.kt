// Web: packages/headless-checkout payment-element events (`validationSucceeded` / `error` / `cancelled`)
// Same: one terminal signal per payment attempt.
// Differs: a sealed class instead of stringly events — merchants branch on the type, never on a
//          message; a redirect return is its own case because it is not an outcome.
package eu.purse.partnerui

import eu.purse.core.error.PurseException
import eu.purse.core.payload.PaymentStatus
import eu.purse.core.payload.ValidationResult

/**
 * How a payment attempt driven by a payment element ended. Delivered once per attempt on
 * [PaymentElementListener.onOutcome]; the shopper may start another attempt after
 * [Canceled] or [Failed], never after [Completed] (the session is spent).
 */
sealed class PaymentOutcome {

    /**
     * `/validate` answered without a redirect, or with a final status and Purse's own confirmation
     * page, which the SDK follows before reporting this (SDK-12583 #12), or with a refusal (`FAILED`,
     * `ERROR`) and any page, reported once that page ends (SDK-12920), or with a final status and a
     * redirect the merchant's `onRedirection` hook took over (SDK-12826). [status] is the Payment API's verdict —
     * [PaymentStatus.SUCCESS] is a payment, anything else a refusal or an error the API reported.
     */
    data class Completed(val result: ValidationResult) : PaymentOutcome() {
        val status: PaymentStatus get() = result.status
        val isSuccess: Boolean get() = result.isSuccess
    }

    /**
     * The shopper came back from a redirect (3-D Secure, a PSP page, PayPal's approval). This is
     * **not** an outcome: the final redirect is built server-side and can land on a URL this client
     * cannot read. Confirm from your backend.
     *
     * [returnUrl] is the URL the shopper came back on. When the platform sent them back through
     * the session's return URL it carries `purse-redirection-data`, the signed token a web return
     * page receives (`authorization_status`, `payment_id`) — the same as web's merchant page gets.
     * The SDK does not verify that token: forward it to your backend, or read the session there,
     * before showing a result. `null` when the redirect was cut short by process death.
     *
     * Also how an attempt ends, at once and with a `null` [returnUrl], when the merchant's
     * `onRedirection` hook took a redirect over while `/validate`'s answer was still pending
     * (`WAITING`, `UNCERTAIN`): the shopper is on the merchant's page, and the merchant confirms the
     * outcome from its backend (SDK-12826).
     */
    data class ReturnedFromRedirect(val returnUrl: String? = null) : PaymentOutcome()

    /** The shopper backed out — a dismissed wallet sheet, an abandoned approval, a closed redirect page. */
    data object Canceled : PaymentOutcome()

    /**
     * The attempt did not produce a payment. Nothing was charged, with one exception: a
     * `PurseCheckoutException.ValidateFailed` whose `outcomeUnknown` is `true` means the request
     * left the device unanswered — confirm from your backend before showing a failure. A
     * `PurseCheckoutException.PartnerFailed` before any submit means the method could not be set
     * up; the item is disabled accordingly on `paymentMethods`.
     */
    data class Failed(val error: PurseException) : PaymentOutcome()
}
