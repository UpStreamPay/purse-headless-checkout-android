package eu.purse.checkout

import eu.purse.core.api.PaymentApiException
import eu.purse.core.api.ValidateGuard
import eu.purse.core.datetime.ServerDatetimeChecker
import eu.purse.partnerui.PaymentCoordinator
import eu.purse.partnerui.PaymentElementListener
import eu.purse.partnerui.PaymentOutcome
import eu.purse.partnerui.PluginHost
import eu.purse.partnerui.redirect.RedirectAction
import eu.purse.partnerui.redirect.RedirectionCheckoutResult
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What a payment element reports once the shopper is back from the redirect WebView (SDK-12583):
 * `ReturnedFromRedirect` carrying the URL the shopper came back on (#22).
 */
class RedirectReturnOutcomeTest {

    private val scope = CoroutineScope(Dispatchers.Default)

    @Before
    fun reset() {
        ValidateGuard.reset() // process-wide; every test here submits the same session id
    }

    @After
    fun stop() {
        scope.cancel()
    }

    private class TestCoordinator(scope: CoroutineScope, listener: PaymentElementListener) : PaymentCoordinator(scope, listener) {
        override val tag = "TestCoordinator"

        fun pay(host: PluginHost) {
            attach(host)
            capture(host)
        }
    }

    private class Run(val coordinator: TestCoordinator, val launched: RedirectAction?, val outcomes: List<PaymentOutcome>)

    /** Pays the PayPal token against [validate] and waits for the redirect to be launched. */
    private fun payUntilRedirect(validate: String): Run = FakePaymentApi().use { api ->
        api.respond("init", """{ "status": { "state": "SUCCESS" }, "step_id": 31, "plugin_result": { "logs": {} } }""")
        api.respond("validate", validate)
        val checkout = PurseHeadlessCheckout.init(
            CheckoutTestSessions.widgetData(CheckoutTestSessions.paypalTokenSessionJson(), api.apiRoot),
            datetimeChecker = ServerDatetimeChecker(fetchServerTime = { throw PaymentApiException("offline") }),
            watchdogIntervalMs = 60_000,
        )
        val token = checkout.paymentTokens.value.single { it.id == "pp-1" }
        checkout.setPrimaryToken(token)

        val outcomes = CopyOnWriteArrayList<PaymentOutcome>()
        val requiresAction = CompletableDeferred<Unit>()
        val coordinator = TestCoordinator(
            scope,
            object : PaymentElementListener {
                override fun onRequiresAction() {
                    requiresAction.complete(Unit)
                }

                override fun onOutcome(outcome: PaymentOutcome) {
                    outcomes += outcome
                }
            },
        )
        var launched: RedirectAction? = null
        coordinator.launchRedirect = { launched = it }
        coordinator.pay(checkout.host(token))
        runBlocking { withTimeout(10_000) { requiresAction.await() } }
        Run(coordinator, launched, outcomes)
    }

    private fun validate(status: String, url: String) = """{"global_status":"$status","results":[],"redirection":{"url":"$url"}}"""

    private val challengePage = "https://acs.example-bank.com/challenge?txn=1"
    private val merchantReturn = "https://merchant.example.com/return?purse-redirection-data=eyJhbGciOiJIUzI1NiJ9.e30.sig"

    @Test
    fun `any other redirect returns ReturnedFromRedirect with the URL the shopper came back on`() {
        val run = payUntilRedirect(validate("SUCCESS", challengePage))
        assertEquals(RedirectAction.Get(challengePage), run.launched)

        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))

        val returned = run.outcomes.single() as PaymentOutcome.ReturnedFromRedirect
        assertEquals(merchantReturn, returned.returnUrl)
    }

    @Test
    fun `a redirect cut short by process death returns without a URL`() {
        val run = payUntilRedirect(validate("SUCCESS", challengePage))

        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(returnUrl = null))

        val returned = run.outcomes.single() as PaymentOutcome.ReturnedFromRedirect
        assertEquals(null, returned.returnUrl)
    }
}
