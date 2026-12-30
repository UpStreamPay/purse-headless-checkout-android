plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Loads KEY=VALUE pairs from a gitignored .env file at the repo root (see .env.example).
// A real environment variable always wins over the .env file, so CI (which sets real env vars)
// is unaffected — this is purely a local-dev convenience for the demo app. Mirrors
// vault-android's app/build.gradle.kts.
val dotEnv: Map<String, String> = rootProject.file(".env")
    .takeIf { it.exists() }
    ?.readLines()
    ?.mapNotNull { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@mapNotNull null
        val separatorIndex = trimmed.indexOf('=')
        if (separatorIndex <= 0) return@mapNotNull null
        trimmed.substring(0, separatorIndex).trim() to trimmed.substring(separatorIndex + 1).trim()
    }
    ?.toMap()
    ?: emptyMap()

fun envOrDotEnv(key: String): String =
    (System.getenv(key) ?: dotEnv[key] ?: "").replace("\"", "\\\"")

android {
    namespace = "eu.purse.checkout.demo"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "eu.purse.checkout.demo"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // usp-widget "alfred" dev server the demo mints orchestration sessions against — set via
        // env var or a gitignored .env file at the repo root (see .env.example). Empty when unset;
        // MainActivity falls back to the emulator default (10.0.2.2:9001).
        buildConfigField("String", "ALFRED_BASE_URL", "\"${envOrDotEnv("ALFRED_BASE_URL")}\"")
    }

    buildTypes {
        release {
            // The consumer path every merchant's release build takes: R8 shrinking + obfuscation
            // against the SDK's consumer rules. CI builds this variant and the sandbox payment is
            // rehearsed on it (SDK-12219 AC 5). Signed with the debug key so it installs anywhere;
            // the demo is never distributed.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    implementation(project(":headless-checkout"))
    // The demo offers every method, so it takes every optional partner artifact. A card-only
    // merchant takes none of these three.
    implementation(project(":partner-googlepay"))
    implementation(project(":partner-klarna"))
    implementation(project(":partner-paypal"))
    // Purse 3DS (Netcetera) for the card form on a NETCETERA session. Optional for a merchant: without it
    // Secure Fields fails a Purse 3DS submit with THREEDS_PROVIDER_UNAVAILABLE.
    implementation(libs.securefields.android.threeds)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    // Material Components is still needed for the XML app theme (Theme.Material3.DayNight) the
    // Activity window and the partner SDKs' own inflated Views (Klarna, SecureFields) render against
    // — the demo's own UI is entirely Compose.
    implementation(libs.material)
    // lifecycleScope + coroutines to observe the SDK's StateFlow surface off the main thread.
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.activity.compose)
    // Payment-method logos: the SDK hands back CDN SVG badge URLs (`checkout.iconUrl`), Coil draws them.
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
