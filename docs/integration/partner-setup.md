# Partner setup

`eu.purse:headless-checkout-android` alone gives you cards and every redirection method. Google Pay,
Klarna and PayPal each bring a partner SDK, so each is a separate artifact you add only if you offer
the method, and one of them needs two settings of its own. Everything else (permissions, return
Activities, R8 rules) ships inside the artifacts.

| Partner | Artifact | Extra setup |
|---|---|---|
| Google Pay | `eu.purse:headless-checkout-googlepay` | none |
| PayPal | `eu.purse:headless-checkout-paypal` | none |
| Klarna | `eu.purse:headless-checkout-klarna` | Klarna's Maven repository and a deep link on your checkout Activity |
| Purse 3DS (cards) | `eu.purse:securefields-android-3ds` | Netcetera's repository, and client sessions created with `device_channel: APP` |

Pin the same version as the SDK: the artifacts release together.

## Google Pay

```kotlin
implementation("eu.purse:headless-checkout-googlepay:<version>")
```

Brings Play Services Wallet. The `com.google.android.gms.wallet.api.enabled` manifest `meta-data`
ships in the artifact's manifest; the 3-D Secure return after an approved sheet uses the SDK's own
Activity. Nothing to declare. Details: [plugins/google-pay.md](../plugins/google-pay.md).

## PayPal

```kotlin
implementation("eu.purse:headless-checkout-paypal:<version>")
```

Brings the PayPal Android SDK. The approval opens the PayPal app or a Custom Tab and returns through
an Activity the artifact declares, on the scheme `${applicationId}.paypal`. Nothing to declare.
Details: [plugins/paypal.md](../plugins/paypal.md).

## Klarna

```kotlin
implementation("eu.purse:headless-checkout-klarna:<version>")
```

Brings the Klarna Mobile SDK, which is not on Maven Central. Declare Klarna's repository next to
`mavenCentral()`:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://x.klarnacdn.net/mobile-sdk/")
    }
}
```

Klarna's widget can open a banking or identity app and must return to the **same Activity instance**
that hosts it. Declare the deep link on your checkout Activity, with `singleTask` so no second
instance is created:

```xml
<activity android:name=".CheckoutActivity" android:launchMode="singleTask" android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="${applicationId}.klarna" android:host="return" />
    </intent-filter>
</activity>
```

`rememberPaymentElement` passes `"{packageName}.klarna://return"` to Klarna by default, which matches
this filter; its `klarnaReturnUrl` parameter overrides it. Details: [plugins/klarna.md](../plugins/klarna.md).

## Purse 3DS

When Purse authenticates your cards itself (Purse 3DS enabled on the entity: the session's
`three_ds_settings.vendor` is `NETCETERA`), the card form runs the Netcetera 3DS Mobile SDK through
Secure Fields. Without the two steps below, a card payment on such a session fails at submit.

1. **Create the client session with `"device_channel": "APP"`** (at the root of
   `POST /v2/client-sessions`). Its `widget.data` then carries `app_sdk_configuration`, the 3DS SDK's
   API key, which the SDK hands to Secure Fields. Pass `widget.data` to the app as usual; do not
   store or log it, since it now holds that key. `APP` is refused with `integration_mode: HOSTED_PAGE`
   or `challenge_rendering: REDIRECT`.
2. **Add the 3DS artifact** next to the SDK, at the Secure Fields version the SDK depends on, and
   declare Netcetera's repository: they publish the AAR themselves, not at the coordinates its POM
   declares.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                ivy("https://nexus.extranet.netcetera.biz/nexus/repository/public-repository-maven/com/netcetera/nca-341-2/3ds-sdk/android") {
                    patternLayout { artifact("[module]/[revision]/[module]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.netcetera.threeds", "3ds-sdk") }
        }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("eu.purse:securefields-android-3ds:<securefields version>")
}
```

The challenge screens are Netcetera's (AppCompat views); the artifact brings what they need and its R8
rules. Behaviour, outcomes and errors: [card plugin, specificity 13](../plugins/card-purse-vault.md#purse-3ds).

## A method the session offers but you did not add

The session decides which methods are listed, not your dependencies. If it offers Google Pay,
PayPal or Klarna and the artifact is missing, the SDK logs a warning at `init` naming the
dependency, the method's payment element has no UI, and `submit()` reports the same message as a
`PaymentOutcome.Failed(NoPluginRegistered)`. Building that element disables the method with
`PARTNER_UI_FATAL_ERROR` for the rest of the session, as web does:

```
no plugin registered for klarna/installments — add the `eu.purse:headless-checkout-klarna` dependency to offer this method
```

Add the artifact, or hide the method in this build:

```kotlin
PurseHeadlessCheckout.init(widgetData, disabledMethods = setOf(MethodKey(Partner.Klarna, Method.Installments)))
```
