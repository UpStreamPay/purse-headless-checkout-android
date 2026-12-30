# Web ↔ Android map

One-page cross-reference between `usp-widget` (web, the reference implementation) and this SDK.
Paths on the web side are under `usp-widget/packages/`. Update this file in the same commit that
adds or removes a divergence.

## Modules

| Web package | Android module |
|---|---|
| `sdk` + `model` + `common` | package `eu.purse.core` |
| `partner-ui` | package `eu.purse.partnerui` in `:headless-checkout` (contract, redirect, card, redirection template) + `:partner-googlepay`, `:partner-klarna`, `:partner-paypal` (optional artifacts, one plugin each) |
| `headless-checkout` | `:headless-checkout` |
| `dropin` (Svelte UI on top of headless) | none; `rememberPaymentElement` is the closest thing |
| playground / `alfred` | `:app` (demo) |

## File-level map

| Web | Android | Same? |
|---|---|---|
| `headless-checkout/src/headless-checkout.ts` | `checkout/PurseHeadlessCheckout.kt` (+ `wallet/WalletTokens.kt`, `simulation/LoanSimulator.kt`, `monitoring/CheckoutMonitoring.kt`) | yes |
| `headless-checkout-validation.ts` (`executePayment`, `preValidateItems`) | `checkout/validation/PaymentValidator.kt` | yes |
| `session/payment/payment.ts` (stores) | `StateFlow`s on `PurseHeadlessCheckout` | Svelte stores → `StateFlow` |
| `session/payment/mops/item-factory/{primaries,secondaries,factories}.ts` | `checkout/session/PaymentSessionBuilder.kt`, `payment/item/PaymentItem.kt` | yes |
| `mops/disabled.ts` | `payment/item/DisabledState.kt`, `MethodAvailability.kt` | yes |
| `mops/secondaries/configs/*.ts` (one file per issuer) | `payment/secondary/SecondaryConfig.kt` (one file) | same keys; `ancv-connect` missing; Android adds `SecondaryConfigs.register` |
| `mops/secondaries/{init,token,validate}-mappers.ts` | `SecondaryConfig.kt`, `SecondaryTokenizer.kt` | yes |
| `splitter/payment-splitter.ts` | `payment/split/PursePaymentSplitter.kt` | yes, integer cents |
| `splitter/middlewares/*` (autofill) | not ported | |
| `payment-element/payment-element.ts` | `checkout/element/PaymentElement.kt` + `partnerui/PaymentCoordinator.kt` and one coordinator per plugin | see divergences |
| none | `partnerui/PluginHost.kt` | the seam through which a coordinator reaches the checkout |
| none (web bundles every plugin) | `partnerui/PartnerModule.kt`, `PartnerArtifacts.kt`, `META-INF/services/eu.purse.partnerui.PartnerModule` in each partner module | optional partner artifacts discovered with `ServiceLoader`; a missing one is named at `init` |
| `monitoring/*`, `monitoringConfigs.ts`, `utils/redirection-log.ts` | `checkout/monitoring/CheckoutEventBus.kt`, `CheckoutEventCode.kt`, `MonitoringPayloads.kt`, `RedirectionLog.kt`, `core/monitoring/*` | web's 40 codes + `METHOD_DISABLED`, envelope + `platform: android` — see [monitoring](integration/monitoring.md) |
| `utils/error/*` | `checkout/PurseCheckoutException.kt`, `core/error/PurseErrorCode.kt` | same codes, plus native-only ones (`ENVIRONMENT_NOT_ALLOWED`, shared with iOS) |
| `sdk/src/API/payment-api.ts` | `core/api/PaymentApiClient.kt` | yes |
| wallet API | `core/api/WalletApiClient.kt` | yes |
| `server-datetime-checker.ts` | `core/datetime/ServerDatetimeChecker.kt`, `DatetimeApiClient.kt` | yes |
| `sdk` `Partner` / `Method` unions | `core/payment/Partner.kt`, `Method.kt` (sealed + `Other`) | yes |
| `LegacyPaymentSession` type + `widget.data` decode | `core/session/LegacyPaymentSession.kt`, `LegacyPaymentSessionParser.kt`, `SessionCodec.kt` | yes |
| `partner-ui/src/commons/Plugin/types.ts` (`Plugin<Context>`) | `partnerui/PartnerUiPlugin.kt` | `Promise` → `suspend` |
| `commons/PartnerUI/types.ts` (`PartnerUIContext`) | `partnerui/PartnerUiContext.kt` | immutable on Android |
| `plugins/index.ts` (`getPlugin`) + `partner_plugins.ts` | `partnerui/PluginRegistry.kt` | static table → registry with the same order |
| `commons/PartnerUI/initGuard.ts` | `core/api/InitGuard.kt` | yes |
| `partner-ui/src/events.ts` (`UnifiedEvent`) | `partnerui/PluginEvent.kt` | trimmed |
| `plugins/utils/noCVV.ts`, `patchItemPayloadWithToken` | `PayToken.requiresCvv`, `PayToken.patchPaymentData` | yes |
| `commons/PartnerUI/theming/*`, `hostedForm` translations | `partnerui/PurseTheme.kt`, `CardFormTexts` | same scopes and fallback chain; colours re-spelled `#AARRGGBB` for SecureFields' `Color.parseColor` |
| `plugins/generics/googlepay/*` + `partners/{adyen,ingenico,default}` + `libs/ingenico-onlinepayments` | `plugins/generics/googlepay/*`, `partners/*`, `WorldlineProductClient.kt` (module `:partner-googlepay`, artifact `headless-checkout-googlepay`) | protocol yes; sheet via Play Services |
| `plugins/generics/redirection/*` + `manageRedirection` | `plugins/generics/redirection/*`, `partnerui/redirect/RedirectionResolver.kt` + WebView Activity | yes; return handled in-app |
| `plugins/partners/klarna-installments` | `plugins/partners/klarna/*` (module `:partner-klarna`, artifact `headless-checkout-klarna`) | JS SDK → `KlarnaPaymentView`; optional artifact |
| `plugins/partners/paypal/wallet` | `plugins/partners/paypal/wallet/*` (module `:partner-paypal`, artifact `headless-checkout-paypal`) | JS popup → PayPal Android SDK; optional artifact |
| `plugins/partners/paypal/bnpl` `ensureClientCompatibility` + `getEligibilityCheck` (`item-factory/primaries.ts`) | `RedirectionPlugin.ensureClientCompatibility` + `PurseHeadlessCheckout.runEligibilityChecks` | probe only; the popup plugin is not ported |
| `plugins/vaults/purse/creditcard` + `generics/hostedfields` | `plugins/vaults/purse/creditcard/*` | iframes → SecureFields Android |
| `plugins/vaults/vaultExtras.ts` `external3DS` (+ `libs/3ds-fingerprinting`, `nca-3ds`, `3ds-in-document`, `generics/lyra/external3DS`) | `plugins/vaults/purse/creditcard/threeds/*`, `PaymentCoordinator.beforeRedirection` | iframes in the page → an off-screen WebView and `ThreeDSChallengeActivity`; no `delegate3DSChallenge` popup (SDK-12710) |
| `plugins/vaults/purse/creditcard/threeDS.ts` (Purse 3DS: `isPurseThreeDS`, `runPurseChallenge`, `withSavedCardThreeDS`) | `threeds/PurseThreeDS.kt`, `CardCoordinator` (`afterPurseThreeDSValidate`, `versionSavedCard`) | the browser channel's iframe challenge → Secure Fields' native `challenge()`; the outcome maps to a `PaymentOutcome` instead of the session's success / failure URL (SDK-12707) |

