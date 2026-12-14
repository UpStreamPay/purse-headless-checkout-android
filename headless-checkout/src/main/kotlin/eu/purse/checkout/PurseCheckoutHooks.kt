// Web: packages/headless-checkout/src/types/headless-checkout.ts (`PurseHeadlessCheckoutHooks`)
// Same: onBeforeValidate / onAfterValidate / redirectionHandler.
// Differs: `redirectionHandler` is `onRedirection`.
package eu.purse.checkout

import eu.purse.checkout.payment.split.PaymentSplit
import eu.purse.partnerui.redirect.RedirectAction

/**
 * Merchant lifecycle hooks around the "create payment" pipeline — the Kotlin analog of web's
 * `PurseHeadlessCheckoutHooks` (`types/api/session.ts`). Pass to [PurseHeadlessCheckout.init].
 *
 * A hook that throws never corrupts the checkout: the failure is reported as a monitoring event,
 * and the split and collected data are left untouched. A throwing `onBeforeValidate` also surfaces
 * as a typed [PurseCheckoutException.HookFailed] and the checkout stays submittable; a throwing
 * `onRedirection` comes after `/validate` answered, so the attempt ends on that answer instead.
 */
class PurseCheckoutHooks(
    /**
     * Runs after the client-side item payloads are prepared, right before `POST /validate` —
     * e.g. to persist the split server-side. **Throwing aborts the submit**: nothing is sent, and
     * [PurseHeadlessCheckout.submitPayment] throws [PurseCheckoutException.HookFailed] with code
     * `ON_BEFORE_VALIDATE_HOOK_FAILED` (web's wrapping) and the merchant exception as its cause;
     * the session state returns to `READY`. Skipped when a plugin auto-submits with
     * `skipOnBeforeValidate` (web's xpay path).
     */
    val onBeforeValidate: (suspend (splits: List<PaymentSplit>) -> Unit)? = null,
    /**
     * Runs after `/validate` responds, before plugin `postValidation` (and so before any
     * redirection). Errors are swallowed, matching web — reported only as a
     * `HEADLESS_CHECKOUT_CLIENT_HOOK_ERROR` monitoring event.
     */
    val onAfterValidate: (suspend () -> Unit)? = null,
    /**
     * Take a redirect over — web's `redirectionHandler`. Called with the resolved [RedirectAction]
     * (`Get` / `PostForm` / `PostHtml`, see `RedirectionResolver`) after `/validate` asked for one
     * and before the SDK opens its in-app WebView. Return `true` to handle it yourself: the SDK
     * opens nothing, and the payment element's attempt ends at once on `/validate`'s answer, as web's
     * submit resolves without waiting for its `redirectionHandler` — `PaymentOutcome.Completed` when
     * that answer is final, `PaymentOutcome.ReturnedFromRedirect` (no URL) while it is pending, never
     * `Canceled` or `Failed`. Confirming a pending one when the shopper is back is yours — see
     * [PurseHeadlessCheckout.paymentStatus]. Return `false` to let the SDK proceed as usual.
     * **Throwing opens nothing**: the failure goes to monitoring as
     * `HEADLESS_CHECKOUT_CLIENT_HOOK_ERROR`, and since `/validate` has already answered — the
     * session is spent, a new submit would be refused — the attempt ends on that answer as if the
     * hook had taken the redirect (`Completed` or `ReturnedFromRedirect`), as web does.
     */
    val onRedirection: (suspend (action: RedirectAction) -> Boolean)? = null,
)
