# Card — Purse vault (SecureFields)

`eu.purse.partnerui.plugins.vaults.purse.creditcard` — ports web's `plugins/vaults/purse/creditcard`
bridge **plus** the generic `plugins/generics/hostedfields` plugin it plugs into, using the
SecureFields Android SDK (`eu.purse.securefields`, published separately — SDK-11769) for the card
fields themselves.

## At a glance

| | |
|---|---|
| Partner / method | **any** partner / `creditcard` whose `configurations.vault.vendor` is `purse` |
| Family | **vault** — `PluginRegistry.registerVault(VaultVendor.PURSE)`, keyed by vault vendor, not `(partner, method)`, and resolved **first** (before generic/partner) |
| Native SDK | `eu.purse.securefields` (`SecureFieldsAndroid`, `VaultField`) wrapped by the SDK's `PurseCardForm` |
| UI surface | Compose — `rememberCardCoordinator(host, listener)` + `PurseCardForm`, or simply `rememberPaymentElement` |
| Native step vs `/validate` | tokenize **before**, then `/validate` — no `/init` (Cybersource aside); Purse 3DS's versioning before and native challenge after ([specificity 13](#purse-3ds)), or the PSP's own 3-D Secure step around it when Purse 3DS is off ([specificity 12](#psp-3ds)) |
| Gates `isPaymentFulfilled`? | **Yes** — the only plugin that does |
| Saved cards | **Yes** — `host(token)`: a CVV-only form when `token.requiresCvv` (`Mode.TOKEN_CVV`), no form behind the no-CVV gates (`Mode.TOKEN_NO_CVV`) |
| Artifact | `eu.purse:headless-checkout-android` (always present) |
| Manifest work | None (3-D Secure uses the Activities the SDK ships) |

Because the vault family resolves first, this plugin serves *any* partner's `creditcard` as long as
the session marks it Purse-vaulted — `CardPlugin(partner)` carries whichever partner that is into the
`/validate` payload.

## Session prerequisites

| Source | Read as | Used for |
|---|---|---|
| session-level `vault.vendor_front_data.purse.tenant_id` | `PartnerUiContext.vaultTenantId` | SecureFields' `tenantId` |
| per-method `configurations.vault.supported_brands` | `PartnerUiContext.configuration?.vault?.supportedBrands` (`List<CardBrand>`) | which schemes SecureFields accepts; empty falls back to `[VISA, MASTERCARD, CB]` |
| per-method `configurations.vault.vendor` | plugin resolution | must be `purse` for this plugin to be chosen |
| session `redirection` | `PluginHost.redirectionReturnUrl` | the 3-D Secure WebView's "known terminal page" hint |
| `widget.data`'s `three_ds_settings.vendor` | `LegacyPaymentSession.threeDsSettings` | `NETCETERA`: Purse 3DS ([specificity 13](#purse-3ds)), and the PSP's own 3-D Secure step off; `PARTNER` or none: the PSP's step, `partner_data.browser` |
| `widget.data`'s `app_sdk_configuration` (a session created with `device_channel: APP`) | `LegacyPaymentSession.appSdkConfiguration`, re-encoded to base64 | Secure Fields' `appSdkConfiguration`: the 3DS Mobile SDK's API key |

Note the two `vault` blocks are **different**: the session-level one carries the tenant, the
per-method one the brands.

## Sequence

```mermaid
sequenceDiagram
    autonumber
    participant App as Your composable
    participant Co as CardCoordinator
    participant SF as SecureFields vault
    participant Ck as PurseHeadlessCheckout
    participant Pl as CardPlugin
    participant Api as Payment API
    participant Rd as RedirectionCheckoutActivity

    App->>Co: rememberCardCoordinator(host, listener)
    Co->>SF: rememberSecureFields(config, env, tenantId)
    Co->>Ck: setFulfilled(item, false)
    Note over Co,Ck: a mounted-but-empty form means NOT payable
    Co->>SF: render()
    App->>App: PurseCardForm(coordinator)

    loop shopper types
        SF-->>Co: onFormValid(hasErrors) / onBrandDetected
        Co->>Ck: setFulfilled(item, valid)
        Co-->>App: Listener.onReady(valid)
    end
    Note over Ck: isPaymentFulfilled flips true only now

    App->>Co: submit()  (Pay tapped)
    Co->>SF: submit(SubmitOptions(selectedNetwork))
    SF-->>Co: SubmitResult.Success - vaultFormToken + card.bin
    Co->>Ck: setCollected(token, bin, selected_network, browser)
    Co->>Ck: submitPayment()
    Ck->>Pl: validateUi(context)
    Pl-->>Ck: true (a vault token exists)
    Ck->>Pl: preValidation(context)
    opt PSP with a device-data collection (payline, centralpay, worldpay, cybersource), Purse 3DS off
        Pl->>Api: POST /3ds/init (the item, vault token included)
        Api-->>Pl: step_id + logs (3DS Method / Cardinal DDC)
        Pl->>Pl: hidden WebView: the collection, its message
    end
    Pl-->>Ck: item payload - vault_vendor_token_id (or partner_data.session) + card.bin + partner_data.browser
    Ck->>Api: POST /validate (all splits)
    Api-->>Ck: results + redirection + global_status
    Ck-->>Co: ValidationResult
    Co-->>App: Listener.onPaymentId (if the response carries one)

    alt PSP step after /validate (Lyra family, axepta, cybersource), SUCCESS, Purse 3DS off
        Co-->>App: Listener.onRequiresAction()
        Co->>Co: ThreeDSChallengeActivity (KrAuthenticate, or the ACS frame)
        Co->>Rd: launch redirection.url
        Rd-->>Co: back (or closed)
        Co-->>App: onOutcome(ReturnedFromRedirect(returnUrl)) — confirm from your backend
    else 3-D Secure redirect present
        Co-->>App: Listener.onRequiresAction()
        Co->>Rd: launch (in-app WebView)
        Rd-->>Co: Approved / Canceled / Failed
        Co-->>App: onOutcome(ReturnedFromRedirect(returnUrl)) — confirm from your backend
    else Purse confirmation page (/client-sessions/{id}/redirection)
        Co->>Rd: launch (in-app WebView)
        Rd-->>Co: back
        Co-->>App: onOutcome(Completed(result)) — /validate's answer
    else no redirect
        Co-->>App: onOutcome(Completed(result))
    end
```

## Specificities

1. **No `/init`, Cybersource aside.** SecureFields tokenizes without it and the Payment API takes a
   vault card's `/validate` without a step, so `preValidation` only builds the `/validate` payload,
   with no `step_id`. This matches web's purse vault bridge, which sets `skipInit` (since
   headless-checkout 3.73.0) and validates with `step_id: null`. The `/init` is not just useless but
   harmful: Worldpay refuses it (`Session data doesn't meet the partner's requirements`, SDK-12570).
   Web lets a partner opt back in with `vaultExtras.skipInit: false`, and only Cybersource does:
   without it `/3ds/init` answers 409. Android sends Cybersource's `/init` at submit (web: when the
   form mounts), then `/validate` names `/3ds/init`'s step (naming `/init`'s answers 412). There is
   **no `buildRequest`** on this plugin.
