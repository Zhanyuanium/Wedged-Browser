package app.doubao.wedged.motion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import app.doubao.wedged.core.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sign

internal const val MAX_FRAME_DELTA_SECONDS = 0.05f

internal fun clampFrameDeltaSeconds(previousFrameNanos: Long, frameTimeNanos: Long): Float =
    ((frameTimeNanos - previousFrameNanos).coerceAtLeast(0L) * 1e-9f).coerceAtMost(MAX_FRAME_DELTA_SECONDS)

internal data class CommitEvent(val track: MotionTrack, val id: String, val generation: Long)

/** Main-thread, window-local. Positive drag and release velocity travel towards Next. */
class BrowserMotionController : MotionController {
    private val state = MutableStateFlow<FlightState?>(null)
    override val flight = state.asStateFlow()
    private val address = MutableStateFlow(AddressAnchor.NarrowCapsule)
    override val anchor = address.asStateFlow()
    private val back = MutableStateFlow(false)
    override val canHandleBack = back.asStateFlow()
    internal var dismiss: () -> Unit = {}
    internal val commits = Channel<CommitEvent>(Channel.UNLIMITED)
    private val frames = Channel<Unit>(Channel.CONFLATED)

    private var ids = emptyList<String>()
    private var tabIds = emptyList<String>()
    private var spaceIds = emptyList<String>()
    private var tabId: String? = null
    private var spaceId: String? = null
    private var origin: String? = null
    private var generation = 0L
    private var pending: CommitEvent? = null
    private var stride = 1f
    private var grabbedTarget = 0
    private var reversalFrom = 0
    private var dragging = false
    private var flying = false
    internal val isDragging: Boolean get() = dragging
    internal val isFlying: Boolean get() = flying
    private val page = Spring()
    private val scroll = ScrollShrink()
    private val drawer = Spring()
    private val prediction = Spring()
    internal var density = 1f
    internal var stiffness = 500f
    internal var dampingRatio = 1f
    // Publish identity and position in the same Compose snapshot. No per-frame
    // flow collector/recomposition is needed to move the three layers.
    internal var center by mutableStateOf<Pair<MotionTrack, String>?>(null)
        private set
    internal var progress by mutableFloatStateOf(0f)
        private set
    internal var shrink by mutableFloatStateOf(0f)
        private set
    internal var drawerProgress by mutableFloatStateOf(0f)
        private set
    internal var backProgress by mutableFloatStateOf(0f)
        private set

    internal fun bind(tabs: List<String>, selectedTab: String?, spaces: List<String>, selectedSpace: String?) {
        tabIds = tabs
        spaceIds = spaces
        tabId = selectedTab
        spaceId = selectedSpace
        val current = state.value ?: return
        val available = if (current.track == MotionTrack.Tabs) tabs else spaces
        val selected = if (current.track == MotionTrack.Tabs) selectedTab else selectedSpace
        if (current.currentId !in available || current.targetId !in available || ids != available ||
            (pending != null && pending?.id == selected)) clearFlight()
    }

    internal fun updateChrome(wide: Boolean, focused: Boolean, handlesBack: Boolean) {
        address.value = when {
            wide && focused -> AddressAnchor.WideFocused
            wide -> AddressAnchor.WideDocked
            focused -> AddressAnchor.NarrowFocused
            else -> AddressAnchor.NarrowCapsule
        }
        back.value = focused || handlesBack
    }

    private fun triplet(track: MotionTrack, id: String, offset: Float): FlightState {
        center = track to id
        val index = ids.indexOf(id)
        return FlightState(track, ids.getOrNull(index - 1), id, ids.getOrNull(index + 1),
            offset, 0, generation)
    }

    override fun begin(track: MotionTrack, source: InputSource, direction: Int, stridePx: Float) {
        if (source == InputSource.Wheel || !stridePx.isFinite() || stridePx <= 0f || dragging) return
        val previous = state.value
        if (previous != null && previous.track != track) return
        val start = previous?.currentId ?: (if (track == MotionTrack.Tabs) tabId else spaceId) ?: return
        ids = if (track == MotionTrack.Tabs) tabIds else spaceIds
        if (start !in ids) return
        if (previous == null || pending != null) origin = start
        pending = null
        generation++
        stride = stridePx
        dragging = true
        flying = false
        grabbedTarget = previous?.flightTarget ?: 0
        reversalFrom = 0
        page.snap(progress)
        state.value = triplet(track, start, progress)
        if (direction != 0) resolveDirection(direction)
    }

