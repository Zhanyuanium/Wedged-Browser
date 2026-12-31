package app.doubao.wedged.motion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import app.doubao.wedged.core.*
import app.doubao.wedged.ui.COLLAPSE_DRAG_THRESHOLD_DP
import app.doubao.wedged.ui.DEFAULT_SIDEBAR_WIDTH_DP
import app.doubao.wedged.ui.MAX_SIDEBAR_WIDTH_DP
import app.doubao.wedged.ui.MIN_SIDEBAR_WIDTH_DP
import app.doubao.wedged.ui.resolveVerticalToolbarTarget
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

internal const val MAX_FRAME_DELTA_SECONDS = 0.05f
internal const val NEW_TAB_SENTINEL_ID = "__wedged_new_tab__"

internal fun clampFrameDeltaSeconds(previousFrameNanos: Long, frameTimeNanos: Long): Float =
    ((frameTimeNanos - previousFrameNanos).coerceAtLeast(0L) * 1e-9f).coerceAtMost(MAX_FRAME_DELTA_SECONDS)

internal data class CommitEvent(val track: MotionTrack, val id: String, val generation: Long)

/** Main-thread, window-local. Positive drag and release velocity travel towards Next. */
class BrowserMotionController : MotionController {
    private val state = MutableStateFlow<FlightState?>(null)
    override val flight = state.asStateFlow()
    internal var activeFlight by mutableStateOf<FlightState?>(null)
        private set

    private fun publishFlight(next: FlightState?) {
        activeFlight = next
        state.value = next
    }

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
    private var multiStepDrag = false
    private var dragging = false
    private var flying = false
    private var resizingSidebar by mutableStateOf(false)
    private var pulling by mutableStateOf(false)
    private var animating by mutableStateOf(false)
    private var dockRequested by mutableStateOf<Boolean?>(null)
    internal val lifted get() = dockRequested != true
    internal val initialized get() = dockRequested != null
    internal val isDragging: Boolean get() = dragging
    internal val isFlying: Boolean get() = flying

    private val page = Spring()
    private val scroll = ScrollShrink()
    private val drawer = Spring()
    private var highAnchor = 1f
    private var pullOrigin = 0f
    private val prediction = Spring()
    private val pose = Spring(1f)
    private val sidebarWidth = Spring(DEFAULT_SIDEBAR_WIDTH_DP)
    private val toolbarMorph = Spring(0f)
    private val editSpring = Spring(0f)
    private val forwardSpring = Spring(0f)

    internal var density = 1f
    internal var stiffness = 500f
    internal var dampingRatio = 1f

    // Publish identity and position in the same Compose snapshot.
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
    internal var poseProgress by mutableFloatStateOf(1f)
        private set
    internal var sidebarWidthDp by mutableFloatStateOf(DEFAULT_SIDEBAR_WIDTH_DP)
        private set
    internal var verticalToolbarLatched by mutableStateOf(false)
        private set
    internal var toolbarMorphProgress by mutableFloatStateOf(0f)
        private set
    internal var editProgress by mutableFloatStateOf(0f)
        private set
    internal var forwardProgress by mutableFloatStateOf(0f)
        private set
    internal var lastInputIsTouch by mutableStateOf(true)
        private set

    internal val isMotionSettled: Boolean
        get() = !animating && !pulling && !resizingSidebar && activeFlight == null && backProgress == 0f

    private fun requestFrame() {
        animating = true
        frames.trySend(Unit)
    }

    internal fun recordPointerKind(isTouch: Boolean) {
        if (lastInputIsTouch != isTouch) {
            lastInputIsTouch = isTouch
        }
    }

    internal fun bind(tabs: List<String>, selectedTab: String?, spaces: List<String>, selectedSpace: String?) {
        tabIds = tabs
        spaceIds = spaces
        tabId = selectedTab
        spaceId = selectedSpace
        val current = activeFlight ?: return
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
        val editTarget = if (focused) 1f else 0f
        if (editSpring.target != editTarget) {
            editSpring.target = editTarget
            requestFrame()
        }
    }

