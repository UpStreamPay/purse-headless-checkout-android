// Web: none — the browser page is the frame's host there.
// Same: see ThreeDSRunner.
// Differs: an off-screen WebView per collection, destroyed when it ends; messages cross through a
//          WebMessageListener that only the host page (not the PSP frame) can reach.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The Android [ThreeDSRunner]: each collection gets its own WebView, never attached to a window
 * (the 3DS Method and Cardinal device-data pages run and post their message all the same), loaded
 * with [HiddenFrameHost]'s page under [FrameOrigins.HOST_ORIGIN] and destroyed once the collection
 * ends, however it ends.
 *
 * The page talks to Kotlin through [WebViewCompat.addWebMessageListener], allowed for the host
 * origin only: a PSP page inside the frame cannot reach it, and cannot fake the `origin` the host
 * page reports, since the browser sets `MessageEvent.origin`.
 */
internal class WebViewThreeDSRunner(private val context: Context) : ThreeDSRunner {

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun collectInHiddenFrame(
        request: HiddenFrameRequest,
        accept: (FrameMessage) -> String?,
    ): HiddenFrameOutcome = withContext(Dispatchers.Main) {
        if (!FrameOrigins.isPostable(request.url)) {
            return@withContext HiddenFrameOutcome.Unavailable("refused 3-D Secure collection url")
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            return@withContext HiddenFrameOutcome.Unavailable("WebView without web message listeners")
        }
        val webView = try {
            WebView(context)
        } catch (e: Exception) {
            // No WebView provider (being updated, disabled): web would have a frame; here, continue without.
            return@withContext HiddenFrameOutcome.Unavailable("no WebView: ${e.message}")
        }
        val outcome = CompletableDeferred<HiddenFrameOutcome>()
        try {
            webView.settings.apply {
                // The 3DS Method / device-data pages are script; nothing needs files, providers,
                // popups or cleartext — the redirect WebView's hardening.
                javaScriptEnabled = true
                domStorageEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            webView.webViewClient = HostOnlyClient
            val listener = WebViewCompat.WebMessageListener { _, message, _, isMainFrame, _ ->
                if (isMainFrame) onHostEvent(message.data, request, accept)?.let(outcome::complete)
            }
            WebViewCompat.addWebMessageListener(webView, HiddenFrameHost.BRIDGE, setOf(FrameOrigins.HOST_ORIGIN), listener)
            webView.loadDataWithBaseURL(
                "${FrameOrigins.HOST_ORIGIN}/purse-3ds/",
                HiddenFrameHost.page(request),
                "text/html",
                "utf-8",
                null,
            )
            withTimeoutOrNull(request.timeoutMs) { outcome.await() } ?: HiddenFrameOutcome.TimedOut
        } finally {
            webView.stopLoading()
            webView.destroy()
        }
    }.also { Log.d(TAG, "hidden frame ${request.url} ended: $it") }

    /**
     * One event from the host page, as the outcome it ends the collection with — or `null` to keep
     * waiting: a message from a disallowed origin or one the PSP's extractor rejects, a navigation
     * the request does not listen for, anything unreadable.
     */
    private fun onHostEvent(data: String?, request: HiddenFrameRequest, accept: (FrameMessage) -> String?): HiddenFrameOutcome? {
        val event = runCatching { JSONObject(data.orEmpty()) }.getOrNull() ?: return null
        return when (event.optString("type")) {
            "message" -> {
                val message = FrameMessage(event.optString("origin"), event.optString("data"))
                if (!request.onlyFromFrame && !FrameOrigins.isAllowed(message.origin, request.url)) return null
                runCatching { accept(message) }.getOrNull()?.let { HiddenFrameOutcome.Accepted(it) }
            }
            "navigated" -> HiddenFrameOutcome.Navigated.takeIf { request.listenForNavigation }
            else -> null
        }
    }

    /**
     * Keeps the host page in place and answers its own origin locally: the host has no server (a
     * favicon request would go to DNS), and the page itself never navigates — only its frame does.
     */
    private object HostOnlyClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            if ("${url.scheme}://${url.host}" != FrameOrigins.HOST_ORIGIN) return null
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    private companion object {
        const val TAG = "PurseThreeDS"
    }
}