    // Down freezes the exact visual position. The first signed sample decides whether to rebase.
    private fun resolveDirection(direction: Int) {
        val target = grabbedTarget
        grabbedTarget = 0
        if (target == 0) return
        if (direction != target) {
            reversalFrom = target
            return
        }
        val old = state.value ?: return
        val id = (if (target > 0) old.nextId else old.previousId) ?: return
        progress -= target
        page.snap(progress)
        state.value = triplet(old.track, id, progress)
    }

    override fun drag(deltaPx: Float) {
        if (!dragging || !deltaPx.isFinite() || deltaPx == 0f) return
        resolveDirection(deltaPx.sign.toInt())
        val current = state.value ?: return
        progress = (progress + deltaPx / stride).coerceIn(
            if (current.previousId == null) 0f else -1f,
            if (current.nextId == null) 0f else 1f,
        )
        page.snap(progress)
        state.value = current.copy(progress = progress)
    }

    override fun settle(velocityPxPerSecond: Float) {
        if (!dragging) return
        dragging = false
        val current = state.value ?: return
        val speed = if (velocityPxPerSecond.isFinite()) velocityPxPerSecond / stride else 0f
        val projected = progress + speed * .18f
        val target = when {
            // A fast re-grab returning toward center must cross it physically before
            // velocity alone can carry the flight to the opposite neighbor.
            reversalFrom != 0 && progress * reversalFrom >= 0f && projected * reversalFrom < 0f -> 0
            projected > .5f && current.nextId != null -> 1
            projected < -.5f && current.previousId != null -> -1
            else -> 0
        }
        state.value = current.copy(flightTarget = target)
        page.launch(target.toFloat(), speed)
        flying = true
        frames.trySend(Unit)
    }

    private fun clearFlight() {
        generation++
        flying = false
        dragging = false
        pending = null
        progress = 0f
        center = null
        state.value = null
    }

    internal fun acknowledge(event: CommitEvent, selected: String?) {
        if (pending != event) return
        // A successful call may return before Compose observes the published VM.
        // Keep the local center until bind sees it. Failures revert to the real VM.
        val visible = if (event.track == MotionTrack.Tabs) tabId else spaceId
        if (selected != event.id || selected == visible) clearFlight()
    }

    private fun arrive(current: FlightState) {
        flying = false
        val id = current.targetId
        if (id == origin) return clearFlight()
        progress = 0f
        state.value = triplet(current.track, id, 0f)
        val event = CommitEvent(current.track, id, current.generation)
        pending = event
        commits.trySend(event)
    }

    override fun onScroll(delta: ScrollDelta) {
        scroll.consume(delta, density)
        if (scroll.follower.moving) frames.trySend(Unit)
    }

    internal fun resetScroll() {
        scroll.reset()
        shrink = 0f
    }

    internal fun pull(fraction: Float) {
        drawer.snap(fraction.coerceIn(0f, 1f))
        drawerProgress = drawer.value
    }

    internal fun settleDrawer(speed: Float = 0f, open: Boolean = drawer.value + speed * .18f > .5f) {
        drawer.launch(if (open) 1f else 0f, speed)
        frames.trySend(Unit)
    }

    override fun onBackProgress(progress: Float) {
        prediction.snap(progress.coerceIn(0f, 1f))
        backProgress = prediction.value
    }

    override fun onBackCancelled() {
        prediction.target = 0f
        frames.trySend(Unit)
    }

    override fun onBackInvoked() {
        if (back.value) dismiss()
        onBackProgress(0f)
    }

    internal fun advance(seconds: Float): Boolean {
        if (!seconds.isFinite()) return flying || scroll.follower.moving || drawer.moving || prediction.moving
        val dt = seconds.coerceIn(0f, MAX_FRAME_DELTA_SECONDS)
        if (flying) {
            val current = checkNotNull(state.value)
            progress = page.advance(dt, stiffness, dampingRatio).coerceIn(
                if (current.previousId == null) 0f else -1f,
                if (current.nextId == null) 0f else 1f,
            )
            if (page.moving) state.value = current.copy(progress = progress) else arrive(current)
        }
        // Keep the scroll-shrink follower critically damped for monotonic capsule scaling.
        shrink = scroll.follower.advance(dt, stiffness, 1f)
        drawerProgress = drawer.advance(dt, stiffness, dampingRatio).coerceIn(0f, 1f)
        backProgress = prediction.advance(dt, stiffness, dampingRatio).coerceIn(0f, 1f)
        return flying || scroll.follower.moving || drawer.moving || prediction.moving
    }

    internal suspend fun runFrames() {
        for (request in frames) {
            var lastFrameNanos = Long.MIN_VALUE
            do {
                val now = withFrameNanos { it }
                val dt = if (lastFrameNanos == Long.MIN_VALUE) 0f else clampFrameDeltaSeconds(lastFrameNanos, now)
                lastFrameNanos = now
                val more = advance(dt)
            } while (more)
        }
    }
}