    internal fun syncAuxTargets(wide: Boolean, collapsed: Boolean, canGoForward: Boolean, high: Float = 1f) {
        if (highAnchor != high) {
            highAnchor = high
            if (drawer.target > 1f || drawer.value > high) {
                drawer.snap(if (drawer.target > 1f) high else drawer.target)
                drawerProgress = drawer.value
            }
        }
        val docked = wide && !collapsed
        if (!resizingSidebar) {
            if (dockRequested == null || !wide && poseProgress < 1f) {
                dockRequested = docked
                drawer.snap(if (docked) 1f else 0f)
                pose.snap(if (docked) 0f else 1f)
                drawerProgress = drawer.value
                poseProgress = pose.value
                pulling = false
            } else if (docked != dockRequested) {
                if (docked) dock() else collapseSidebar()
            }
            updateRail(docked)
        }
        val fwTarget = if (canGoForward) 1f else 0f
        if (forwardSpring.target != fwTarget) {
            forwardSpring.target = fwTarget
            requestFrame()
        }
    }

    private fun updateRail(docked: Boolean) {
        verticalToolbarLatched = resolveVerticalToolbarTarget(sidebarWidth.value, verticalToolbarLatched, docked)
        val target = if (verticalToolbarLatched) 1f else 0f
        if (toolbarMorph.target != target) {
            toolbarMorph.target = target
            requestFrame()
        }
    }

    internal fun dock() {
        dockRequested = true
        pulling = false
        if (drawer.value <= 0f) {
            pose.snap(0f)
            poseProgress = 0f
        }
        pose.target = 0f
        if (drawer.value > 1f) drawer.snap(1f)
        drawer.target = 1f
        scroll.follower.target = 0f
        updateRail(true)
        requestFrame()
    }

    private fun collapseSidebar() {
        dockRequested = false
        drawer.target = 0f
        updateRail(false)
        requestFrame()
    }

    internal fun beginSidebarResize() {
        resizingSidebar = true
    }

