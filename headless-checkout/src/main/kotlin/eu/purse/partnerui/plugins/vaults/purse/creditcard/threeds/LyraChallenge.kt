// Web: packages/partner-ui/src/plugins/generics/lyra/external3DS.ts + constants.ts
// Same: `plugin_result.logs.{publicKey, authenticationUrl}` of the card item; no `authenticationUrl`,
//       no step; the brand's `kr-authenticate` script; `authenticate(operationUrl, callback)`.
// Differs: only the library mode — web's delegated expert loop serves `delegate3DSChallenge`, a
//          popup that has no app equivalent. A script error does not reach Kotlin as a log, it ends
//          the step with ERROR and the shopper goes on to the redirection, as web does on any error.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.core.payload.ValidationResult

/** The Lyra family's 3-D Secure step after `/validate` (lyra, payzen, sogecommerce, systempay, scellius). */
internal object LyraChallenge {

    /** Web's `LyraEndpoints`: each brand's static host, where its `kr-authenticate` script lives. */
    val endpoints: Map<String, String> = mapOf(
        "lyra" to "https://static.lyra.com",
        "payzen" to "https://static.payzen.eu",
        "sogecommerce" to "https://static-sogecommerce.societegenerale.eu",
        "systempay" to "https://static.systempay.fr",
        "scellius" to "https://static.scelliuspaiement.labanquepostale.fr",
    )

    /** The script web's `getLyra3DSSource` loads, for every environment. */
    fun scriptUrl(partner: String): String? =
        endpoints[partner]?.let { "$it/static/js/authenticate-client/V1.0/kr-authenticate.umd.js" }

    /** [Challenge] for [partner]: the step when the card item's logs carry an `authenticationUrl`, else none. */
    fun challengeFor(partner: String) = Challenge { result: ValidationResult, method: String, nextUrl: String, _, _ ->
        val logs = result.pluginLogs(partner, method)
        val operationUrl = logs?.optString("authenticationUrl").orEmpty()
        val script = scriptUrl(partner)
        if (operationUrl.isEmpty() || script == null) {
            null
        } else {
            AfterValidate.Show(
                ThreeDSChallenge.Lyra(
                    scriptUrl = script,
                    publicKey = logs?.optString("publicKey").orEmpty(),
                    operationUrl = operationUrl,
                    nextUrl = nextUrl,
                ),
            )
        }
    }

    /**
     * The page [ThreeDSChallengeActivity] runs the step in: the script (from [endpoints] only, never
     * from the API, so it is written into the attribute as is), then `authenticate`, reporting to
     * [HiddenFrameHost.BRIDGE] — `done` from the library's callback, `error` on a script that did
     * not load or threw.
     */
    fun page(challenge: ThreeDSChallenge.Lyra): String = """
        <!DOCTYPE html>
        <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head>
        <body style="margin:0">
        <script>
        function purseReport(type, detail) {
          ${HiddenFrameHost.BRIDGE}.postMessage(JSON.stringify({ type: type, detail: String(detail || '') }));
        }
        </script>
        <script src="${challenge.scriptUrl}" onerror="purseReport('error', 'script')"></script>
        <script>
        (function () {
          // A script that failed to load has already reported through its onerror.
          if (typeof window.KrAuthenticate !== 'function') { purseReport('error', 'no KrAuthenticate'); return; }
          try {
            var kr = new window.KrAuthenticate(${HiddenFrameHost.jsString(challenge.publicKey)});
            kr.authenticate(${HiddenFrameHost.jsString(challenge.operationUrl)}, function () { purseReport('done'); });
          } catch (e) {
            purseReport('error', e && e.message);
          }
        })();
        </script>
        </body></html>
    """.trimIndent()
}
