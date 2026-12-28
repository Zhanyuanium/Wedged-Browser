package app.doubao.wedged.webview

import android.util.LruCache
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The native blob and portable history are independent, device-local checkpoints. */
internal class Checkpoints(
    private val scope: CoroutineScope,
    val previews: Previews,
    private val missing: Set<String>,
) {
    private val states = LruCache<SurfaceOwner, SavedPage>(8)
    private val writes = mutableMapOf<SurfaceOwner, Job>()
    private val disposal = mutableMapOf<SurfaceOwner, Job>()

    fun pending() = writes.values + disposal.values + previews.pending()

    fun acquired(owner: SurfaceOwner): SavedPage? {
        disposal.remove(owner)?.cancel()
        return states.get(owner)
    }

    fun capture(surface: BrowserSurface, budget: CleanupBudget? = null): List<Job> {
        val owner = surface.owner
        val view = surface.view
        val core = surface.core
        val jobs = mutableListOf<Job>()
        if (budget?.remaining() == 0L) return jobs
        val snapshot = runCatching { view.historySnapshot() }.getOrNull() ?: return jobs
        if (budget?.remaining() != 0L) previews.refresh(owner, view)?.let(jobs::add)
        val native = if (WebViewFeature.SAVE_STATE !in missing && budget?.remaining() != 0L) {
            runCatching { view.boundedState() }.getOrNull()
        } else null
        if (owner.role != SurfaceRole.Tab && owner.role != SurfaceRole.Pwa) return jobs
        val previous = states.get(owner)?.takeIf { it.history.currentUrl == snapshot.currentUrl }
        states.put(owner, SavedPage(snapshot, native ?: previous?.native))
        if (owner.role != SurfaceRole.Tab) return jobs
        if (core.viewModel.value.tab(owner.id) == null) return jobs
        val version = nativeVersion()
        writes.remove(owner)?.cancel()
        // A captured checkpoint is an immutable value. No worker retains the view.
        val write = scope.launch(Dispatchers.Main) {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = runCatching {
                        native?.encodeState(version, checkNotNull(snapshot.currentUrl))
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
        disposal[owner] = scope.launch(Dispatchers.Main) {
            try {
                jobs.forEach { it.join() }
                val durable = if (jobs.isNotEmpty() && jobs.none { it.isCancelled }) true else {
                    withContext(Dispatchers.IO) { core.getTabHistorySnapshot(owner.id)?.currentUrl != null }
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