## Vocabulary

| Web | Android |
|---|---|
| `PurseHeadlessCheckout.init(widgetData)` | `PurseHeadlessCheckout.init(widgetData, lockedEnvironment, hooks, options)` |
| `mops` store | `paymentMethods` (primaries + secondaries), `paymentTokens`, `savedSecondaryTokens` |
| `type: 'token'` secondary in `mops` | `SavedSecondaryToken` on its own flow |
| `method.setAsPrimarySource()` | `setPrimary(method)` / `setPrimaryToken(token)` |
| `element.isFulfilled()` refused by `setAsPrimarySource` | `isPaymentFulfilled` flow + `setFulfilled(item, …)` gate |
| `getPaymentElement()`, `element.appendTo()`, `hasUI()` | `rememberPaymentElement()`, `PaymentElementUi()`, `PaymentElement.hasUi` |
| `element.on('ready' …)` | `PaymentElementListener.onReady` and `pluginEvents` flow |
| `redirectionHandler` | `PurseCheckoutHooks.onRedirection` (through `RedirectionDelegate`); a hook that takes the redirect ends the attempt at once on `/validate`'s answer, as web's submit resolves (SDK-12826) |
| `context.dmz.initialStepId` | `PartnerUiContext.collected[COLLECTED_STEP_ID]` |
| `temporaryToken.register()` | `registerSecondary(token, …)` |
| `withEvents(plugin)` proxy | `PartnerUiContext.dispatchEvent` + `PurseHeadlessCheckout.onPluginEvent` |
| `teardown()` | `teardown()` |

