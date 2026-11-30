package eu.purse.checkout

import eu.purse.core.api.PaymentApiException
import eu.purse.core.api.ValidateGuard
import eu.purse.core.datetime.ServerDatetimeChecker
import eu.purse.core.payload.PaymentStatus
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What a payment element reports once the shopper is back from the redirect WebView (SDK-12583):
 * the Purse confirmation page ends on `/validate`'s own answer (#12), any other redirect on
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

    /**
     * Pays the PayPal token against [validate] and waits for the redirect to be launched (or for an
     * outcome, when nothing could open). [launcher] stands in for the Activity-result launcher.
     */
    private fun payUntilRedirect(
        validate: String,
        hooks: PurseCheckoutHooks? = null,
        launcher: ((RedirectAction) -> Unit)? = {},
    ): Run = FakePaymentApi().use { api ->
        api.respond("init", """{ "status": { "state": "SUCCESS" }, "step_id": 31, "plugin_result": { "logs": {} } }""")
        api.respond("validate", validate)
        val checkout = PurseHeadlessCheckout.init(
            CheckoutTestSessions.widgetData(CheckoutTestSessions.paypalTokenSessionJson(), api.apiRoot),
            hooks = hooks,
            datetimeChecker = ServerDatetimeChecker(fetchServerTime = { throw PaymentApiException("offline") }),
            watchdogIntervalMs = 60_000,
        )
        val token = checkout.paymentTokens.value.single { it.id == "pp-1" }
        checkout.setPrimaryToken(token)

        val outcomes = CopyOnWriteArrayList<PaymentOutcome>()
        val settledOrWaiting = CompletableDeferred<Unit>()
        val coordinator = TestCoordinator(
            scope,
            object : PaymentElementListener {
                override fun onRequiresAction() {
                    settledOrWaiting.complete(Unit)
                }

                override fun onOutcome(outcome: PaymentOutcome) {
                    outcomes += outcome
                    settledOrWaiting.complete(Unit)
                }
            },
        )
        var launched: RedirectAction? = null
        coordinator.launchRedirect = launcher?.let { launch ->
            { action ->
                launched = action
                launch(action)
            }
        }
        coordinator.pay(checkout.host(token))
        runBlocking { withTimeout(10_000) { settledOrWaiting.await() } }
        Run(coordinator, launched, outcomes)
    }

    private fun validate(status: String, url: String) = """{"global_status":"$status","results":[],"redirection":{"url":"$url"}}"""

    private val confirmationPage = "https://api.purse-test.tech/api/v2/client-sessions/session-pp/redirection"
    private val challengePage = "https://acs.example-bank.com/challenge?txn=1"
    private val merchantReturn = "https://merchant.example.com/return?purse-redirection-data=eyJhbGciOiJIUzI1NiJ9.e30.sig"

    @Test
    fun `the Purse confirmation page is followed, and the return reports the validate answer`() {
        val run = payUntilRedirect(validate("SUCCESS", confirmationPage))
        assertEquals("followed, as on web", RedirectAction.Get(confirmationPage), run.launched)
        assertTrue("nothing reported while the page is open", run.outcomes.isEmpty())

        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))

        val completed = run.outcomes.single() as PaymentOutcome.Completed
        assertEquals(PaymentStatus.SUCCESS, completed.status)
        assertEquals(confirmationPage, completed.result.redirection?.url)
    }

    @Test
    fun `the confirmation page closed or failed still reports the validate answer, which it cannot change`() {
        val closed = payUntilRedirect(validate("SUCCESS", confirmationPage))
        closed.coordinator.onRedirectReturn(RedirectionCheckoutResult.Canceled)
        assertTrue((closed.outcomes.single() as PaymentOutcome.Completed).isSuccess)

        ValidateGuard.reset()
        val failed = payUntilRedirect(validate("FAILED", confirmationPage))
        failed.coordinator.onRedirectReturn(RedirectionCheckoutResult.Failed("the payment page did not load"))
        assertEquals(PaymentStatus.FAILED, (failed.outcomes.single() as PaymentOutcome.Completed).status)
    }

    @Test
    fun `a pending answer behind the confirmation page is a plain return, confirmed from the backend`() {
        val run = payUntilRedirect(validate("WAITING", confirmationPage))
        assertEquals(RedirectAction.Get(confirmationPage), run.launched)

        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))

        assertEquals(merchantReturn, (run.outcomes.single() as PaymentOutcome.ReturnedFromRedirect).returnUrl)
    }

    @Test
    fun `a pending answer behind a closed or broken confirmation page is never a cancel or a failure`() {
        val closed = payUntilRedirect(validate("WAITING", confirmationPage))
        closed.coordinator.onRedirectReturn(RedirectionCheckoutResult.Canceled)
        assertEquals(null, (closed.outcomes.single() as PaymentOutcome.ReturnedFromRedirect).returnUrl)

        ValidateGuard.reset()
        val broken = payUntilRedirect(validate("UNCERTAIN", confirmationPage))
        broken.coordinator.onRedirectReturn(RedirectionCheckoutResult.Failed("the payment page did not load"))
        assertTrue(broken.outcomes.single() is PaymentOutcome.ReturnedFromRedirect)
    }

    @Test
    fun `a confirmation page that cannot open still concludes on the validate answer`() {
        val unwired = payUntilRedirect(validate("SUCCESS", confirmationPage), launcher = null)
        assertTrue("no launcher: concluded at once", (unwired.outcomes.single() as PaymentOutcome.Completed).isSuccess)

        ValidateGuard.reset()
        val throwing = payUntilRedirect(validate("SUCCESS", confirmationPage), launcher = { error("no Activity to handle it") })
        assertTrue("a launch failure is not a failed payment", (throwing.outcomes.single() as PaymentOutcome.Completed).isSuccess)
    }

    @Test
    fun `a confirmation page the merchant hook took over leaves no settled answer behind`() {
        val run = payUntilRedirect(
            validate("SUCCESS", confirmationPage),
            hooks = PurseCheckoutHooks(onRedirection = { true }),
        )
        assertEquals("the SDK opened nothing", null, run.launched)

        // A stray return through the SDK's own launcher is a plain return, never a replayed Completed.
        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))
        assertTrue(run.outcomes.single() is PaymentOutcome.ReturnedFromRedirect)
    }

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

    @Test
    fun `a confirmation answer is not carried over to the next attempt`() {
        val run = payUntilRedirect(validate("SUCCESS", confirmationPage))
        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))
        assertNotNull(run.outcomes.single() as? PaymentOutcome.Completed)

        // A stray second return (a duplicate deep link) is a plain return, not a second Completed.
        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))
        assertTrue(run.outcomes.last() is PaymentOutcome.ReturnedFromRedirect)
    }
}
