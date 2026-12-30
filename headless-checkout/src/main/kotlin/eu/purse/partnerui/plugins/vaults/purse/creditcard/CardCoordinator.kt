// Web: packages/partner-ui/src/plugins/vaults/purse/creditcard + generics/hostedfields
// Same: fresh card / token with CVV (`cvvOnly`) / token without CVV; tokenize, then /validate.
// Differs: SecureFields Android (Compose) instead of iframes; Purse 3DS's challenge is native (Secure
//          Fields' `challenge()`), not an iframe; the form's validity is pushed into
//          the checkout through `PluginHost.setFulfilled` rather than refused at `setAsPrimarySource`;
//          the PSP's 3-D Secure step after /validate (bridge `postValidate`) opens its own Activity.
package eu.purse.partnerui.plugins.vaults.purse.creditcard

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payload.ValidationResult
import eu.purse.partnerui.CardFormTexts
import eu.purse.partnerui.PayToken
import eu.purse.partnerui.PaymentCoordinator
import eu.purse.partnerui.PaymentElementListener
import eu.purse.partnerui.PaymentOutcome
import eu.purse.partnerui.PluginEvent
import eu.purse.partnerui.PluginHost
import eu.purse.partnerui.PurseTheme
import eu.purse.partnerui.ThemeValues
import eu.purse.partnerui.plugins.generics.redirection.RedirectionMapper
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.AfterValidate
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.External3DSRegistry
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.LiveChallenges
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.PurseThreeDS
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.ThreeDSChallenge
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.ThreeDSChallengeContract
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.ThreeDSChallengeResult
import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.WebViewThreeDSRunner
import eu.purse.partnerui.redirect.RedirectionCheckoutContract
import eu.purse.securefields.SecureFieldsAndroid
import eu.purse.securefields.SecureFieldsException
import eu.purse.securefields.SecureFieldsListener
import eu.purse.securefields.config.SecureFieldsConfig
import eu.purse.securefields.config.SecureFieldsFieldsConfig
import eu.purse.securefields.config.VaultEnvironment
import eu.purse.securefields.config.VaultFieldConfig
import eu.purse.securefields.config.VaultStyles
import eu.purse.securefields.events.BrandDetectedPayload
import eu.purse.securefields.events.BrandUserSelectionPayload
import eu.purse.securefields.events.FieldStatePayload
import eu.purse.securefields.events.FormValidPayload
import eu.purse.securefields.model.Brand
import eu.purse.securefields.model.SubmitOptions
import eu.purse.securefields.model.SubmitResult
import eu.purse.securefields.rememberSecureFields
import eu.purse.securefields.threeds.ThreeDSError
import eu.purse.securefields.threeds.ThreeDSSavedCard
import eu.purse.securefields.threeds.ThreeDSSdkBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Creates and remembers the card flow's interactive half: a [SecureFieldsAndroid] instance plus the
 * [CardCoordinator] that tokenizes on submit and runs `/validate` through [host]. The host's
 * token (and its `requiresCvv`) selects the [CardCoordinator.Mode]. Render the form with
 * [PurseCardForm]; mounting it reports the item unfulfilled until SecureFields says every field is valid.
 */
