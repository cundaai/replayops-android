package ai.replayops.demo

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.util.Log

/**
 * Answers "what does the browser SDK actually get inside an Android WebView?"
 * with defaults, not documentation — the counterpart of the iOS probe behind
 * the WebView section of docs/sdk-install.md.
 *
 * Deliberately only enables JavaScript (without it nothing runs at all) and
 * leaves everything else at its default, which is the situation a customer's
 * app is in before they read our docs.
 */
class WebViewProbeActivity : Activity() {
  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val web = WebView(this)
    web.settings.javaScriptEnabled = true
    web.addJavascriptInterface(object {
      @JavascriptInterface fun report(json: String) = Log.d("ReplayOpsProbe", json)
    }, "probe")

    val html = """
      <!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
      <body><pre id=out>running…</pre>
      <script src="https://replayops.ai/sdk/v1/replayops.min.js"></script>
      <script>
      function run() {
        var r = {};
        try { localStorage.setItem('k','1'); r.localStorage = localStorage.getItem('k') === '1'; }
        catch (e) { r.localStorage = 'THROWS: ' + e.name; }
        r.fetchKeepalive = (function(){ try { return 'keepalive' in new Request('/', {}); } catch(e){ return 'unknown'; } })();
        r.sendBeacon = typeof navigator.sendBeacon === 'function';
        r.webSocket = typeof WebSocket === 'function';
        r.getDisplayMedia = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
        r.performanceObserver = typeof PerformanceObserver === 'function';
        r.mutationObserver = typeof MutationObserver === 'function';
        r.getRandomValues = !!(window.crypto && crypto.getRandomValues);
        r.secureContext = window.isSecureContext;
        r.sdkLoaded = typeof window.ReplayOps === 'object';
        var popup = null; try { popup = window.open('about:blank','_blank'); } catch(e) {}
        r.windowOpen = !!popup; if (popup) popup.close();
        document.getElementById('out').textContent = JSON.stringify(r, null, 1);
        probe.report(JSON.stringify(r));
      }
      window.addEventListener('load', function(){ setTimeout(run, 1500); });
      </script></body>
    """.trimIndent()
    web.loadDataWithBaseURL("https://harness.replayops.local/", html, "text/html", "utf-8", null)
    setContentView(web)
  }
}
