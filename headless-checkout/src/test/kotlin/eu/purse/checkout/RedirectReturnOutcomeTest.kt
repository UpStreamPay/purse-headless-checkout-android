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
import eu.purse.partnerui.redirect.RedirectDispatcher
import eu.purse.partnerui.redirect.RedirectionCheckoutResult
import eu.purse.partnerui.redirect.RedirectionDelegate
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
            submitting = true // as every coordinator's submit() does
            capture(host)
        }

        /** A second tap on the same attempt: `true` when it went through to `/validate`. */
        fun tapAgain(): Boolean {
            val bound = host ?: return false
            if (submitting) return false
            submitting = true
            capture(bound)
            return true
        }
    }

    private class Run(
        val coordinator: TestCoordinator,
        val launched: RedirectAction?,
        val outcomes: List<PaymentOutcome>,
        /** Every listener call in order: `"requiresAction"` or the outcome's class name. */
        val calls: List<String>,
    )

    /**
     * Pays the PayPal token against [validate] and waits for the redirect to be launched (or for an
     * outcome, when nothing could open). [launcher] stands in for the Activity-result launcher.
     * With [untilOutcome], waits for an outcome even past `onRequiresAction`.
     */
    private fun payUntilRedirect(
        validate: String,
        hooks: PurseCheckoutHooks? = null,
        launcher: ((RedirectAction) -> Unit)? = {},
        untilOutcome: Boolean = false,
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
        val calls = CopyOnWriteArrayList<String>()
        val settledOrWaiting = CompletableDeferred<Unit>()
        val coordinator = TestCoordinator(
            scope,
            object : PaymentElementListener {
                override fun onRequiresAction() {
                    calls += "requiresAction"
                    if (!untilOutcome) settledOrWaiting.complete(Unit)
                }

                override fun onOutcome(outcome: PaymentOutcome) {
                    outcomes += outcome
                    calls += outcome::class.simpleName.orEmpty()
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
        Run(coordinator, launched, outcomes, calls)
    }

    private fun validate(status: String, url: String) = """{"global_status":"$status","results":[],"redirection":{"url":"$url"}}"""

    private val confirmationPage = "https://api.purse-test.tech/api/v2/client-sessions/session-pp/redirection"
    private val refusalPage = "https://psp.example.com/payment-refused?txn=1"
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
    fun `a confirmation page the merchant hook took over concludes at once and leaves no settled answer behind`() {
        val run = payUntilRedirect(
            validate("SUCCESS", confirmationPage),
            hooks = PurseCheckoutHooks(onRedirection = { true }),
            untilOutcome = true,
        )
        assertEquals("the SDK opened nothing", null, run.launched)
        assertTrue((run.outcomes.single() as PaymentOutcome.Completed).isSuccess)

        // A stray return through the SDK's own launcher is a plain return, never a replayed Completed.
        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))
        assertEquals(2, run.outcomes.size)
        assertTrue(run.outcomes.last() is PaymentOutcome.ReturnedFromRedirect)
    }

    // SDK-12826: a redirect the merchant's onRedirection hook takes over ends the attempt at once on
    // /validate's answer — web's submit resolves without waiting for its redirectionHandler.

    private fun delegated(validate: String) = payUntilRedirect(
        validate,
        hooks = PurseCheckoutHooks(onRedirection = { true }),
        untilOutcome = true,
    )

    @Test
    fun `a pending answer behind a redirect the hook took over ends at once as a return without URL`() {
        val run = delegated(validate("WAITING", challengePage))

        assertEquals("the SDK opened nothing", null, run.launched)
        assertEquals("requires action first, then the outcome", listOf("requiresAction", "ReturnedFromRedirect"), run.calls)
        assertEquals(null, (run.outcomes.single() as PaymentOutcome.ReturnedFromRedirect).returnUrl)
    }

    @Test
    fun `an uncertain answer behind a redirect the hook took over is never a refusal, a failure or a cancel`() {
        val run = delegated(validate("UNCERTAIN", challengePage))

        assertTrue(run.outcomes.single() is PaymentOutcome.ReturnedFromRedirect)
    }

    @Test
    fun `a final answer behind a redirect the hook took over is the outcome`() {
        val paid = delegated(validate("SUCCESS", challengePage))
        assertEquals(listOf("requiresAction", "Completed"), paid.calls)
        assertTrue((paid.outcomes.single() as PaymentOutcome.Completed).isSuccess)

        ValidateGuard.reset()
        val refused = delegated(validate("FAILED", challengePage))
        assertEquals(PaymentStatus.FAILED, (refused.outcomes.single() as PaymentOutcome.Completed).status)
    }

    @Test
    fun `a throwing hook opens nothing and ends on the validate answer, which the session already spent`() {
        val throwing = PurseCheckoutHooks(onRedirection = { error("no browser available") })

        val pending = payUntilRedirect(validate("WAITING", challengePage), hooks = throwing, untilOutcome = true)
        assertEquals(null, pending.launched)
        assertEquals("nothing was opened, so no requires-action", listOf("ReturnedFromRedirect"), pending.calls)

        ValidateGuard.reset()
        val confirmed = payUntilRedirect(validate("SUCCESS", confirmationPage), hooks = throwing, untilOutcome = true)
        assertTrue("a settled payment is never reported as failed", (confirmed.outcomes.single() as PaymentOutcome.Completed).isSuccess)
    }

    @Test
    fun `a second tap after a delegated or failed hook is absorbed, never a refused submit`() {
        val delegatedRun = delegated(validate("WAITING", challengePage))
        assertEquals("the spent session keeps the guard up", false, delegatedRun.coordinator.tapAgain())

        ValidateGuard.reset()
        val threw = payUntilRedirect(
            validate("WAITING", challengePage),
            hooks = PurseCheckoutHooks(onRedirection = { error("no browser available") }),
            untilOutcome = true,
        )
        assertEquals(false, threw.coordinator.tapAgain())
        assertEquals(1, threw.outcomes.size)
    }

    @Test
    fun `a cancellation inside the hook is a failed hook, the scope's own is rethrown`() {
        runBlocking {
            val ownTimeout = object : RedirectionDelegate {
                override suspend fun delegateRedirection(action: RedirectAction): Boolean =
                    throw CancellationException("the hook's own withTimeout")
            }
            val failed = RedirectDispatcher.dispatch(RedirectAction.Get(challengePage), ownTimeout, launch = null)
            assertTrue("the attempt still concludes", failed is RedirectDispatcher.Outcome.HookFailed)

            val started = CompletableDeferred<Unit>()
            var outcome: RedirectDispatcher.Outcome? = null
            val waiting = object : RedirectionDelegate {
                override suspend fun delegateRedirection(action: RedirectAction): Boolean {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val job = launch { outcome = RedirectDispatcher.dispatch(RedirectAction.Get(challengePage), waiting, launch = null) }
            started.await()
            job.cancelAndJoin()
            assertEquals("the scope's cancellation reports nothing", null, outcome)
        }
    }

    @Test
    fun `a hook that declines leaves the SDK to open the page, with nothing reported until the return`() {
        val run = payUntilRedirect(validate("WAITING", challengePage), hooks = PurseCheckoutHooks(onRedirection = { false }))

        assertEquals(RedirectAction.Get(challengePage), run.launched)
        assertTrue(run.outcomes.isEmpty())
    }

    /** SDK-12920: `/validate`'s refusal is the outcome, whichever page the platform shows after it. */
    @Test
    fun `a refusal stays the outcome whatever page follows it and however that page ends`() {
        val endings = listOf(
            RedirectionCheckoutResult.Approved(merchantReturn),
            RedirectionCheckoutResult.Canceled,
            RedirectionCheckoutResult.Failed("the payment page did not load"),
        )
        for (status in listOf("FAILED", "ERROR")) {
            for (page in listOf(confirmationPage, refusalPage)) {
                for (ending in endings) {
                    ValidateGuard.reset()
                    val run = payUntilRedirect(validate(status, page))
                    assertEquals("followed, as on web", RedirectAction.Get(page), run.launched)
                    assertTrue("nothing reported while the page is open", run.outcomes.isEmpty())

                    run.coordinator.onRedirectReturn(ending)

                    val outcome = run.outcomes.single()
                    assertTrue("$status, $page, $ending ended as $outcome", outcome is PaymentOutcome.Completed)
                    assertEquals(status, (outcome as PaymentOutcome.Completed).result.globalStatus)
                }
            }
        }
    }

    @Test
    fun `a refusal whose page cannot open still ends on the refusal`() {
        val run = payUntilRedirect(validate("FAILED", refusalPage), launcher = { error("no Activity to handle it") })
        assertEquals(PaymentStatus.FAILED, (run.outcomes.single() as PaymentOutcome.Completed).status)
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
