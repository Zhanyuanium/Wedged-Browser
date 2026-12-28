package app.doubao.wedged.webview

import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/** Mutations run on the view thread. Only the published lease crosses to request workers. */
internal class SurfacePool<T : Any> {
    private val published = AtomicReferenceArray<WebViewLease>(WebViewHost.MAX_SLOTS)
    private val slots = arrayOfNulls<Entry<T>>(WebViewHost.MAX_SLOTS)
    private var sequence = 0L

    private class Entry<T>(val lease: WebViewLease) {
        var value: T? = null
        var used = lease.generation
    }

    fun current(slot: Int): WebViewLease? = if (slot in slots.indices) published[slot] else null
    fun isCurrent(lease: WebViewLease) = lease.matches(current(lease.slot))
    fun get(lease: WebViewLease) = if (isCurrent(lease)) slots[lease.slot]?.value else null
    fun live() = slots.mapNotNull { it?.takeIf { entry -> isCurrent(entry.lease) }?.value }
    fun touch(lease: WebViewLease) {
        if (isCurrent(lease)) slots[lease.slot]?.used = ++sequence
    }

    fun acquire(
        owner: SurfaceOwner,
        protected: (T) -> Boolean,
        destroy: (T) -> Unit,
        create: (WebViewLease, T?) -> T,
    ): WebViewLease? {
        val matching = slots.filterNotNull().firstOrNull { it.lease.owner == owner }
        if (matching != null && !isCurrent(matching.lease)) return null
        val background = owner.role == SurfaceRole.ExtensionBackground
        val competitor = if (background) slots.filterNotNull().firstOrNull {
            it.lease.owner.role == SurfaceRole.ExtensionBackground
        } else null
        val empty = slots.indexOfFirst { it == null }
        val index = when {
            matching != null -> matching.lease.slot
            competitor != null -> {
                if (!isCurrent(competitor.lease) || protected(checkNotNull(competitor.value))) return null
                competitor.lease.slot
            }
            empty >= 0 -> empty
            else -> slots.filterNotNull()
                .filter { isCurrent(it.lease) && !protected(checkNotNull(it.value)) }
                .minByOrNull { it.used }?.lease?.slot ?: return null
        }

        val previous = matching?.value
        val victim = slots[index]
        published.set(index, null)
        // A failed destroy leaves the slot reserved. Never assume that the view is gone.
        if (victim != null && previous == null) destroy(checkNotNull(victim.value))
        val lease = WebViewLease(owner, index, ++sequence)
        val entry = Entry<T>(lease)
        slots[index] = entry
        try {
            entry.value = create(lease, previous)
        } catch (failure: Throwable) {
            if (previous != null) destroy(previous)
            slots[index] = null
            throw failure
        }
        published.set(index, lease)
        return lease
    }

    fun remove(lease: WebViewLease, destroy: (T) -> Unit) {
        val value = get(lease) ?: return
        published.set(lease.slot, null)
        destroy(value)
        slots[lease.slot] = null
    }
}

/** One absolute deadline, including dispatch to the view thread and all pending writes. */
internal class CleanupBudget(requested: Long, private val now: () -> Long) {
    private val deadline = minOf(requested.coerceAtLeast(0), now() + WebViewHost.BACKGROUND_BUDGET_MS)
    fun remaining() = (deadline - now()).coerceAtLeast(0)

    suspend fun await(jobs: List<Job>) {
        withTimeoutOrNull(remaining()) { jobs.joinAll() }
    }
}
