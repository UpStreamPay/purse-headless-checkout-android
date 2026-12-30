// Web: packages/headless-checkout/src/headless-checkout.ts + session/payment/payment.ts
// Same: session, method list, split, submit, tokens, setSession, monitoring events.
// Differs: Svelte stores → StateFlow; `host(item)` seam for coordinators; `awaitPaymentOutcome` (deprecated, SDK-12574);
//          the submit latch throws SubmitBlocked and sets SUBMITTING on every item; teardown() refuses later calls.
package eu.purse.checkout

import android.util.Log
import eu.purse.checkout.confirmation.PaymentSessionStatus
import eu.purse.checkout.confirmation.SESSION_READ_DEPRECATED
import eu.purse.checkout.monitoring.CheckoutEventBus
import eu.purse.checkout.monitoring.CheckoutEventCode
import eu.purse.checkout.monitoring.CheckoutMonitoring
import eu.purse.checkout.monitoring.EventLevel
import eu.purse.checkout.monitoring.MonitoringInstance
import eu.purse.checkout.monitoring.errorPayload
import eu.purse.checkout.monitoring.monitoringPayload
import eu.purse.checkout.monitoring.postRedirection
import eu.purse.checkout.monitoring.summarizeValidationResults
import eu.purse.checkout.payment.item.DisabledState
import eu.purse.checkout.payment.item.MethodAvailability
import eu.purse.checkout.payment.item.PaymentItem
import eu.purse.checkout.payment.item.PaymentToken
import eu.purse.checkout.payment.item.PrimaryMethod
import eu.purse.checkout.payment.item.SavedSecondaryToken
import eu.purse.checkout.payment.item.SecondaryMethod
import eu.purse.checkout.payment.registration.RegistrationState
import eu.purse.checkout.payment.secondary.SecondaryConfig
import eu.purse.checkout.payment.secondary.SecondaryConfigs
import eu.purse.checkout.payment.secondary.SecondaryToken
import eu.purse.checkout.payment.secondary.SecondaryTokenizer
import eu.purse.checkout.payment.split.PaymentSplit
import eu.purse.checkout.payment.split.PrimarySource
import eu.purse.checkout.payment.split.PursePaymentSplitter
import eu.purse.checkout.session.PaymentSession
import eu.purse.checkout.session.PaymentSessionBuilder
import eu.purse.checkout.simulation.LoanSimulator
import eu.purse.checkout.state.CheckoutSavedState
import eu.purse.checkout.state.SessionState
import eu.purse.checkout.state.secondaryTokenFromSavedJson
import eu.purse.checkout.state.toCollectedMap
import eu.purse.checkout.state.toSavedJson
import eu.purse.checkout.validation.PaymentValidator
import eu.purse.checkout.wallet.WalletTokens
import eu.purse.core.SdkVersion
import eu.purse.core.api.PaymentApiClient
import eu.purse.core.api.PaymentApiException
import eu.purse.core.api.ValidateGuard
import eu.purse.core.api.WalletApiClient
import eu.purse.core.assets.PurseAssets
import eu.purse.core.datetime.DatetimeApiClient
import eu.purse.core.datetime.ServerDatetimeChecker
import eu.purse.core.environment.EnvironmentPolicy
import eu.purse.core.environment.HostApp
import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.error.PurseErrorCode
import eu.purse.core.payload.ItemPayload
import eu.purse.core.payload.ValidationResult
import eu.purse.core.payment.LoanProduct
import eu.purse.core.payment.LoanSimulation
import eu.purse.core.payment.Method
import eu.purse.core.payment.MethodKey
import eu.purse.core.payment.Partner
import eu.purse.core.session.LegacyPaymentSession
import eu.purse.core.session.PurseSessionParams
import eu.purse.core.session.SessionCodec
import eu.purse.partnerui.PartnerArtifacts
import eu.purse.partnerui.PartnerUiContext
import eu.purse.partnerui.PartnerUiPlugin
import eu.purse.partnerui.PluginEvent
import eu.purse.partnerui.PluginHost
import eu.purse.partnerui.PluginOptions
import eu.purse.partnerui.PluginRegistry
import eu.purse.partnerui.redirect.RedirectAction
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The headless purse-payment SDK — the Kotlin analog of web's `PurseHeadlessCheckout`. It owns the
 * purse-payment concept and lets a merchant build their own checkout UI on top:
 *
 * - **session (V2)**: [init] decodes the base64 `widget.data` blob (via `:core`'s [SessionCodec])
 *   down to a [PaymentSession];
 * - **payment model**: [paymentMethods] — primaries + secondaries, with live disabled states;
 * - **splits**: pick a primary ([setPrimary]) and/or draw down secondaries ([takeSecondary]);
 *   [remainingAmountToPay], [amountSplit] and [isPaymentFulfilled] track the split reactively;
 * - **create payment**: [submitPayment] runs the plugin-driven `/validate` pipeline over the split;
 * - **session params / vault / merchant_specifics** are handed to `:partner-ui` plugins through the
 *   [PaymentValidator] → `PartnerUiContext`.
 *
 * The reactive surface is exposed as [StateFlow] (the analog of web's Svelte stores). Collect it
 * from a coroutine scope. The Payment API is blocking, so [submitPayment] is `suspend`.
 */
class PurseHeadlessCheckout private constructor(
    initialWidgetData: String,
    initialParams: PurseSessionParams,
    initialSession: PaymentSession,
    initialPaymentApiRoot: String,
    private val hooks: PurseCheckoutHooks?,
    /** Presentation preferences (locale, theme, text overrides) forwarded to every plugin. */
    val options: PluginOptions,
    private val datetimeChecker: ServerDatetimeChecker,
    private val watchdogIntervalMs: Long,
    /** The build-locked environment [init] was given and the TEST / DEVELOPMENT gate, re-applied by [setSession]. */
    private val environmentPolicy: EnvironmentPolicy,
    /** Methods this app build opts out of — never listed, whatever the session offers; re-applied by [setSession]. */
    val disabledMethods: Set<MethodKey>,
    /** This checkout's monitoring identity — see [instanceId]. */
    private val instance: MonitoringInstance,
) {
    /**
     * Identifies this checkout in Purse's monitoring — the `instanceId` on every message it sends.
     * Stable for the checkout's life, across [setSession] and [saveState] / [restore], so one
     * shopper's journey reads as one instance even after Android killed the process. Correlate
     * your own logs with it.
     */
    val instanceId: String get() = instance.id

    /** The `widget.data` string the current session came from — what [saveState] carries. */
    private var widgetData: String = initialWidgetData

    /** The decoded widget data behind [session]; replaced by [setSession]. */
    var params: PurseSessionParams = initialParams
        private set

    /**
     * The session this checkout currently pays — replaced in place by [setSession] (web's
     * `setSession`), so hold the checkout, not the session. Observe replacements on [paymentSession].
     */
    var session: PaymentSession = initialSession
        private set

    /** Resolved Payment API root; calls go to `{root}/{entityId}/sessions/{sessionId}/…`. */
    var paymentApiRoot: String = initialPaymentApiRoot
        private set

    private val bus = CheckoutEventBus.getInstance()

    /** Owns the expiry watchdog (and later background work); cancelled by [teardown]. */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e ->
                // Web's WindowErrorWatcher analog, scoped to the SDK's own coroutines — an SDK
                // must never install a process-global uncaught-exception handler.
                bus.post(
                    CheckoutEventCode.HEADLESS_CHECKOUT_UNCAUGHT_ERROR,
                    EventLevel.ERROR,
                    // Web caps its stacks at 1 000; a minified stack says no more past that.
                    monitoringPayload("stack" to e.stackTraceToString().take(1_000)),
                )
            },
    )
    private val splitter = PursePaymentSplitter(session.amount)

    /**
     * The live means-of-payment list — starts as the session's build output and is recomputed on
     * every split change, preserving non-recomputable disabled states (a suspension or a plugin
     * failure survives amount changes). Items whose disabled state is a filtered code
     * ([DisabledState.isFiltered]) are kept here but never exposed — web removes them from `mops`
     * outright (`payment.ts:88-97`).
     */
    private var meansOfPayment: List<PaymentItem> = session.meansOfPayment
        set(value) {
            reportDisabledTransitions(field, value)
            field = value
        }

    /** Interactively-collected data per method id (e.g. a Google Pay token) — see [setCollected]. */
    private val collectedByMethod = mutableMapOf<String, Map<String, Any?>>()

    /**
     * Per-item form fulfillment, keyed by method id — the analog of web's per-element `fulfilled`
     * flag (`PaymentElement.isFulfilled()`), fed by [setFulfilled]. An **absent** entry means the
     * item declares no such gate (a redirection, or an xpay like Google Pay whose sheet *is* the
     * form) and so never blocks; `false` blocks until the item says otherwise. See [setFulfilled].
     */
    private val fulfilledByMethod = mutableMapOf<String, Boolean>()

    private val _sessionState = MutableStateFlow(
        if (session.expirationDate.isBefore(Instant.now())) SessionState.EXPIRED else SessionState.READY,
    )
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    /**
     * Web's `#validationConsumed`: the API answered `/validate` about the payment (any
     * `global_status`), so the session's single validation is spent — a declined payment included.
     * A `/validate` whose answer was lost after it left the device spends it too (SDK-12621), as
     * does one answered before a plugin's `postValidation` failed. Only a `/validate` the API
     * *refused*, or one that never left the device, leaves the session submittable again.
     */
    @Volatile private var validationConsumed = false

    /** `true` between `submitPayment` start and return — overlays [DisabledState.Submitting] on every item. */
    @Volatile private var submitting = false

    private val _isTornDown = MutableStateFlow(false)

    /** `true` once [teardown] ran; every further operation throws [PurseCheckoutException.CheckoutTornDown]. */
    val isTornDown: StateFlow<Boolean> = _isTornDown.asStateFlow()

    /** The current [PaymentSession]; emits again whenever [setSession] swaps it. */
    private val _paymentSession = MutableStateFlow(initialSession)
    val paymentSession: StateFlow<PaymentSession> = _paymentSession.asStateFlow()

    /**
     * Per-item generation counters, bumped by [setSession] for every item that did **not** survive
     * the refresh (its configuration changed or it disappeared). Anything remembered per item —
     * a `PaymentElement`, a coordinator, a form — should be keyed on `(item.id, generation)` so a
     * changed method rebuilds its UI while an unchanged one keeps it, and whatever the shopper typed.
     * `rememberPaymentElement` does this for you.
     */
    private val _itemGenerations = MutableStateFlow<Map<String, Int>>(emptyMap())
    val itemGenerations: StateFlow<Map<String, Int>> = _itemGenerations.asStateFlow()

    /** The current generation of [item] — see [itemGenerations]. */
    fun generationOf(item: PaymentItem): Int = _itemGenerations.value[item.id] ?: 0

    private val _paymentMethods = MutableStateFlow(visibleMethods())
    val paymentMethods: StateFlow<List<PaymentItem>> = _paymentMethods.asStateFlow()

    /**
     * The saved cards (card-on-file) this session offers — web's `paymentTokens` store, from each
     * method's `integrated_tokens`. Empty for information-request sessions. Managing them (rename /
     * delete / favorite) additionally needs a `wallet_session` — see [editToken] / [deleteToken] /
     * [setTokenFavorite].
     */
    private val _paymentTokens = MutableStateFlow(visibleTokens())
    val paymentTokens: StateFlow<List<PaymentToken>> = _paymentTokens.asStateFlow()

    /**
     * The saved gift cards / vouchers (secondary card-on-file) this session offers — web keeps them
     * in `mops` as `type: 'token'` secondaries; here they get their own flow, like [paymentTokens],
     * and never appear on [paymentMethods]. Balances are unknown at build time and resolved in the
     * background right after construction (one `/init` per token, with its stored number + pin);
     * watch [SavedSecondaryToken.balanceResolved]. A token whose `/init` fails stays listed but
     * disabled with [DisabledState.TokenInitFailed], as on web. Apply one with
     * [applySecondary]; rename / delete need a `wallet_session` — see [editToken] / [deleteToken].
     */
    private val _savedSecondaryTokens = MutableStateFlow(visibleSavedSecondaryTokens())
    val savedSecondaryTokens: StateFlow<List<SavedSecondaryToken>> = _savedSecondaryTokens.asStateFlow()

    /** Wallet API access and the wallet's own token list, when the widget data carried a `wallet_session`. */
    private val wallet = WalletTokens(params)

    private val loans = LoanSimulator(::apiClient, bus)

    /** Per-method save-token decisions — web's `registration` stores. */
    private val registrationByMethod = mutableMapOf<String, RegistrationState>()

    /** Per-temporary-gift-card save decisions, keyed by token id — web's temporary token `registration`. */
    private val registrationBySecondaryToken = mutableMapOf<String, RegistrationState>()

    private val _remainingAmountToPay = MutableStateFlow(splitter.remaining)
    val remainingAmountToPay: StateFlow<BigDecimal> = _remainingAmountToPay.asStateFlow()

    /**
     * `true` once the payment can actually be submitted: the split covers the amount **and** every
     * item in it whose plugin collects a form (the card's SecureFields form) reports that form
     * complete and valid. Web reaches the same guarantee from the other end — `setAsPrimarySource`
     * refuses an element that isn't fulfilled — but the reactive shape suits Kotlin's flow surface
     * better, and it lets a merchant select a method *before* its form is filled in.
     */
    private val _isPaymentFulfilled = MutableStateFlow(splitter.fulfilled)
    val isPaymentFulfilled: StateFlow<Boolean> = _isPaymentFulfilled.asStateFlow()

    /**
     * The slices [submitPayment] would send. A primary whose form is not complete and valid yet
     * (a mounted card form still empty, a CVV-gated saved card — see [setFulfilled]) is engaged but
     * **not** listed: it joins the list as soon as its form is valid. Web reaches the same `[]` by
     * refusing the engagement itself (`ELEMENT_NOT_FULFILLED`); natively `setPrimary` stays allowed
     * before input (SDK-12583 #30). Meanwhile the slices can sum to less than the order:
     * [remainingAmountToPay] still reads what that primary will cover.
     */
    private val _amountSplit = MutableStateFlow(splitter.splits)
    val amountSplit: StateFlow<List<PaymentSplit>> = _amountSplit.asStateFlow()

    /**
     * Every [PluginEvent] any plugin dispatched, tagged with its item id — the analog of web's
     * `element.on(...)` streams, flattened. The checkout itself already reacts to the load-bearing
     * ones (see [onPluginEvent]); collect this for rendering concerns (spinners, dim states, …).
     */
    private val _pluginEvents = MutableSharedFlow<CheckoutPluginEvent>(extraBufferCapacity = 64)
    val pluginEvents: SharedFlow<CheckoutPluginEvent> = _pluginEvents.asSharedFlow()

    /**
     * Plugins with a live host, keyed by item id — the checkout drives their web-parity lifecycle
     * (`onSessionSet` at host creation, `onAmountUpdate` when the split moves, `destroyClient` at
     * [teardown]).
     */
    private val activePlugins = mutableMapOf<String, Pair<PaymentItem, PartnerUiPlugin>>()

    /**
     * The last remaining amount plugins were told about — gates [notifyAmountUpdate], and is what
     * every [PluginHost.amount] reads, so a coordinator re-prepares on the same beat.
     */
    private val notifiedRemaining = MutableStateFlow(splitter.remaining)

    init {
        // Web emits CREATE + SET_SESSION + READY across init/setSession; one construction here.
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_CREATE,
            // Web sends navigator.userAgent + screen here; the platform itself travels on the message
            // envelope (`platform: android`), so this stays a genuine user agent, and `device` adds
            // what RUN would parse out of a web user agent (OS version, model).
            payload = monitoringPayload(
                "sessionType" to "v2",
                "user_agent" to CheckoutMonitoring.androidUserAgent(),
                "device" to CheckoutMonitoring.deviceContext(),
                "screen" to CheckoutMonitoring.screen(),
                // Only on a restore: the same instance continues after process death.
                "restored" to instance.restored.takeIf { it },
            ),
        )
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SET_SESSION,
            payload = monitoringPayload(
                "paymentSessionId" to session.id,
                "sessionType" to "v2",
                // No amount (web sends one): SDK-12220 keeps raw amounts out of every event.
                "nb_methods" to session.meansOfPayment.size,
            ),
        )
        // The states the session was built with (a platform suspension, an unreachable minimum).
        reportDisabledTransitions(emptyList(), meansOfPayment)
        bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_READY)

        startExpiryWatchdog()

        // Wallet session — fetch the shopper's token list once (web's `setWalletSession`); it only
        // gates management operations and syncs names/favorites, so a failure is reported but never
        // breaks the checkout.
        if (wallet.client != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    syncWalletTokens(wallet.fetch())
                    bus.post(
                        CheckoutEventCode.HEADLESS_CHECKOUT_SET_WALLET_SESSION,
                        payload = monitoringPayload("walletSessionId" to params.walletSession?.sessionId),
                    )
                } catch (e: Exception) {
                    bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_SET_WALLET_SESSION_FAILED, EventLevel.ERROR, errorPayload(e))
                }
            }
        }

        // A restore probes once its saved state is applied (see [restore]): a spent session is never probed.
        if (!instance.restored) runEligibilityChecks()

        // Saved gift cards carry no balance in the session — re-`/init` each one now (web's
        // `buildSecondaryPaymentToken` fires the same call as the token is built).
        resolveSavedSecondaryBalances()
    }

    /** The running expiry watchdog, so [setSession] can restart it against the new expiry. */
    private var watchdogJob: Job? = null

    /**
     * Expiry watchdog — web's `onExpires` (5s poll against the server-offset-corrected clock,
     * `server-datetime-checker.ts`). The one-shot clock sync happens on the watchdog's thread so
     * construction stays synchronous and network-free.
     */
    private fun startExpiryWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
        if (_sessionState.value == SessionState.READY) {
            watchdogJob = scope.launch(Dispatchers.IO) {
                delay(watchdogIntervalMs)
                datetimeChecker.sync()
                while (isActive) {
                    if (datetimeChecker.isExpiredForServer(session.expirationDate)) {
                        expire()
                        break
                    }
                    delay(watchdogIntervalMs)
                }
            }
        } else if (_sessionState.value == SessionState.EXPIRED) {
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_EXPIRED_SESSION,
                EventLevel.WARNING,
                monitoringPayload("paymentSessionId" to session.id),
            )
        }
    }

    /** Flip to `EXPIRED` and report it — from the watchdog, or from a submit that re-checked the clock. */
    private fun expire() {
        _sessionState.value = SessionState.EXPIRED
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_EXPIRED_SESSION,
            EventLevel.WARNING,
            monitoringPayload("paymentSessionId" to session.id),
        )
    }

    /** @throws PurseCheckoutException.CheckoutTornDown after [teardown]. */
    private fun requireOpen() {
        if (_isTornDown.value) throw PurseCheckoutException.CheckoutTornDown()
    }

    /**
     * Refuse to put a disabled item in the split — web's `setAsPrimarySource` (`METHOD_DISABLED`).
     * Checked against the live list, so a stale instance from an earlier emission is judged on the
     * current state, and the live instance is returned for the caller to engage; the submit lock
     * counts too. An item the current session no longer offers is refused as
     * [DisabledState.PartnerUiFatalError], like iOS, rather than entering the split from a
     * previous session.
     */
    private fun requireSelectable(item: PaymentItem): PaymentItem {
        val live = meansOfPayment.firstOrNull { it.id == item.id }
            ?: throw PurseCheckoutException.MethodDisabled(item.id, DisabledState.PartnerUiFatalError(NOT_IN_SESSION))
        val disabled = live.disabled ?: if (submitting) DisabledState.Submitting else null
        if (disabled != null) throw PurseCheckoutException.MethodDisabled(item.id, disabled)
        return live
    }

    /**
     * Refuse to engage an item no plugin serves (a missing partner artifact, a template nothing
     * registers) — SDK-12583 #44. Web refuses at engagement too, since such an element never
     * fulfills; `METHOD_DISABLED` rather than web's `ELEMENT_NOT_FULFILLED`, because natively an
     * unfilled form may be engaged. The item is retired as [refuseUnservedSplit] would at submit,
     * so [paymentMethods] shows why; [refuseUnservedSplit] stays as the net for a split restored
     * from a saved state.
     */
    private fun requireServed(live: PaymentItem): PaymentItem {
        if (isServed(live)) return live
        retireUnserved(live)
        throw PurseCheckoutException.MethodDisabled(
            live.id,
            meansOfPayment.firstOrNull { it.id == live.id }?.disabled
                ?: DisabledState.PartnerUiFatalError(PartnerArtifacts.missingPluginMessage(live.partner, live.method)),
        )
    }

    /**
     * Eligibility pre-check — web's `getEligibilityCheck` at session build
     * (`item-factory/primaries.ts:118`): a plugin that rejects the current client/session gets its
     * method deactivated with the filtered PLUGIN_INCOMPATIBLE code before it is rendered.
     *
     * A probe may `/init` (PayPal bnpl in redirection mode), so none runs on a session that is not
     * [SessionState.READY] — a restored one whose payment already left, an expired one — nor after a
     * `/validate` consumed it (SDK-12461: never re-`/init` a spent session).
     */
    private fun runEligibilityChecks() {
        meansOfPayment.forEach { item ->
            val plugin = PluginRegistry.getPlugin(item.partner, item.method, session.source)
            if (plugin == null) {
                // A method the session offers but no plugin serves. When a Purse artifact would serve
                // it, say which one: the most likely cause is a missing Gradle dependency.
                PartnerArtifacts.forMethod(item.partner, item.method)?.let { artifact ->
                    val hint = PartnerArtifacts.missingPluginMessage(item.partner, item.method)
                    Log.w("PurseHeadlessCheckout", "session offers ${item.id} but $hint")
                    // An integration gap Purse would otherwise never see: the merchant ships without
                    // the artifact and the method silently never renders.
                    bus.post(
                        CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_DISABLED,
                        EventLevel.WARNING,
                        monitoringPayload(
                            "partner" to item.partner.wireValue,
                            "method" to item.method.wireValue,
                            "code" to MISSING_PARTNER_ARTIFACT,
                            "artifact" to artifact,
                        ),
                    )
                }
                return@forEach
            }
            scope.launch {
                if (validationConsumed || _sessionState.value != SessionState.READY) return@launch
                try {
                    plugin.ensureClientCompatibility(pluginContext(item))
                } catch (e: Exception) {
                    // Web's `pluginIsIncompatibleWithClient` partner-UI event — a nominal deactivation,
                    // logged as a WARNING since SDK-12071, never an error.
                    bus.post(
                        CheckoutEventCode.HEADLESS_CHECKOUT_PARTNER_UI_EVENT,
                        EventLevel.WARNING,
                        monitoringPayload(
                            "code" to PLUGIN_INCOMPATIBLE_EVENT,
                            "partner" to item.partner.wireValue,
                            "method" to item.method.wireValue,
                            "reason" to e.message?.take(MAX_REASON_LENGTH),
                        ),
                    )
                    deactivate(item, DisabledState.PluginIncompatible)
                }
            }
        }
    }

    // --- session refresh (SDK-12216 / US-24) ----------------------------------------------------------

    /**
     * Hand this checkout a **new session** without rebuilding it — web's `setSession`. Use it when
     * the cart changed (the merchant backend minted a new Client Session for the new amount) or the
     * current session expired ([sessionState] is `EXPIRED`) and a fresh one was issued.
     *
     * What survives, mirroring web's `payment.setSession`: a **primary method whose configuration is
     * unchanged** between the two sessions (`protocols[partner][method]` deep-equal) keeps its
     * collected data, its form-fulfilment gate, its save-token decision and its live plugin — and,
     * beyond web, its place as the split's primary when it was selected. Everything else is torn
     * down: methods that changed or disappeared lose their plugin (`destroyClient`) and get a new
     * [itemGenerations] generation so any UI remembered for them rebuilds; applied gift cards and
     * their registrations are dropped (they were tokenized against the old session); saved cards and
     * saved gift cards are rebuilt from the new session. The amount is the new session's; the
     * watchdog restarts against its expiry; [sessionState] returns to `READY`.
     *
     * Same session id → ignored (a warning is logged), as on web.
     *
     * @throws PurseCheckoutException.SessionExpired when the new session is already expired.
     * @throws PurseCheckoutException.SubmitBlocked while a payment is being submitted.
     * @throws PurseCheckoutException.CheckoutTornDown after [teardown].
     * @throws eu.purse.core.session.PurseSessionException.SessionMalformed if [widgetData] can't be decoded.
     * @throws eu.purse.core.session.PurseSessionException.EnvironmentNotAllowed `ENVIRONMENT_NOT_ALLOWED`
     * — the new session is TEST / DEVELOPMENT in a release app, exactly as at [init]; the current
     * session is kept.
     */
    suspend fun setSession(widgetData: String) {
        requireOpen()
        if (_sessionState.value == SessionState.SUBMITTING) throw PurseCheckoutException.SubmitBlocked(SessionState.SUBMITTING)
        val (newParams, newSession, newRoot) = resolve(widgetData, environmentPolicy, disabledMethods)
        this.widgetData = widgetData
        if (newSession.id == session.id) {
            Log.w("PurseHeadlessCheckout", "setSession: attempting to set the same payment session again, ignoring.")
            return
        }
        withContext(Dispatchers.IO) { runCatching { datetimeChecker.sync() } }
        if (datetimeChecker.isExpiredForServer(newSession.expirationDate)) {
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_EXPIRED_SESSION,
                EventLevel.WARNING,
                monitoringPayload("paymentSessionId" to newSession.id),
            )
            throw PurseCheckoutException.SessionExpired(newSession.id)
        }
        applySession(newParams, newSession, newRoot)
    }

    private fun applySession(newParams: PurseSessionParams, newSession: PaymentSession, newRoot: String) {
        val previous = session
        val previousItems = meansOfPayment
        // A primary method survives (keeps its plugin and any in-progress input) only when its own
        // configuration is unchanged — web's `hasSameMethodConfiguration`. Tokens ride along their
        // method: a saved card survives when its method does and the new session still lists it.
        val survivingMethodIds = previousItems
            .filterIsInstance<PrimaryMethod>()
            .filter { previous.source.sameMethodConfiguration(newSession.source, it.partner, it.method) }
            .map { it.id }
            .toSet()
        val survivingTokenIds = previousItems
            .filterIsInstance<PaymentToken>()
            .filter { it.methodId in survivingMethodIds }
            .filter { token -> newSession.meansOfPayment.any { it is PaymentToken && it.id == token.id } }
            .map { it.id }
            .toSet()
        val survivors = survivingMethodIds + survivingTokenIds
        val previousPrimaryId = splitter.primaryMethod?.id

        // Tear down what does not survive.
        val dropped = activePlugins.filterKeys { it !in survivors }
        dropped.forEach { (id, tracked) ->
            activePlugins.remove(id)
            val (item, plugin) = tracked
            scope.launch { runCatching { plugin.destroyClient(pluginContext(item)) } }
        }
        collectedByMethod.keys.retainAll(survivors)
        fulfilledByMethod.keys.retainAll(survivors)
        registrationByMethod.keys.retainAll(survivors)
        registrationBySecondaryToken.clear()
        val generations = _itemGenerations.value.toMutableMap()
        previousItems.map { it.id }.filter { it !in survivors }.forEach { id ->
            generations[id] = (generations[id] ?: 0) + 1
        }
        _itemGenerations.value = generations

        // Swap the session and rebuild the list from it.
        params = newParams
        session = newSession
        paymentApiRoot = newRoot
        CheckoutMonitoring.sessionChanged(newParams, newSession.id)
        meansOfPayment = newSession.meansOfPayment
        splitter.reset(newSession.amount)
        // Beyond web (which resets the whole split): an unchanged, still-selectable primary stays
        // selected — the shopper's choice is "input still valid" in the AC's sense.
        if (previousPrimaryId != null && previousPrimaryId in survivors) {
            (meansOfPayment.firstOrNull { it.id == previousPrimaryId && it.disabled == null } as? PrimarySource)
                ?.let { splitter.setPrimary(it) }
        }
        _paymentSession.value = newSession
        validationConsumed = false
        _sessionState.value =
            if (newSession.expirationDate.isBefore(Instant.now())) SessionState.EXPIRED else SessionState.READY

        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SET_SESSION,
            payload = monitoringPayload(
                "paymentSessionId" to newSession.id,
                "previousPaymentSessionId" to previous.id,
                "sessionType" to "v2",
                "nb_methods" to newSession.meansOfPayment.size,
                "nb_surviving_methods" to survivingMethodIds.size,
            ),
        )

        refresh()
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
        syncWalletTokens(wallet.tokens)
        startExpiryWatchdog()
        runEligibilityChecks()
        resolveSavedSecondaryBalances()
    }

    /** Web's `hasSameMethodConfiguration`: the two sessions describe `(partner, method)` identically. */
    private fun LegacyPaymentSession.sameMethodConfiguration(
        other: LegacyPaymentSession,
        partner: Partner,
        method: Method,
    ): Boolean {
        val mine = protocols[partner]?.get(method) ?: return false
        return mine == other.protocols[partner]?.get(method)
    }

    val currency: String get() = session.currency
    val isInformationRequest: Boolean get() = session.isInformationRequest
    val currentSessionId: String get() = session.id

    val primaryMethods: List<PrimaryMethod> get() = _paymentMethods.value.filterIsInstance<PrimaryMethod>()
    val secondaryMethods: List<SecondaryMethod> get() = _paymentMethods.value.filterIsInstance<SecondaryMethod>()

    /** Applied secondary tokens, in the order they were added. */
    val appliedSecondaries: List<SecondaryToken> get() = splitter.appliedSecondaries

    /**
     * Choose (or clear, with `null`) the primary method that covers the remaining amount.
     *
     * @throws PurseCheckoutException.MethodDisabled when [method] is disabled (its `disabled` state,
     * or a submit in flight) — web's `METHOD_DISABLED` — the current session no longer offers it
     * (a stale instance from before [setSession]), or no plugin serves it (a missing partner
     * artifact): that method is then retired with [DisabledState.PartnerUiFatalError] and the split
     * is left as it was (unless that method already was the primary — engaged by [restore] — which
     * the retirement clears).
     */
    fun setPrimary(method: PrimaryMethod?) {
        val live = if (method != null) {
            val live = requireServed(requireSelectable(method)) as PrimaryMethod
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_SET_PRIMARY,
                payload = monitoringPayload("partner" to method.partner.wireValue, "method" to method.method.wireValue),
            )
            live
        } else {
            bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_CLEAR_PRIMARY_SPLIT)
            null
        }
        splitter.setPrimary(live)
        refresh()
    }

    /** Clear the primary from the split, keeping applied secondaries — web's `clearPrimarySplit`. */
    fun clearPrimarySplit() = setPrimary(null)

    // --- saved cards (wallet) ---------------------------------------------------------------------

    /**
     * Pay with a saved card — web's `token.setAsPrimarySource()`.
     *
     * A token that still needs its CVV ([PaymentToken.requiresCvv]) is **not** payable as it
     * stands: selecting it arms the same per-item fulfillment gate a fresh card form arms at mount,
     * so [isPaymentFulfilled] stays `false` — and [submitPayment] throws
     * [PurseCheckoutException.ItemNotFulfilled] — until the CVV-only form rendered for it (the card
     * element, or `rememberCardCoordinator(host(token), …)`) reports valid through
     * [setFulfilled]. A token behind the no-CVV gates is payable immediately, as before — and so is
     * a token with no card form behind it at all (a saved PayPal: [PaymentToken.isVaultedCard]
     * `false`), for which no CVV exists.
     *
     * @throws PurseCheckoutException.MethodDisabled when [token] is disabled — web's `METHOD_DISABLED` —
     * the current session no longer offers it, or no plugin serves it (retired, as in [setPrimary]).
     */
    fun setPrimaryToken(token: PaymentToken) {
        val live = requireServed(requireSelectable(token)) as PaymentToken
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_PRIMARY_TOKEN_SET_AS_PRIMARY,
            payload = monitoringPayload("partner" to token.partner.wireValue, "method" to token.method.wireValue),
        )
        // Armed at selection rather than at form mount so a host that never renders the CVV form
        // cannot submit a token the PSP wants a CVV for; a mounted form then owns the flag.
        if (live.requiresCvv) fulfilledByMethod.putIfAbsent(live.id, false)
        splitter.setPrimary(live)
        refresh()
    }

    /** The current save-token decision for [method] (defaults from its `SaveTokenMode`). */
    fun registrationOf(method: PrimaryMethod): RegistrationState =
        registrationByMethod[method.id] ?: RegistrationState(method.saveTokenMode.registeredByDefault)

    /**
     * Decide whether [method]'s fresh card should be saved at `/validate`, optionally under [name]
     * — web's `method.register(value, {name})`. The label must match web's
     * `^[a-zA-Z0-9\s]{1,25}$` and be unique across saved tokens.
     *
     * On a method whose `save_token_mode` leaves the shopper no choice ([PrimaryMethod.canBeRegistered]
     * `false`) the call is ignored with a warning, as on web (`TOKEN_NOT_REGISTERABLE` on the console):
     * a log line and a WARNING `HEADLESS_CHECKOUT_METHOD_REGISTER` carrying `code: METHOD_NOT_REGISTERABLE`
     * (no `saveToken`), no exception, the decision unchanged (SDK-12583 #28).
     *
     * @throws PurseCheckoutException.WalletOperationFailed INVALID_TOKEN_NAME / TOKEN_NAME_EXISTS.
     */
    fun register(method: PrimaryMethod, registered: Boolean = true, name: String? = null) {
        if (!method.canBeRegistered) {
            Log.w(
                "PurseHeadlessCheckout",
                "${method.id} cannot be registered (save_token_mode=${method.saveTokenMode}), ignoring register($registered)",
            )
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_REGISTER,
                EventLevel.WARNING,
                // No `saveToken`: nothing was decided, so an opt-in count must not see one.
                monitoringPayload(
                    "partner" to method.partner.wireValue,
                    "method" to method.method.wireValue,
                    "code" to PurseErrorCode.METHOD_NOT_REGISTERABLE.name,
                ),
            )
            return
        }
        if (name != null) validateTokenLabel(name, excludingTokenId = null)
        registrationByMethod[method.id] =
            RegistrationState(registered, name ?: registrationByMethod[method.id]?.name)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_REGISTER,
            payload = monitoringPayload(
                "partner" to method.partner.wireValue,
                "method" to method.method.wireValue,
                "saveToken" to registered,
            ),
        )
    }

    /**
     * The current save decision for a **temporary** gift card (one the shopper just typed and
     * [getSecondaryToken] tokenized) — defaults from its method's `SaveTokenMode`, like primaries.
     * Always `registered = false` for a saved instrument.
     */
    fun registrationOf(token: SecondaryToken): RegistrationState =
        if (token.isSaved) {
            RegistrationState(registered = false)
        } else {
            registrationBySecondaryToken[token.id] ?: RegistrationState(token.saveTokenMode.registeredByDefault)
        }

    /**
     * Ask to keep a temporary gift card for the next session, optionally under [name] — web's
     * `temporaryToken.register(value, {name})`. Travels into `/validate` as
     * `payment_preferences.registration` + `payment_data.card.token_label` on that card's item.
     * Same label rules as [register].
     *
     * @throws PurseCheckoutException.WalletOperationFailed TOKEN_NOT_REGISTERABLE (the method's
     * policy doesn't let the shopper choose, or the token is already saved) / INVALID_TOKEN_NAME /
     * TOKEN_NAME_EXISTS.
     */
    fun registerSecondary(token: SecondaryToken, registered: Boolean = true, name: String? = null) {
        if (!token.canBeRegistered) {
            throw PurseCheckoutException.WalletOperationFailed(
                if (token.isSaved) {
                    "${token.id} is already a saved instrument"
                } else {
                    "${token.id} cannot be registered (save_token_mode=${token.saveTokenMode})"
                },
                PurseErrorCode.TOKEN_NOT_REGISTERABLE,
            )
        }
        if (name != null) validateTokenLabel(name, excludingTokenId = null)
        registrationBySecondaryToken[token.id] =
            RegistrationState(registered, name ?: registrationBySecondaryToken[token.id]?.name)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SECONDARY_TOKEN_REGISTER,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "saveToken" to registered,
            ),
        )
    }

    /**
     * Rename a saved card (`PATCH …/tokens/{id}/name`) — web's `token.edit({name})`. Needs a
     * wallet session and the token present in the wallet.
     */
    suspend fun editToken(token: PaymentToken, name: String) {
        val client = wallet.requireClient()
        wallet.requireToken(token.id)
        validateTokenLabel(name, excludingTokenId = token.id)
        withContext(Dispatchers.IO) { client.editTokenName(token.id, name) }
        updateTokenItem(token.id) { it.copy(name = name) }
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_TOKEN_EDIT,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "tokenId" to token.id,
            ),
        )
    }

    /**
     * Delete a saved card (`DELETE …/tokens/{id}`) — web's `token.delete()`: also clears it from
     * the split and removes it from [paymentTokens].
     */
    suspend fun deleteToken(token: PaymentToken) {
        val client = wallet.requireClient()
        wallet.requireToken(token.id)
        withContext(Dispatchers.IO) { client.deleteToken(token.id) }
        if (splitter.primaryMethod?.id == token.id) splitter.setPrimary(null)
        meansOfPayment = meansOfPayment.filterNot { it.id == token.id }
        wallet.forget(token.id)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_TOKEN_DELETE,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "tokenId" to token.id,
            ),
        )
        refresh()
    }

    /**
     * Toggle a saved card's favorite flag — web's `token.setAsFavorite()`: optimistic local update,
     * reverted if the wallet call fails.
     */
    suspend fun setTokenFavorite(token: PaymentToken) {
        val client = wallet.requireClient()
        wallet.requireToken(token.id)
        val newFavorite = !token.favorite
        updateTokenItem(token.id) { it.copy(favorite = newFavorite) }
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_TOKEN_SET_FAVORITE,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "tokenId" to token.id,
                "favorite" to newFavorite,
            ),
        )
        try {
            val tokens = withContext(Dispatchers.IO) {
                client.setAsFavorite(token.id, newFavorite)
                wallet.fetch()
            }
            syncWalletTokens(tokens)
        } catch (e: Exception) {
            updateTokenItem(token.id) { it.copy(favorite = !newFavorite) }
            throw e
        }
    }

    /** Delete every wallet token — web's `deleteAllTokens()`. */
    suspend fun deleteAllTokens() {
        val client = wallet.requireClient()
        withContext(Dispatchers.IO) { client.deleteAllTokens() }
        val tokenIds = visibleTokens().map { it.id }.toSet()
        if (splitter.primaryMethod?.id in tokenIds) splitter.setPrimary(null)
        // Saved gift cards are wallet tokens too — gone with the rest, and out of the split.
        meansOfPayment.filterIsInstance<SavedSecondaryToken>().forEach { splitter.clearSplit(it.asSecondaryToken()) }
        meansOfPayment = meansOfPayment.filterNot { it is PaymentToken || it is SavedSecondaryToken }
        wallet.clear()
        bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_DELETE_ALL_TOKENS)
        refresh()
    }

    /** Web's token-name rules, checked against the session's tokens and the wallet's. */
    private fun validateTokenLabel(name: String, excludingTokenId: String?) {
        val taken = (visibleTokens().map { it.id to it.name } + visibleSavedSecondaryTokens().map { it.id to it.name })
            .filter { (id, _) -> id != excludingTokenId }
            .map { (_, tokenName) -> tokenName }
        wallet.validateLabel(name, taken, excludingTokenId)
    }

    /** Overlay the wallet's names/favorites onto the session's token items (web's subscription). */
    private fun syncWalletTokens(tokens: List<WalletApiClient.WalletToken>) {
        val byId = tokens.associateBy { it.id }
        meansOfPayment = meansOfPayment.map { item ->
            when (item) {
                is PaymentToken -> {
                    val walletToken = byId[item.id] ?: return@map item
                    item.copy(
                        favorite = walletToken.favorite ?: item.favorite,
                        name = walletToken.name ?: item.name,
                    )
                }
                is SavedSecondaryToken -> {
                    val walletToken = byId[item.id] ?: return@map item
                    item.copy(
                        favorite = walletToken.favorite ?: item.favorite,
                        name = walletToken.name ?: item.name,
                    )
                }
                else -> item
            }
        }
        _paymentTokens.value = visibleTokens()
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
    }

    private fun updateTokenItem(tokenId: String, transform: (PaymentToken) -> PaymentToken) {
        meansOfPayment = meansOfPayment.map {
            if (it is PaymentToken && it.id == tokenId) transform(it) else it
        }
        _paymentTokens.value = visibleTokens()
    }

    /**
     * Release everything this checkout owns — stops the expiry watchdog and any background work,
     * and gives every live plugin its `destroyClient`. Web's `teardown()`. Call it when the checkout
     * screen is dismissed for good (not on configuration changes). Afterwards [isTornDown] is `true`
     * and every operation that reaches the network, hands out a host or replaces the session throws
     * [PurseCheckoutException.CheckoutTornDown]; calling it again is a no-op.
     */
    /**
     * Snapshot this checkout for [restore] after process death: the session's `widget.data`, the
     * primary selection, the applied gift cards and their slices, the save decisions, what the native
     * steps collected (JSON-representable values only) and whether a submit has left the device.
     * Cheap and synchronous — call it from `onSaveInstanceState`, a `SavedStateHandle`, or a
     * `rememberSaveable` saver. No card data is ever included.
     *
     * @throws PurseCheckoutException.CheckoutTornDown after [teardown].
     */
    fun saveState(): CheckoutSavedState {
        if (_isTornDown.value) throw PurseCheckoutException.CheckoutTornDown()
        val splits = splitter.splits
        val json = JSONObject()
            .put(CheckoutSavedState.KEY_VERSION, CheckoutSavedState.VERSION)
            .put(CheckoutSavedState.WIDGET_DATA, widgetData)
            .put(CheckoutSavedState.INSTANCE_ID, instanceId)
            .put(CheckoutSavedState.LOCKED_ENVIRONMENT, environmentPolicy.locked?.wireValue ?: JSONObject.NULL)
            .put(
                CheckoutSavedState.DISABLED_METHODS,
                JSONArray().also { array ->
                    disabledMethods.forEach {
                        array.put(JSONObject().put("partner", it.partner.wireValue).put("method", it.method.wireValue))
                    }
                },
            )
            .put(CheckoutSavedState.PRIMARY_ID, splitter.primaryMethod?.id ?: JSONObject.NULL)
            .put(
                CheckoutSavedState.SECONDARIES,
                JSONArray().also { array ->
                    splits.filter { it.source is SecondaryToken }
                        .forEach { array.put((it.source as SecondaryToken).toSavedJson(it.amount)) }
                },
            )
            .put(CheckoutSavedState.REGISTRATION_BY_METHOD, registrationByMethod.toSavedJson())
            .put(CheckoutSavedState.REGISTRATION_BY_SECONDARY_TOKEN, registrationBySecondaryToken.toSavedJson())
            .put(
                CheckoutSavedState.COLLECTED,
                JSONObject().also { out -> collectedByMethod.forEach { (id, data) -> out.put(id, data.toSavedJson()) } },
            )
            .put(
                CheckoutSavedState.SUBMITTED,
                validationConsumed || ValidateGuard.isSpent(session.id) ||
                    _sessionState.value == SessionState.SUBMITTING || _sessionState.value == SessionState.SUBMITTED,
            )
            .put(CheckoutSavedState.SAVED_AT, System.currentTimeMillis())
        return CheckoutSavedState(json)
    }

    private fun Map<String, RegistrationState>.toSavedJson(): JSONObject = JSONObject().also { out ->
        forEach { (id, state) -> out.put(id, JSONObject().put("registered", state.registered).put("name", state.name ?: JSONObject.NULL)) }
    }

    private fun JSONObject.toRegistrations(): Map<String, RegistrationState> = keys().asSequence().associateWith { id ->
        val entry = getJSONObject(id)
        RegistrationState(entry.optBoolean("registered"), entry.optString("name").takeIf { !entry.isNull("name") })
    }

    /** Replay a [CheckoutSavedState] onto this freshly built checkout — see [restore]. */
    private fun applySavedState(json: JSONObject) {
        json.optJSONObject(CheckoutSavedState.REGISTRATION_BY_METHOD)?.let { registrationByMethod.putAll(it.toRegistrations()) }
        json.optJSONObject(CheckoutSavedState.REGISTRATION_BY_SECONDARY_TOKEN)?.let {
            registrationBySecondaryToken.putAll(it.toRegistrations())
        }
        json.optJSONObject(CheckoutSavedState.COLLECTED)?.let { collected ->
            collected.keys().forEach { id -> collectedByMethod[id] = collected.getJSONObject(id).toCollectedMap() }
        }
        json.optJSONArray(CheckoutSavedState.SECONDARIES)?.let(::restoreSecondaries)
        json.optString(CheckoutSavedState.PRIMARY_ID).takeIf { !json.isNull(CheckoutSavedState.PRIMARY_ID) }?.let(::restorePrimary)
        if (json.optBoolean(CheckoutSavedState.SUBMITTED)) markSubmittedBeforeDeath()
        refresh()
    }

    private fun restoreSecondaries(array: JSONArray) {
        for (i in 0 until array.length()) {
            val (token, amount) = secondaryTokenFromSavedJson(array.getJSONObject(i))
            // A slice the new session cannot honour (a smaller order, a spent usage limit) is dropped.
            runCatching { splitter.takeSplit(token, amount) }
                .onFailure { Log.w("PurseHeadlessCheckout", "restore: dropping ${token.id}: ${it.message}") }
        }
    }

    private fun restorePrimary(id: String) {
        val item = meansOfPayment.firstOrNull { it.id == id } as? PrimarySource
        if (item == null || (item as PaymentItem).disabled != null) {
            Log.w("PurseHeadlessCheckout", "restore: primary $id is not selectable in the session, skipping")
            return
        }
        // Armed at selection, as setPrimaryToken does: a CVV-gated token stays unfulfilled until its form says otherwise.
        if (item is PaymentToken && item.requiresCvv) fulfilledByMethod.putIfAbsent(item.id, false)
        splitter.setPrimary(item)
    }

    /**
     * A `/validate` left the device before the process died: the session's one submit is spent
     * whatever the answer was. Never send another; the merchant confirms the outcome.
     */
    private fun markSubmittedBeforeDeath() {
        validationConsumed = true
        if (_sessionState.value != SessionState.EXPIRED && _sessionState.value != SessionState.TERMINATED) {
            _sessionState.value = SessionState.SUBMITTED
        }
    }

    fun teardown() {
        if (!_isTornDown.compareAndSet(expect = false, update = true)) return
        // Give every tracked plugin its destroyClient (web parity), then cancel everything.
        val plugins = activePlugins.values.toList()
        activePlugins.clear()
        scope.launch {
            plugins.forEach { (item, plugin) -> runCatching { plugin.destroyClient(pluginContext(item)) } }
        }.invokeOnCompletion { scope.cancel() }
        bus.flush()
    }

    /** The per-partner config for a secondary method (PAN/CVV rules, take policy) — `null` if none. */
    fun secondaryConfig(method: SecondaryMethod): SecondaryConfig? = SecondaryConfigs.forMethod(method)

    /**
     * Tokenize a secondary card — `POST /init` — against the amount a primary would still cover,
     * returning the [SecondaryToken] (balance/name/expiry) to hand to [applySecondary]. Validate
     * PAN/CVV with [secondaryConfig] first. Blocking API work happens via `suspend`; move it to
     * `Dispatchers.IO` at the call site.
     *
     * @throws PurseCheckoutException.NoSecondaryConfig / InvalidSecondaryCard / SecondaryTokenizationFailed
     * @throws eu.purse.core.api.PaymentApiException on network/API failure.
     */
    suspend fun getSecondaryToken(method: SecondaryMethod, pan: String, cvv: String? = null): SecondaryToken =
        try {
            bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_GET_SECONDARY_TOKEN)
            val api = apiClient()
            withContext(Dispatchers.IO) { SecondaryTokenizer(api).tokenize(method, pan, cvv, splitter.remaining) }
        } catch (e: Exception) {
            // A terminal API answer (already submitted / expired / gone) ends the whole session,
            // not just this tokenization — web's `onSessionTerminated` path (`secondaries.ts:176`).
            if (e.sessionTerminal()) _sessionState.value = SessionState.TERMINATED
            throw e
        }

    /**
     * Draw an applied [token] down against what's left. A splittable gift card
     * ([SecondaryTakePolicy.NONE][eu.purse.checkout.payment.secondary.SecondaryTakePolicy.NONE])
     * takes exactly [amount], which it requires, as on web; a non-splittable one (`MAX`, loyalty)
     * takes the most it can cover and ignores [amount]. See [PursePaymentSplitter].
     *
     * @throws PurseCheckoutException.InvalidTake `INVALID_TAKE_AMOUNT` when [amount] is missing on
     * a splittable card, or is negative, above the balance or above what is left to pay;
     * `MAX_AMOUNT_REACHED` / `USAGE_LIMIT_ERROR` as described on [PursePaymentSplitter.takeSplit].
     */
    fun applySecondary(token: SecondaryToken, amount: BigDecimal? = null) {
        splitter.takeSplit(token, amount)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SECONDARY_TOKEN_TAKE,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                // Whether the shopper chose the slice, never how much it is.
                "partial" to (amount != null),
            ),
        )
        refresh()
    }

    fun removeSecondary(token: SecondaryToken) {
        splitter.clearSplit(token)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SECONDARY_TOKEN_REMOVE_FROM_SPLIT,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "id" to token.id,
            ),
        )
        refresh()
    }

    // --- saved secondary tokens (gift cards on file) -----------------------------------------------

    /**
     * Draw a **saved** gift card into the split — the saved-token counterpart of
     * [applySecondary] for a [SecondaryToken]. The latest known state of the token is used, so a
     * stale instance from an earlier [savedSecondaryTokens] emission is fine.
     *
     * @throws PurseCheckoutException.MethodDisabled (`METHOD_DISABLED`) when the token is disabled —
     * typically [DisabledState.TokenInitFailed], its issuer refused the `/init` — with the reason on
     * [PurseCheckoutException.MethodDisabled.disabled], as web does (SDK-12583 #18).
     * `FAILED_TO_INIT_SECONDARY_TOKEN` stays reserved for a card tokenized during the session
     * ([getSecondaryToken]).
     * @throws PurseCheckoutException.SecondaryTokenizationFailed with
     * [PurseErrorCode.SECONDARY_TOKEN_EMPTY_BALANCE] while the balance isn't resolved yet or is zero.
     * @throws PurseCheckoutException.InvalidTake as the [SecondaryToken] overload — notably
     * `INVALID_TAKE_AMOUNT` when [amount] is missing on a splittable card.
     */
    fun applySecondary(token: SavedSecondaryToken, amount: BigDecimal? = null) {
        val current = savedSecondary(token.id) ?: token
        current.disabled?.let { throw PurseCheckoutException.MethodDisabled(token.id, it) }
        if (!current.balanceResolved || current.balance.signum() <= 0) {
            throw PurseCheckoutException.SecondaryTokenizationFailed(
                if (current.balanceResolved) {
                    "saved token ${token.id} has no balance"
                } else {
                    "saved token ${token.id} balance is not resolved yet"
                },
                PurseErrorCode.SECONDARY_TOKEN_EMPTY_BALANCE,
            )
        }
        applySecondary(current.asSecondaryToken(), amount)
    }

    /** Put a saved gift card's amount back — see [removeSecondary]. */
    fun removeSecondary(token: SavedSecondaryToken) {
        removeSecondary((savedSecondary(token.id) ?: token).asSecondaryToken())
    }

    /**
     * Rename a saved gift card (`PATCH …/tokens/{id}/name`) — same rules as the card overload of
     * [editToken]: wallet session required, token present in the wallet, label valid and unique.
     */
    suspend fun editToken(token: SavedSecondaryToken, name: String) {
        val client = wallet.requireClient()
        wallet.requireToken(token.id)
        validateTokenLabel(name, excludingTokenId = token.id)
        withContext(Dispatchers.IO) { client.editTokenName(token.id, name) }
        updateSavedSecondary(token.id) { it.copy(name = name) }
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_TOKEN_EDIT,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "tokenId" to token.id,
            ),
        )
    }

    /**
     * Delete a saved gift card (`DELETE …/tokens/{id}`) — web's secondary `token.delete()`: also
     * clears it from the split and removes it from [savedSecondaryTokens].
     */
    suspend fun deleteToken(token: SavedSecondaryToken) {
        val client = wallet.requireClient()
        wallet.requireToken(token.id)
        withContext(Dispatchers.IO) { client.deleteToken(token.id) }
        splitter.clearSplit(token.asSecondaryToken())
        meansOfPayment = meansOfPayment.filterNot { it.id == token.id }
        wallet.forget(token.id)
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_TOKEN_DELETE,
            payload = monitoringPayload(
                "partner" to token.partner.wireValue,
                "method" to token.method.wireValue,
                "tokenId" to token.id,
            ),
        )
        refresh()
    }

    /**
     * Re-`/init` every saved gift card to learn its balance — sequentially on one IO coroutine,
     * because `InitGuard` coalesces concurrent `/init`s of the same `(partner, method, amount)`
     * and two saved cards of one issuer would otherwise share a single answer.
     */
    private fun resolveSavedSecondaryBalances() {
        val saved = meansOfPayment.filterIsInstance<SavedSecondaryToken>()
        if (saved.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            saved.forEach { token -> resolveSavedSecondaryBalance(token) }
        }
    }

    private fun resolveSavedSecondaryBalance(token: SavedSecondaryToken) {
        try {
            val config = SecondaryConfigs.forMethod(token.partner, token.method)
                ?: throw PurseCheckoutException.NoSecondaryConfig("no secondary config for saved token ${token.id}")
            val method = SecondaryMethod(
                "${token.partner.wireValue}-${token.method.wireValue}",
                token.partner, token.method, token.configuration, disabled = null,
            )
            val payload = ItemPayload(
                partner = token.partner,
                method = token.method,
                amount = splitter.remaining,
                paymentData = config.buildInitPaymentData(token.pan, token.cvv),
            ).toJson()
            val parsed = config.parseToken(method, apiClient().init(payload), token.pan, token.cvv)
            updateSavedSecondary(token.id) {
                it.copy(
                    balance = parsed.balance,
                    totalBalance = parsed.totalBalance,
                    balanceResolved = true,
                    name = it.name.ifBlank { parsed.name },
                    expirationDate = it.expirationDate ?: parsed.expirationDate.ifBlank { null },
                )
            }
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_GET_SECONDARY_TOKEN,
                payload = monitoringPayload(
                    "partner" to token.partner.wireValue,
                    "method" to token.method.wireValue,
                    "tokenId" to token.id,
                    "saved" to true,
                ),
            )
        } catch (e: Exception) {
            // A terminal API answer ends the whole session (web's `onSessionTerminated`); anything
            // else dims just this token — it stays listed, technically disabled.
            if (e.sessionTerminal()) {
                _sessionState.value = SessionState.TERMINATED
                return
            }
            deactivate(token, DisabledState.TokenInitFailed)
            _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_PAYMENT_ERROR,
                EventLevel.WARNING,
                errorPayload(e, "saved secondary token init failed", "tokenId" to token.id),
            )
        }
    }

    private fun savedSecondary(tokenId: String): SavedSecondaryToken? =
        meansOfPayment.firstOrNull { it is SavedSecondaryToken && it.id == tokenId } as SavedSecondaryToken?

    private fun updateSavedSecondary(tokenId: String, transform: (SavedSecondaryToken) -> SavedSecondaryToken) {
        meansOfPayment = meansOfPayment.map {
            if (it is SavedSecondaryToken && it.id == tokenId) transform(it) else it
        }
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
    }

    /** The saved gift cards, minus filtered states — what [savedSecondaryTokens] renders. */
    private fun visibleSavedSecondaryTokens(): List<SavedSecondaryToken> =
        meansOfPayment.filterIsInstance<SavedSecondaryToken>().filterNot { it.disabled?.isFiltered == true }
            .map { it.lockedWhileSubmitting() as SavedSecondaryToken }

    // --- interactive plugins (e.g. Google Pay) ---------------------------------------------------

    /**
     * Stash data an interactive plugin collected outside the headless flow — e.g. the Google Pay
     * token + selected network from the payment sheet — keyed to [item]. It's threaded into that
     * item's `preValidation` on the next [submitPayment] (via `PartnerUiContext.collected`).
     */
    fun setCollected(item: PaymentItem, data: Map<String, Any?>) {
        collectedByMethod[item.id] = data
    }

    /**
     * Report whether [item]'s own interactive form is complete and valid — the Kotlin analog of web
     * partner-ui's `fulfilled` event (`{ isFulfilled }`), which its `PaymentElement` mirrors as
     * `isFulfilled()`. While any item in the current split reports `false`, [isPaymentFulfilled] is
     * `false` and [submitPayment] throws [PurseCheckoutException.ItemNotFulfilled].
     *
     * A plugin coordinator that collects a form calls this itself — `CardCoordinator` reports
     * `false` the moment its SecureFields form mounts and then tracks the form's validity, so an
     * empty card form can never look payable. Items that never call it are ungated, matching web,
     * where a redirection plugin or an xpay button dispatches no `fulfilled` event either.
     */
    fun setFulfilled(item: PaymentItem, fulfilled: Boolean) {
        fulfilledByMethod[item.id] = fulfilled
        refresh()
    }

    /**
     * A [PartnerUiContext] for [item] against the current split — for a plugin coordinator (in an
     * interactive plugin module) that needs to drive plugin-specific steps (e.g. building the Google
     * Pay request) before submit. `amount` is what a primary would still cover.
     */
    fun pluginContext(item: PaymentItem): PartnerUiContext = PartnerUiContext(
        partner = item.partner,
        method = item.method,
        session = session.source,
        amount = splitter.remaining,
        api = apiClient(),
        collected = collectedByMethod[item.id] ?: emptyMap(),
        options = options,
        register = (item as? PrimaryMethod)?.let { registrationOf(it).registered } ?: false,
        // A saved card rides into the plugin as web's `token` attribute (and decides whether the
        // card element renders a CVV-only form, a full one, or none).
        token = (item as? PaymentToken)?.toPayToken(),
        dispatchEvent = { event -> onPluginEvent(item, event) },
    )

    /** The CDN badge SVG for [item] — web's `iconUrl` on every payment item. */
    fun iconUrl(item: PaymentItem): String =
        PurseAssets.resolveIconUrl(item.partner, item.method, item.isSecondary, params.environment)

    /** Card-scheme badges + labels for a vaulted card method — web's `additionalAssets`. */
    fun schemeAssets(method: PrimaryMethod): List<PurseAssets.CardSchemeAsset> =
        PurseAssets.buildCardSchemeAssets(method.supportedBrands, params.environment)

    /**
     * The host-side reaction to a plugin's lifecycle events — the Kotlin analog of web's
     * `item-factory/utils.ts:109-123` wiring plus `payment-element.ts`'s `endOfSession`. Every
     * event is then re-exposed on [pluginEvents].
     */
    private fun onPluginEvent(item: PaymentItem, event: PluginEvent) {
        when (event) {
            // Web clears a recoverable disabled state when the partner comes back up.
            PluginEvent.Ready -> clearRecoverableDisabled(item)
            // Stays in the list but technically disabled (web dims it), not filtered away —
            // an /init failure is partner trouble the shopper should still see the method for.
            is PluginEvent.InitFailed ->
                deactivate(item, DisabledState.PartnerUiFatalError(event.message))
            is PluginEvent.ClientError ->
                deactivate(item, DisabledState.PartnerUiFatalError(event.message))
            is PluginEvent.PartnerError -> deactivate(
                item,
                if (event.recoverable) {
                    DisabledState.PartnerUiRecoverableError(event.message)
                } else {
                    DisabledState.PartnerUiFatalError(event.message)
                },
            )
            // The token alone: [item] is the saved card, its method's card form stays usable.
            PluginEvent.SavedCardNotEligible -> deactivate(item, DisabledState.SavedCardNotEligible)
            PluginEvent.EndOfSession -> _sessionState.value = SessionState.TERMINATED
            // Informational — merchants observe these on [pluginEvents].
            PluginEvent.Redirect, PluginEvent.Cancelled -> Unit
        }
        // Web's `resolveUIEventLevel`: a partner failure is an error, one the method recovers from a
        // warning, everything else informational.
        val level = when (event) {
            is PluginEvent.InitFailed, is PluginEvent.ClientError -> EventLevel.ERROR
            is PluginEvent.PartnerError -> if (event.recoverable) EventLevel.WARNING else EventLevel.ERROR
            // An issuer-side answer about one card, not an SDK or partner failure.
            PluginEvent.SavedCardNotEligible -> EventLevel.WARNING
            else -> EventLevel.INFO
        }
        val reason = when (event) {
            is PluginEvent.InitFailed -> event.message
            is PluginEvent.ClientError -> event.message
            is PluginEvent.PartnerError -> event.message
            else -> null
        }
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_PARTNER_UI_EVENT,
            level,
            monitoringPayload(
                "code" to event.code,
                "partner" to item.partner.wireValue,
                "method" to item.method.wireValue,
                "reason" to reason?.take(MAX_REASON_LENGTH),
            ),
        )
        _pluginEvents.tryEmit(CheckoutPluginEvent(item.id, event))
    }

    /**
     * One `HEADLESS_CHECKOUT_METHOD_DISABLED` per method whose disabled state changed between [before]
     * and [after] — the suspension model as events (SDK-12220). A technical failure is a WARNING; a
     * nominal deactivation (suspended by the platform, amount rule, incompatible plugin) is INFO and
     * never pollutes the error dashboards. Only the code travels: a state's message can quote amounts.
     */
    private fun reportDisabledTransitions(before: List<PaymentItem>, after: List<PaymentItem>) {
        val previous = before.associate { it.id to it.disabled?.code }
        after.forEach { item ->
            val state = item.disabled ?: return@forEach
            if (previous[item.id] == state.code) return@forEach
            val technical = state.isTechnicallyDisabled || state.code == DisabledState.Code.FATAL_ERROR_BEFORE_RENDER
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_DISABLED,
                if (technical) EventLevel.WARNING else EventLevel.INFO,
                monitoringPayload(
                    "partner" to item.partner.wireValue,
                    "method" to item.method.wireValue,
                    "code" to state.code.name,
                    "filtered" to state.isFiltered,
                    "recoverable" to state.isRecoverable,
                ),
            )
        }
    }

    /**
     * Disable [item] with [reason], clearing it from the split first when the reason requires the
     * UI cleared — web's `fatalError → clearSplit + deactivateMop`. A filtered reason removes the
     * item from [paymentMethods] entirely.
     */
    private fun deactivate(item: PaymentItem, reason: DisabledState) {
        meansOfPayment = meansOfPayment.map { if (it.id == item.id) it.withDisabled(reason) else it }
        if (reason.requiresUiClear || reason.isFiltered) {
            if (splitter.primaryMethod?.id == item.id) {
                // The amount really changed, so a full recompute is web-accurate here; the fresh
                // state survives it (fatal/filtered codes are not recomputable).
                splitter.setPrimary(null)
                refresh()
                return
            }
        }
        // No amount change — publish without recompute, mirroring web where recompute only runs on
        // a `primaryReach` change (a recoverable state must not be wiped by its own deactivation).
        // Saved cards live on their own flow: a retired token must read disabled there too.
        _paymentMethods.value = visibleMethods()
        _paymentTokens.value = visibleTokens()
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
    }

    /**
     * Web's answer to an item no plugin serves — a template nothing registers outside redirection
     * mode (QA's `axepta_wero`), a partner artifact missing from the build: partner-ui's element
     * dies `not supported` when it mounts, so the item takes [DisabledState.PartnerUiFatalError],
     * leaves the split and is refused for the rest of the session (the state is not recomputable).
     * Runs when its payment element is built and when a submit finds it in the split; a no-op for
     * an item the session no longer offers or one already retired.
     */
    internal fun retireUnserved(item: PaymentItem) {
        if (_isTornDown.value) return
        val live = meansOfPayment.firstOrNull { it.id == item.id } ?: return
        if (live.disabled?.code == DisabledState.Code.PARTNER_UI_FATAL_ERROR) return
        deactivate(live, DisabledState.PartnerUiFatalError(PartnerArtifacts.missingPluginMessage(item.partner, item.method)))
    }

    private fun isServed(item: PaymentItem): Boolean =
        PluginRegistry.getPlugin(item.partner, item.method, session.source) != null

    private fun clearRecoverableDisabled(item: PaymentItem) {
        meansOfPayment = meansOfPayment.map {
            if (it.id == item.id && it.disabled?.isRecoverable == true) it.withDisabled(null) else it
        }
        _paymentMethods.value = visibleMethods()
    }

    /**
     * Commit [item] as the split's primary when it can be one — the SDK-side half of web's
     * `validationRequested` wiring, used by self-submitting flows (an approved wallet sheet /
     * PayPal order chooses its own method; the merchant never pre-selects it).
     *
     * A host outlives the item it was built for across [setSession], so the live item is engaged,
     * not [item] (web `getEngageableMop`, SDK-12349). One the new session no longer offers throws
     * [PurseCheckoutException.MethodDisabled], like iOS: a silent return would let the submit that
     * follows charge whichever primary is already engaged instead of the one the shopper approved.
     */
    private fun makePrimary(item: PaymentItem) {
        val source = requireSelectable(item) as? PrimarySource
            ?: throw PurseCheckoutException.MethodDisabled(item.id, DisabledState.PartnerUiFatalError(NOT_IN_SESSION))
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_METHOD_SET_PRIMARY,
            payload = monitoringPayload("partner" to item.partner.wireValue, "method" to item.method.wireValue),
        )
        splitter.setPrimary(source)
        refresh()
    }

    /**
     * Track the plugin behind [item] once its host exists, and give it web's `onSessionSet` — the
     * lifecycle point plugins use to create their vendor client.
     */
    private fun trackPlugin(item: PaymentItem) {
        if (activePlugins.containsKey(item.id)) return
        val plugin = PluginRegistry.getPlugin(item.partner, item.method, session.source) ?: return
        activePlugins[item.id] = item to plugin
        scope.launch { runCatching { plugin.onSessionSet(pluginContext(item)) } }
    }

    /**
     * Every transaction so far, raw (`GET /{entityId}/sessions/{sessionId}`). Runs on `Dispatchers.IO`.
     *
     * **Deprecated**: the Payment API answers `401` to the session's client key, so this can never
     * confirm a payment from the app. Take the outcome from [submitPayment] / the element's
     * `onOutcome` / the redirection return, then confirm the payment from your backend, which reads
     * the session with its own credentials. Removed in the next major.
     */
    @Deprecated(SESSION_READ_DEPRECATED)
    @Suppress("DEPRECATION") // deprecated itself; it only chains to the rest of the session read
    suspend fun sessionTransactions(): JSONArray {
        val api = apiClient()
        return withContext(Dispatchers.IO) { api.getSession() }
    }

    /**
     * What the session's transactions say about the payment, right now.
     *
     * **Deprecated**: the Payment API answers `401` to the client key. A shopper returning from a
     * 3-D Secure or PSP page tells you they came back, nothing more: ask your backend. Removed in
     * the next major.
     */
    @Deprecated(SESSION_READ_DEPRECATED)
    @Suppress("DEPRECATION") // deprecated itself; it only chains to the rest of the session read
    suspend fun paymentStatus(): PaymentSessionStatus = PaymentSessionStatus.from(sessionTransactions())

    /**
     * Poll [paymentStatus] until the payment settles — the mobile-specific confirmation step web
     * doesn't need (its redirect lands on the merchant's own success/failure page, while an app
     * returns to the very screen that launched the redirect). Returns the last status on timeout
     * (typically [PaymentSessionStatus.Pending]); cancellable like any suspend function.
     *
     * **Deprecated**: every poll is the same `GET` session, which answers `401` to the client key.
     * On `ReturnedFromRedirect`, or a `ValidateFailed` whose `outcomeUnknown` is `true`, ask your
     * backend instead. Removed in the next major.
     */
    @Deprecated(SESSION_READ_DEPRECATED)
    @Suppress("DEPRECATION") // deprecated itself; it only chains to the rest of the session read
    suspend fun awaitPaymentOutcome(
        timeoutMs: Long = 60_000,
        pollIntervalMs: Long = 3_000,
    ): PaymentSessionStatus = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var status = paymentStatus()
        while (status is PaymentSessionStatus.Pending && System.currentTimeMillis() < deadline) {
            delay(pollIntervalMs)
            status = paymentStatus()
        }
        status
    }

    /**
     * The [PluginHost] a coordinator drives [item] through — everything `:partner-ui` needs from
     * this checkout without depending on `:headless-checkout`. [item] is a [PrimaryMethod] or one
     * of its saved [PaymentToken]s (the token reaches the plugin as `PartnerUiContext.token`).
     * Asking for a host also gives the plugin web's `onSessionSet`.
     *
     * @throws IllegalArgumentException for a secondary method or a saved gift card.
     */
    fun host(item: PaymentItem): PluginHost {
        requireOpen()
        require(item is PrimaryMethod || item is PaymentToken) { "${item.id} cannot be driven by a plugin coordinator" }
        trackPlugin(item)
        return object : PluginHost {
            override val environment get() = params.environment
            override val redirectionReturnUrl get() = session.source.redirection
            override val amount = notifiedRemaining.asStateFlow()
            override fun buildContext() = pluginContext(item)
            override fun setCollected(data: Map<String, Any?>) = setCollected(item, data)
            override fun setAsPrimary() = makePrimary(item)
            override fun setFulfilled(fulfilled: Boolean) = setFulfilled(item, fulfilled)
            override suspend fun submitPayment() = this@PurseHeadlessCheckout.submitPayment()
            override suspend fun delegateRedirection(action: RedirectAction) =
                this@PurseHeadlessCheckout.delegateRedirection(action)
            override fun onRedirecting(action: RedirectAction, delegated: Boolean) = bus.postRedirection(action, delegated)
        }
    }

    /**
     * The merchant's [PurseCheckoutHooks.onRedirection] hook, as every coordinator host sees it
     * (`RedirectionDelegate`). No hook → `false` (the SDK opens its WebView). A throwing hook is
     * reported as `HEADLESS_CHECKOUT_CLIENT_HOOK_ERROR` and rethrown typed, so the coordinator opens
     * nothing and ends the attempt on `/validate`'s answer (SDK-12826) — web runs its
     * `redirectionHandler` inside `postValidation`, hence `POST_VALIDATE_FAILED`.
     */
    private suspend fun delegateRedirection(action: RedirectAction): Boolean {
        val hook = hooks?.onRedirection ?: return false
        return try {
            hook(action)
        } catch (e: CancellationException) {
            // Our own scope cancelled: rethrown. A cancellation inside the hook (its own
            // withTimeout, a job it cancelled) is a failed hook like any other throw.
            currentCoroutineContext().ensureActive()
            throw redirectionHookFailed(e)
        } catch (e: Exception) {
            throw redirectionHookFailed(e)
        }
    }

    private fun redirectionHookFailed(e: Exception): PurseCheckoutException.HookFailed {
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_CLIENT_HOOK_ERROR,
            EventLevel.ERROR,
            monitoringPayload("hook" to "onRedirection", "message" to e.message),
        )
        return PurseCheckoutException.HookFailed("onRedirection", e, PurseErrorCode.POST_VALIDATE_FAILED)
    }

    /**
     * Create the payment — run the plugin-driven `/validate` pipeline over the current split. Must
     * be called once [isPaymentFulfilled] is `true`. The network work runs on `Dispatchers.IO`.
     *
     * Exactly one submit per session goes out: the session's expiry is re-checked against the
     * server clock first, then an atomic latch turns `READY`/`ERROR` into `SUBMITTING` — a second
     * call while one is in flight, or after the API has answered about the payment (approved or
     * declined), is refused with [PurseCheckoutException.SubmitBlocked] and never reaches the PSP.
     * While in flight every item reads [DisabledState.Submitting]; the lock lifts on return.
     *
     * @throws PurseCheckoutException.PaymentNotFulfilled if the split doesn't cover the amount.
     * @throws PurseCheckoutException.ItemNotFulfilled if an item in the split has an incomplete or
     * invalid form (see [setFulfilled]).
     * @throws PurseCheckoutException.SessionExpired if the session expired (state moves to `EXPIRED`).
     * @throws PurseCheckoutException.SubmitBlocked if a submit is in flight or the session is spent.
     * @throws PurseCheckoutException.CheckoutTornDown after [teardown].
     * @throws PurseCheckoutException.ValidateFailed if `/validate` failed — when its `outcomeUnknown`
     * is `true` the request left the device and the payment may exist: the outcome is unknown, so
     * confirm it from your backend (server-side session read) and, if it did not go through, start a
     * new session. Such a session is spent: a later submit is refused rather than sending a second
     * `/validate`.
     * @throws PurseCheckoutException.NoPluginRegistered if no plugin serves an item in the split
     * (a missing partner artifact, a `configurations.template` nothing registers): that item is
     * retired with [DisabledState.PartnerUiFatalError], nothing is sent and the state is unchanged.
     */
    suspend fun submitPayment(skipOnBeforeValidate: Boolean = false): ValidationResult {
        requireOpen()
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_SUBMIT_PAYMENT,
            payload = monitoringPayload(
                "trigger" to if (skipOnBeforeValidate) "xpay" else "api",
                "nb_splits" to splitter.splits.size,
            ),
        )
        if (!splitter.fulfilled) throw PurseCheckoutException.PaymentNotFulfilled()
        unfulfilledItemId()?.let { throw PurseCheckoutException.ItemNotFulfilled(it) }
        refuseUnservedSplit()
        acquireSubmitLock()
        submitting = true
        publishItems()
        bus.post(
            CheckoutEventCode.HEADLESS_CHECKOUT_VALIDATION_STARTED,
            payload = monitoringPayload("session_id" to session.id, "nb_items" to splitter.splits.size),
        )
        return try {
            // Every primary method in the split carries its save-token decision (defaults from its
            // SaveTokenMode) — web's preValidateItems enhancement.
            // Temporary gift cards ride the same map, keyed by their token id (never a method id).
            val registrations = splitter.splits
                .mapNotNull { it.source as? PrimaryMethod }
                .associate { it.id to registrationOf(it) } +
                splitter.splits
                    .mapNotNull { it.source as? SecondaryToken }
                    .filter { it.canBeRegistered }
                    .associate { it.id to registrationOf(it) }
            val validator = PaymentValidator(apiClient())
            val result = withContext(Dispatchers.IO) {
                validator.execute(
                    splitter.splits,
                    session.source,
                    collectedByMethod,
                    hooks = hooks,
                    skipOnBeforeValidate = skipOnBeforeValidate,
                    registrationByMethod = registrations,
                )
            }
            // A `global_status` means the API answered about the payment rather than refusing the
            // call: the session's single validation is spent either way (web's `#validationConsumed`).
            validationConsumed = true
            _sessionState.value = if (result.isSuccess) SessionState.SUBMITTED else SessionState.ERROR
            // Web levels: a refused payment is a WARNING on VALIDATION_FAILED and an ERROR on the
            // PAYMENT_ERROR that follows it, both saying why attempt by attempt (SDK-12197).
            val attempts = summarizeValidationResults(result.raw)
            if (result.isSuccess) {
                bus.post(
                    CheckoutEventCode.HEADLESS_CHECKOUT_VALIDATION_SUCCESS,
                    EventLevel.SUCCESS,
                    monitoringPayload("global_status" to result.globalStatus, "results" to attempts),
                )
            } else {
                bus.post(
                    CheckoutEventCode.HEADLESS_CHECKOUT_VALIDATION_FAILED,
                    EventLevel.WARNING,
                    monitoringPayload("global_status" to result.globalStatus, "results" to attempts),
                )
                bus.post(
                    CheckoutEventCode.HEADLESS_CHECKOUT_PAYMENT_ERROR,
                    EventLevel.ERROR,
                    monitoringPayload(
                        "message" to "validate answered ${result.globalStatus}",
                        "api_status" to result.globalStatus,
                        "has_redirection" to (result.redirection?.url != null),
                        "results" to summarizeValidationResults(result.raw, onlyFailures = true),
                    ),
                )
            }
            result
        } catch (e: Throwable) {
            // The /validate left the device and the server may have accepted it — its answer was lost,
            // or a plugin's postValidation failed after it: never send another (SDK-12621).
            if (ValidateGuard.isSpent(session.id)) validationConsumed = true
            _sessionState.value = when {
                e.sessionTerminal() -> SessionState.TERMINATED
                // A merchant onBeforeValidate hook aborted the submit before anything was sent:
                // no payment was attempted, so the checkout is exactly as submittable as before.
                e is PurseCheckoutException.HookFailed -> SessionState.READY
                else -> SessionState.ERROR
            }
            bus.post(CheckoutEventCode.HEADLESS_CHECKOUT_PAYMENT_ERROR, EventLevel.ERROR, errorPayload(e))
            throw e
        } finally {
            submitting = false
            publishItems()
        }
    }

    /**
     * Web's re-entrancy latch, throwing: re-evaluate expiry now (not only at init and on the
     * watchdog's tick), then move `READY`/`ERROR` to `SUBMITTING` atomically so two racing calls
     * cannot both pass. `ERROR` stays submittable only while the API never answered about the
     * payment ([validationConsumed] false) — a declined payment is a spent session too. The
     * process-wide [ValidateGuard] also blocks a session another checkout instance already sent or
     * is sending (a checkout rebuilt for the same session).
     */
    private fun acquireSubmitLock() {
        if (_sessionState.value == SessionState.READY && datetimeChecker.isExpiredForServer(session.expirationDate)) expire()
        val from = _sessionState.value
        if (from == SessionState.EXPIRED) throw PurseCheckoutException.SessionExpired(session.id)
        val blocked = from == SessionState.SUBMITTING || from == SessionState.SUBMITTED ||
            from == SessionState.TERMINATED || validationConsumed || ValidateGuard.blocks(session.id) ||
            !_sessionState.compareAndSet(from, SessionState.SUBMITTING)
        if (blocked) {
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_SUBMIT_BLOCKED,
                EventLevel.WARNING,
                monitoringPayload("state" to _sessionState.value.name),
            )
            throw PurseCheckoutException.SubmitBlocked(_sessionState.value)
        }
    }

    /** Whether [this] (or its cause chain) is a terminal Payment API answer for the session. */
    private fun Throwable.sessionTerminal(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if ((current as? PaymentApiException)?.isSessionTerminal == true) return true
            current = current.cause
        }
        return false
    }

    /**
     * An item no plugin serves never reaches `/validate`: web's element dies `not supported` at
     * engagement, so a split built without mounting one (`setPrimary` then submit) retires it here,
     * before the submit lock, and refuses the call (SDK-12575).
     */
    private fun refuseUnservedSplit() {
        val unserved = splitter.splits.map { it.source }
            .filter { it is PrimaryMethod || it is PaymentToken }
            .filterIsInstance<PaymentItem>()
            .firstOrNull { !isServed(it) }
            ?: return
        retireUnserved(unserved)
        throw PurseCheckoutException.NoPluginRegistered(PartnerArtifacts.missingPluginMessage(unserved.partner, unserved.method))
    }

    /** [PursePaymentSplitter.splits] minus a primary whose form is not fulfilled yet — see [amountSplit]. */
    private fun publishedSplits(): List<PaymentSplit> {
        val pendingPrimary = splitter.primaryMethod?.id?.takeIf { fulfilledByMethod[it] == false }
        return splitter.splits.filterNot { it.source.id == pendingPrimary }
    }

    /** The first item in the current split that reports its form unfulfilled, if any. */
    private fun unfulfilledItemId(): String? =
        splitter.splits.map { it.source.id }.firstOrNull { fulfilledByMethod[it] == false }

    private fun refresh() {
        // Recomputed first: a primary the rest to pay has just suspended must leave the split before
        // fulfillment and the split are published.
        meansOfPayment = MethodAvailability.recompute(
            meansOfPayment,
            session.isInformationRequest,
            splitter.remaining,
            splitter.splits.map { it.source },
        )
        releaseSuspendedPrimary()
        _remainingAmountToPay.value = splitter.remaining
        val fulfilled = splitter.fulfilled && unfulfilledItemId() == null
        if (fulfilled != _isPaymentFulfilled.value) {
            bus.post(
                CheckoutEventCode.HEADLESS_CHECKOUT_PAYMENT_FULFILLED,
                payload = monitoringPayload("isFulfilled" to fulfilled),
            )
        }
        _isPaymentFulfilled.value = fulfilled
        _amountSplit.value = publishedSplits()
        _paymentMethods.value = visibleMethods()
        _paymentTokens.value = visibleTokens()
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
        notifyAmountUpdate()
    }

    /**
     * A suspended primary stops being payable — web's `mop.disabled` subscription (SDK-12349).
     * [requireSelectable] refuses a coded item, but one already engaged that then gets a code
     * requiring its UI cleared (`MAX_AMOUNT_EXCEEDED` once the rest to pay outgrows its maximum,
     * `MIN_AMOUNT_NOT_MET`, `PAYMENT_FULFILLED`) is taken out of the split here, so
     * [isPaymentFulfilled] falls back to `false` and [submitPayment] refuses instead of sending
     * `/validate` out of bounds. Unlike [clearPrimarySplit], no event: the shopper did not ask, and
     * web's monitoring only wraps the public `clearPrimarySplit`, not this internal `clearSplit`.
     * The primary's slice is the rest to pay, so clearing it moves no amount and needs no recompute.
     */
    private fun releaseSuspendedPrimary() {
        val primaryId = splitter.primaryMethod?.id ?: return
        val live = meansOfPayment.firstOrNull { it.id == primaryId } ?: return
        if (live.disabled?.requiresUiClear == true) splitter.setPrimary(null)
    }

    /**
     * Tell every tracked plugin the amount it must cover moved — web's `onAmountUpdate`, driven by
     * the splitter's `primaryReach` store. Gated on an actual change so form-validity refreshes
     * (which also [refresh]) don't spam plugins.
     */
    private fun notifyAmountUpdate() {
        val remaining = splitter.remaining
        if (remaining.compareTo(notifiedRemaining.value) == 0) return
        notifiedRemaining.value = remaining
        activePlugins.values.forEach { (item, plugin) ->
            scope.launch { runCatching { plugin.onAmountUpdate(pluginContext(item)) } }
        }
    }

    /** [meansOfPayment] minus filtered states and saved instruments — what [paymentMethods] renders. */
    private fun visibleMethods(): List<PaymentItem> =
        meansOfPayment.filterNot { it.disabled?.isFiltered == true || it is PaymentToken || it is SavedSecondaryToken }
            .map { it.lockedWhileSubmitting() }

    /** The saved tokens, minus filtered states — what [paymentTokens] renders. */
    private fun visibleTokens(): List<PaymentToken> =
        meansOfPayment.filterIsInstance<PaymentToken>().filterNot { it.disabled?.isFiltered == true }
            .map { it.lockedWhileSubmitting() as PaymentToken }

    /**
     * The public view of an item while a submit is in flight: every otherwise-enabled item reads
     * [DisabledState.Submitting] (web's `SUBMITTING` code) until `submitPayment` returns. An overlay
     * on the published lists only — the internal list keeps its real states, so nothing has to be
     * undone afterwards.
     */
    private fun PaymentItem.lockedWhileSubmitting(): PaymentItem =
        if (submitting && disabled == null) withDisabled(DisabledState.Submitting) else this

    /** Re-publish the three item lists — after the submit lock flips. */
    private fun publishItems() {
        _paymentMethods.value = visibleMethods()
        _paymentTokens.value = visibleTokens()
        _savedSecondaryTokens.value = visibleSavedSecondaryTokens()
    }

    // --- BNPL loan simulation (SDK-12216 / US-51) ---------------------------------------------------

    /**
     * Quote a BNPL instalment schedule for [product] with [method] — web's
     * `method.simulateLoan(product)`. Only methods flagged [PrimaryMethod.simulable] (the
     * `simulable` configuration label) answer; every other method fails fast with a dedicated code
     * instead of a partner error. Runs the blocking call on `Dispatchers.IO`.
     *
     * The schedule carries counts and amounts only (no per-instalment dates) — see
     * [LoanSimulation].
     *
     * @throws PurseCheckoutException.MethodNotSimulable `METHOD_IS_NOT_SIMULABLE` — [method] does
     * not offer simulation.
     * @throws PurseCheckoutException.LoanSimulationFailed `INVALID_LOAN_SIMULATION` — the API
     * answered without usable schedule data.
     * @throws PaymentApiException on network / HTTP failure.
     */
    suspend fun simulateLoan(method: PrimaryMethod, product: LoanProduct): LoanSimulation = loans.simulate(method, product)

    /**
     * Every schedule the partner offers for [product] (`…/simulation/…/multi`) — web's
     * `getSimulationMulti`. Same preconditions and errors as [simulateLoan]; the list may be empty.
     */
    suspend fun simulateLoans(method: PrimaryMethod, product: LoanProduct): List<LoanSimulation> = loans.simulateAll(method, product)

    /** Every network path goes through here, so one [requireOpen] covers them all. */
    private fun apiClient(): PaymentApiClient {
        requireOpen()
        return PaymentApiClient(params.apiKey, paymentApiRoot, params.entityId, session.id)
    }

    companion object {
        /** [DisabledState.PartnerUiFatalError] reason for an item the current session no longer offers. */
        private const val NOT_IN_SESSION = "not in the current session"

        /**
         * @param widgetData the base64-encoded `widget.data` string from the merchant backend's
         * Client Session response (the "V2" params).
         * @param disabledMethods methods this app build opts out of, whatever the session offers —
         * never listed on [paymentMethods] (their saved instruments included), scoped to this checkout.
         * @param lockedEnvironment when non-null, overrides whatever [widgetData] declares — a
         * release build should always pass [PurseEnvironment.PRODUCTION] rather than trusting a
         * session-declared environment. It locks the tier's host, not the API version: the session's
         * `api_url` is kept when it sits on that host, else the tier's `…/payment/v1` root is used.
         * @throws eu.purse.core.session.PurseSessionException.SessionMalformed if [widgetData]
         * can't be decoded, or the session is missing `id` / `expiration_date`.
         * @throws eu.purse.core.session.PurseSessionException.EnvironmentNotAllowed
         * `ENVIRONMENT_NOT_ALLOWED` — the host app is a release (non-debuggable) build and the
         * checkout would reach [PurseEnvironment.TEST] or [PurseEnvironment.DEVELOPMENT]: through
         * [lockedEnvironment], or, unlocked, through the session's `environment` or its `api_url`'s
         * host. Never swapped for production. Debug builds are unaffected.
         */
        fun init(
            widgetData: String,
            lockedEnvironment: PurseEnvironment? = null,
            hooks: PurseCheckoutHooks? = null,
            options: PluginOptions = PluginOptions(),
            disabledMethods: Set<MethodKey> = emptySet(),
        ): PurseHeadlessCheckout =
            init(widgetData, lockedEnvironment, hooks, options, datetimeChecker = null, disabledMethods = disabledMethods)

        /**
         * Test seam: inject a [datetimeChecker] (and a fast watchdog) so unit tests never touch the
         * network. Production callers use the public overload, which builds the real checker.
         */
        internal fun init(
            widgetData: String,
            lockedEnvironment: PurseEnvironment? = null,
            hooks: PurseCheckoutHooks? = null,
            options: PluginOptions = PluginOptions(),
            datetimeChecker: ServerDatetimeChecker?,
            watchdogIntervalMs: Long = WATCHDOG_INTERVAL_MS,
            disabledMethods: Set<MethodKey> = emptySet(),
            instance: MonitoringInstance = MonitoringInstance(),
            isDebugHost: Boolean = HostApp.isDebuggable,
        ): PurseHeadlessCheckout {
            val policy = EnvironmentPolicy(lockedEnvironment, isDebugHost)
            val (params, session, apiRoot) = resolve(widgetData, policy, disabledMethods)
            val checker = datetimeChecker ?: ServerDatetimeChecker(
                fetchServerTime = {
                    DatetimeApiClient(params.apiKey, params.environment.datetimeApiRoot).datetime()
                },
            )
            // Monitoring — only against a real checker (i.e. never from unit tests): route the
            // event bus's batches to the monitoring API with this session's context attached.
            if (datetimeChecker == null) {
                CheckoutMonitoring.install(params, sessionId = params.paymentSession.id, version = VERSION, instanceId = instance.id)
            }
            return PurseHeadlessCheckout(
                widgetData, params, session, apiRoot, hooks, options, checker, watchdogIntervalMs, policy, disabledMethods,
                instance,
            )
        }

        /**
         * Rebuild a checkout from a [CheckoutSavedState] — after Android killed the process while the
         * shopper was in a bank app, PayPal or a 3-D Secure page. The session is decoded again from the
         * saved `widget.data`; the primary selection, the applied gift cards and their slices, the save
         * decisions and what the native steps collected come back; a form re-mounts empty (card data is
         * never saved). When a submit had already left the device ([CheckoutSavedState.submitted]) the
         * restored session is **spent**: [sessionState] is `SUBMITTED`, [submitPayment] refuses, and
         * the merchant confirms the outcome from its backend — a second `/validate` for the same
         * session is never sent.
         *
         * [hooks] and [options] are not saved (they hold code): pass the same ones as at [init].
         * Anything the saved snapshot names that the session no longer offers is skipped silently.
         */
        fun restore(
            state: CheckoutSavedState,
            hooks: PurseCheckoutHooks? = null,
            options: PluginOptions = PluginOptions(),
        ): PurseHeadlessCheckout = restore(state, hooks, options, datetimeChecker = null)

        internal fun restore(
            state: CheckoutSavedState,
            hooks: PurseCheckoutHooks? = null,
            options: PluginOptions = PluginOptions(),
            datetimeChecker: ServerDatetimeChecker?,
            watchdogIntervalMs: Long = WATCHDOG_INTERVAL_MS,
        ): PurseHeadlessCheckout {
            val json = state.json
            val lockedEnvironment = PurseEnvironment.fromWire(
                json.optString(CheckoutSavedState.LOCKED_ENVIRONMENT).takeIf {
                    it.isNotBlank()
                }
            )
            val disabled = json.optJSONArray(CheckoutSavedState.DISABLED_METHODS)?.let { array ->
                (0 until array.length()).map { i ->
                    val pair = array.getJSONObject(i)
                    MethodKey.of(pair.getString("partner"), pair.getString("method"))
                }.toSet()
            } ?: emptySet()
            // The saved instance id keeps telemetry on one instance across the process death; a
            // snapshot from a build that did not save one gets a fresh id.
            val checkout = init(
                json.getString(CheckoutSavedState.WIDGET_DATA),
                lockedEnvironment,
                hooks,
                options,
                datetimeChecker,
                watchdogIntervalMs,
                disabled,
                MonitoringInstance(
                    id = json.optString(CheckoutSavedState.INSTANCE_ID).ifBlank { UUID.randomUUID().toString() },
                    restored = true,
                ),
            )
            checkout.applySavedState(json)
            checkout.runEligibilityChecks()
            return checkout
        }

        /** Decoded params, built session and Payment API root for [widgetData] — shared by [init] and [setSession]. */
        private fun resolve(
            widgetData: String,
            policy: EnvironmentPolicy,
            disabledMethods: Set<MethodKey>,
        ): Triple<PurseSessionParams, PaymentSession, String> {
            val decoded = SessionCodec.decode(widgetData)
            policy.requireAllowed(decoded)
            val lockedEnvironment = policy.locked
            val params = if (lockedEnvironment != null && lockedEnvironment != decoded.environment) {
                decoded.copy(environment = lockedEnvironment)
            } else {
                decoded
            }
            // A build-locked (release) environment keeps the session's `api_url` only on its own
            // tier's host; otherwise use `api_url`, falling back to the env root.
            val apiRoot = if (lockedEnvironment != null) {
                lockedEnvironment.lockedPaymentApiRoot(params.apiUrl)
            } else {
                params.apiUrl.ifBlank { params.environment.paymentApiRoot }
            }
            return Triple(params, PaymentSessionBuilder.build(params.paymentSession, disabledMethods), apiRoot)
        }

        /** Web's `ServerDatetimeChecker.WATCHDOG_DURATION`. */
        const val WATCHDOG_INTERVAL_MS = 5_000L

        /** Web's partner-UI event code for a plugin refusing the client (`events.ts`). */
        private const val PLUGIN_INCOMPATIBLE_EVENT = "pluginIsIncompatibleWithClient"

        /** `METHOD_DISABLED` code for a method whose optional artifact the app does not ship — not a [DisabledState.Code]. */
        private const val MISSING_PARTNER_ARTIFACT = "MISSING_PARTNER_ARTIFACT"

        /** Partner and plugin wording is free text: capped like web caps its descriptions. */
        private const val MAX_REASON_LENGTH = 200

        /**
         * SDK version stamped onto every monitoring message — web's `version` extra. The value the
         * artifact is published under (release tag in CI, `0.0.0-SNAPSHOT` for a local build).
         */
        const val VERSION = SdkVersion.VALUE
    }
}
