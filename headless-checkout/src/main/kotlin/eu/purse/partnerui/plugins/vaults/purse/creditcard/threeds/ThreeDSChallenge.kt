// Web: packages/partner-ui/src/plugins/vaults/types.ts (`get3DSRedirection`) + vaults/purse/creditcard/bridge.ts `postValidate`
// Same: after a SUCCESS `/validate` on a session without Purse 3DS, the PSP's visible 3-D Secure
//       step runs, then the shopper goes to `redirection.url`, where the server settles the payment.
// Differs: the step runs in [ThreeDSChallengeActivity], launched through [ThreeDSChallengeContract];
//          the redirection that follows goes through the usual redirect flow.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import org.json.JSONObject

/**
 * A PSP's 3-D Secure step after `/validate`, and the [nextUrl] the shopper is sent to once it ends —
 * `/validate`'s `redirection.url`, whatever the step's own result (web ignores it too: the server
 * reads the authentication from the PSP).
 */
internal sealed interface ThreeDSChallenge {
    val nextUrl: String

    /**
     * Web's `getLyraExternal3DS` (library mode): Lyra's `kr-authenticate` script from the brand's
     * static host runs `new KrAuthenticate(publicKey).authenticate(operationUrl, callback)` — device
     * data, and the ACS challenge in its own modal when the issuer asks for one.
     */
    data class Lyra(
        val scriptUrl: String,
        val publicKey: String,
        val operationUrl: String,
        override val nextUrl: String,
    ) : ThreeDSChallenge

    /**
     * An ACS challenge web shows in an iframe (axepta's `creq`, Cybersource's StepUp): [fields]
     * posted to [url] in a full-screen frame; the frame's first message [end] recognises ends it, or
     * [timeoutMs]. [returnOrigins]: the Purse CDNs whose return page may end it (Cybersource).
     */
    data class Frame(
        val url: String,
        val fields: JSONObject,
        val end: FrameEnd,
        val timeoutMs: Long,
        override val nextUrl: String,
        val returnOrigins: List<String> = emptyList(),
    ) : ThreeDSChallenge

    /** Which message from its frame ends a [Frame] challenge — web's matcher for that PSP. */
    enum class FrameEnd {
        /** Web's axepta `parseThreeDSMessage`. */
        AXEPTA {
            override fun ends(message: FrameMessage, frame: Frame) = AxeptaChallenge.threeDSResponse(message.data) != null
        },

        /** Web's cybersource `matchChallengeEnd`. */
        CYBERSOURCE {
            override fun ends(message: FrameMessage, frame: Frame) = CybersourceChallenge.ends(message, frame.returnOrigins)
        },
        ;

        abstract fun ends(message: FrameMessage, frame: Frame): Boolean
    }
}

/** How a [ThreeDSChallenge] ended. Each one continues to [nextUrl]: only the server knows whether the shopper authenticated. */
internal data class ThreeDSChallengeResult(val nextUrl: String, val ending: Ending) {
    enum class Ending {
        /** The PSP's script reported the end of its flow. */
        COMPLETED,

        /** The shopper left the page, or the Activity was recreated without its page (process death). */
        ABANDONED,

        /** The step could not run (script not loaded, no WebView bridge, a script error). */
        ERROR,
    }
}

/**
 * Starts [ThreeDSChallengeActivity] on a [ThreeDSChallenge]. `null` when the Activity ended without
 * a result — its caller then still holds the next URL.
 */
internal class ThreeDSChallengeContract : ActivityResultContract<ThreeDSChallenge, ThreeDSChallengeResult?>() {