    internal fun dragSidebarTo(rawWidthDp: Float, collapsible: Boolean): Boolean {
        resizingSidebar = true
        val willCollapse = collapsible && rawWidthDp < COLLAPSE_DRAG_THRESHOLD_DP
        if (willCollapse && dockRequested == false) return true
        sidebarWidth.snap(rawWidthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP))
        sidebarWidthDp = sidebarWidth.value
        if (willCollapse) {
            collapseSidebar()
        } else if (lifted || drawer.target != 1f) {
            // Once the edge drag crosses the threshold, track the pointer
            // directly. Do not trail its width with a second opening spring.
            if (drawer.value == 0f || pose.value == 0f) {
                pose.snap(0f)
                poseProgress = 0f
                drawer.snap(1f)
                drawerProgress = 1f
            }
            dock()
        } else {
            updateRail(true)
        }
        return willCollapse
    }

    internal fun endSidebarResize(collapsed: Boolean) {
        if (!resizingSidebar) return
        resizingSidebar = false
        if (collapsed) {
            if (!lifted) collapseSidebar()
            sidebarWidth.target = DEFAULT_SIDEBAR_WIDTH_DP
            requestFrame()
        } else dock()
    }

    private fun triplet(track: MotionTrack, id: String, offset: Float): FlightState {
        center = track to id
        val index = ids.indexOf(id)
        return FlightState(track, ids.getOrNull(index - 1), id, ids.getOrNull(index + 1),
            offset, 0, generation)
    }

    override fun begin(track: MotionTrack, source: InputSource, direction: Int, stridePx: Float) {
        beginTrack(track, source, direction, stridePx, multiStep = false)
    }

    internal fun beginTrack(
        track: MotionTrack,
        source: InputSource,
        direction: Int,
        stridePx: Float,
        multiStep: Boolean,
    ) {
        if (source == InputSource.Wheel || !stridePx.isFinite() || stridePx <= 0f || dragging) return
        val previous = activeFlight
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
        multiStepDrag = multiStep
        if (scroll.follower.target > 0f || shrink > 0f) {
            scroll.follower.target = 0f
            requestFrame()
        }
        grabbedTarget = previous?.flightTarget ?: 0
        reversalFrom = 0
        page.snap(progress)
        publishFlight(triplet(track, start, progress))
        if (direction != 0) resolveDirection(direction)
    }

    /**
     * Notched mouse wheel stepping: each notch advances exactly one item along [track] (Doc 07 §4).
     */
    internal fun stepByWheel(track: MotionTrack, stepDirection: Int) {
        val dir = stepDirection.sign
        if (dir == 0 || dragging) return
        val previous = activeFlight
        if (previous != null && previous.track != track) return
        ids = if (track == MotionTrack.Tabs) tabIds else spaceIds
        // Wheel notches accumulate from the destination, even when reversing a flight.
        val baseId = previous?.targetId ?: (if (track == MotionTrack.Tabs) tabId else spaceId) ?: return
        val baseIndex = ids.indexOf(baseId)
        if (baseIndex < 0) return
        val destination = ids.getOrNull(baseIndex + dir) ?: return
        if (destination == NEW_TAB_SENTINEL_ID) return
        if (previous == null || pending != null) origin = baseId
        val offset = if (previous != null && flying) progress - previous.flightTarget else 0f
        pending = null
        generation++
        progress = offset
        page.snap(offset)
        publishFlight(triplet(track, baseId, offset).copy(flightTarget = dir))
        page.launch(dir.toFloat(), 0f)
        flying = true
        requestFrame()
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
        val old = activeFlight ?: return
        val id = (if (target > 0) old.nextId else old.previousId) ?: return
        progress -= target
        page.snap(progress)
        publishFlight(triplet(old.track, id, progress))
    }

    override fun drag(deltaPx: Float) {
        if (!dragging || !deltaPx.isFinite() || deltaPx == 0f) return
        resolveDirection(deltaPx.sign.toInt())
        var current = activeFlight ?: return
        var nextProgress = progress + deltaPx / stride
        if (multiStepDrag) {
            while (nextProgress >= 1f) {
                val next = current.nextId ?: break
                nextProgress -= 1f
                current = triplet(current.track, next, nextProgress)
            }
            while (nextProgress <= -1f) {
                val prev = current.previousId ?: break
                nextProgress += 1f
                current = triplet(current.track, prev, nextProgress)
            }
        }
        progress = nextProgress.coerceIn(
            if (current.previousId == null) 0f else -1f,
            if (current.nextId == null) 0f else 1f,
        )
        page.snap(progress)
        publishFlight(current.copy(progress = progress))
    }

    override fun settle(velocityPxPerSecond: Float) {
        if (!dragging) return
        dragging = false
        val useMulti = multiStepDrag
        multiStepDrag = false
        var current = activeFlight ?: return
        val speed = if (velocityPxPerSecond.isFinite()) velocityPxPerSecond / stride else 0f
        if (useMulti && abs(speed) > 1.5f) {
            val extraSteps = (progress + speed * 0.1f).roundToInt().coerceIn(-3, 3)
            var remaining = extraSteps
            while (remaining > 1) {
                val next = current.nextId ?: break
                progress -= 1f
                current = triplet(current.track, next, progress)
                remaining--
            }
            while (remaining < -1) {
                val prev = current.previousId ?: break
                progress += 1f
                current = triplet(current.track, prev, progress)
                remaining++
            }
            page.snap(progress)
        }
        val projected = progress + speed * .18f
        val target = when {
            // A fast re-grab returning toward center must cross it physically before
            // velocity alone can carry the flight to the opposite neighbor.
            reversalFrom != 0 && progress * reversalFrom >= 0f && projected * reversalFrom < 0f -> 0
            projected > .5f && current.nextId != null -> 1
            projected < -.5f && current.previousId != null -> -1
            else -> 0
        }
        publishFlight(current.copy(flightTarget = target))
        page.launch(target.toFloat(), speed)
        flying = true
        requestFrame()
    }

    private fun clearFlight() {
        generation++
        flying = false
        dragging = false
        multiStepDrag = false
        pending = null
        progress = 0f
        center = null
        publishFlight(null)
    }

    internal fun acknowledge(event: CommitEvent, selected: String?) {
        if (pending != event) return
        if (event.id == NEW_TAB_SENTINEL_ID) {
            clearFlight()
            return
        }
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
        publishFlight(triplet(current.track, id, 0f))
        val event = CommitEvent(current.track, id, current.generation)
        pending = event
        commits.trySend(event)
    }

    override fun onScroll(delta: ScrollDelta) {
        if (drawerProgress > 0f || editProgress > 0f) return
        scroll.consume(delta, density)
        if (scroll.follower.moving) requestFrame()
    }

    internal fun resetScroll() {
        scroll.reset()
        shrink = 0f
    }

    internal fun restoreMinimized() {
        scroll.resetTracking()
        scroll.follower.target = 0f
        requestFrame()
    }

    private fun lift() {
        if (pose.target == 1f) return
        if (drawer.value <= 0.01f) {
            pose.snap(1f)
            poseProgress = 1f
        } else {
            pose.target = 1f
            requestFrame()
        }
    }

    internal fun pull(fraction: Float) {
        if (!lifted) return
        lift()
        if (!pulling) pullOrigin = drawer.target
        pulling = true
        if (scroll.follower.target > 0f) {
            scroll.follower.target = 0f
            requestFrame()
        }
        drawer.snap(fraction.coerceIn(0f, highAnchor))
        drawerProgress = drawer.value
    }

    internal fun settleDrawer(speed: Float = 0f, open: Boolean? = null) {
        if (!lifted) return
        val projected = drawer.value + speed * .18f
        val target = when {
            open != null -> if (open) 1f else 0f
            // The first flick opens at the low stop. A long continuous pull
            // can still reach high without requiring the finger to lift.
            (if (pullOrigin < 0.5f) drawer.value else projected) > (1f + highAnchor) / 2f -> highAnchor
            projected > 0.5f || pullOrigin > 1f && drawer.value >= 1f -> 1f
            else -> 0f
        }
        pulling = false
        if (target > 0f) {
            lift()
            scroll.follower.target = 0f
        }
        drawer.launch(target, speed)
        requestFrame()
    }

    override fun onBackProgress(progress: Float) {
        prediction.snap(progress.coerceIn(0f, 1f))
        backProgress = prediction.value
    }

    override fun onBackCancelled() {
        prediction.target = 0f
        requestFrame()
    }

    override fun onBackInvoked() {
        if (back.value) dismiss()
        onBackProgress(0f)
    }

    internal fun spaceProgress() = if (activeFlight?.track == MotionTrack.Spaces) progress else 0f

    /**
     * Continuous global Space index aligned with `model.spaces`.
     */
    internal fun continuousSpaceIndex(spacesCount: Int, activeSpaceIndex: Int): Float {
        if (spacesCount <= 0) return 0f
        val currentFlight = activeFlight
        if (currentFlight == null || currentFlight.track != MotionTrack.Spaces) {
            return activeSpaceIndex.coerceIn(0, spacesCount - 1).toFloat()
        }
        val currentIdx = spaceIds.indexOf(currentFlight.currentId)
        if (currentIdx < 0) return activeSpaceIndex.coerceIn(0, spacesCount - 1).toFloat()
        return currentIdx + progress
    }

    internal fun advance(seconds: Float): Boolean {
        val activeBefore = flying || scroll.follower.moving || drawer.moving || prediction.moving ||
            pose.moving || sidebarWidth.moving || toolbarMorph.moving || editSpring.moving || forwardSpring.moving
        if (!seconds.isFinite()) return activeBefore
        val dt = seconds.coerceIn(0f, MAX_FRAME_DELTA_SECONDS)
        if (flying) {
            val current = checkNotNull(activeFlight)
            progress = page.advance(dt, stiffness, dampingRatio).coerceIn(
                if (current.previousId == null) 0f else -1f,
                if (current.nextId == null) 0f else 1f,
            )
            if (page.moving) publishFlight(current.copy(progress = progress)) else arrive(current)
        }
        // Keep the scroll-shrink follower critically damped for monotonic capsule scaling.
        shrink = scroll.follower.advance(dt, stiffness, 1f)
        // Spring overshoot at the low stop must not resize the list for a
        // handful of frames. Only a genuine second pull enters the high range.
        val limit = if (drawer.value > 1f || drawer.target > 1f) highAnchor else 1f
        drawerProgress = drawer.advance(dt, stiffness, dampingRatio).coerceIn(0f, limit)
        if (limit == 1f && drawer.value > 1f && drawer.target == 1f) drawer.snap(1f)
        backProgress = prediction.advance(dt, stiffness, dampingRatio).coerceIn(0f, 1f)
        if (lifted && !drawer.moving && drawer.value == 0f) pose.snap(1f)
        poseProgress = pose.advance(dt, stiffness, 1f).coerceIn(0f, 1f)
        sidebarWidthDp = sidebarWidth.advance(dt, stiffness, 0.92f)
            .coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
        toolbarMorphProgress = toolbarMorph.advance(dt, stiffness, 1f).coerceIn(0f, 1f)
        editProgress = editSpring.advance(dt, stiffness * 1.15f, 0.95f).coerceIn(0f, 1f)
        forwardProgress = forwardSpring.advance(dt, stiffness, 0.95f).coerceIn(0f, 1f)
        animating = flying || scroll.follower.moving || drawer.moving || prediction.moving ||
            pose.moving || sidebarWidth.moving || toolbarMorph.moving || editSpring.moving || forwardSpring.moving
        return animating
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
