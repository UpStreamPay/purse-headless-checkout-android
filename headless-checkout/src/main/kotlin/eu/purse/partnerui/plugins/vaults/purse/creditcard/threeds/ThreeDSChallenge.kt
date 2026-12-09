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
        const val KIND_LYRA = "lyra"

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
                else -> null
            }
        }
    }
}