## Divergences and why

| Topic | Web | Android | Why |
|---|---|---|---|
| Plugin activation | static lookup table | `PluginRegistry` with all built-ins registered in `init` | same effect; registry kept for `Partner.Other` and host-registered plugins |
| Google Pay resolution | template `googlepay` | pair `(ingenico, googlepay)` + method fallback | historical; harmless for today's sessions |
| Item no plugin serves (unknown template outside redirection mode, missing artifact) | partner-ui dies `not supported` on mount → `PARTNER_UI_FATAL_ERROR`, `clearSplit`, `deactivateMop` | same state when its payment element is built (`PurseHeadlessCheckout.retireUnserved`) or `setPrimary` / `setPrimaryToken` engages it (throws `MethodDisabled`, split unchanged — SDK-12583 #44), and when `submitPayment` finds it in a restored split (throws `NoPluginRegistered`, nothing sent) | no DOM mount to die in; `METHOD_DISABLED`, not web's `ELEMENT_NOT_FULFILLED`, since an unfilled form may be engaged natively (SDK-12575, SDK-12583) |
| Interactive step | plugin renders into the DOM and owns its client | a `PaymentCoordinator` subclass owns the native SDK; the base owns `/validate`, redirects and the return; the plugin stays pure protocol | Activity lifecycle and result contracts have no web analogue |
| Plugin ↔ checkout access | plugin holds the checkout context | one `PluginHost` interface, implemented by `PurseHeadlessCheckout.host(item)` | keeps `eu.purse.partnerui` from depending on `eu.purse.checkout` |
| Fulfilment | `setAsPrimarySource` refuses an unfulfilled element | reactive `isPaymentFulfilled`, selectable before the form is filled | fits `StateFlow` UIs |
| PayPal `/init` timing | at render | on button tap | avoids orphan PayPal orders |
| PayPal bnpl eligibility probe | on the dedicated `paypal/bnpl` plugin, looked up by pair whatever plugin renders | on the generic `RedirectionPlugin`, the plugin that serves bnpl (redirection mode only) | no dedicated bnpl plugin on Android; the probe needs no PayPal SDK, so no artifact either (iOS does the same) |
| Eligibility probes on a spent session | run at every primary build | skipped when the session is not `READY` or its `/validate` was consumed, so a restore after a submit never re-`/init`s | web has no restore; SDK-12461 (never `/init` a spent session) |
| PayPal `redirection.url` in `/validate` | never followed | explicitly dropped when it is a PayPal approval URL | it is the web popup URL echoed back; following it re-opens PayPal |
| Klarna return | page URL | host app must declare a `singleTask` deep link | `KlarnaPaymentView` resumes the same Activity |
| Payment confirmation after redirect | `/validate`, the redirection return and the success/failure URLs; the merchant confirms on its server | `ReturnedFromRedirect(returnUrl)` — `returnUrl` carries `purse-redirection-data` when the platform sent the shopper through the return URL (SDK-12583 #22) — then the app asks the merchant's backend; after Purse's own confirmation page, `Completed` with `/validate`'s answer (#12). `paymentStatus()` / `awaitPaymentOutcome()` are deprecated (removed at the next major): the session read answers `401` to the client key (SDK-12574, iOS SDK-12559) | the app returns to the launching screen, which cannot read the final redirect |
| `setSession` survivors | resets the split | keeps an unchanged primary selected | AC of US-24 |
| `TEST` / `DEVELOPMENT` in a release app | n/a (a page has no release build) | refused at `init` / `restore` / `setSession` with `EnvironmentNotAllowed` (`ENVIRONMENT_NOT_ALLOWED`) when the host app is not debuggable — the locked tier, else the declared one and the `api_url`'s host | same code and rule as iOS (SDK-12562 / SDK-12577); never swapped for production |
| Second submit | latch posts `HEADLESS_CHECKOUT_SUBMIT_BLOCKED` and returns silently | same latch, atomic, **throws** `SubmitBlocked` (`SUBMIT_BLOCKED`) and re-checks expiry first | a merchant needs a code to react to, not a silent no-op (SDK-12218) |
| `/validate` once per session | per-instance `#validationConsumed`; `fetch` never replays a POST | same latch, plus a process-wide `ValidateGuard` per session id, streamed bodies (no `HttpURLConnection` replay), and a lost answer (`outcomeUnknown`) spends the session | a re-created Activity can rebuild the checkout for the same session, and `HttpURLConnection` re-sends a buffered POST whose answer was lost (SDK-12621) |
| `SUBMITTING` disabled state | declared, never set | overlaid on every selectable item while `submitPayment` runs | US-22 |
| `teardown()` | unsubscribes the event bus; instance stays usable | releases everything, `isTornDown`, later calls throw `CheckoutTornDown` | US-25 |
| Redirect WebView | page navigation | `https`-only navigation, file/content access off, DOM storage on (PSP pages such as iDEAL need `localStorage`), return intent checked against the app's own scheme | US-08 / US-09, SDK-12572 |
| Process death during a redirect | n/a | recreation reports a *return* (ask the merchant's backend), never a cancel | US-27 |
| Saved gift cards | listed in `mops` | `savedSecondaryTokens` flow, balances re-`/init`ed sequentially | `InitGuard` would coalesce parallel `/init`s of one issuer |
| Monitoring envelope | `wrapper`, `env`, … | same plus `platform: "android"` | matches the native vault SDKs |
| `HEADLESS_CHECKOUT_CREATE` payload | `user_agent`, `screen` | same plus `device` (OS version, API level, manufacturer, model) | what RUN parses out of a web user agent (SDK-12189) |
| Amounts in telemetry | `SET_SESSION.amount`, `SECONDARY_TOKEN_TAKE.amount` | never — `nb_methods`, `partial` | SDK-12220 AC: no raw amount in any event |
| A method's disabled state | only `pluginIsIncompatibleWithClient` and partner errors, through `PARTNER_UI_EVENT` | `HEADLESS_CHECKOUT_METHOD_DISABLED` on every transition (code, filtered, recoverable), plus web's partner-UI event for an incompatible plugin | the suspension model as events (SDK-12220) |
| `PAYMENT_ERROR` on a thrown error | `message`, `stack` | plus `code`, `api_path`, `api_status`, `api_error`, `outcome_unknown` | a minified Android stack says nothing; the codes do |
| `instanceId` on the envelope | one per page load (`window.__PURSE_INSTANCE_ID__`) | one per checkout, exposed as `instanceId`, saved with `saveState` and kept by `restore`; CREATE says `restored: true` | a shopper's journey survives process death as one instance |
| SDK `version` on the envelope | `package.json` version | `SdkVersion.VALUE`, generated from the release tag at build time | `0.0.0-SNAPSHOT` for a local build |
| Card form levels | one element (`appendTo`) | the drop-in element, or `rememberCardCoordinator` + `PurseCardForm` / `VaultField` with `fieldStates` and `errorMessage(field)` ([card form](integration/card-form.md)) | the iOS split; a native app lays out its own fields more often (SDK-12579) |
| Card field names | `aria-labelledby` to the visible label | the label as the input's `contentDescription`, plus a `purse_card_*` test tag | no label/input association across the SecureFields `AndroidView`; tags match iOS (SDK-12579) |
| UI toolkit | DOM | Compose only: `rememberPaymentElement`, `remember*Coordinator`, `PurseCardForm` | SecureFields Android is Compose-first; a View app hosts a `ComposeView` |
| Secondaries extension | static configs | `SecondaryConfigs.register`, `pollForToken`, `classifyInitError` hooks | lets a host add an issuer without an SDK release |
