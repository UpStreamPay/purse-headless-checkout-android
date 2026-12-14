package eu.purse.checkout

import eu.purse.core.api.PaymentApiException
import eu.purse.core.api.ValidateGuard
import eu.purse.core.datetime.ServerDatetimeChecker
import eu.purse.core.payload.ValidationResult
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A step a coordinator runs between `/validate` and its redirection — a PSP's own 3-D Secure
 * (SDK-12710). `/validate`'s answer predates the authentication: past the step, the redirection is
 * followed as usual, and the attempt ends on `ReturnedFromRedirect` however the page ends — never on
 * `/validate`'s answer, never as a cancel.
 */
class PastValidationStepOutcomeTest {

    private val scope = CoroutineScope(Dispatchers.Default)

    @Before
    fun reset() = ValidateGuard.reset()

    @After
    fun stop() = scope.cancel()

    /** Takes over every answer, as the card does for a Lyra `authenticationUrl`, and records it. */
    private class StepCoordinator(scope: CoroutineScope, listener: PaymentElementListener) : PaymentCoordinator(scope, listener) {
        override val tag = "StepCoordinator"
        val stepped = CompletableDeferred<ValidationResult>()

        fun pay(host: PluginHost) {
            attach(host)
            capture(host)
        }

        override suspend fun beforeRedirection(result: ValidationResult, host: PluginHost): Boolean {
            stepped.complete(result)
            return true
        }

        fun stepEnded(nextUrl: String) = continueToRedirection(nextUrl)
    }

    private class Run(
        val coordinator: StepCoordinator,
        val launched: CompletableDeferred<RedirectAction>,
        val outcomes: List<PaymentOutcome>,
    )

    private val confirmationPage = "https://api.purse-test.tech/api/v2/client-sessions/session-pp/redirection"
    private val merchantReturn = "https://merchant.example.com/return?purse-redirection-data=eyJhbGciOiJIUzI1NiJ9.e30.sig"

    private fun payThroughStep(
        launcher: ((RedirectAction) -> Unit)? = {},
        hooks: PurseCheckoutHooks? = null,
    ): Run = FakePaymentApi().use { api ->
        api.respond("init", """{ "status": { "state": "SUCCESS" }, "step_id": 31, "plugin_result": { "logs": {} } }""")
        api.respond("validate", """{"global_status":"SUCCESS","results":[],"redirection":{"url":"$confirmationPage"}}""")
        val checkout = PurseHeadlessCheckout.init(
            CheckoutTestSessions.widgetData(CheckoutTestSessions.paypalTokenSessionJson(), api.apiRoot),
            datetimeChecker = ServerDatetimeChecker(fetchServerTime = { throw PaymentApiException("offline") }),
            watchdogIntervalMs = 60_000,
            hooks = hooks,
        )
        val token = checkout.paymentTokens.value.single { it.id == "pp-1" }
        checkout.setPrimaryToken(token)
        val outcomes = CopyOnWriteArrayList<PaymentOutcome>()
        val launched = CompletableDeferred<RedirectAction>()
        val coordinator = StepCoordinator(
            scope,
            object : PaymentElementListener {
                override fun onOutcome(outcome: PaymentOutcome) {
                    outcomes += outcome
                }
            },
        )
        coordinator.launchRedirect = launcher?.let { launch ->
            { action ->
                launched.complete(action)
                launch(action)
            }
        }
        coordinator.pay(checkout.host(token))
        runBlocking { withTimeout(10_000) { coordinator.stepped.await() } }
        Run(coordinator, launched, outcomes)
    }

    private fun Run.continueAndAwaitLaunch(): RedirectAction {
        coordinator.stepEnded(confirmationPage)
        return runBlocking { withTimeout(10_000) { launched.await() } }
    }

    private fun Run.awaitOutcome(): PaymentOutcome = runBlocking {
        withTimeout(10_000) {
            while (outcomes.isEmpty()) kotlinx.coroutines.delay(10)
            outcomes.single()
        }
    }

    @Test
    fun `nothing is followed nor reported while the step runs`() {
        val run = payThroughStep()

        assertTrue(run.outcomes.isEmpty())
        assertTrue(!run.launched.isCompleted)
    }

    @Test
    fun `past the step, the redirection is followed and its return is a plain return, not the validate answer`() {
        val run = payThroughStep()
        assertEquals(RedirectAction.Get(confirmationPage), run.continueAndAwaitLaunch())

        run.coordinator.onRedirectReturn(RedirectionCheckoutResult.Approved(merchantReturn))

        assertEquals(merchantReturn, (run.outcomes.single() as PaymentOutcome.ReturnedFromRedirect).returnUrl)
    }

    @Test
    fun `past the step, a closed or broken page is never a cancel or a failure`() {
        val closed = payThroughStep()
        closed.continueAndAwaitLaunch()
        closed.coordinator.onRedirectReturn(RedirectionCheckoutResult.Canceled)
        assertNull((closed.outcomes.single() as PaymentOutcome.ReturnedFromRedirect).returnUrl)

        ValidateGuard.reset()
        val broken = payThroughStep()
        broken.continueAndAwaitLaunch()
        broken.coordinator.onRedirectReturn(RedirectionCheckoutResult.Failed("the payment page did not load"))
        assertTrue(broken.outcomes.single() is PaymentOutcome.ReturnedFromRedirect)
    }

    @Test
    fun `past the step, a redirection that cannot open still ends as a return`() {
        val unwired = payThroughStep(launcher = null)
        unwired.coordinator.stepEnded(confirmationPage)
        assertNull((unwired.awaitOutcome() as PaymentOutcome.ReturnedFromRedirect).returnUrl)

        ValidateGuard.reset()
        val throwing = payThroughStep(launcher = { error("no Activity to handle it") })
        throwing.coordinator.stepEnded(confirmationPage)
        assertTrue(throwing.awaitOutcome() is PaymentOutcome.ReturnedFromRedirect)
    }

    // /validate answered SUCCESS before the step: concluding on it would wrongly report Completed.
    @Test
    fun `past the step, a redirection the onRedirection hook takes over or throws on ends as a return, not the validate answer`() {
        val delegated = payThroughStep(hooks = PurseCheckoutHooks(onRedirection = { true }))
        delegated.coordinator.stepEnded(confirmationPage)
        assertNull((delegated.awaitOutcome() as PaymentOutcome.ReturnedFromRedirect).returnUrl)
        assertTrue("the hook owns the page: the SDK opens nothing", !delegated.launched.isCompleted)

        ValidateGuard.reset()
        val throwing = payThroughStep(hooks = PurseCheckoutHooks(onRedirection = { error("no browser available") }))
        throwing.coordinator.stepEnded(confirmationPage)
        assertNull((throwing.awaitOutcome() as PaymentOutcome.ReturnedFromRedirect).returnUrl)
        assertTrue("nothing opened", !throwing.launched.isCompleted)
    }
}
