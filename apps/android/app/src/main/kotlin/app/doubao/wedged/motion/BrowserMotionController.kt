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
internal const val NEW_SPACE_SENTINEL_ID = "__wedged_new_space__"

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
    private var multiStepDrag = false
    private var dragging = false
    private var flying = false
    private var resizingSidebar = false
    internal val isDragging: Boolean get() = dragging
    internal val isFlying: Boolean get() = flying

    private val page = Spring()
    private val scroll = ScrollShrink()
    private val drawer = Spring()
    private val prediction = Spring()
    private val widePanel = Spring(1f)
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
    internal var widePanelProgress by mutableFloatStateOf(1f)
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
        get() = !dragging && !flying && !resizingSidebar &&
            !scroll.follower.moving && !drawer.moving && !prediction.moving &&
            !widePanel.moving && !sidebarWidth.moving && !toolbarMorph.moving && !editSpring.moving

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
        val editTarget = if (focused) 1f else 0f
        if (editSpring.target != editTarget) {
            editSpring.target = editTarget
            frames.trySend(Unit)
        }
    }

    internal fun syncAuxTargets(wide: Boolean, collapsed: Boolean, canGoForward: Boolean) {
        val openTarget = if (!collapsed) 1f else 0f
        if (!resizingSidebar && widePanel.target != openTarget) {
            widePanel.target = openTarget
            frames.trySend(Unit)
        }
        val nextVertical = resolveVerticalToolbarTarget(
            sidebarWidthDp = sidebarWidth.value,
            currentlyVertical = verticalToolbarLatched,
            panelOpen = wide && !collapsed,
        )
        if (verticalToolbarLatched != nextVertical) {
            verticalToolbarLatched = nextVertical
        }
        val morphTarget = if (wide && nextVertical) 1f else 0f
        if (toolbarMorph.target != morphTarget) {
            toolbarMorph.target = morphTarget
            frames.trySend(Unit)
        }
        val fwTarget = if (canGoForward) 1f else 0f
        if (forwardSpring.target != fwTarget) {
            forwardSpring.target = fwTarget
            frames.trySend(Unit)
        }
    }

    internal fun beginSidebarResize() {
        resizingSidebar = true
    }

    internal fun dragSidebarTo(rawWidthDp: Float, collapsible: Boolean): Boolean {
        resizingSidebar = true
        val willCollapse = collapsible && rawWidthDp < COLLAPSE_DRAG_THRESHOLD_DP
        val clamped = rawWidthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
        sidebarWidth.snap(clamped)
        sidebarWidthDp = clamped
        val openTarget = if (willCollapse) 0f else 1f
        if (widePanel.target != openTarget) {
            widePanel.target = openTarget
        }
        val nextVertical = resolveVerticalToolbarTarget(
            sidebarWidthDp = clamped,
            currentlyVertical = verticalToolbarLatched,
            panelOpen = !willCollapse,
        )
        verticalToolbarLatched = nextVertical
        toolbarMorph.target = if (nextVertical) 1f else 0f
        frames.trySend(Unit)
        return willCollapse
    }

    internal fun endSidebarResize(collapsed: Boolean) {
        resizingSidebar = false
        if (collapsed) {
            widePanel.target = 0f
            verticalToolbarLatched = false
            toolbarMorph.target = 0f
            sidebarWidth.target = DEFAULT_SIDEBAR_WIDTH_DP
        } else {
            widePanel.target = 1f
            sidebarWidth.target = sidebarWidthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
        }
        frames.trySend(Unit)
    }

    internal fun animateSidebarWidthTo(widthDp: Float) {
        val clamped = widthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
        widePanel.target = 1f
        sidebarWidth.target = clamped
        val nextVertical = resolveVerticalToolbarTarget(clamped, verticalToolbarLatched, panelOpen = true)
        verticalToolbarLatched = nextVertical
        toolbarMorph.target = if (nextVertical) 1f else 0f
        frames.trySend(Unit)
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
        multiStepDrag = multiStep
        if (scroll.follower.target > 0f || shrink > 0f) {
            scroll.follower.target = 0f
            frames.trySend(Unit)
        }
        grabbedTarget = previous?.flightTarget ?: 0
        reversalFrom = 0
        page.snap(progress)
        state.value = triplet(track, start, progress)
        if (direction != 0) resolveDirection(direction)
    }

    /**
     * Notched mouse wheel stepping: each notch advances exactly one item along [track] (Doc 07 §4).
     */
    internal fun stepByWheel(track: MotionTrack, stepDirection: Int) {
        val dir = stepDirection.sign
        if (dir == 0 || dragging) return
        val previous = state.value
        if (previous != null && previous.track != track) return
        val available = if (track == MotionTrack.Tabs) tabIds else spaceIds
        // Exclude virtual creation sentinels from accidental wheel stepping unless explicitly desired;
        // keep real Spaces/Tabs crisp per notch.
        val realAvailable = available.filter { it != NEW_TAB_SENTINEL_ID && it != NEW_SPACE_SENTINEL_ID }
        if (realAvailable.size <= 1) return
        ids = realAvailable
        var baseId = previous?.currentId?.takeIf { it in ids }
            ?: (if (track == MotionTrack.Tabs) tabId else spaceId)?.takeIf { it in ids }
            ?: return
        var baseOffset = if (previous != null && previous.currentId in ids) progress else 0f
        if (previous != null && previous.flightTarget == dir) {
            val rebased = if (dir > 0) previous.nextId else previous.previousId
            if (rebased != null && rebased in ids) {
                baseId = rebased
                baseOffset -= dir
            }
        }
        val currentTriplet = triplet(track, baseId, baseOffset)
        val destination = (if (dir > 0) currentTriplet.nextId else currentTriplet.previousId) ?: return
        if (previous == null || pending != null) origin = baseId
        pending = null
        generation++
        val target = dir
        progress = baseOffset
        page.snap(baseOffset)
        state.value = currentTriplet.copy(flightTarget = target, generation = generation)
        page.launch(target.toFloat(), 0f)
        flying = true
        frames.trySend(Unit)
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
        var current = state.value ?: return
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
        state.value = current.copy(progress = progress)
    }

    override fun settle(velocityPxPerSecond: Float) {
        if (!dragging) return
        dragging = false
        val useMulti = multiStepDrag
        multiStepDrag = false
        var current = state.value ?: return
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
        state.value = current.copy(flightTarget = target)
        page.launch(target.toFloat(), speed)
        flying = true
        frames.trySend(Unit)
    }

    private fun clearFlight() {
        generation++
        flying = false
        dragging = false
        multiStepDrag = false
        pending = null
        progress = 0f
        center = null
        state.value = null
    }

    internal fun acknowledge(event: CommitEvent, selected: String?) {
        if (pending != event) return
        // Sentinels (new tab / new space) or failed commits clear local flight immediately once handled.
        if (event.id == NEW_TAB_SENTINEL_ID || event.id == NEW_SPACE_SENTINEL_ID) {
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

    internal fun restoreMinimized() {
        scroll.reset()
        scroll.follower.target = 0f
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

    /**
     * Continuous global Space index aligned with `model.spaces` (plus trailing new-space slot).
     */
    internal fun continuousSpaceIndex(spacesCount: Int, activeSpaceIndex: Int): Float {
        if (spacesCount <= 0) return 0f
        val currentFlight = state.value
        if (currentFlight == null || currentFlight.track != MotionTrack.Spaces) {
            return activeSpaceIndex.coerceIn(0, spacesCount - 1).toFloat()
        }
        val currentIdx = spaceIds.indexOf(currentFlight.currentId)
        if (currentIdx < 0) return activeSpaceIndex.coerceIn(0, spacesCount - 1).toFloat()
        return currentIdx + progress
    }

    internal fun advance(seconds: Float): Boolean {
        val activeBefore = flying || scroll.follower.moving || drawer.moving || prediction.moving ||
            widePanel.moving || sidebarWidth.moving || toolbarMorph.moving || editSpring.moving || forwardSpring.moving
        if (!seconds.isFinite()) return activeBefore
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
        widePanelProgress = widePanel.advance(dt, stiffness, dampingRatio).coerceIn(0f, 1f)
        sidebarWidthDp = sidebarWidth.advance(dt, stiffness, 0.92f)
            .coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
        toolbarMorphProgress = toolbarMorph.advance(dt, stiffness * 0.85f, 0.94f).coerceIn(0f, 1f)
        editProgress = editSpring.advance(dt, stiffness * 1.15f, 0.95f).coerceIn(0f, 1f)
        forwardProgress = forwardSpring.advance(dt, stiffness, 0.95f).coerceIn(0f, 1f)
        return flying || scroll.follower.moving || drawer.moving || prediction.moving ||
            widePanel.moving || sidebarWidth.moving || toolbarMorph.moving || editSpring.moving || forwardSpring.moving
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
