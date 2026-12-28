package app.doubao.wedged.webview

import android.os.Bundle
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface CheckpointTarget {
    val owner: SurfaceOwner
    val core: CoreService?
    val currentPageUrl: String?
    fun refreshPreview(): Job?
    fun captureHistory(): NavigationHistorySnapshot?
    fun captureNativeState(): Bundle?
}

private class BoundedStateCache<K : Any, V : Any>(private val maxEntries: Int) {
    private val map = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
    }

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = value
    }
}

/** The native blob and portable history are independent, device-local checkpoints. */
internal class Checkpoints(
    private val scope: CoroutineScope,
    private val previewsOrNull: Previews?,
    private val missing: Set<String>,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val encodeNative: (Bundle, version: String, url: String) -> ByteArray? = { bundle, version, url ->
        bundle.encodeState(version, url)
    },
    private val versionProvider: () -> String = ::nativeVersion,
) {
    val previews: Previews get() = checkNotNull(previewsOrNull)
    private val states = BoundedStateCache<SurfaceOwner, SavedPage>(8)
    private val writes = mutableMapOf<SurfaceOwner, Job>()
    private val disposal = mutableMapOf<SurfaceOwner, Job>()

    fun pending() = writes.values + disposal.values + previewsOrNull?.pending().orEmpty()

    fun acquired(owner: SurfaceOwner): SavedPage? {
        disposal.remove(owner)?.cancel()
        return states.get(owner)
    }

    private fun BrowserSurface.asCheckpointTarget(): CheckpointTarget = object : CheckpointTarget {
        override val owner: SurfaceOwner get() = this@asCheckpointTarget.owner
        override val core: CoreService get() = this@asCheckpointTarget.core
        override val currentPageUrl: String? get() = pageUrl(view.url)
        override fun refreshPreview(): Job? = previews.refresh(owner, view)
        override fun captureHistory(): NavigationHistorySnapshot? = view.historySnapshot()
        override fun captureNativeState(): Bundle? = view.boundedState()
    }

    /** Lightweight preview refresh for scroll settle / detach; never runs saveState or Parcel. */
    fun capturePreview(surface: BrowserSurface): Job? = capturePreview(surface.asCheckpointTarget())

    internal fun capturePreview(target: CheckpointTarget): Job? {
        if (target.currentPageUrl == null) return null
        return target.refreshPreview()
    }

    /** Full checkpoint including saveState + Parcel; reserved for eviction, release, and backgrounding. */
    fun capture(surface: BrowserSurface, budget: CleanupBudget? = null): List<Job> =
        capture(surface.asCheckpointTarget(), budget)

    internal fun capture(target: CheckpointTarget, budget: CleanupBudget? = null): List<Job> {
        val owner = target.owner
        val core = target.core
        val jobs = mutableListOf<Job>()
        if (budget?.remaining() == 0L) return jobs
        val snapshot = runCatching { target.captureHistory() }.getOrNull() ?: return jobs
        if (budget?.remaining() != 0L) target.refreshPreview()?.let(jobs::add)
        val native = if (WebViewFeature.SAVE_STATE !in missing && budget?.remaining() != 0L) {
            runCatching { target.captureNativeState() }.getOrNull()
        } else null
        if (owner.role != SurfaceRole.Tab && owner.role != SurfaceRole.Pwa) return jobs
        val previous = states.get(owner)?.takeIf { it.history.currentUrl == snapshot.currentUrl }
        states.put(owner, SavedPage(snapshot, native ?: previous?.native))
        if (owner.role != SurfaceRole.Tab || core == null) return jobs
        if (core.viewModel.value.tab(owner.id) == null) return jobs
        val version = versionProvider()
        writes.remove(owner)?.cancel()
        // A captured checkpoint is an immutable value. No worker retains the view.
        val write = scope.launch(mainDispatcher) {
            try {
                withContext(ioDispatcher) {
                    val bytes = runCatching {
                        native?.let { encodeNative(it, version, checkNotNull(snapshot.currentUrl)) }
                    }.getOrNull()
                    core.saveTabHistorySnapshot(owner.id, snapshot)
                    if (bytes != null) core.saveTabNativeState(owner.id, NATIVE_KIND, bytes)
                }
            } finally {
                writes.remove(owner, coroutineContext[Job])
            }
        }
        writes[owner] = write
        jobs.add(write)
        return jobs
    }

    /** Called after destroy. Reacquisition cancels a pending Disposed acknowledgment. */
    fun disposed(surface: BrowserSurface, jobs: List<Job>) {
        val owner = surface.owner
        if (owner.role != SurfaceRole.Tab) return
        val core = surface.core
        disposal[owner] = scope.launch(mainDispatcher) {
            try {
                jobs.forEach { it.join() }
                val durable = if (jobs.isNotEmpty() && jobs.none { it.isCancelled }) true else {
                    withContext(ioDispatcher) { core.getTabHistorySnapshot(owner.id)?.currentUrl != null }
                }
                if (durable && core.viewModel.value.tab(owner.id) != null) {
                    core.setTabMemoryTier(owner.id, TabMemoryTier.Disposed)
                }
            } finally {
                disposal.remove(owner, coroutineContext[Job])
            }
        }
    }
}
