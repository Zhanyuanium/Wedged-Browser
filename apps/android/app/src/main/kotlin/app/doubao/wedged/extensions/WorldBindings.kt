package app.doubao.wedged.extensions

import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.webkit.JavaScriptExecutionWorld
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.*

/** WebViewHost adapter. Construct only after assigning the profile, once for each new lease. */
@MainThread
class WorldBindings(private val view: WebView, private val current: () -> Boolean) {
    init {
        check(current())
        for (feature in listOf(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD, WebViewFeature.COOKIE_INTERCEPT)) {
            check(WebViewFeature.isFeatureSupported(feature)) { "Update Android System WebView for $feature" }
        }
        WebSettingsCompat.setCookiesIncludedInShouldInterceptRequest(view.settings, true)
    }

    fun registerScript(script: DocumentScript): AutoCloseable {
        check(current())
        val world = WebViewCompat.getExecutionWorld(view, script.isolatedWorld ?: JavaScriptExecutionWorld.PAGE_WORLD_NAME)
        val source = if (script.mainFrameOnly) "if (window === window.top) {\n${script.source}\n}" else script.source
        val handler = WebViewCompat.addJavaScriptOnEvent(view, source,
            WebViewCompat.INJECTION_EVENT_DOCUMENT_START, script.originRules, world)
        return AutoCloseable { handler.remove() }
    }

    fun registerBridge(
        world: String, name: String, originRules: Set<String>,
        receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
    ): AutoCloseable {
        require(world.isNotBlank() && world != JavaScriptExecutionWorld.PAGE_WORLD_NAME)
        check(current())
        val execution = WebViewCompat.getExecutionWorld(view, world)
        var live = true
        WebViewCompat.addWebMessageListener(view, name, originRules, execution) { source, msg, origin, main, proxy ->
            if (source === view && current() && live && msg.type == androidx.webkit.WebMessageCompat.TYPE_STRING) {
                msg.data?.let { text ->
                    receive(ScriptMessage(origin, main, text)) { if (live && current()) proxy.postMessage(it) }
                }
            }
        }
        return AutoCloseable {
            live = false
            WebViewCompat.removeWebMessageListener(view, execution, name)
        }
    }
}
