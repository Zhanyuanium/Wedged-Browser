package app.doubao.wedged.pwa

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.doubao.wedged.MainActivity
import app.doubao.wedged.R
import app.doubao.wedged.WedgedApplication
import app.doubao.wedged.core.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.UUID

class PwaStandaloneActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ID = "app.doubao.wedged.pwa.id"
        private const val WORLD = "wedged.pwa"
        private const val CHANNEL = "pwa-foreground"
    }

    private lateinit var services: PlatformServices
    private val registrations = mutableListOf<AutoCloseable>()
    private var lease: WebViewLease? = null
    private var ask = mutableStateOf(false)
    private var respond: ((String) -> Unit)? = null
    private var allowed = false
    private var record: PwaAppInfo? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        completePermission(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            try {
                val id = requireNotNull(intent.getStringExtra(EXTRA_ID))
                require(intent.data == launchIntent(this@PwaStandaloneActivity, id).data)
                services = (application as WedgedApplication).services()
                val service = checkNotNull(services.pwa as? AndroidPwaService)
                val host = checkNotNull(services.webViewHost)
                val app = service.resolve(id)
                record = app
                val view = checkNotNull(host.acquire(SurfaceOwner(service.profile,
                    "$id-${UUID.randomUUID()}", SurfaceRole.Pwa)))
                lease = view
                val url = app.startUrl.toHttpUrl()
                val origin = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
                    .toString().removeSuffix("/")
                register(host, view, app, origin)
                setContent {
                    host.Viewport(view, Modifier.fillMaxSize()) {}
                    if (ask.value) AlertDialog(
                        onDismissRequest = { completePermission(false) },
                        text = { Text("允许 $origin 在前台发送通知？") },
                        confirmButton = {
                            TextButton(onClick = {
                                ask.value = false
                                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }) { Text("允许") }
                        },
                        dismissButton = {
                            TextButton(onClick = { completePermission(false) }) { Text("拒绝") }
                        },
                    )
                }
                host.load(view, app.startUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finishAndRemoveTask()
            }
        }
    }

    /** Also usable by the host's main-frame navigation policy before network dispatch. */
    fun shouldOverrideNavigation(url: String): Boolean {
        val app = record ?: return true
        if (services.pwa?.inScope(app, url) == true) return false
        if (url.toHttpUrlOrNull() != null && lease?.let { services.webViewHost?.isCurrent(it) } == true) {
            lifecycleScope.launch {
                services.core.openTab(url, null, null, true, false)
                startActivity(Intent(this@PwaStandaloneActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        }
        return true
    }

    private fun register(host: WebViewHost, view: WebViewLease, app: PwaAppInfo, origin: String) {
        registrations += host.registerNavigation(view, ::shouldOverrideNavigation)
        val boundary = app.startUrl.toHttpUrl().resolve(app.scope)!!.encodedPath
        registrations += host.registerBridge(view, WORLD, "WedgedRoute", setOf("*")) { msg, _ ->
            if (msg.mainFrame && host.isCurrent(view) && lease == view) shouldOverrideNavigation(msg.body)
        }
        registrations += host.registerScript(view, DocumentScript(setOf("*"), """
            (() => {
              const path = ${JSONObject.quote(boundary)}, origin = ${JSONObject.quote(origin)};
              const outside = u => u.origin !== origin ||
                !(u.pathname===path || u.pathname.startsWith(path.replace(/\/$/, '')+'/'));
              if(outside(location)) { window.stop(); WedgedRoute.postMessage(location.href); return; }
              document.addEventListener('click', e => {
                const a=e.target.closest?.('a[href]');
                if(a && outside(new URL(a.href,location.href))) {
                  e.preventDefault(); WedgedRoute.postMessage(a.href);
                }
              }, true);
            })();
        """, WORLD, true))
        val rules = setOf(origin)
        registrations += host.registerBridge(view, WORLD, "WedgedNotify", rules) { msg, reply ->
            if (!msg.mainFrame || msg.origin.toString() != origin || !host.isCurrent(view) || lease != view ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || msg.body.length > 8192) {
                return@registerBridge
            }
            val request = runCatching { JSONObject(msg.body) }.getOrNull() ?: return@registerBridge
            when (request.optString("op")) {
                "permission" -> if (allowed) reply("granted") else if (respond == null) {
                    respond = reply
                    ask.value = true
                }
                "show" -> if (allowed && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) {
                    val manager = getSystemService(NotificationManager::class.java)!!
                    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Wedged", NotificationManager.IMPORTANCE_DEFAULT))
                    val notification = Notification.Builder(this, CHANNEL)
                        .setSmallIcon(R.drawable.ic_stat_wedged)
                        .setSubText(origin)
                        .setContentTitle(request.optString("title").take(128))
                        .setContentText(request.optString("body").take(512))
                        .build()
                    manager.notify(shortcutId(app.id), request.optInt("id"), notification)
                }
            }
        }
        registrations += host.registerScript(view, DocumentScript(rules, """
            (() => {
              WedgedNotify.onmessage = e => document.dispatchEvent(new CustomEvent('wedged-permission',{detail:e.data}));
              document.addEventListener('wedged-notify', e => {
                if(typeof e.detail==='string') WedgedNotify.postMessage(e.detail);
              });
            })();
        """, WORLD, true))
        registrations += host.registerScript(view, DocumentScript(rules, """
            (() => {
              const send = data => document.dispatchEvent(new CustomEvent('wedged-notify',{detail:JSON.stringify(data)}));
              let state='default', id=0;
              window.Notification = class Notification extends EventTarget {
                static get permission() { return state; }
                static requestPermission() {
                  if (!navigator.userActivation.isActive) return Promise.resolve(state);
                  return new Promise(resolve => {
                    document.addEventListener('wedged-permission', e => resolve(state=e.detail), {once:true});
                    send({op:'permission'});
                  });
                }
                constructor(title, options={}) {
                  super();
                  if(state==='granted') send({op:'show',title,body:options.body,id:++id});
                }
              };
            })();
        """, null, true))
    }

    private fun completePermission(granted: Boolean) {
        ask.value = false
        allowed = granted
        if (lease?.let { services.webViewHost?.isCurrent(it) } == true) {
            respond?.invoke(if (granted) "granted" else "denied")
        }
        respond = null
    }

    override fun onStop() {
        (application as WedgedApplication).checkpoint()
        super.onStop()
    }

    override fun onDestroy() {
        val view = lease
        lease = null
        respond = null
        registrations.asReversed().forEach { it.close() }
        if (view != null) lifecycleScope.launch(NonCancellable + Dispatchers.Main.immediate) {
            services.webViewHost?.release(view)
        }
        super.onDestroy()
    }
}