    override fun createIntent(context: Context, input: ThreeDSChallenge): Intent {
        val intent = Intent(context, ThreeDSChallengeActivity::class.java).putExtra(EXTRA_NEXT_URL, input.nextUrl)
        return when (input) {
            is ThreeDSChallenge.Lyra ->
                intent
                    .putExtra(EXTRA_KIND, KIND_LYRA)
                    .putExtra(EXTRA_SCRIPT_URL, input.scriptUrl)
                    .putExtra(EXTRA_PUBLIC_KEY, input.publicKey)
                    .putExtra(EXTRA_OPERATION_URL, input.operationUrl)
            is ThreeDSChallenge.Frame ->
                intent
                    .putExtra(EXTRA_KIND, KIND_FRAME)
                    .putExtra(EXTRA_FRAME_URL, input.url)
                    .putExtra(EXTRA_FRAME_FIELDS, input.fields.toString())
                    .putExtra(EXTRA_FRAME_END, input.end.name)
                    .putExtra(EXTRA_TIMEOUT_MS, input.timeoutMs)
                    .putExtra(EXTRA_RETURN_ORIGINS, input.returnOrigins.toTypedArray())
        }
    }

    override fun parseResult(resultCode: Int, intent: Intent?): ThreeDSChallengeResult? {
        if (resultCode != Activity.RESULT_OK || intent == null) return null
        val nextUrl = intent.getStringExtra(EXTRA_NEXT_URL) ?: return null
        val ending = intent.getStringExtra(EXTRA_ENDING)
            ?.let { runCatching { ThreeDSChallengeResult.Ending.valueOf(it) }.getOrNull() }
            ?: ThreeDSChallengeResult.Ending.ABANDONED
        return ThreeDSChallengeResult(nextUrl, ending)
    }

    companion object {
        const val EXTRA_KIND = "eu.purse.threeds.KIND"
        const val EXTRA_NEXT_URL = "eu.purse.threeds.NEXT_URL"
        const val EXTRA_SCRIPT_URL = "eu.purse.threeds.SCRIPT_URL"
        const val EXTRA_PUBLIC_KEY = "eu.purse.threeds.PUBLIC_KEY"
        const val EXTRA_OPERATION_URL = "eu.purse.threeds.OPERATION_URL"
        const val EXTRA_ENDING = "eu.purse.threeds.ENDING"
        const val EXTRA_FRAME_URL = "eu.purse.threeds.FRAME_URL"
        const val EXTRA_FRAME_FIELDS = "eu.purse.threeds.FRAME_FIELDS"
        const val EXTRA_FRAME_END = "eu.purse.threeds.FRAME_END"
        const val EXTRA_TIMEOUT_MS = "eu.purse.threeds.TIMEOUT_MS"
        const val EXTRA_RETURN_ORIGINS = "eu.purse.threeds.RETURN_ORIGINS"
        const val KIND_LYRA = "lyra"
        const val KIND_FRAME = "frame"

        /** Read a [ThreeDSChallenge] back from [intent]; `null` when it is not one. */
        fun challengeOf(intent: Intent): ThreeDSChallenge? {
            val nextUrl = intent.getStringExtra(EXTRA_NEXT_URL) ?: return null
            return when (intent.getStringExtra(EXTRA_KIND)) {
                KIND_LYRA -> ThreeDSChallenge.Lyra(
                    scriptUrl = intent.getStringExtra(EXTRA_SCRIPT_URL) ?: return null,
                    publicKey = intent.getStringExtra(EXTRA_PUBLIC_KEY) ?: return null,
                    operationUrl = intent.getStringExtra(EXTRA_OPERATION_URL) ?: return null,
                    nextUrl = nextUrl,
                )
                KIND_FRAME -> ThreeDSChallenge.Frame(
                    url = intent.getStringExtra(EXTRA_FRAME_URL) ?: return null,
                    fields = runCatching { JSONObject(intent.getStringExtra(EXTRA_FRAME_FIELDS).orEmpty()) }.getOrNull() ?: return null,
                    end = ThreeDSChallenge.FrameEnd.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_FRAME_END) }
                        ?: return null,
                    timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, 0L),
                    nextUrl = nextUrl,
                    returnOrigins = intent.getStringArrayExtra(EXTRA_RETURN_ORIGINS)?.toList().orEmpty(),
                )
                else -> null
            }
        }
    }
}
