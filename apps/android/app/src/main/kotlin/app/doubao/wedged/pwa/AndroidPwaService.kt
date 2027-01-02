package app.doubao.wedged.pwa

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.doubao.wedged.core.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal fun shortcutId(id: String): String {
    require(id.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
    return "app.doubao.wedged.pwa.$id"
}

internal fun withinScope(start: String, scope: String, url: String): Boolean {
    val base = start.toHttpUrlOrNull() ?: return false
    val boundary = base.resolve(scope) ?: return false
    val target = url.toHttpUrlOrNull() ?: return false
    if (!base.isHttps || listOf(boundary, target).any {
        it.scheme != base.scheme || it.host != base.host || it.port != base.port ||
            it.username.isNotEmpty() || it.password.isNotEmpty()
    }) return false
    val path = boundary.encodedPath
    return target.encodedPath == path || target.encodedPath.startsWith(path.trimEnd('/') + "/")
}

internal fun expectedLaunchDataString(id: String): String = "wedged://pwa/${shortcutId(id)}"

internal fun launchIntent(context: Context, id: String) = Intent(context, PwaStandaloneActivity::class.java)
    .setAction(Intent.ACTION_VIEW)
    .setData(Uri.parse(expectedLaunchDataString(id)))
    .putExtra(PwaStandaloneActivity.EXTRA_ID, id)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

class AndroidPwaService(context: Context, private val core: CoreService, internal val profile: String) : PwaService {
    private val app = context.applicationContext
    private val icons = File(app.filesDir, "pwa-icons")
    private val requests = app.getSharedPreferences("pin-requests", Context.MODE_PRIVATE)
    private val refreshedPins = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(15, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    override suspend fun discover(pageUrl: String, manifestUrl: String) = withContext(Dispatchers.IO) {
        val page = pageUrl.toHttpUrlOrNull() ?: return@withContext null
        if (!withinScope(pageUrl, "/", manifestUrl) || page.host.endsWith(".local.androidplatform.net") ||
            page.host.endsWith(".wedged.local")) return@withContext null
        val json = client.newCall(Request.Builder().url(manifestUrl).build()).execute().use {
            if (!it.isSuccessful || it.body.source().request(512 * 1024L + 1)) return@withContext null
            it.body.string()
        }
        core.parsePwaManifest(json, pageUrl).takeIf { withinScope(pageUrl, "/", it.startUrl) }
    }

    override suspend fun install(candidate: PwaManifestCandidate): PwaAppInfo {
        require(withinScope(candidate.startUrl, candidate.scope, candidate.startUrl))
        return core.preparePwaInstall(
            candidate.copy(faviconCacheDir = app.cacheDir.resolve("favicons/$profile").absolutePath),
            icons.absolutePath,
        )
    }

    internal suspend fun resolve(id: String): PwaAppInfo {
        shortcutId(id)
        return core.listPwaApps().single { it.id == id }.also { require(inScope(it, it.startUrl)) }
    }

    private fun buildShortcut(pwaId: String, record: PwaAppInfo): ShortcutInfoCompat {
        val file = File(record.iconPath).canonicalFile
        require(file.toPath().startsWith(icons.canonicalFile.toPath()))
        val raw = checkNotNull(BitmapFactory.decodeFile(file.path))
        val adaptive = composeAdaptivePwaBitmap(raw, record.themeColor)
        return ShortcutInfoCompat.Builder(app, shortcutId(pwaId))
            .setShortLabel(record.name)
            .setIcon(IconCompat.createWithAdaptiveBitmap(adaptive))
            .setIntent(launchIntent(app, pwaId))
            .build()
    }

    override suspend fun requestPin(pwaId: String): PinState = withContext(Dispatchers.IO) {
        val record = resolve(pwaId)
        val key = shortcutId(pwaId)
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(app)) return@withContext PinState.Unpinned
        val shortcut = buildShortcut(pwaId, record)
        if (pinState(pwaId) == PinState.Confirmed) {
            ShortcutManagerCompat.updateShortcuts(app, listOf(shortcut))
            refreshedPins.add(pwaId)
            return@withContext PinState.Confirmed
        }
        if (ShortcutManagerCompat.requestPinShortcut(app, shortcut, null)) {
            requests.edit().putBoolean(key, true).apply()
        }
        pinState(pwaId)
    }

    override suspend fun pinState(pwaId: String): PinState = withContext(Dispatchers.IO) {
        val key = shortcutId(pwaId)
        if (app.getSystemService(ShortcutManager::class.java)!!.pinnedShortcuts.any { it.id == key && it.isEnabled }) {
            requests.edit().remove(key).apply()
            if (refreshedPins.add(pwaId)) {
                try {
                    val record = resolve(pwaId)
                    ShortcutManagerCompat.updateShortcuts(app, listOf(buildShortcut(pwaId, record)))
                } catch (_: Exception) {}
            }
            PinState.Confirmed
        } else if (requests.getBoolean(key, false)) PinState.Requested else PinState.Unpinned
    }

    override suspend fun launch(pwaId: String) {
        resolve(pwaId)
        withContext(Dispatchers.Main.immediate) {
            app.startActivity(launchIntent(app, pwaId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun inScope(app: PwaAppInfo, url: String) = withinScope(app.startUrl, app.scope, url)
}
