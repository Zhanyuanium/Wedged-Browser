package app.doubao.wedged.webview

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionWorld
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import app.doubao.wedged.core.CosmeticFilterResult
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.ScriptMessage
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonPrimitive

/** Registrations belong to a single generation. A late close cannot remove a replacement. */
internal class DocumentBindings(
    private val view: WebView,
    private val supported: Boolean,
    private val valid: () -> Boolean,
) {
    private val registrations = mutableSetOf<Registration>()
    private val main = Handler(Looper.getMainLooper())
    private val names = mutableSetOf<Pair<String, String>>()
    private val playing = mutableSetOf<String>()

    private class Registration(var remove: (() -> Unit)?) : AutoCloseable {
        val active = AtomicBoolean(true)
        override fun close() {
            active.set(false)
            if (!Looper.getMainLooper().isCurrentThread) {
                Handler(Looper.getMainLooper()).post { close() }
                return
            }
            val revoke = remove
            remove = null
            revoke?.invoke()
        }
    }

    private fun register(remove: () -> Unit): Registration {
        val registration = Registration(null)
        registration.remove = {
            registrations.remove(registration)
            remove()
        }
        registrations.add(registration)
        return registration
    }

    fun track(handle: AutoCloseable): AutoCloseable = register { handle.close() }

    fun revoke(dead: Boolean) {
        for (registration in registrations.toList()) {
            if (dead) registration.remove = null
            try {
                registration.close()
            } catch (error: RuntimeException) {
                Log.w("Wedged", "Registration removal failed (${error.javaClass.simpleName})")
            }
        }
        registrations.clear()
    }

    fun script(script: DocumentScript, internal: Boolean = false): AutoCloseable {
        check(supported) { "Update Android System WebView for isolated scripts" }
        require(script.originRules.isNotEmpty())
        val name = script.isolatedWorld?.let {
            require(it.isNotBlank())
            if (internal) it else "extension.$it"
        } ?: JavaScriptExecutionWorld.PAGE_WORLD_NAME
        val world = WebViewCompat.getExecutionWorld(view, name)
        val source = if (script.mainFrameOnly) "if (self === top) {\n${script.source}\n}" else script.source
        val handle = WebViewCompat.addJavaScriptOnEvent(
            view, source, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, script.originRules, world,
        )
        return track { handle.remove() }
    }

    fun bridge(
        world: String,
        name: String,
        rules: Set<String>,
        internal: Boolean = false,
        receive: (ScriptMessage, (String) -> Unit) -> Unit,
    ): AutoCloseable {
        check(supported) { "Update Android System WebView for isolated bridges" }
        require(world.isNotBlank() && name.isNotBlank() && rules.isNotEmpty())
        val key = (if (internal) world else "extension.$world") to name
        val execution = WebViewCompat.getExecutionWorld(view, key.first)
        check(names.add(key)) { "Duplicate bridge in this world" }
        val registration = register {
            names.remove(key)
            WebViewCompat.removeWebMessageListener(view, execution, name)
        }
        try {
            // WebKit validates allowed origins and binds the proxy to the sending frame/world.
            WebViewCompat.addWebMessageListener(view, name, rules, execution) { sender, message, origin, top, proxy ->
                if (sender === view && valid() && registration.active.get() &&
                    message.type == WebMessageCompat.TYPE_STRING &&
                    (origin.scheme == "https" || origin.scheme == "http") && origin.host != null
                ) {
                    val body = message.data ?: return@addWebMessageListener
                    receive(ScriptMessage(origin, top, body, proxy)) { reply ->
                        main.post {
                            if (valid() && registration.active.get()) proxy.postMessage(reply)
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            names.remove(key)
            registrations.remove(registration)
            registration.remove = null
            throw failure
        }
        return registration
    }

    fun resetMedia() = playing.clear()

    /** WebView has no native per-tab audible callback. Track live media in isolated frames. */
    fun observeMedia(update: (Boolean) -> Unit) {
        if (!supported) return
        bridge("wedged.media", "wedgedAudio", setOf("*"), internal = true) { message, _ ->
            val frame = message.body.drop(1)
            if (message.body.startsWith("+")) playing.add(frame) else playing.remove(frame)
            update(playing.isNotEmpty())
        }
        script(DocumentScript(setOf("*"), MEDIA_SCRIPT, "wedged.media", false), internal = true)
    }
}

private const val MEDIA_SCRIPT = """
(() => {
  const id = Math.random().toString(36);
  const media = new Set();
  const report = () => wedgedAudio.postMessage((media.size ? '+' : '-') + id);
  const changed = e => {
    const el = e.target;
    if (!(el instanceof HTMLMediaElement)) return;
    if (!el.paused && !el.ended && !el.muted && el.volume > 0) media.add(el);
    else media.delete(el);
    report();
  };
  for (const event of ['playing','pause','ended','volumechange','emptied'])
    document.addEventListener(event, changed, true);
  addEventListener('pagehide', () => wedgedAudio.postMessage('-' + id));
  addEventListener('pageshow', report);
})();
"""

internal fun CosmeticFilterResult.source(): String {
    // The current Rust serializer appends its own style installer to injectedScript.
    if (hideSelectors.isEmpty() || injectedScript.contains("style.textContent = ")) return injectedScript
    val css = JsonPrimitive(hideSelectors.joinToString("\n") { "$it{display:none!important}" })
    return """
        (() => {
          const install = () => {
            const style = document.createElement("style");
            style.textContent = $css;
            (document.head || document.documentElement).appendChild(style);
          };
          if (document.documentElement) install();
          else document.addEventListener('readystatechange', install, {once:true});
        })();
        $injectedScript
    """.trimIndent()
}