@Composable
fun rememberCardCoordinator(host: PluginHost, listener: PaymentElementListener): CardCoordinator {
    val scope = rememberCoroutineScope()
    val androidContext = LocalContext.current
    val context = remember(host) { host.buildContext() }
    val payToken = context.token
    val mode = remember(payToken) { CardCoordinator.Mode.of(payToken) }

    val brands = remember(context, payToken) {
        // A saved card's own scheme first (a CVV-only form has no PAN to detect from), else the
        // session's supported_brands, else a sane default.
        val tokenBrand = payToken?.selectedNetwork?.let { Brand.fromString(it) }?.takeIf { it != Brand.UNKNOWN }
        listOfNotNull(tokenBrand).ifEmpty {
            context.configuration?.vault?.supportedBrands.orEmpty()
                .map { Brand.fromString(it.wireValue) }
                .filter { it != Brand.UNKNOWN }
                .distinct()
                .ifEmpty { listOf(Brand.VISA, Brand.MASTERCARD, Brand.CARTE_BANCAIRE) }
        }
    }
    val texts = rememberCardTexts(context.options.cardFormTexts, context.options.locale)
    val theme = remember(context.options.theme) { (context.options.theme ?: PurseTheme()).resolve() }
    val config = remember(brands, mode, texts, theme) {
        SecureFieldsConfig(
            brands = brands,
            // A co-badged card (Carte Bancaire + Visa/Mastercard) lets the shopper pick the network,
            // as web's hosted fields do; SecureFields renders the picker in the card-number field
            // and reports the choice through `onBrandUserSelection`.
            brandSelector = mode == CardCoordinator.Mode.FRESH_CARD,
            fields = when (mode) {
                CardCoordinator.Mode.FRESH_CARD -> SecureFieldsFieldsConfig(
                    cardNumber = texts.cardNumber.vaultFieldConfig(),
                    expDate = texts.expDate.vaultFieldConfig(),
                    cvv = texts.cvv.vaultFieldConfig(),
                    holderName = texts.holderName.vaultFieldConfig(),
                )
                // CVV only: with no card-number field mounted SecureFields omits the `card` object,
                // which the vault reads as a CVV-only submission (securefields-android ≥ 1.4.0).
                CardCoordinator.Mode.TOKEN_CVV,
                CardCoordinator.Mode.TOKEN_NO_CVV,
                -> SecureFieldsFieldsConfig(cvv = texts.cvv.vaultFieldConfig())
            },
            styles = theme.toVaultStyles(),
        )
    }
    // Purse 3DS (`three_ds_settings.vendor` NETCETERA): Secure Fields needs the 3DS Mobile SDK's
    // key (the session's app SDK configuration, ORC-2965) and the gateway api_key its
    // `challenge-result` call is authenticated with. Lent on such a session only.
    val purseThreeDS = remember(context) { PurseThreeDS.isActive(context) }
    val sdk = rememberSecureFields(
        config = config,
        environment = host.environment.toVaultEnvironment(),
        tenantId = context.vaultTenantId.orEmpty(),
        apiKey = if (purseThreeDS) context.api.apiKey else null,
        monitoringEnabled = false,
        appSdkConfiguration = if (purseThreeDS) context.session.appSdkConfiguration?.encoded else null,
    )

    val coordinator = remember(sdk, host) {
        CardCoordinator(sdk, host, androidContext, mode, payToken, theme, texts, scope, listener, purseThreeDS)
    }
    LaunchedEffect(coordinator) { coordinator.concludeInterruptedChallenge() }
    val redirectLauncher = rememberLauncherForActivityResult(RedirectionCheckoutContract()) { coordinator.onRedirectReturn(it) }
    coordinator.launchRedirect = { action -> redirectLauncher.launch(action) }
    val challengeLauncher = rememberLauncherForActivityResult(ThreeDSChallengeContract()) { coordinator.onThreeDSChallengeReturn(it) }
    coordinator.launchChallenge = { challenge -> challengeLauncher.launch(challenge) }

    DisposableEffect(sdk, coordinator) {
        if (mode == CardCoordinator.Mode.TOKEN_NO_CVV) {
            // Nothing to render, nothing to gate: the saved card is payable as it stands.
            listener.onReady(true)
            return@DisposableEffect onDispose { }
        }
        // A mounted-but-empty form means the payment is not fulfilled.
        host.setFulfilled(false)
        val unregister = sdk.addListener(object : SecureFieldsListener {
            override fun onFormValid(payload: FormValidPayload) {
                coordinator.formValid = !payload.hasErrors
                host.setFulfilled(coordinator.formValid)
                listener.onReady(coordinator.formValid)
            }
            override fun onBrandDetected(payload: BrandDetectedPayload) {
                coordinator.selectedBrand = payload.brands.firstOrNull()
            }
            override fun onBrandNotDetected() {
                coordinator.selectedBrand = null
            }
            override fun onBrandUserSelection(payload: BrandUserSelectionPayload) {
                coordinator.selectedBrand = payload.selected
            }
            override fun onChange(payload: FieldStatePayload) = coordinator.fieldTracker.onChange(payload)
            override fun onFocus(payload: FieldStatePayload) = coordinator.fieldTracker.onFocus(payload)
            override fun onBlur(payload: FieldStatePayload) = coordinator.fieldTracker.onBlur(payload)
        })
        sdk.render()
        onDispose {
            unregister()
            // An item can only be fulfilled by a form that is actually on screen.
            host.setFulfilled(false)
        }
    }

    return coordinator
}

