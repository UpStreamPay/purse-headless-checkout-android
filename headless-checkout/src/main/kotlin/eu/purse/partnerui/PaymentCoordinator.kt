// Web: none — web plugins render into the DOM and follow redirects by navigating the page.
// Same: `/validate` through the checkout, then web's `manageRedirection` on the answer.
// Differs: Activity-result launchers and an in-app WebView stand in for page navigation; a
//          returned redirect is reported as "came back", never as the payment outcome — except
//          after the Purse confirmation page, where `/validate` already settled it.
package eu.purse.partnerui

import android.util.Log
import eu.purse.core.InternalPurseApi
import eu.purse.core.payload.PaymentStatus
import eu.purse.core.payload.ValidationResult
import eu.purse.partnerui.redirect.RedirectAction
import eu.purse.partnerui.redirect.RedirectDispatcher
import eu.purse.partnerui.redirect.RedirectionCheckoutResult
import eu.purse.partnerui.redirect.RedirectionResolver
import eu.purse.partnerui.redirect.isPurseConfirmationPage
import eu.purse.partnerui.redirect.withReturnUrlPrefix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What every method's interactive half shares: a [PluginHost], a re-entrancy guard, and the
 * `/validate` → redirect → return flow. Subclasses add only their native step (a sheet, a browser
 * switch, a widget, a card form) and call [capture] once it has produced what `/validate` needs.
 *
 * Created through the `remember*Coordinator` functions, which wire the Activity-result launchers.
 */
