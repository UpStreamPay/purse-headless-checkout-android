// Web: none — the step renders in the merchant's page there (the library's modal, or a dialog).
// Same: the PSP's script and its ACS frames, untouched; its end, its error or the shopper leaving all
//       continue to the redirection.
// Differs: a full-screen WebView of its own, reporting through an origin-scoped message listener.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import org.json.JSONObject

/**
 * Runs a [ThreeDSChallenge] full screen and returns a [ThreeDSChallengeResult] — always with the
 * challenge's next URL: however the step ends, the payment is decided at the redirection, not here.
 * Not exported; started only through [ThreeDSChallengeContract].
 *
 * Survives rotation (the manifest keeps it through configuration changes: a reloaded page would run
 * the authentication a second time). Recreated after process death, the page is gone, and the
 * Activity ends at once as [ThreeDSChallengeResult.Ending.ABANDONED].
 */
internal class ThreeDSChallengeActivity : ComponentActivity() {

    private var webView: WebView? = null
    private var delivered = false
    private lateinit var nextUrl: String
    private var challenge: ThreeDSChallenge? = null
    private val timeouts = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val challenge = ThreeDSChallengeContract.challengeOf(intent)
        if (challenge == null) {
            Log.w(TAG, "no 3-D Secure step in the intent")
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        this.challenge = challenge
        nextUrl = challenge.nextUrl
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = finishWith(ThreeDSChallengeResult.Ending.ABANDONED)
            },
        )
        if (savedInstanceState != null) {
            finishWith(ThreeDSChallengeResult.Ending.ABANDONED)
            return
        }
        if (challenge is ThreeDSChallenge.Frame && !FrameOrigins.isPostable(challenge.url)) {
            Log.w(TAG, "refused 3-D Secure challenge url")
            finishWith(ThreeDSChallengeResult.Ending.ERROR)
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            finishWith(ThreeDSChallengeResult.Ending.ERROR)
            return
        }
        val view = try {
            WebView(this)
        } catch (e: Exception) {
            Log.w(TAG, "no WebView: ${e.message}")
            finishWith(ThreeDSChallengeResult.Ending.ERROR)
            return
        }
        webView = view
        view.settings.apply {
            // The PSP's script and its ACS pages: script and storage, as the redirect WebView allows;
            // no files, providers, popups or cleartext.
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.webViewClient = PageClient
        val listener = WebViewCompat.WebMessageListener { _, message, _, isMainFrame, _ ->
            if (isMainFrame) onPageEvent(message.data)
        }
        WebViewCompat.addWebMessageListener(view, HiddenFrameHost.BRIDGE, setOf(FrameOrigins.HOST_ORIGIN), listener)
        setContentView(insetContainer(view))
        val page = when (challenge) {
            is ThreeDSChallenge.Lyra -> LyraChallenge.page(challenge)
            is ThreeDSChallenge.Frame -> {
                // Web's challenge wait: past it, on to the redirection and let the backend decide.
                if (challenge.timeoutMs > 0) {
                    timeouts.postDelayed({ finishWith(ThreeDSChallengeResult.Ending.ERROR) }, challenge.timeoutMs)
                }
                FrameChallengePage.page(challenge)
            }
        }
        view.loadDataWithBaseURL("${FrameOrigins.HOST_ORIGIN}/purse-3ds/", page, "text/html", "utf-8", null)
    }

    /**
     * [view] inside a frame kept clear of the system bars, the display cutout and the keyboard: apps
     * targeting SDK 35+ are drawn edge to edge, which would put the ACS's submit button under the
     * navigation bar.
     */
    private fun insetContainer(view: WebView): FrameLayout {
        val container = FrameLayout(this)
        container.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        return container
    }

    private fun onPageEvent(data: String?) {
        val event = runCatching { JSONObject(data.orEmpty()) }.getOrNull() ?: return
        when (event.optString("type")) {
            "done" -> finishWith(ThreeDSChallengeResult.Ending.COMPLETED)
            "message" -> {
                val frame = challenge as? ThreeDSChallenge.Frame ?: return
                if (frame.end.ends(FrameMessage(event.optString("origin"), event.optString("data")), frame)) {
                    finishWith(ThreeDSChallengeResult.Ending.COMPLETED)
                }
            }
            "error" -> {
                Log.w(TAG, "the 3-D Secure step could not run: ${event.optString("detail")}")
                finishWith(ThreeDSChallengeResult.Ending.ERROR)
            }
        }
    }

    private fun finishWith(ending: ThreeDSChallengeResult.Ending) {
        if (delivered) return
        delivered = true
        Log.d(TAG, "3-D Secure step ended: $ending")
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(ThreeDSChallengeContract.EXTRA_NEXT_URL, nextUrl)
                .putExtra(ThreeDSChallengeContract.EXTRA_ENDING, ending.name),
        )
        finish()
    }

    override fun onDestroy() {
        timeouts.removeCallbacksAndMessages(null)
        webView?.let {
            it.stopLoading()
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }

    /**
     * Keeps the host page in place — the step lives in it and its frames — and answers its own
     * origin locally, as [WebViewThreeDSRunner] does.
     */
    private object PageClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame) Log.w(TAG, "the 3-D Secure page tried to leave for ${request.url.host}")
            return request.isForMainFrame
        }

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
