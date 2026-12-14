// Web: packages/partner-ui/src/libs/nca-3ds (`createIFrameAndInit3DSChallengeRequest`, `postToFrame`)
//      + libs/3ds-in-document `waitForFrameMessage`
// Same: the challenge form posted into an iframe; only that frame's own messages count.
// Differs: the frame fills the screen instead of a dialog sized by `challengeWindowSize`; the
//          messages are judged in Kotlin ([ThreeDSChallenge.FrameEnd]).
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

/** The page [ThreeDSChallengeActivity] runs a [ThreeDSChallenge.Frame] in. */
internal object FrameChallengePage {

    /**
     * A full-screen iframe, the challenge form posted into it, and every message that frame posts
     * forwarded to [HiddenFrameHost.BRIDGE] as `{"type":"message","origin":…,"data":…}`. Values enter
     * through [HiddenFrameHost.jsString].
     */
    fun page(challenge: ThreeDSChallenge.Frame): String = """
        <!DOCTYPE html>
        <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>html, body { margin: 0; height: 100%; } iframe { display: block; border: 0; width: 100%; height: 100%; }</style>
        </head><body>
        <iframe name="purse3dsChallenge" id="purse3dsChallenge"></iframe>
        <script>
        (function () {
          var target = ${HiddenFrameHost.jsString(challenge.url)};
          var fields = JSON.parse(${HiddenFrameHost.jsString(challenge.fields.toString())});
          var frame = document.getElementById('purse3dsChallenge');
          window.addEventListener('message', function (e) {
            if (e.source !== frame.contentWindow) return;
            var data = typeof e.data === 'string' ? e.data : JSON.stringify(e.data);
            ${HiddenFrameHost.BRIDGE}.postMessage(JSON.stringify({ type: 'message', origin: String(e.origin), data: data }));
          });
          var form = document.createElement('form');
          form.method = 'post';
          form.action = target;
          form.target = frame.name;
          Object.keys(fields).forEach(function (key) {
            var input = document.createElement('input');
            input.type = 'hidden';
            input.name = key;
            var value = fields[key];
            input.value = typeof value === 'string' ? value : JSON.stringify(value);
            form.appendChild(input);
          });
          document.body.appendChild(form);
          form.submit();
        })();
        </script>
        </body></html>
    """.trimIndent()
}