2. **`partner_data.browser` on `/validate`**, fresh card and saved token alike — web's
   hostedfields `getBrowserData`. The coordinator reads it at submit with
   `RedirectionMapper.browserData`, so it describes the in-app WebView a 3-D Secure challenge opens
   in. Without it dalenys refuses a token (`Missing parameter`) and centralpay or axepta never open a
   challenge (SDK-12569). A saved token paid through `submitPayment()` with no coordinator mounted
   gets `RedirectionMapper.fallbackBrowserData` instead: system screen size, `"MOBILE"` as the user
   agent (as on iOS), `options.locale`, and no `referrer`. With no `options.locale`, the device
   locale is sent as language-region only (`zh-TW`), within EMV 3-D Secure's 8 characters.
3. **Form completeness gates the payment** — the Kotlin analog of web's `fulfilled` event. Web builds
   a `final-form` model whose managed (iframe) fields hold sentinel values (`'valid'`/`'required'`/
   `'format'`), subscribes to `state.valid`, and dispatches `fulfilled { isFulfilled }`; its
   `PaymentElement` mirrors that, and `setAsPrimarySource` throws `ELEMENT_NOT_FULFILLED` without it.
   Here SecureFields Android already owns that form state and emits `onFormValid(hasErrors)` (a field
   with no state is *not* valid, so an empty form has errors), so the coordinator needs no form model
   of its own: it reports `false` at mount, mirrors every change, and `submit()` refuses to tokenize an
   invalid form. `PurseHeadlessCheckout` folds that per-item flag into `isPaymentFulfilled` and
   `submitPayment` (which throws `ItemNotFulfilled`). See
   [consumer-api §6](../integration/consumer-api.md#form-completeness-gates-the-payment).
4. **`submit()` on an invalid form is a no-op, never an error.** SecureFields is already showing its
   own per-field errors; the coordinator just logs, re-reports `onReady(false)` so a host that let its
   button through corrects itself, and returns. An unfilled form is not a failed payment.
   **A second `submit()` while one is in flight is absorbed silently too**, on every coordinator
   (card, redirection, Google Pay, Klarna, PayPal), as web's surfaces do: one attempt reports one
   outcome, so the double tap gets none. Disable the Pay button between `submit()` and the outcome if
   you want it to look busy. Only the low-level `checkout.submitPayment()` throws `SubmitBlocked`
   (`SUBMIT_BLOCKED`) on a second call (SDK-12583 #38).
5. **`validateUi` is the last line of defence**: no collected vault token means the form was never
   successfully submitted, so `PaymentValidator` raises `ValidateFailed` before `preValidation` can
   build a payload — its message names the missing step (`CardCoordinator.submit()`), the usual cause
   being a bare `checkout.submitPayment()`. `CardCoordinator.submit()` **pays** (tokenize →
   `submitPayment()` → 3-D Secure); iOS's only tokenizes and leaves `submitPayment()` to the app.
6. **Compose-first, and the `host` must be `remember`ed.** `rememberCardCoordinator` keys its
   SecureFields instance on the `host` object, so building the host inline recreates the form — and
   loses whatever's been typed — on every recomposition:
   ```kotlin
   val host = remember(method.id) { checkout.host(method) }   // NOT checkout.host(method)
   val coordinator = rememberCardCoordinator(host, listener)
   ```
   `rememberSecureFields` destroys the SDK on disposal; `rememberPaymentElement` does the `remember` for you.
7. **Three brand vocabularies, converted twice.** The session's `CardBrand`
   (`vault.supported_brands`) → SecureFields' own `Brand` (its BIN-lookup vocabulary) → the Payment
   API's gateway scheme string for `payment_data.card.selected_network` (e.g. `CB` → `"CARTE_BANCAIRE"`).
   `CardCoordinator.toGatewayScheme()` mirrors SecureFields Android's own internal, non-public
   `schemeFor()`.
8. **Co-badged selection is listener-driven.** The default is the first brand SecureFields' BIN lookup
   matches (`onBrandDetected`); `onBrandUserSelection` is wired for a host that renders its own brand
   picker calling `sdk.setBrandSelection` — none ships here, so that path is future-proofing.
9. **`vault_vendor_token_id` is top-level, not nested under `card`.** `payment_data` carries
   `vault_vendor_token_id` + `vault_vendor` at the top, and only the non-sensitive `card.bin` /
   `card.selected_network` inside — exactly web's `submitForResult` shape.
10. **Two separate environment enums.** `PurseEnvironment` (Payment API) maps to SecureFields'
   `VaultEnvironment`; `DEVELOPMENT` maps to `SANDBOX`, since the vault has no development target.
11. **A saved card runs through the same coordinator, in one of two token modes.** `host(token)`
    hands the coordinator the `PaymentToken` as `PartnerUiContext.token` (web's `token` attribute),
    and `CardCoordinator.Mode.of(token)` decides the shape — the port of web's `isNoCVV` +
    `cvvOnly` hosted fields:
    - `TOKEN_CVV` (`token.requiresCvv`, i.e. neither `pay_token_no_cvv` nor an enabled network token):
      SecureFields is configured with **only the `cvv` field**. SecureFields ≥ 1.4.0 then omits the
      `card` object from its gateway request — absent `card` + present `cvv` is what the Vault reads
      as a CVV-only submission — and `submit()` still returns a `vaultFormToken`. The plugin puts it
      in `payment_data.vault_vendor_token_id` **next to** `payment_data.token` (web's
      `submitForResult` over a token); the Vault pairs the two. The fulfillment gate is armed twice
      over: by `setPrimaryToken` (so a host that never renders the field cannot submit) and by the
      form at mount, and `validateUi` refuses the item until a CVV vault token was collected.
      `saveToken` is forced `false` (the card is already saved) and `selectedNetwork` is the token's
      own scheme — there is no PAN to detect a brand from, and SecureFields' CVV length therefore
      stays at its 3-digit default (a 4-digit AMEX CVV is a known gap on the SecureFields side).
    - `TOKEN_NO_CVV`: nothing is rendered (`sdk.render()` is never called — SecureFields builds its
      native fields lazily) and nothing gates; `submit()` skips tokenization and goes straight to
      `/validate` with the token payload, then follows a 3-D Secure redirect as usual.
12. <a id="psp-3ds"></a>**The PSP's own 3-D Secure (web's `vaultExtras.external3DS`, SDK-12710).** On a
    session whose `three_ds_settings.vendor` is not a Purse vendor, some PSPs need a browser step the
    card plugin runs for them, as web's purse vault bridge does. Without it payline answered
    `BAD_REQUEST`, worldpay declined, and payzen, sogecommerce and lyra stayed `PENDING` (SDK-12584).

    | PSP | Before `/validate` (`preValidate`) | After a SUCCESS `/validate` (`get3DSRedirection`) |
    |---|---|---|
    | payline | `/3ds/init`, 3DS Method in a hidden frame; its notification is `partner_data.session` | — (a challenge comes as the usual `creq` redirect) |
    | centralpay | the same, waited for (message, navigation or 10 s), `session: null` | — (same) |
    | worldpay | `/3ds/init`, Cardinal device-data collection; its `SessionId` | — (StepUp as the usual redirect) |
    | cybersource | `/init`, `/3ds/init`, Cardinal DDC; `profile.completed`'s `SessionId` | StepUp form in the challenge frame, if the logs carry a JWT |
    | axepta | — | 3DS Method in a hidden frame (45 s); a challenge in the frame if the issuer asks |
    | lyra, payzen, sogecommerce, systempay, scellius | — | `KrAuthenticate(publicKey).authenticate(authenticationUrl)` from the brand's static host |

    - **Before `/validate`** (`CardPlugin.preValidation`): only with a vault token (a fresh card or a
      saved card's CVV); `/3ds/init` takes the item, so `/validate` goes without
      `vault_vendor_token_id`. The collection runs in an off-screen WebView the coordinator lends
      through `collected` (`WebViewThreeDSRunner`); without one (process death) it is skipped and
      `session` is `null`. A refused `/3ds/init` fails the attempt before `/validate`.
    - **After `/validate`** (`CardCoordinator.beforeRedirection`): `ThreeDSChallengeActivity`, full
      screen, not exported, kept through configuration changes. However it ends — the PSP's callback,
      an error, a timeout, the shopper backing out — the shopper goes on to `redirection.url`, where
      the server reads the authentication from the PSP. `/validate`'s answer predates it, so the
      attempt ends as `ReturnedFromRedirect`, even behind the Purse confirmation page, and never as
      `Canceled`. The window keeps clear of the system bars and the keyboard (edge to edge on SDK 35+).
    - **Back during a challenge** abandons it, unlike web's dialog, which has no exit: the shopper still
      goes on to `redirection.url`, but the payment may stay pending (a payzen challenge left this way
      stays `authorize_pending`). The outcome is `ReturnedFromRedirect` as for any end of the step:
      confirm from your backend ([recipe 9](../integration/recipes.md#9-confirm-after-a-redirect-ask-your-backend)).
    - **Cybersource's StepUp** ends on Cardinal's `stepUp.error`, or on the return page of the session
      environment's Purse CDN only (web's `RETURN_ORIGINS_BY_ENV`: `cdn.purse-secure.com` in
      production, `cdn.purse-sandbox.com` in sandbox, `cdn.purse-test.com` / `cdn.purse-dev.com` in
      test and development).
    - **Keyed per partner and method**, as web's `vaultExtras`: every step above is the PSP's
      `creditcard`'s.
    - **Bridge**: the WebViews' pages are local (`https://appassets.androidplatform.net`) and report to
      Kotlin through androidx.webkit's `addWebMessageListener`, allowed for that origin only. Messages
      are then judged as web does: the fingerprint's origin allowlist (the page, the target, the
      Payment API hosts), or only the frame's own messages (axepta, challenges). Values from the API
      enter the pages as escaped JS strings; Lyra's script comes from the brand table only.
    - **Not ported**: web's `delegate3DSChallenge` popup and Lyra's delegated expert loop — an app has
      no popup. The merchant's `onRedirection` hook still gets the redirection that follows the step.

13. <a id="purse-3ds"></a>**Purse 3DS, native (Netcetera, SDK-12707).** On a session whose
    `three_ds_settings.vendor` is `NETCETERA`, Purse authenticates the card itself, in the app channel
    (`deviceChannel 01`): orchestration-api `doc/3DS/13-3DS-app-sdk-integration.md` §5a, the twin of
    web's purse vault bridge with `threeDS`. Secure Fields does the 3DS work; the card plugin carries
    its ids and reads the answer.

    - **Prerequisites**: the client session is created with `device_channel: APP` (its `widget.data`
      then carries `app_sdk_configuration`, ORC-2965) and the app links
      `eu.purse:securefields-android-3ds` ([partner setup](../integration/partner-setup.md#purse-3ds)).
      The coordinator lends Secure Fields that configuration and the session's gateway `api_key`
      (its `challenge-result` call needs it) on such a session only.
    - **Before `/validate`**: a fresh card is submitted with `SubmitOptions(threeDSEnabled = true)`
      (tokenize, versioning, EMVCo transaction); a saved card, after its CVV-only tokenization if
      any, goes through `submitSavedCard(ThreeDSSavedCard.Session(token id, session id))`, on its
      network token when it pays without a CVV for that reason.
    - **`/validate`**: `payment_data.three_ds_server_trans_id` and `partner_data.sdk` (Secure Fields'
      `ThreeDSSdkBlock`), **no `partner_data.browser`** — Orchestration refuses `browser` on an app
      transaction (400). A saved card pays with its oneWallet **id** as `payment_data.token`, not its
      value. No `/3ds/init`, no PSP step: Purse's replaces it.
    - **The answer** is read on `authentication` before any redirection
      (`CardCoordinator.beforeRedirection`):

      | Verdict | Answer | Card plugin |
      |---|---|---|
      | `C` | `authentication.challenge_data`, no results | Secure Fields' `challenge()` over the host Activity (Netcetera draws the screens, 5 min); no redirection |
      | `Y` / `A` | `authentication.status SUCCESS`, OnePay results | releases the EMVCo transaction, then as usual: `Completed`, or the PSP's `redirection` |
      | `N` / `U` / `R` / … | `global_status FAILED`, no results | releases the transaction, `Completed` with the refusal (SDK-12920); the session is spent, no second `/validate` |

    - **After a challenge**, the outcome is what `POST /v2/3ds/challenge-result` read back on the
      server (`PurseThreeDS.outcomeOf`), never the device's callback: `SETTLED` + `AUTHORIZED` →
      `Completed(SUCCESS)`; `SETTLED` with a refused authentication or authorization →
      `Completed` with the refusal; `PENDING`, `REJECTED`, an authorization still in flight, or a
      challenge that could not run → `ReturnedFromRedirect(null)`, confirmed from your backend.
      Nothing on the device polls.
    - **A saved card Purse 3DS will not authenticate** ("not eligible", before `/validate`): the token
      takes `SAVED_CARD_NOT_ELIGIBLE` (`PluginEvent.SavedCardNotEligible`) and leaves the split; its
      method's card form stays usable — offer it. The attempt ends `Failed`, the session unspent.
    - **Errors before `/validate`**: a card the issuer does not enrol or a network failure fails the
      attempt and keeps the form (Secure Fields kept the fields), the shopper may retry. No 3DS artifact
      (`THREEDS_PROVIDER_UNAVAILABLE`) or no app SDK configuration (`THREEDS_CONFIGURATION_MISSING`)
      means this build or this session cannot pay by card: the method is retired
      (`PARTNER_UI_FATAL_ERROR`).

## Host integration

```kotlin
@Composable
fun CardPaymentForm(checkout: PurseHeadlessCheckout, method: PrimaryMethod, listener: PaymentElementListener) {
    val host = remember(method.id) { checkout.host(method) }
    val coordinator = rememberCardCoordinator(host, listener)

    // The SDK's form: labels, help texts, error messages and PluginOptions.theme around the secure
    // fields. Or SecureFields' bare VaultForm(coordinator.sdk) / VaultField(...) for your own layout.
    PurseCardForm(coordinator, Modifier.fillMaxWidth())

    // Hoist submit for your own Pay button; enable it off isPaymentFulfilled (or coordinator.formValid).
    LaunchedEffect(coordinator) { onSubmitReady { coordinator.submit() } }
}
```

Your app needs a Compose entry point for the form (a `ComposeView` inside an otherwise View-based
layout is fine). No `PluginRegistry` call — the card plugin is registered by default.

A saved card is the same three lines with the token as the host's item; only the rendering is
conditional:

```kotlin
@Composable
fun SavedCardForm(checkout: PurseHeadlessCheckout, token: PaymentToken, listener: PaymentElementListener) {
    val host = remember(token.id) { checkout.host(token) }          // selects TOKEN_CVV / TOKEN_NO_CVV
    val coordinator = rememberCardCoordinator(host, listener)

    if (coordinator.mode.rendersForm) {                                   // TOKEN_CVV: just the CVV field
        PurseCardForm(coordinator, Modifier.fillMaxWidth())
    }
    LaunchedEffect(coordinator) { onSubmitReady { coordinator.submit() } }
}
```

Or let the unified element do the dispatch: `rememberPaymentElement(checkout, token, listener)` —
`hasUi` is `false` in `TOKEN_NO_CVV`. Select the token with `checkout.setPrimaryToken(token)`
either way.

## Outcomes

| Callback | Fires |
|---|---|
| `onReady(ready)` | Form validity changed (mirrors `formValid`; also re-fired if `submit()` is refused) |
| `onOutcome(PaymentOutcome.Completed)` | Terminal, no redirect pending — `status` is the API's verdict (`SUCCESS`, or a refusal) |
| `onOutcome(PaymentOutcome.ReturnedFromRedirect)` | The shopper came back from a redirect — not an outcome, confirm from your backend ([recipe 9](../integration/recipes.md#9-confirm-after-a-redirect-ask-your-backend)). Always the end of an attempt that went through the PSP's own 3-D Secure step after `/validate`, the redirection closed or not; and of a Purse 3DS challenge the server has no verdict for yet (`PENDING`, `REJECTED`) |
| `onRequiresAction()` | A 3-D Secure step is being launched — a redirect, the PSP's step, or Purse 3DS's native challenge (informational) |
| `onPaymentId(id)` | Informational `payment_id` off the confirmation-page JWT |
| `onOutcome(PaymentOutcome.Canceled)` | The 3-D Secure WebView was dismissed (not after the PSP's own step: see `ReturnedFromRedirect`) | |
| `onOutcome(PaymentOutcome.Failed)` | Tokenization (`SubmitResult.Error`), `/validate`, or redirect launch failed |; `error` is the typed `PurseException` (`PartnerUiException` for the partner's own failures) |

## Failure modes

| Symptom | Cause |
|---|---|
| Pay button never enables | The form isn't valid — SecureFields reports `hasErrors` until every configured field is valid |
| `PurseCheckoutException.ItemNotFulfilled` | `submitPayment()` called directly while the card form is incomplete — or a saved token that requires a CVV was selected and its CVV field never validated (or was never rendered) |
| `PurseCheckoutException.ValidateFailed: client-side validation failed for … — the card form was never submitted…` | No vault token collected: `checkout.submitPayment()` was called instead of the element's / `CardCoordinator`'s `submit()` (which tokenizes, then pays), or tokenization never succeeded (for a `TOKEN_CVV` saved card: the CVV-only tokenization) |
| `IllegalArgumentException: … cannot be driven by a plugin coordinator` | `host(item)` called with a secondary method or a saved gift card — only a `PrimaryMethod` or a `PaymentToken` can |
| Form rebuilds and loses input on every keystroke elsewhere | The `host` wasn't `remember`ed — specificity 5 |
| SecureFields fails to initialize | Blank `vaultTenantId` — the session carries no `vault.vendor_front_data.purse.tenant_id` |
| `selected_network` missing from `/validate` | No brand detected/selected (`Brand.UNKNOWN` maps to `null`) — valid, the backend resolves it |
| `Failed` with `Payment API POST /3ds/init failed` | The PSP refused the 3-D Secure initialisation; nothing was validated, the shopper may retry |
| `adb logcat -s PurseThreeDS` | The PSP 3-D Secure step: how each hidden collection and challenge ended |
| `Failed` … `(THREEDS_PROVIDER_UNAVAILABLE)` | Purse 3DS session, `eu.purse:securefields-android-3ds` missing from the app |
| `Failed` … `(THREEDS_CONFIGURATION_MISSING)` | Purse 3DS session created without `device_channel: APP` (no `app_sdk_configuration` in `widget.data`) |
| `Failed` … `(THREEDS_CARD_NOT_ELIGIBLE)`, token `SAVED_CARD_NOT_ELIGIBLE` | Purse 3DS will not authenticate this saved card: offer the card form |
| `ValidateFailed: … Purse 3DS transaction missing` | `submitPayment()` called on a Purse 3DS session without the card coordinator's `submit()` |
| `adb logcat -s CardCoordinator` | Purse 3DS: how the native challenge ended (`SETTLED` / `PENDING` / `REJECTED`, the device-side status) |

## Files

| File | Role |
|---|---|
| `CardPlugin.kt` | `validateUi`, `preValidation` (the `/validate` item) |
| `CardMapper.kt` | `/validate` `payment_data` (fresh card and saved token) |
| `threeds/PurseThreeDS.kt` | Purse 3DS rules: the gate, the `C` blob, a challenge's outcome |
| `CardCoordinator.kt` | `rememberCardCoordinator`, SecureFields listeners, fulfillment reporting, tokenize, brand mapping (the shared submit/redirect flow lives in `PaymentCoordinator`) |
| `CardForm.kt` | `PurseCardForm` — labels, help texts and errors around the secure fields |
| `CardField.kt` | `CardField` (+ `purse_card_*` test tags), `CardFieldState`, the per-field state reducer and error rule behind `fieldStates` / `errorMessage` |
| `CardFormCopy.kt` | `CardFormTexts` over the `purse_card_*` resources, read in `PluginOptions.locale` |
| `threeds/External3DS.kt` | the per-PSP table (web's `vaultExtras.external3DS`), the fingerprints, the post-validate gate |
| `threeds/LyraChallenge.kt`, `AxeptaChallenge.kt`, `CybersourceChallenge.kt` | each PSP's step after `/validate` |
| `threeds/ThreeDSRunner.kt`, `HiddenFrameHost.kt`, `WebViewThreeDSRunner.kt` | the hidden collection frame and its origin check |
| `threeds/ThreeDSChallenge.kt`, `ThreeDSChallengeActivity.kt`, `FrameChallengePage.kt` | the visible step, its contract and pages |

Web reference: `usp-widget/packages/partner-ui/src/plugins/vaults/purse/creditcard/` (bridge) and
`plugins/generics/hostedfields/` (the form/lifecycle half).
