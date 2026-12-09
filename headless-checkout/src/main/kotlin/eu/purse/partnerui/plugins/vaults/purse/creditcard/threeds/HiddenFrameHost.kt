// Web: packages/partner-ui/src/libs/3ds-fingerprinting/iframe-fingerprinting.ts (the DOM half)
// Same: a hidden iframe, a POST form targeting it with one hidden input per field, a `message`
//       listener, and web's two navigation signals (the blank window's `pagehide`, a `load` off
//       `about:blank`).
// Differs: the page reports to Kotlin instead of resolving a promise; the origin check runs there.
package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import org.json.JSONObject

/**
 * The page [WebViewThreeDSRunner] loads to run a [HiddenFrameRequest]. It forwards every frame
 * event to [BRIDGE] as JSON text — `{"type":"message","origin":…,"data":…}` or
 * `{"type":"navigated"}` — and judges nothing itself.
 */
internal object HiddenFrameHost {

    /** The JS object name the WebView's message listener injects. */
    const val BRIDGE = "purseThreeDS"

    /**
     * The host page for [request]. Every value enters the script through [jsString]: neither the URL
     * nor a field can close the string, the script, or open markup the HTML parser would act on.
     */
    fun page(request: HiddenFrameRequest): String = """
        <!DOCTYPE html>
        <html><head><meta charset="utf-8"></head><body>
        <iframe name="purse3dsMethod" id="purse3dsMethod" style="display:none;width:0;height:0;border:0"></iframe>
        <script>
        (function () {
          var target = ${jsString(request.url)};
          var fields = JSON.parse(${jsString(request.fields.toString())});
          var listenForNavigation = ${request.listenForNavigation};
          var onlyFromFrame = ${request.onlyFromFrame};
          function send(event) { $BRIDGE.postMessage(JSON.stringify(event)); }
          window.addEventListener('message', function (e) {
            if (onlyFromFrame && e.source !== document.getElementById('purse3dsMethod').contentWindow) return;
            var data = typeof e.data === 'string' ? e.data : JSON.stringify(e.data);
            send({ type: 'message', origin: String(e.origin), data: data });
          });
          var frame = document.getElementById('purse3dsMethod');
          if (listenForNavigation) {
            var blank = frame.contentWindow;
            blank.addEventListener('pagehide', function () { send({ type: 'navigated' }); });
            frame.addEventListener('load', function () {
              try { if (frame.contentWindow.location.href === 'about:blank') return; } catch (err) { /* cross-origin: it navigated */ }
              send({ type: 'navigated' });
            });
          }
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

    /**
     * A JavaScript string literal for [value]: [JSONObject.quote]'s escaping, plus `<`, `>` and `&` as
     * unicode escapes — inside a `<script>`, `<!--` or `<script` in a string still drives the HTML
     * tokenizer, an escape does not.
     */
    internal fun jsString(value: String): String =
        JSONObject.quote(value).replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
}
