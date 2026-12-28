package app.doubao.wedged.extensions

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.ExtensionHost
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.core.InstalledExtensionInfo
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AndroidExtensionHost(
    context: Context,
    private val core: CoreService,
    private val host: WebViewHost,
    private val profile: String,
) : ExtensionHost {
    private companion object {
        // The pool spans profiles. Never allocate another background WebView for a second profile.
        val backgroundLock = Mutex()
        var backgroundOwner: AndroidExtensionHost? = null
    }

    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = restrictedClient()
    private val router = ExtensionRouter(
        core,
        client,
        app.getSharedPreferences("extensions-$profile", Context.MODE_PRIVATE),
        scope,
    )
    private val lock = Mutex()
    private val popupView = MutableStateFlow<WebViewLease?>(null)
    override val popup = popupView.asStateFlow()
    override val supportsRemotePackageInstall: Boolean
        get() = ExtensionAcquisition.supportsRemoteInstall

    private val attached = mutableMapOf<WebViewLease, Binding>()
    private var background: Binding? = null
    private var popupBinding: Binding? = null
    private val packages = mutableMapOf<String, ExtensionPackage>()
    private var initialized = false

    private inner class Binding(val lease: WebViewLease, val tab: WebViewLease? = null) : AutoCloseable {
        @Volatile private var live = true
        val handles = mutableListOf<AutoCloseable>()
        var ruffle: AutoCloseable? = null
        fun current() = live && host.isCurrent(lease) && (tab == null || host.isCurrent(tab))
        override fun close() {
            live = false
            ruffle?.close()
            handles.asReversed().forEach { it.close() }
            handles.clear()
        }
    }

    private suspend fun <T> serialized(block: suspend () -> T) =
        withContext(Dispatchers.Main.immediate) { lock.withLock { block() } }

    override fun packagePickerIntent(): Intent = ExtensionAcquisition.picker()

    override suspend fun installRemotePackage(packageId: String): InstalledExtensionInfo =
        ExtensionAcquisition.installRemote(packageId, ::stage)

    override suspend fun importPackage(document: Uri) = withContext(Dispatchers.IO) {
        require(document.scheme == "content")
        val resolver = app.contentResolver
        val name = checkNotNull(resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null))
            .use { require(it.moveToFirst()); it.getString(0) }
        checkNotNull(resolver.openInputStream(document)).use { stage(name, it) }
    }

    internal suspend fun stage(name: String, input: InputStream): InstalledExtensionInfo = withContext(Dispatchers.IO) {
        val type = name.substringAfterLast('.').lowercase()
        require(type in setOf("zip", "crx"))
        val file = File.createTempFile("import", ".$type", app.cacheDir)
        try {
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= 128L * 1024 * 1024) { "Package too large" }
                    out.write(buffer, 0, n)
                }
            }
            val record = core.installExtensionPackage(file.path, File(app.filesDir, "extensions").path)
            check(record.targetProfile == "AndroidIsolated")
            serialized { refresh() }
            record
        } finally {
            file.delete()
        }
    }

    private suspend fun loadPackages() {
        val enabled = core.viewModel.value.extensions.filter { it.enabled }
        val loaded = withContext(Dispatchers.IO) { enabled.map(::ExtensionPackage) }
        packages.clear()
        loaded.associateByTo(packages) { it.id }
        initialized = true
    }

    private fun checkProvider() {
        for (feature in listOf(WebViewFeature.COOKIE_INTERCEPT, WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)) {
            check(feature !in host.missingFeatures.value && WebViewFeature.isFeatureSupported(feature)) {
                "Update Android System WebView for $feature"
            }
        }
    }

    override suspend fun attach(tab: WebViewLease) = serialized {
        require(tab.owner.role == SurfaceRole.Tab && tab.owner.profile == profile && host.isCurrent(tab))
        checkProvider()
        if (!initialized) loadPackages()
        attached.keys.filterNot(host::isCurrent).forEach { attached.remove(it)?.close() }
        ensureBackground()
        bindTab(tab)
    }

    private fun bindTab(tab: WebViewLease) {
        require(host.isCurrent(tab))
        attached.remove(tab)?.close()
        val binding = Binding(tab, tab)
        try {
            for (pkg in packages.values) {
                registerAssets(binding, pkg)
                pkg.scripts.forEachIndexed { i, plan ->
                    val rules = originRules(plan.matches)
                    val name = "Wedged_${pkg.id}_$i"
                    val api = if (plan.pageWorld) {
                        ""
                    } else {
                        bridge(binding, pkg, plan, name, rules)
                        val snapshot = if (
                            plan.granted("getValue") ||
                            plan.granted("listValues") ||
                            plan.granted("addValueChangeListener")
                        ) {
                            router.snapshot(pkg.id)
                        } else {
                            "{}"
                        }
                        runtimeApi(pkg, name, plan, snapshot)
                    }
                    binding.handles += host.registerScript(
                        tab,
                        DocumentScript(
                            originRules = rules,
                            source = guardedScript(plan, api),
                            isolatedWorld = pkg.world.takeUnless { plan.pageWorld },
                            mainFrameOnly = !plan.frames,
                        ),
                    )
                }
            }
            attached[tab] = binding
        } catch (e: Exception) {
            binding.close()
            throw e
        }
    }

    /** Explicit per-page opt-in. A fresh attachment, disable or removal drops the probe. */
    override suspend fun setRuffleEnabled(tab: WebViewLease, enabled: Boolean) = serialized {
        val binding = checkNotNull(attached[tab])
        binding.ruffle?.close()
        binding.ruffle = null
        if (enabled) {
            val model = core.viewModel.value
            val page = model.spaces.flatMap { it.treeTabs + it.pinnedTabs }.single { it.id == tab.owner.id }.url
            val origin = Uri.parse(canonicalHttpsOrigin(page))
            val expectedPage = checkNotNull(canonicalUrlWithoutFragment(page))
            binding.ruffle = host.registerGet(tab, origin, GetHandler { request ->
                if (request.method != "GET") return@GetHandler null
                val requestUrl = request.url.toString()
                if (!binding.current() || !isRuffleEligibleUrl(requestUrl) ||
                    canonicalUrlWithoutFragment(requestUrl) != expectedPage
                ) {
                    return@GetHandler null
                }
                ruffle(client, request)
            })
        }
    }

    override suspend fun detach(tab: WebViewLease) = serialized {
        attached.remove(tab)?.close()
        if (popupBinding?.tab == tab) dismissPopup()
        if (attached.isEmpty()) releaseBackground()
    }

    private fun bridge(binding: Binding, pkg: ExtensionPackage, plan: ScriptPlan?, name: String, rules: Set<String>) {
        val endpoint = ExtensionRouter.Endpoint(pkg, binding.lease, plan, binding.tab, binding::current)
        binding.handles += AutoCloseable { router.remove(endpoint) }
        binding.handles += host.registerBridge(binding.lease, pkg.world, name, rules) { message, reply ->
            router.receive(endpoint, message, reply)
        }
    }

    private fun registerAssets(binding: Binding, pkg: ExtensionPackage) {
        binding.handles += host.registerGet(
            binding.lease,
            Uri.parse(pkg.origin),
            pkg.assets(binding.lease.owner.role, binding::current),
        )
    }

    private fun registerAuxiliary(binding: Binding, pkg: ExtensionPackage) {
        registerAssets(binding, pkg)
        val rules = setOf(pkg.origin)
        val name = "Wedged_${pkg.id}"
        val popup = binding.lease.owner.role == SurfaceRole.ExtensionPopup
        bridge(binding, pkg, null, name, rules)
        binding.handles += host.registerScript(
            binding.lease,
            DocumentScript(rules, auxiliaryRelay(name), pkg.world, popup),
        )
        binding.handles += host.registerScript(
            binding.lease,
            DocumentScript(rules, runtimeApi(pkg, name, null, "{}"), null, popup),
        )
    }

    private suspend fun ensureBackground() {
        if (background?.current() == true) return
        val modules = packages.values.filter { it.hasBackground }
        if (modules.isEmpty()) return
        backgroundLock.withLock {
            val previous = backgroundOwner
            check(previous?.background?.current() != true) { "Extension background busy in another profile" }
            previous?.disposeBackground()
            startBackground(modules)
        }
    }

    private suspend fun startBackground(modules: List<ExtensionPackage>) {
        val lease = checkNotNull(host.acquire(SurfaceOwner(profile, "background", SurfaceRole.ExtensionBackground))) {
            "No free WebView slot for extension background"
        }
        val binding = Binding(lease)
        backgroundOwner = this
        background = binding
        try {
            val origin = "https://background.wedged.local"
            val frames = modules.joinToString("") { pkg ->
                val entry = checkNotNull(pkg.backgroundEntryPath)
                registerAuxiliary(binding, pkg)
                """<iframe hidden src="${pkg.origin}/${encodeUrlPath(entry)}"></iframe>"""
            }
            binding.handles += host.registerGet(lease, Uri.parse(origin), GetHandler { request ->
                if (request.method != "GET") return@GetHandler null
                if (binding.current() && request.url.toString() == "$origin/") html("<!doctype html>$frames") else missing()
            })
            host.load(lease, "$origin/")
        } catch (e: Exception) {
            disposeBackground()
            throw e
        }
    }

    private suspend fun releaseBackground() = backgroundLock.withLock { disposeBackground() }

    private suspend fun disposeBackground() {
        val binding = background ?: return
        backgroundOwner = null
        background = null
        binding.close()
        host.release(binding.lease)
    }

    override suspend fun openPopup(extensionId: String, tab: WebViewLease) = serialized {
        require(attached[tab]?.current() == true && core.viewModel.value.activeTabId == tab.owner.id)
        val pkg = checkNotNull(packages[extensionId])
        val path = requireNotNull(pkg.defaultPopupPath ?: pkg.info.defaultPopupPath?.also(pkg::assetFile))
        dismissPopup()
        ensureBackground()
        val lease = checkNotNull(host.acquire(SurfaceOwner(profile, extensionId, SurfaceRole.ExtensionPopup))) {
            "No free WebView slot for popup"
        }
        val binding = Binding(lease, tab)
        popupBinding = binding
        try {
            check(binding.current())
            registerAuxiliary(binding, pkg)
            host.load(lease, "${pkg.origin}/${encodeUrlPath(path)}")
            popupView.value = lease
        } catch (e: Exception) {
            dismissPopup()
            throw e
        }
    }

    private suspend fun dismissPopup() {
        val binding = popupBinding ?: return
        popupBinding = null
        popupView.value = null
        binding.close()
        host.release(binding.lease)
    }

    override suspend fun closePopup() = serialized { dismissPopup() }

    private suspend fun refresh() {
        val tabs = attached.keys.toList()
        attached.values.forEach { it.close() }
        attached.clear()
        initialized = false
        dismissPopup()
        releaseBackground()
        loadPackages()
        if (tabs.any(host::isCurrent)) ensureBackground()
        tabs.filter(host::isCurrent).forEach(::bindTab)
    }

    override suspend fun setEnabled(extensionId: String, enabled: Boolean) = serialized {
        core.setExtensionEnabled(extensionId, enabled)
        refresh()
    }

    override suspend fun remove(extensionId: String) = serialized {
        core.removeExtension(extensionId)
        router.clearStorage(extensionId)
        refresh()
    }
}