/** The state holder [rememberCardCoordinator] returns; [sdk] is the live SecureFields instance [PurseCardForm] renders. */
class CardCoordinator internal constructor(
    val sdk: SecureFieldsAndroid,
    private val cardHost: PluginHost,
    /** Reads the device for `partner_data.browser` ([RedirectionMapper.browserData]). */
    private val androidContext: Context,
    /** Which of the three card flows this coordinator drives — decided by the host's token. */
    val mode: Mode,
    private val payToken: PayToken?,
    /** The merchant's [PurseTheme] resolved over the defaults — what [PurseCardForm] styles with. */
    val theme: PurseTheme.Resolved,
    internal val texts: ResolvedCardTexts,
    private val scope: CoroutineScope,
    listener: PaymentElementListener,
    /**
     * Purse, not the PSP, runs 3-D Secure on this session ([PurseThreeDS.isActive]): Secure Fields
     * versions the card before `/validate`, and a `C` verdict runs its native challenge after.
     */
    private val purseThreeDS: Boolean = false,
) : PaymentCoordinator(scope, listener) {

    override val tag = "CardCoordinator"

    init {
        attach(cardHost)
    }

    /** Web's hosted-fields plugin without a token, with a token in `cvvOnly` mode, or behind the no-CVV gates. */
    enum class Mode {
        /** The full PAN / expiry / CVV / holder form, tokenized on submit. */
        FRESH_CARD,

        /** A saved card whose PSP still wants the CVV: a CVV-only form, tokenized into a `vault_vendor_token_id`. */
        TOKEN_CVV,

        /** A saved card that pays without a CVV (`pay_token_no_cvv` / network token): no form. */
        TOKEN_NO_CVV;

        val rendersForm: Boolean get() = this != TOKEN_NO_CVV

        companion object {
            fun of(token: PayToken?): Mode = when {
                token == null -> FRESH_CARD
                token.requiresCvv -> TOKEN_CVV
                else -> TOKEN_NO_CVV
            }
        }
    }

    /** The form's validity; always `true` without a form. Mirrored into the checkout through `setFulfilled`. */
    var formValid: Boolean by mutableStateOf(!mode.rendersForm)
        internal set

    internal val fieldTracker = CardFieldStates(texts)

    /**
     * Per-field state (Compose state), refreshed on every SecureFields change, focus and blur event —
     * whether the form is [PurseCardForm] or your own `VaultField` layout. A field nothing has
     * happened to yet is absent; read it as `CardFieldState()`.
     */
    val fieldStates: Map<CardField, CardFieldState> get() = fieldTracker.current

    /**
     * The error [PurseCardForm] shows under [field] right now, or `null` — for a host that draws its
     * own messages (iOS `errorMessage(for:)`). Never while the shopper is typing in the field: a
     * format error appears once the field is left with content SecureFields rejects, and clears once
     * it is valid; a required error appears once an empty field has been left. The copy is the
     * field's `formatError` / `requiredError` from [CardFormTexts], else the SDK default in the
     * checkout locale.
     */
    fun errorMessage(field: CardField): String? = fieldTracker.errorMessage(field)

    /** Opens a PSP's 3-D Secure step ([ThreeDSChallengeContract]); set by [rememberCardCoordinator]. */
    internal var launchChallenge: ((ThreeDSChallenge) -> Unit)? = null

    /** The redirection the open 3-D Secure step leads to — for a step that ends without a result. */
    private var challengeNextUrl: String? = null

    /** Which co-badged brand to submit as: SecureFields' BIN detection, or the shopper's choice. */
    internal var selectedBrand: Brand? by mutableStateOf(null)

    /**
     * Pays: tokenize (the full card, or just the CVV of a saved one), then the checkout's
     * `submitPayment()` — `/validate` over the whole split, no `/init` for the card — then any 3-D
     * Secure redirect. A saved card that needs no CVV skips straight to `/validate`. The result arrives on
     * the listener's [PaymentElementListener.onOutcome], never as a return value.
     *
     * **Differs from iOS**, where `CardCoordinator.submit()` only tokenizes and the app calls
     * `submitPayment()` next. Here, do not call `submitPayment()` yourself: before this, it fails
     * with `ValidateFailed` (no vault token); while or after it pays, with `SubmitBlocked` (one
     * submit per session).
     * Make the card the split's primary first (`setPrimary`): `submitPayment()` pays the split, not
     * this form.
     *
     * No-op while the form is invalid: SecureFields is already showing the errors, and an unfilled
     * form is not a failed payment.
     */
    fun submit() {
        if (submitting) return
        if (mode == Mode.TOKEN_NO_CVV) {
            submitting = true
            if (purseThreeDS) {
                // Purse 3DS versions the saved card first (no form, no tokenization).
                launchAttempt {
                    val threeDS = versionSavedCard() ?: return@launchAttempt
                    collectAndCapture(tokenized = null, selectedNetwork = payToken?.selectedNetwork, threeDS = threeDS)
                }
                return
            }
            // Runs on the caller's click, not in a launched `try`: building the context throws once
            // the checkout is torn down, and that must reach onSubmitFailed, not the app.
            try {
                collectAndCapture(tokenized = null, selectedNetwork = payToken?.selectedNetwork)
            } catch (e: Exception) {
                submitting = false
                fail(e)
            }
            return
        }
        if (!formValid) {
            Log.d(tag, "submit() ignored — the card form is not complete and valid yet")
            listener.onReady(false)
            return
        }
        submitting = true
        launchAttempt { tokenizeAndCapture() }
    }

    /** Runs one attempt off the click; anything it throws ends the attempt as a failure. */
    private fun launchAttempt(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                submitting = false
                fail(e)
            }
        }
    }

    /** Tokenize the form (the full card, or a saved card's CVV), then [collectAndCapture]. */
    private suspend fun tokenizeAndCapture() {
        val submitOptions = when (mode) {
            // `selected_network` is the Payment API's scheme vocabulary, not SecureFields' Brand.
            // `saveToken` forwards the checkout's registration decision (web's `client.submit({saveToken})`).
            // `threeDSEnabled` chains Purse 3DS's versioning onto the tokenization (web's
            // `client.submit({ threeDSEnabled })`); a CVV-only form ignores it, a saved card
            // being versioned by `submitSavedCard` instead.
            Mode.FRESH_CARD -> SubmitOptions(
                selectedNetwork = selectedBrand?.toGatewayScheme(),
                saveToken = cardHost.buildContext().register,
                threeDSEnabled = purseThreeDS,
            )
            Mode.TOKEN_CVV, Mode.TOKEN_NO_CVV -> SubmitOptions(selectedNetwork = null, saveToken = false)
        }
        when (val tokenized = withContext(Dispatchers.IO) { sdk.submit(submitOptions) }) {
            is SubmitResult.Success -> onTokenized(tokenized, submitOptions.selectedNetwork)
            is SubmitResult.Error -> onSubmitError(tokenized)
        }
    }

    /**
     * The form is tokenized: on to `/validate`, with Purse 3DS's transaction on such a session — the
     * one `submit` versioned for a fresh card, or the saved card's, versioned now.
     */
    private suspend fun onTokenized(tokenized: SubmitResult.Success, freshCardNetwork: String?) {
        // The 3DS SDK started (a fresh card's submit chained it): the next failure counts from zero.
        if (purseThreeDS && mode == Mode.FRESH_CARD) consecutiveInitFailures = 0
        val threeDS = when {
            !purseThreeDS -> null
            mode == Mode.FRESH_CARD -> tokenized.sdk?.let { sdkBlock -> tokenized.threeDSServerTransID?.to(sdkBlock) }
            else -> versionSavedCard() ?: return
        }
        collectAndCapture(
            tokenized,
            selectedNetwork = if (mode == Mode.FRESH_CARD) freshCardNetwork else payToken?.selectedNetwork,
            threeDS = threeDS,
        )
    }

    /**
     * Secure Fields refused to submit. A Purse 3DS refusal of this card (not enrolled, a network
     * blip) leaves the form usable: the shopper may retry, Secure Fields kept the fields. Only an
     * integration that cannot run Purse 3DS at all retires the method, like any other client error
     * ([retiresMethod]).
     */
    private fun onSubmitError(error: SubmitResult.Error) {
        submitting = false
        val threeDSError = error.threeDS
        if (threeDSError == null || retiresMethod(threeDSError)) {
            dispatch(PluginEvent.ClientError(error.message))
        }
        fail(threeDSError?.let { "${error.message} (${it.code})" } ?: error.message)
    }

    /** 3DS SDK initialisations that failed in a row on this form — see [PurseThreeDS.retiresMethod]. */
    private var consecutiveInitFailures = 0

    /** Whether [error] retires the card method, counting a failed 3DS SDK start towards the limit. */
    private fun retiresMethod(error: ThreeDSError): Boolean {
        consecutiveInitFailures = if (error is ThreeDSError.InitializationFailed) consecutiveInitFailures + 1 else 0
        return PurseThreeDS.retiresMethod(error, consecutiveInitFailures)
    }

    /**
     * Web's bridge `postValidate` with a `vaultExtras` `get3DSRedirection`: after a SUCCESS
     * `/validate` on a session without Purse 3DS, the PSP's visible 3-D Secure step (Lyra's
     * `KrAuthenticate`, axepta's 3DS Method and challenge), then `redirection.url`. Any other answer —
     * a failure, Purse 3DS, a PSP or an answer with no step — follows the redirection as usual.
     */
    override suspend fun beforeRedirection(result: ValidationResult, host: PluginHost): Boolean {
        if (purseThreeDS) return afterPurseThreeDSValidate(result)
        val step = External3DSRegistry.challengeAfter(
            result,
            host.buildContext(),
            WebViewThreeDSRunner(androidContext),
            host.environment,
        ) ?: return false
        val challenge = when (step) {
            is AfterValidate.Continue -> {
                continueToRedirection(step.nextUrl)
                return true
            }
            is AfterValidate.Show -> step.challenge
        }
        val nextUrl = challenge.nextUrl
        try {
            (launchChallenge ?: error("no launcher wired"))(challenge)
        } catch (e: Exception) {
            // The step could not open: as web after a failed step, on to the redirection — the
            // answer is no longer /validate's to settle, a hidden part may already have run.
            Log.w(tag, "the 3-D Secure step did not open: ${e.message}")
            continueToRedirection(nextUrl)
            return true
        }
        challengeNextUrl = nextUrl
        listener.onRequiresAction()
        return true
    }

    /**
     * Purse 3DS after `/validate` (13 §5a, web's `postValidate` on a Purse 3DS session): the answer's
     * `authentication` is read before any redirection.
     *
     * - A `C` (`authentication.challenge_data`): Secure Fields' native challenge over the host
     *   Activity — no redirection is opened — and its server-read result decides the outcome
     *   ([PurseThreeDS.outcomeOf]). However the challenge ends, the session is spent: a challenge
     *   that could not run ends as [PaymentOutcome.ReturnedFromRedirect], confirmed from the
     *   merchant's backend, never as a failed attempt inviting a second `/validate`.
     * - Anything else (`Y` / `A`, a refusal): the EMVCo transaction is released and the answer goes
     *   on as usual — `global_status`, and `redirection` if the PSP sent one.
     */
    private suspend fun afterPurseThreeDSValidate(result: ValidationResult): Boolean {
        val challengeData = PurseThreeDS.challengeData(result)
        if (challengeData == null) {
            sdk.releaseThreeDS()
            return false
        }
        dispatch(PluginEvent.Redirect)
        listener.onRequiresAction()
        // Outlives this coordinator: if the Activity is recreated under the challenge, the
        // composition — and this coroutine — goes, and nothing would ever end the attempt. The
        // registry tells a coordinator built meanwhile whether this one is still alive to end it.
        val sessionId = runCatching { cardHost.buildContext().session.id }.getOrNull()
        val job = currentCoroutineContext()[Job]
        markChallengePending(sessionId)
        if (sessionId != null && job != null) liveChallenges.register(sessionId, job)
        val outcome = try {
            val activity = androidContext.findActivity() ?: error("no Activity to show the 3-D Secure challenge over")
            val challenge = sdk.challenge(challengeData, activity)
            Log.d(tag, "Purse 3DS challenge ended: ${challenge.result} (${challenge.challengeStatus})")
            PurseThreeDS.outcomeOf(result, challenge)
        } catch (e: CancellationException) {
            // This coordinator's own scope gone: the marker hands the end to the next one.
            currentCoroutineContext().ensureActive()
            // Anything else cancelled under us (Secure Fields torn down): the challenge ended, the
            // validation is spent, never a failed attempt.
            challengeCutShort(e)
        } catch (e: Exception) {
            challengeCutShort(e)
        } finally {
            if (sessionId != null && job != null) liveChallenges.unregister(sessionId, job)
        }
        // This coordinator's composition went while the challenge ran — a challenge() deaf to the
        // cancellation may still come back: stay silent, its listener belongs to a dead screen. The
        // marker hands the end to the coordinator built next (concludeInterruptedChallenge).
        if (!currentCoroutineContext().isActive) return true
        markChallengePending(null)
        submitting = false
        listener.onOutcome(outcome)
        return true
    }

    /** A Purse 3DS challenge that could not run or end on the device: the server settles the payment. */
    private fun challengeCutShort(e: Exception): PaymentOutcome {
        // Only the error's stable code: an SDK message is not ours to log.
        Log.w(tag, "Purse 3DS challenge did not run: ${(e as? SecureFieldsException.ThreeDS)?.error?.code ?: e.javaClass.simpleName}")
        sdk.releaseThreeDS()
        return PaymentOutcome.ReturnedFromRedirect(null)
    }

    /**
     * Records in the checkout (kept across a recreated Activity and its saved state) that a challenge
     * is up on [sessionId]'s payment; `null` clears it. The session id keeps a marker a later
     * `setSession` carried over from concluding a payment it never belonged to.
     */
    private fun markChallengePending(sessionId: String?) {
        runCatching {
            val collected = cardHost.buildContext().collected
            cardHost.setCollected(
                if (sessionId != null) {
                    collected + (CardPlugin.COLLECTED_THREEDS_CHALLENGE_PENDING to sessionId)
                } else {
                    collected - CardPlugin.COLLECTED_THREEDS_CHALLENGE_PENDING
                },
            )
        }
    }

    /**
     * A coordinator built while an earlier one's Purse 3DS challenge was still up — the host
     * Activity recreated under it. That challenge's result is lost with the earlier coordinator, and
     * the session's validation is spent: the attempt ends as [PaymentOutcome.ReturnedFromRedirect],
     * confirmed from the merchant's backend, and the submit guard stays up (a second `/validate`
     * would be refused). Called once when the coordinator is first composed.
     *
     * While a coordinator of this process is still alive to end that challenge (a new host for the
     * same item while the old composition lives on), it waits for it: that one ends the attempt, or
     * dies without doing so and this one concludes ([LiveChallenges.interrupted]). A marker from
     * another session (carried over by `setSession`) is dropped without an outcome.
     */
    internal suspend fun concludeInterruptedChallenge() {
        val sessionId = runCatching { cardHost.buildContext().session.id }.getOrNull() ?: return
        val decision = liveChallenges.interrupted(sessionId, currentCoroutineContext()[Job]) {
            runCatching { cardHost.buildContext().collected[CardPlugin.COLLECTED_THREEDS_CHALLENGE_PENDING] as? String }
                .getOrNull()
        }
        when (decision) {
            LiveChallenges.Interrupted.NONE -> Unit
            LiveChallenges.Interrupted.STALE -> markChallengePending(null)
            LiveChallenges.Interrupted.CONCLUDE -> {
                markChallengePending(null)
                submitting = true
                listener.onOutcome(PaymentOutcome.ReturnedFromRedirect(null))
            }
        }
    }

    /**
     * Purse 3DS for a saved card: Secure Fields' `submitSavedCard` versions it on the session (web's
     * `withSavedCardThreeDS`), before anything reaches `/validate`. `null` when it failed — the
     * attempt is then already reported: a card Purse 3DS will not authenticate retires the token
     * ([PluginEvent.SavedCardNotEligible]) and leaves the card form to the shopper.
     */
    private suspend fun versionSavedCard(): Pair<String, ThreeDSSdkBlock>? {
        val token = payToken ?: error("no saved card to version")
        val card = ThreeDSSavedCard.Session(
            walletTokenId = token.walletTokenId ?: error("saved card without its wallet id"),
            clientSessionId = cardHost.buildContext().session.id,
        )
        return try {
            val versioned = withContext(Dispatchers.IO) { sdk.submitSavedCard(card, networkToken = token.networkToken) }
            consecutiveInitFailures = 0
            versioned.threeDSServerTransID to versioned.sdk
        } catch (e: SecureFieldsException.ThreeDS) {
            submitting = false
            when {
                e.error == ThreeDSError.CardNotEligible -> dispatch(PluginEvent.SavedCardNotEligible)
                retiresMethod(e.error) -> dispatch(PluginEvent.ClientError(e.message))
            }
            fail(e)
            null
        }
    }

    /**
     * Back from the PSP's 3-D Secure step, however it ended: on to the redirection, where the server
     * settles the payment. A step that returned nothing (its Activity lost) still continues, to the
     * URL this coordinator kept — or, recreated meanwhile, ends as a redirect cut short.
     */
    internal fun onThreeDSChallengeReturn(result: ThreeDSChallengeResult?) {
        val nextUrl = result?.nextUrl ?: challengeNextUrl
        challengeNextUrl = null
        Log.d(tag, "3-D Secure step ended: ${result?.ending}")
        if (nextUrl != null) {
            continueToRedirection(nextUrl)
        } else {
            submitting = false
            listener.onOutcome(PaymentOutcome.ReturnedFromRedirect(null))
        }
    }

    /**
     * Hands `preValidation` what it needs, then `/validate`. The browser block is read at submit, in
     * every [Mode]: a 3-D Secure challenge renders in [RedirectionCheckoutContract]'s WebView, the
     * same surface the redirection template describes.
     */
    private fun collectAndCapture(
        tokenized: SubmitResult.Success?,
        selectedNetwork: String?,
        threeDS: Pair<String, ThreeDSSdkBlock>? = null,
    ) {
        val browser = RedirectionMapper.browserData(androidContext, cardHost.buildContext().options.locale)
        cardHost.setCollected(
            buildMap {
                put(CardPlugin.COLLECTED_BROWSER, browser)
                put(CardPlugin.COLLECTED_THREEDS_RUNNER, WebViewThreeDSRunner(androidContext))
                if (tokenized != null) {
                    put(CardPlugin.COLLECTED_TOKEN, tokenized.vaultFormToken)
                    put(CardPlugin.COLLECTED_BIN, tokenized.card?.bin)
                    put(CardPlugin.COLLECTED_NETWORK, selectedNetwork)
                }
                threeDS?.let { (transId, block) ->
                    put(CardPlugin.COLLECTED_THREEDS_TRANS_ID, transId)
                    put(CardPlugin.COLLECTED_THREEDS_SDK, block.toJson())
                }
            },
        )
        capture(cardHost)
    }

    private companion object {
        /** The Purse 3DS challenges card coordinators of this process are awaiting. */
        val liveChallenges = LiveChallenges()
    }
}