abstract class PaymentCoordinator protected constructor(
    private val scope: CoroutineScope,
    protected val listener: PaymentElementListener,
) {
    /** Opens the in-app redirect WebView; set by the `remember*` function that owns the launcher. */
    @InternalPurseApi
    var launchRedirect: ((RedirectAction) -> Unit)? = null

    protected var host: PluginHost? = null
        private set

    /**
     * Set from the shopper's submit gesture to a terminal outcome — a double tap must never
     * `POST /validate` twice for one session (the second answer is a `409`). Cleared on every
     * terminal listener call and on return from a redirect.
     */
    protected var submitting = false

    /**
     * `/validate`'s answer while the shopper is on the Purse confirmation page (SDK-12583 #12): the
     * session's one validation is spent, so however the page ends the attempt concludes on it —
     * see [concludeBehindConfirmation]. Lost with this coordinator (a host Activity recreated
     * meanwhile): the return then falls back to [PaymentOutcome.ReturnedFromRedirect], which the
     * merchant confirms from its backend as usual.
     */
    private var behindConfirmation: ValidationResult? = null

    /**
     * Set when the redirect being followed comes after a step past `/validate` (a PSP's own 3-D
     * Secure, see [continueToRedirection]): `/validate`'s answer predates the authentication, so it
     * no longer decides the payment, and however the page ends — returned, closed, failed to open —
     * the attempt ends as [PaymentOutcome.ReturnedFromRedirect], confirmed from the merchant's
     * backend. Never [PaymentOutcome.Canceled]: the validation is spent.
     */
    private var pastValidation = false

    /** A redirect whose end concludes the attempt whatever the page does — see [concludeBehindConfirmation]. */
    private val concludesOnReturn: Boolean get() = behindConfirmation != null || pastValidation

    protected abstract val tag: String

    /** Bind [host] for the next payment and clear a previous attempt's state. */
    protected fun attach(host: PluginHost) {
        this.host = host
        submitting = false
        behindConfirmation = null
        pastValidation = false
    }

    /**
     * Whether [host] still has an amount to prepare a payment for. At 0 (a gift card covers the
     * rest) a coordinator that bakes the amount into an `/init` or a sheet request must not prepare:
     * a refused `/init` would end as `PARTNER_UI_FATAL_ERROR`, which no later amount change lifts,
     * and send a `Failed` outcome with no shopper tap. It clears what it prepared and waits for the
     * amount to move again.
     */
    protected fun hasAmountToPrepare(host: PluginHost): Boolean = host.amount.value.signum() > 0

    /** Tell the checkout what happened, so it can deactivate the method or end the session. */
    protected fun dispatch(event: PluginEvent) {
        runCatching { host?.buildContext()?.dispatchEvent(event) }
    }

    /** Whether a redirect `/validate` returned is a real next step. PayPal drops its echoed approval URL. */
    protected open fun shouldFollow(action: RedirectAction): Boolean = true

    /**
     * A step of the subclass's own between `/validate` and its redirection — a PSP's 3-D Secure.
     * Return `true` to take the attempt over: it then ends through [continueToRedirection]. `false`
     * (the default) follows the answer as usual.
     */
    protected open suspend fun beforeRedirection(result: ValidationResult, host: PluginHost): Boolean = false

    /**
     * After a step [beforeRedirection] took over: send the shopper to [url], `/validate`'s
     * `redirection.url`, through the usual redirect flow (the merchant's `onRedirection` hook first).
     * The payment is decided there, so the attempt ends as [PaymentOutcome.ReturnedFromRedirect].
     */
    protected fun continueToRedirection(url: String) {
        val host = host ?: return
        scope.launch {
            pastValidation = true
            try {
                follow(RedirectAction.Get(url).withReturnUrlPrefix(host.redirectionReturnUrl), result = null, host)
            } catch (e: Exception) {
                // The validation is spent and the authentication ran: never a failed attempt.
                Log.w(tag, "the redirection after the 3-D Secure step did not open: ${e.message}")
                submitting = false
                concludeBehindConfirmation(returnUrl = null)
            }
        }
    }

    /** `/validate` answered without a redirect. */
    protected open fun onSettled(result: ValidationResult) {
        listener.onOutcome(PaymentOutcome.Completed(result))
    }

    /**
     * `/validate` never landed or errored. Usually nothing was charged and the shopper may retry —
     * but a [PurseCheckoutException.ValidateFailed][eu.purse.checkout.PurseCheckoutException.ValidateFailed]
     * with `outcomeUnknown` means the payment may exist: the checkout then refuses a second submit;
     * the outcome is unknown, so the merchant confirms it from its backend (server-side session read)
     * and, if it did not go through, starts a new session.
     */
    protected open fun onSubmitFailed(e: Exception) {
        submitting = false
        fail(e)
    }

    /** Report a failed attempt: [error] as is when it is already an SDK error, wrapped as a partner failure otherwise. */
    protected fun fail(error: Throwable) {
        listener.onOutcome(PaymentOutcome.Failed(error.asPurseException()))
    }

    /** Report a failed attempt from a partner's own message (no exception behind it). */
    protected fun fail(message: String?) {
        listener.onOutcome(PaymentOutcome.Failed(PartnerUiException(message ?: "unexpected partner error")))
    }

    /** The shopper backed out. */
    protected fun cancel() {
        listener.onOutcome(PaymentOutcome.Canceled)
    }

    /**
     * A self-submitting flow's approval: make this item the primary, then [capture]. The checkout
     * refuses a disabled item (`METHOD_DISABLED`) — that refusal ends the attempt as a submit
     * failure instead of escaping into the result callback.
     */
    protected fun selectAndCapture(host: PluginHost) {
        try {
            host.setAsPrimary()
        } catch (e: Exception) {
            onSubmitFailed(e)
            return
        }
        capture(host)
    }

    /** `POST /validate` through [host] and act on the answer. */
    protected fun capture(host: PluginHost) {
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { host.submitPayment() }
                resolveOutcome(result, host)
            } catch (e: Exception) {
                onSubmitFailed(e)
            }
        }
    }

    private suspend fun resolveOutcome(result: ValidationResult, host: PluginHost) {
        val context = host.buildContext()
        val partner = context.partner.wireValue
        val method = context.method.wireValue
        Log.d(tag, "validate response: global_status=${result.globalStatus} redirection=${result.raw.optJSONObject("redirection")}")
        RedirectionResolver.extractWidgetConfirmationPaymentId(
            validateResponse = result.raw,
            partnerWireValue = partner,
            methodWireValue = method,
        )?.let { listener.onPaymentId(it) }
        if (beforeRedirection(result, host)) return
        val action = RedirectionResolver.resolve(
            validateResponse = result.raw,
            partnerWireValue = partner,
            methodWireValue = method,
            sessionReturnUrl = host.redirectionReturnUrl,
        )?.withReturnUrlPrefix(host.redirectionReturnUrl)?.takeIf(::shouldFollow)
        if (action == null) {
            submitting = false
            onSettled(result)
            return
        }
        follow(action, result, host)
    }

    /**
     * Open [action]: the merchant's hook first, then the SDK's WebView. [result] is the `/validate`
     * answer the redirect follows, `null` past a step of the subclass's ([continueToRedirection]).
     */
    private suspend fun follow(action: RedirectAction, result: ValidationResult?, host: PluginHost) {
        behindConfirmation = result?.takeIf { action.isPurseConfirmationPage() }
        // The merchant's onRedirection hook goes first (web's redirectionHandler); the SDK's WebView
        // opens only when the hook declines.
        val outcome = try {
            RedirectDispatcher.dispatch(action, host, launchRedirect)
        } catch (e: Exception) {
            // The WebView could not open. Behind the confirmation page that changes nothing: the
            // payment already went through /validate, so never report it as a failed attempt.
            if (!concludesOnReturn) throw e
            Log.w(tag, "the confirmation page did not open: ${e.message}")
            submitting = false
            concludeBehindConfirmation(returnUrl = null)
            return
        }
        when (outcome) {
            is RedirectDispatcher.Outcome.HookFailed -> {
                submitting = false
                behindConfirmation = null
                pastValidation = false
                fail(outcome.error)
            }
            RedirectDispatcher.Outcome.Delegated -> {
                // The merchant's hook owns the page and its return: nothing comes back here.
                behindConfirmation = null
                pastValidation = false
                dispatch(PluginEvent.Redirect)
                listener.onRequiresAction()
            }
            RedirectDispatcher.Outcome.Launched -> {
                if (launchRedirect == null && concludesOnReturn) {
                    // No launcher wired: no page opened and no return will come — conclude now.
                    submitting = false
                    concludeBehindConfirmation(returnUrl = null)
                    return
                }
                dispatch(PluginEvent.Redirect)
                listener.onRequiresAction()
            }
        }
    }

    /**
     * End an attempt whose `/validate` sent the shopper through the Purse confirmation page. A final
     * answer (`SUCCESS`, `FAILED`, `ERROR`) is the outcome: [PaymentOutcome.Completed]. A pending one
     * (`WAITING`, `UNCERTAIN`, unknown) is still a payment in flight, never a cancel or a failure —
     * the validation is spent — so it ends as [PaymentOutcome.ReturnedFromRedirect], confirmed from
     * the merchant's backend.
     */
    private fun concludeBehindConfirmation(returnUrl: String?) {
        val answer = behindConfirmation
        val afterStep = pastValidation
        behindConfirmation = null
        pastValidation = false
        when {
            answer != null -> listener.onOutcome(
                if (answer.status in FINAL_STATUSES) PaymentOutcome.Completed(answer) else PaymentOutcome.ReturnedFromRedirect(returnUrl),
            )
            // Past a step after /validate (a PSP's 3-D Secure), its answer settles nothing: the backend confirms.
            afterStep -> listener.onOutcome(PaymentOutcome.ReturnedFromRedirect(returnUrl))
        }
    }

    /**
     * The shopper is back from the redirect WebView. `Approved` only means they came back
     * ([PaymentOutcome.ReturnedFromRedirect], with the URL they came back on): a 3-D Secure
     * challenge's final redirect is built server-side and can land on a URL this client cannot
     * read, so the merchant's backend confirms the real outcome, never inferred here.
     *
     * The exception is the Purse confirmation page (SDK-12583 #12): `/validate` had already
     * answered before it, so however the page ended — returned, closed or failed to load, none of
     * which changes the payment — the attempt concludes on that answer ([concludeBehindConfirmation]):
     * [PaymentOutcome.Completed] when it is final, [PaymentOutcome.ReturnedFromRedirect] when it is
     * still pending. Not when the SDK did not open the page itself (the merchant's `onRedirection`
     * hook took it).
     */
    @InternalPurseApi
    fun onRedirectReturn(result: RedirectionCheckoutResult) {
        submitting = false
        if (concludesOnReturn) {
            concludeBehindConfirmation((result as? RedirectionCheckoutResult.Approved)?.returnUrl)
            return
        }
        when (result) {
            is RedirectionCheckoutResult.Approved -> listener.onOutcome(PaymentOutcome.ReturnedFromRedirect(result.returnUrl))
            RedirectionCheckoutResult.Canceled -> {
                dispatch(PluginEvent.Cancelled)
                cancel()
            }
            is RedirectionCheckoutResult.Failed -> fail(result.message)
        }
    }

    private companion object {
        /** `/validate` statuses that settle the payment; anything else is still pending. */
        val FINAL_STATUSES = setOf(PaymentStatus.SUCCESS, PaymentStatus.FAILED, PaymentStatus.ERROR)
    }
}
