package app.doubao.wedged.webview

import android.webkit.WebView
import app.doubao.wedged.core.DocumentScript

/** The document survives tab detachment. Only the current subscription may update the window. */
internal class PageBackground(private val evaluate: (String, (String?) -> Unit) -> Unit) {
    private var listener: ((Int?) -> Unit)? = null
    private var ready = false
    private var document: String? = null
    private var requested = 0L
    private var applied = 0L

    fun install(view: WebView) {
        // Register once for the lifetime of this pooled view, independently of tab leases.
        val bindings = DocumentBindings(view, supported = true) { listener != null }
        val world = "wedged.background"
        bindings.bridge(world, "wedgedBackground", setOf("*"), internal = true) { message, _ ->
            if (message.mainFrame) changed(message.body)
        }
        bindings.script(DocumentScript(setOf("*"), OBSERVE, world, mainFrameOnly = true), internal = true)
    }

    fun observe(onChange: (Int?) -> Unit): AutoCloseable {
        applied = requested
        listener = onChange
        refresh()
        return AutoCloseable { if (listener === onChange) detach() }
    }

    fun detach() {
        applied = requested
        listener = null
    }

    fun loading() {
        ready = false
        document = null
        applied = requested
        listener?.invoke(null)
    }

    fun committed() {
        ready = true
        refresh()
    }

    // Only a native read establishes the current document. Push changes directly
    // from the isolated world so a busy renderer needn't service another round trip.
    fun changed(message: String) {
        if (document != message.substringBefore(':')) return
        applied = requested
        listener?.invoke(backgroundArgb(message))
    }

    private fun refresh() {
        val update = listener ?: return
        if (!ready) return
        val request = ++requested
        evaluate(READ_BACKGROUND) { raw ->
            // Style changes can arrive faster than WebView replies. Advance in order
            // without waiting for the last mutation in a Dark Reader update.
            if (request > applied) {
                applied = request
                val message = raw?.trim('"')
                document = message?.substringBefore(':')
                update(backgroundArgb(message))
            }
        }
    }
}

private fun backgroundArgb(message: String?): Int? =
    message?.substringAfter(':', "")?.toIntOrNull()?.takeIf { it in 0..0xffffff }?.or(0xff000000.toInt())

// An opaque root paints the canvas. With a transparent root the body can supply it.
// Chromium serializes opaque sRGB as rgb(), and translucent colors as rgba().
private const val READ_BACKGROUND = """
performance.timeOrigin + ':' + (() => {
  if (document.readyState !== 'complete') return null;
  for (const node of [document.documentElement, document.body]) {
    if (!node) continue;
    const match = /^rgb\((\d+),\s*(\d+),\s*(\d+)\)$/.exec(getComputedStyle(node).backgroundColor);
    if (match) return (+match[1] << 16) | (+match[2] << 8) | +match[3];
  }
  return null;
})()
"""

// Watch theme inputs, never the content subtree or scrolling. Coalesce stylesheet
// batches (including Dark Reader injection/removal) into one notification per frame.
private const val OBSERVE = """
addEventListener('load', () => {
  let pending = false;
  let previous;
  const changed = () => {
    if (pending) return;
    pending = true;
    requestAnimationFrame(() => {
      pending = false;
      const color = $READ_BACKGROUND;
      if (color !== previous) wedgedBackground.postMessage(color);
      previous = color;
    });
  };
  const observer = new MutationObserver(changed);
  for (const node of [document.documentElement, document.body]) {
    if (!node) continue;
    observer.observe(node, {attributes:true});
    for (const event of ['transitionend','transitioncancel','animationend']) {
      node.addEventListener(event, e => { if (e.target === node) changed(); });
    }
  }
  if (document.head) observer.observe(document.head, {
    childList:true, subtree:true, characterData:true, attributes:true,
    attributeFilter:['media','href','disabled']
  });
  document.addEventListener('load', e => {
    if (e.target instanceof HTMLLinkElement && e.target.relList.contains('stylesheet')) changed();
  }, true);
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', changed);
  addEventListener('resize', changed);
  addEventListener('pageshow', changed);
}, {once:true});
"""