/** The Activity this composition runs in, for Secure Fields' native 3-D Secure challenge. */
private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/** SecureFields' `Brand` → the gateway scheme the Payment API expects in `payment_data.card.selected_network`. */
private fun Brand.toGatewayScheme(): String? = when (this) {
    Brand.VISA -> "VISA"
    Brand.MASTERCARD -> "MASTERCARD"
    Brand.AMEX -> "AMERICAN_EXPRESS"
    Brand.CARTE_BANCAIRE -> "CARTE_BANCAIRE"
    Brand.DISCOVER -> "DISCOVER"
    Brand.DINERS -> "DINERS_CLUB"
    Brand.JCB -> "JCB"
    Brand.MAESTRO -> "MAESTRO"
    Brand.UNIONPAY -> "UNIONPAY"
    Brand.ONEY -> "ONEY"
    Brand.UNKNOWN -> null
}

/**
 * The placeholder inside the secure input, and its label as the input's `contentDescription` — the
 * name TalkBack and Espresso see, since the label [PurseCardForm] draws above is a separate node
 * (web: `aria-labelledby`; iOS: `SecureFieldConfig.accessibilityLabel`).
 */
private fun ResolvedFieldTexts.vaultFieldConfig() = VaultFieldConfig(
    placeholder = placeholder,
    contentDescription = label?.takeIf { it.isNotBlank() },
)

