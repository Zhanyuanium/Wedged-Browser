package app.doubao.wedged.pwa

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.doubao.wedged.MainActivity
import app.doubao.wedged.R
import app.doubao.wedged.WedgedApplication
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import app.doubao.wedged.ui.BrowserTheme
import app.doubao.wedged.ui.DialogBlur
import app.doubao.wedged.ui.color
import app.doubao.wedged.ui.skin
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * Coordinates PWA WebView slot acquisition, registration binding, cancellation recovery,
 * and idempotent process-level teardown so activity cancellation/destruction never leaks a slot.
 */
internal class PwaLeaseGuard(
    private val releaseLease: (WebViewLease) -> Unit,
) {
    private val lock = Any()
    private val registrations = mutableListOf<AutoCloseable>()
    private var current: WebViewLease? = null
    private var isDestroyed = false

    val lease: WebViewLease?
        get() = synchronized(lock) { current }

    val destroyed: Boolean
        get() = synchronized(lock) { isDestroyed }

    suspend fun acquire(
        acquireLease: suspend () -> WebViewLease?,
        bind: (WebViewLease) -> Unit,
    ): WebViewLease {
        if (destroyed || !currentCoroutineContext().isActive) {
            throw CancellationException("PWA activity already destroyed")
        }
        var candidate: WebViewLease? = null
        try {
            val acquired = acquireLease() ?: error("No free WebView slot for PWA")
            candidate = acquired
            val coroutineActive = currentCoroutineContext().isActive
            val accepted = synchronized(lock) {
                if (isDestroyed || !coroutineActive) {
                    false
                } else {
                    current = acquired
                    true
                }
            }
            if (!accepted) {
                candidate = null
                releaseLease(acquired)
                throw CancellationException("PWA activity destroyed during WebView acquisition")
            }
            candidate = null
            bind(acquired)
            if (destroyed || !currentCoroutineContext().isActive) {
                destroy()
                throw CancellationException("PWA activity destroyed during binding")
            }
            return acquired
        } catch (t: Throwable) {
            val unaccepted = candidate
            candidate = null
            if (unaccepted != null) {
                releaseLease(unaccepted)
            }
            destroy()
            throw t
        }
    }

    fun addRegistration(registration: AutoCloseable) {
        val closeImmediately = synchronized(lock) {
            if (isDestroyed || current == null) {
                true
            } else {
                registrations += registration
                false
            }
        }
        if (closeImmediately) closeRegistration(registration)
    }

    private fun closeRegistration(registration: AutoCloseable) {
        try {
            registration.close()
        } catch (_: Exception) {
            // A failed unregistration must not prevent release of the remaining handles or lease.
        }
    }

    fun destroy() {
        val toClose: List<AutoCloseable>
        val toRelease: WebViewLease?
        synchronized(lock) {
            isDestroyed = true
            toClose = registrations.asReversed().toList()
            registrations.clear()
            toRelease = current
            current = null
        }
        toClose.forEach(::closeRegistration)
        if (toRelease != null) {
            releaseLease(toRelease)
        }
    }
}

class PwaStandaloneActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ID = "app.doubao.wedged.pwa.id"
        private const val WORLD = "wedged.pwa"
        private const val CHANNEL = "pwa-foreground"
    }

    private lateinit var services: PlatformServices
    private val leaseGuard = PwaLeaseGuard { view ->
        (application as WedgedApplication).releaseLease(view)
    }
    private val lease: WebViewLease? get() = leaseGuard.lease
    private var ask = mutableStateOf(false)
    private var respond: ((String) -> Unit)? = null
    private var allowed = false
    private var record: PwaAppInfo? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        completePermission(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        lifecycleScope.launch {
            try {
                val incoming = intent
                val id = requireNotNull(incoming?.getStringExtra(EXTRA_ID))
                require(incoming.data == launchIntent(this@PwaStandaloneActivity, id).data)
                services = (application as WedgedApplication).services()
                launch {
                    repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        services.downloads?.notifications?.collect { message ->
                            Toast.makeText(this@PwaStandaloneActivity, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                val service = checkNotNull(services.pwa as? AndroidPwaService)
                val host = checkNotNull(services.webViewHost)
                val app = service.resolve(id)
                record = app
                val url = app.startUrl.toHttpUrl()
                val origin = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
                    .toString().removeSuffix("/")
                leaseGuard.acquire(
                    acquireLease = {
                        host.acquire(SurfaceOwner(service.profile, "$id-${UUID.randomUUID()}", SurfaceRole.Pwa))
                    },
                    bind = { view ->
                        register(host, view, app, origin)
                        setContent {
                            BrowserTheme((application as WedgedApplication).skins.active) {
                                Surface(Modifier.fillMaxSize()) {
                                    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
                                    val density = LocalDensity.current
                                    val topDp = ceil(bars.getTop(density) / density.density).toInt()
                                    val bottomDp = ceil(bars.getBottom(density) / density.density).toInt()
                                    LaunchedEffect(view, topDp, bottomDp) {
                                        host.updateViewportClearance(view, topDp, bottomDp)
                                    }
                                    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                                    host.Viewport(view, Modifier.fillMaxSize().windowInsetsPadding(horizontalCutout)) {}
                                    if (ask.value) AlertDialog(
                                        shape = MaterialTheme.shapes.extraLarge,
                                        containerColor = skin.components.dialog.color().copy(alpha = skin.panelAlpha),
                                        onDismissRequest = { completePermission(false) },
                                        text = {
                                            DialogBlur()
                                            Text(Ui.format("permission.notifications", "origin" to origin))
                                        },
                                        confirmButton = {
                                            TextButton(onClick = {
                                                ask.value = false
                                                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            }) { Text(Ui["common.allow"]) }
                                        },
                                        dismissButton = {
                                            TextButton(onClick = { completePermission(false) }) { Text(Ui["common.deny"]) }
                                        },
                                    )
                                }
                            }
                        }
                        host.load(view, app.startUrl)
                    },
                )
            } catch (e: CancellationException) {
                leaseGuard.destroy()
                throw e
            } catch (_: Exception) {
                leaseGuard.destroy()
                finishAndRemoveTask()
            }
        }
    }

    /** Also usable by the host's main-frame navigation policy before network dispatch. */
    fun shouldOverrideNavigation(url: String): Boolean {
        val app = record ?: return true
        if (!::services.isInitialized) return true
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
        leaseGuard.addRegistration(host.registerNavigation(view, ::shouldOverrideNavigation))
        val boundary = app.startUrl.toHttpUrl().resolve(app.scope)!!.encodedPath
        leaseGuard.addRegistration(host.registerBridge(view, WORLD, "WedgedRoute", setOf("*")) { msg, _ ->
            if (msg.mainFrame && host.isCurrent(view) && lease == view) shouldOverrideNavigation(msg.body)
        })
        leaseGuard.addRegistration(host.registerScript(view, DocumentScript(setOf("*"), """
            (() => {
              const path = ${JSONObject.quote(boundary)}, origin = ${JSONObject.quote(origin)};
              const outside = u => u.origin !== origin ||
                !(u.pathname===path || u.pathname.startsWith(path.replace(/\/$/, '')+'/'));
              if(outside(location)) { window.stop(); WedgedRoute.postMessage(location.href); return; }
              document.addEventListener('click', e => {
                const a=e.target.closest?.('a[href]');
                if(a && !a.hasAttribute('download') && outside(new URL(a.href,location.href))) {
                  e.preventDefault(); WedgedRoute.postMessage(a.href);
                }
              }, true);
            })();
        """, WORLD, true)))
        val rules = setOf(origin)
        leaseGuard.addRegistration(host.registerBridge(view, WORLD, "WedgedNotify", rules) { msg, reply ->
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
        })
        leaseGuard.addRegistration(host.registerScript(view, DocumentScript(rules, """
            (() => {
              WedgedNotify.onmessage = e => document.dispatchEvent(new CustomEvent('wedged-permission',{detail:e.data}));
              document.addEventListener('wedged-notify', e => {
                if(typeof e.detail==='string') WedgedNotify.postMessage(e.detail);
              });
            })();
        """, WORLD, true)))
        leaseGuard.addRegistration(host.registerScript(view, DocumentScript(rules, """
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
        """, null, true)))
    }

    private fun completePermission(granted: Boolean) {
        ask.value = false
        allowed = granted
        if (::services.isInitialized && lease?.let { services.webViewHost?.isCurrent(it) } == true) {
            respond?.invoke(if (granted) "granted" else "denied")
        }
        respond = null
    }

    override fun onStop() {
        (application as WedgedApplication).checkpoint()
        super.onStop()
    }

    override fun onDestroy() {
        respond = null
        leaseGuard.destroy()
        super.onDestroy()
    }
}
