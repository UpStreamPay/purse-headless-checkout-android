// Web: packages/partner-ui/src/libs/3ds-fingerprinting/iframe-fingerprinting.ts
// Same: POST the PSP's 3DS Method / device-data collection fields into a hidden frame; the first
//       message from an allowed origin that the PSP's extractor accepts ends the wait, else the
//       frame navigating away (when asked) or a 10 s timeout.
// Differs: the frame lives in a WebView the SDK creates and never shows ([WebViewThreeDSRunner]);
//          its messages reach Kotlin, where the origin check and the PSP's extractor run.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import java.net.URI
import org.json.JSONObject

/**
 * Runs the browser half of a PSP's 3-D Secure step for the card plugin — the parts that only exist
 * as an HTML form posted into a frame and answered with `postMessage`. The protocol half (which
 * fields, which message, which timeout) stays in the PSP's [External3DS], so it is testable without
 * a WebView.
 */
internal interface ThreeDSRunner {

    /**
     * Post [request]'s fields into a hidden frame and wait for the first message [accept] maps to a
     * value. [accept] only sees messages from [FrameOrigins.isAllowed] origins — or, with
     * [HiddenFrameRequest.onlyFromFrame], only the frame's own.
     */
    suspend fun collectInHiddenFrame(request: HiddenFrameRequest, accept: (FrameMessage) -> String?): HiddenFrameOutcome
}

/** A device-data collection: POST [fields] to [url] in a hidden frame. */
internal data class HiddenFrameRequest(
    val url: String,
    val fields: JSONObject,
    /** Web's `listenForNavigation`: the frame leaving its blank page ends the wait too (centralpay). */
    val listenForNavigation: Boolean = false,
    /**
     * Web's `waitForFrameMessage` instead of the fingerprint's origin check: only messages the frame
     * itself posts count, from whatever origin it navigated to (axepta's notification page).
     */
    val onlyFromFrame: Boolean = false,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        /** Web's fingerprint timeout. */
        const val DEFAULT_TIMEOUT_MS = 10_000L
    }
}

/** A `message` event the hidden frame's host page received: its sender's [origin] and its [data], a string or JSON text. */
internal data class FrameMessage(val origin: String, val data: String)

/** How a hidden-frame collection ended. Every outcome lets the payment go on: web continues on all of them. */
internal sealed interface HiddenFrameOutcome {
    /** A message the PSP's extractor accepted, and the [value] it extracted. */
    data class Accepted(val value: String) : HiddenFrameOutcome

    /** The frame navigated away from its blank page before any accepted message (only with `listenForNavigation`). */
    data object Navigated : HiddenFrameOutcome

    /** Nothing ended the wait within the request's timeout. */
    data object TimedOut : HiddenFrameOutcome

    /** No hidden frame could run here (no WebView, or one without web message listeners). */
    data class Unavailable(val reason: String) : HiddenFrameOutcome

    /** What a log may say: the outcome, never an accepted value (a 3DS Method notification, a Cardinal `SessionId`). */
    val logLabel: String
        get() = when (this) {
            is Accepted -> "Accepted"
            Navigated, TimedOut, is Unavailable -> toString()
        }
}

/** Web's origin check on the fingerprint frame's messages (`iframe-fingerprinting.ts`). */
internal object FrameOrigins {

    /** The origin of the page [WebViewThreeDSRunner] hosts the frame in — web's `document.location.origin`. */
    const val HOST_ORIGIN = "https://appassets.androidplatform.net"

    /** The Payment API hosts whose 3DS Method notification page posts the result back. */
    private val PURSE_API_HOSTS = setOf(
        "api.purse-dev.com",
        "api.purse-test.com",
        "api.purse-sandbox.com",
        "api.purse-live.com",
    )

    /** The host page's own origin, [targetUrl]'s origin, or a Payment API host — nothing else. */
    fun isAllowed(origin: String, targetUrl: String): Boolean {
        if (origin == HOST_ORIGIN || origin == originOf(targetUrl)) return true
        val host = runCatching { URI(origin).host }.getOrNull() ?: return false
        return host in PURSE_API_HOSTS
    }

    /**
     * Whether a 3DS page may post to [url]: https only, as the redirect WebView loads — never
     * `javascript:` or a scheme an ACS has no business with (web's `isValidUrl`).
     */
    fun isPostable(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()
    }

    private fun originOf(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: return null
        val host = uri.host ?: return null
        if (uri.port == -1) "$scheme://$host" else "$scheme://$host:${uri.port}"
    }.getOrNull()
}