/**
 * The resolved `input` scope and its variants → SecureFields' [VaultStyles]; keys without an analog
 * don't travel. Colours go through [ThemeValues.parseColorArgb]: SecureFields reads them with
 * `Color.parseColor`, which turns the default theme's `transparent` into opaque black.
 */
internal fun PurseTheme.Resolved.toVaultStyles(): VaultStyles = input.toVaultStyles(
    focus = inputFocus.toVaultStyles(),
    invalid = inputInvalid.toVaultStyles(),
    valid = inputValid.toVaultStyles(),
)

private fun PurseTheme.FieldStyle.toVaultStyles(
    focus: VaultStyles? = null,
    invalid: VaultStyles? = null,
    valid: VaultStyles? = null,
): VaultStyles = VaultStyles(
    fontFamily = fontFamily,
    fontSize = fontSize,
    lineHeight = lineHeight,
    fontWeight = fontWeight,
    color = ThemeValues.parseColorArgb(color),
    placeholderColor = ThemeValues.parseColorArgb(placeholderColor),
    backgroundColor = ThemeValues.parseColorArgb(backgroundColor),
    focus = focus,
    invalid = invalid,
    valid = valid,
)

/** Purse's Payment API environment → SecureFields' vault environment. */
private fun PurseEnvironment.toVaultEnvironment(): VaultEnvironment = when (this) {
    PurseEnvironment.PRODUCTION -> VaultEnvironment.PRODUCTION
    PurseEnvironment.SANDBOX -> VaultEnvironment.SANDBOX
    PurseEnvironment.TEST -> VaultEnvironment.TEST
    PurseEnvironment.DEVELOPMENT -> VaultEnvironment.SANDBOX
}
