package app.doubao.wedged.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import app.doubao.wedged.core.*
import app.doubao.wedged.core.AddressAnchor.*
import app.doubao.wedged.isExternalHtmlViewIntent
import app.doubao.wedged.motion.BrowserMotionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChromeTest {
    private val narrow = Stage(412f, 900f, 1f, 24f, 32f, 40f, 36f, false)

    private fun Stage.frame(
        open: Float = 0f,
        shrink: Float = 0f,
        morph: Float = 0f,
        forward: Float = 0f,
        pose: Float = if (lifted) 1f else 0f,
        mergedRow: BoxRect? = null,
    ) = resolveLayout(open, 0f, shrink, morph, forward, 0f, 0f, mergedRow, 2_000f, pose)

    private fun tabWithAddress(url: String) = TabNode(
        id = "tab-1", spaceId = "space-1", orderKey = "a", title = url, url = url,
        isPinned = false, isActive = true, isLoading = false, canGoBack = false, canGoForward = false,
        isMuted = false, isAudible = false, memoryTier = TabMemoryTier.Active, blockedCount = 0,
        isLocalProject = false, lastActiveUnixMs = 1L, depth = 0,
    )

    @Test fun localAddressesHideFileUrisAndInternalDocumentHosts() {
        val file = "file:///storage/emulated/0/Download/report.html"
        assertEquals("report.html", formatDisplayAddress(file, file))
        assertEquals("my report.html", formatDisplayAddress(null, "FILE:///Download/my%20report.html"))
        assertEquals("file:///", formatDisplayAddress(null, "file:///"))

        val url = "https://single-d75764d9-657e-4a10-b96c-5b0f74123456.local.androidplatform.net/document"
        val tab = tabWithAddress(url).copy(title = url.removePrefix("https://"))
        val short = formatDisplayAddress(url, null)
        assertEquals("本地文件", short)
        assertEquals("本地文件", tab.displayTitle(short))
        assertEquals("report.html", tab.displayTitle(formatDisplayAddress(url, file)))
        assertEquals("demo.html", formatDisplayAddress(url, "demo.html"))
        assertEquals("本地文件", formatDisplayAddress("https://local.androidplatform.net/", null))
        assertEquals("my page.html", formatDisplayAddress("https://app.local.androidplatform.net/my%20page.html?q", null))
        assertFalse(isInternalLocalVirtualHost("notlocal.androidplatform.net"))
    }

    @Test fun shortOriginAndTitleFallbackNeverChangeTheEditingUrl() {
        val url = "https://www.example.com:8080/docs/guide?q=long#section"
        val short = formatDisplayAddress(url, null)
        assertEquals("example.com:8080", short)
        assertEquals("example.com", formatDisplayAddress("http://www.example.com:80/a/b?x=2#title", null))
        assertEquals("example.com", formatDisplayAddress("https://example.com:443/path", null))
        assertEquals("my file.html", formatDisplayAddress("file:///tmp/my%20file.html?x=1", null))
        assertEquals("Report", formatDisplayAddress(url, "Report"))
        assertEquals("", formatDisplayAddress("about:blank", null))

        val tab = tabWithAddress(url)
        for (title in listOf("", "about:blank", url, url.removePrefix("https://"))) {
            assertEquals(short, tab.copy(title = title).displayTitle(short))
        }
        assertEquals("Guide", tab.copy(title = "Guide").displayTitle(short))
        val space = Space(
            id = tab.spaceId, name = "Home", iconGlyph = "", accentHex = "#4568C4", orderKey = "a",
            pinnedTabs = emptyList(), treeTabs = listOf(tab),
        )
        val vm = emptyViewModel().copy(spaces = listOf(space))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val session = BrowserSession(
                PlatformServices(FakeCoreService(vm)), "Wedged", BrowserMotionController(), scope, mutableStateOf(vm),
            )
            session.edit()
            assertEquals(url, session.query.text)
            assertEquals(url.length, session.query.selection.length)
        } finally {
            scope.cancel()
        }
    }

    @Test fun liftedMergedAddressFollowsTheMovingRowWithoutCrossingThePanelEdge() {
        for (width in listOf(412f, 1100f)) for (position in AddressBarPosition.entries) {
            val stage = narrow.copy(
                width = width, collapsed = true, position = position, style = AddressBarStyle.Integrated,
            )
            val rest = stage.frame().restRect
            val panel = stage.frame(open = 1f).panelRect
            val rowHeight = stage.mergedRowHeightPx
            val topAddress = position == AddressBarPosition.Top
            val first = if (topAddress) stage.safeTopPx else panel.top + 26f
            val last = if (topAddress) panel.bottom - 26f - rowHeight else stage.toolbarTopY - 10f - rowHeight
            for (rowTop in listOf(first, last)) {
                val row = BoxRect(
                    panel.left + stage.outerPadPx, rowTop, panel.width - 2f * stage.outerPadPx, rowHeight,
                )
                assertEquals(rest, stage.frame(mergedRow = row).addressRect)
                assertEquals(row, stage.frame(open = 1f, mergedRow = row).addressRect)
                // The shorter low panel takes a larger fraction of its travel
                // to cover the stationary capsule. Test both sides of contact.
                val contact = if (topAddress) rest.bottom else stage.height - rest.top
                val growth = if (topAddress) rowHeight - rest.height else 0f
                val covered = (contact + 24f * stage.density) / (stage.pullDistance - growth)
                assertEquals(rest.top, stage.frame(open = covered / 2f, mergedRow = row).addressRect.top, 0.001f)
                for (open in listOf(covered, 0.45f, 0.75f)) {
                    val frame = stage.frame(open = open, mergedRow = row)
                    val bar = frame.addressRect
                    val dy = frame.panelTranslationY
                    val message = "$position width=$width rowTop=$rowTop open=$open"
                    assertTrue(message, bar.top >= panel.top + dy - 0.001f)
                    assertTrue(message, bar.bottom <= panel.bottom + dy + 0.001f)
                    val movingTop = row.top + dy
                    val reached = (movingTop - rest.top) * stage.pullSign >= 0f
                    assertEquals(message, if (reached) movingTop else rest.top, bar.top, 0.001f)
                }
            }
        }
    }

    @Test fun collapsedWideSidebarCoversPhysicalEdgeAndKeepsGripClearOfCutout() {
        val density = 3f
        val geo = computeWideSidebarHandleGeometry(
            webStartInsetPx = 0f,
            safeLeftInsetPx = 136f,
            systemGestureLeftPx = 90f,
            viewportHeightPx = 1224f,
            density = density,
        )
        assertEquals(0f, geo.touchLeftPx, 0f)
        assertEquals(232f, geo.touchRightPx, 0f)
        assertEquals(342f, geo.topPx, 0f)
        assertEquals(540f, geo.heightPx, 0f)
        assertTrue(geo.touchLeftPx < 2f && 2f < geo.touchRightPx)
        assertTrue(geo.topPx < 595f && 595f < geo.topPx + geo.heightPx)

        // These are the exact integer bounds passed to the platform Rect constructor.
        val bounds = requireNotNull(geo.exclusionBounds)
        assertEquals(IntRect(0, 342, 232, 882), bounds)
        assertTrue(bounds.contains(IntOffset(2, 595)))
        assertTrue(bounds.height <= 600)
        val indicatorCenterXPx = geo.touchLeftPx + geo.indicatorStartInBoxPx + 2f * density
        assertEquals(166f, indicatorCenterXPx, 0f)
    }

    @Test fun expandedWideSidebarTracksTheDividerAndReleasesTheSystemEdge() {
        val geo = computeWideSidebarHandleGeometry(
            webStartInsetPx = 980f,
            safeLeftInsetPx = 136f,
            systemGestureLeftPx = 90f,
            viewportHeightPx = 1224f,
            density = 3f,
        )
        assertEquals(932f, geo.touchLeftPx, 0f)
        assertEquals(1028f, geo.touchRightPx, 0f)
        assertEquals(42f, geo.indicatorStartInBoxPx, 0f)
        assertNull(geo.exclusionRect)
    }

    @Test fun wideSidebarCoversTheGestureInsetThroughTheEdgeThresholdInShortWindows() {
        val geo = computeWideSidebarHandleGeometry(
            webStartInsetPx = 150f,
            safeLeftInsetPx = 0f,
            systemGestureLeftPx = 90f,
            viewportHeightPx = 400f,
            density = 3f,
        )
        assertEquals(0f, geo.touchLeftPx, 0f)
        assertEquals(400f, geo.heightPx, 0f)
        assertEquals(IntRect(0, 0, 198, 400), geo.exclusionBounds)
    }

    @Test fun closedSidebarUsesTheSameLiftTravelAndFixedBottomButtonsAsNarrow() {
        for (width in listOf(412f, 1100f)) for (position in AddressBarPosition.entries) {
            val stage = narrow.copy(width = width, collapsed = true, position = position)
            val rest = stage.frame()
            val pulled = stage.frame(open = 37f / stage.pullDistance)
            val open = stage.frame(open = 1f)
            assertEquals(rest.toolbar.back, open.toolbar.back)
            assertEquals(rest.toolbar.more, open.toolbar.more)
            assertEquals(stage.toolbarTopY, rest.toolbar.more.top, 0f)
            assertEquals(stage.toolbarTopY, rest.toolbar.back.top, 0f)
            assertEquals(0f, open.webStartInsetPx, 0f)
            assertEquals(stage.pullDistance, open.panelRect.height + 24f, 0f)
            assertEquals(37f * stage.pullSign, pulled.panelTranslationY - rest.panelTranslationY, 0.001f)
            if (stage.wide) {
                assertEquals(420f, rest.toolbar.more.right - rest.toolbar.back.left, 0f)
                assertEquals(440f, open.panelRect.width, 0f)
                assertEquals(width / 2f, open.panelRect.centerX, 0f)
            }
            if (position == AddressBarPosition.Top) {
                assertEquals(stage.safeTopPx, rest.addressRect.top, 0f)
                assertEquals(stage.toolbarTopY, rest.toolbar.horizontalStrip.top, 0f)
                assertEquals(1f, rest.toolbar.horizontalStripAlpha, 0f)
                if (stage.wide) assertEquals(420f, rest.addressRect.width, 0f)
            }
        }
    }

    @Test fun rootRailTracksPanelTranslationDuringBothDirectionsOfSidebarTravel() {
        val wide = narrow.copy(width = 1100f, sidebarWidthDp = 380f, safeLeftInsetPx = 40f)
        for (position in AddressBarPosition.entries) {
            val stage = wide.copy(position = position)
            val docked = stage.frame(open = 1f, morph = 1f, forward = 1f).toolbar
            for (open in listOf(1f, 0.8f, 0.5f, 0.1f, 0f, 0.25f, 0.75f, 1f)) {
                val frame = stage.frame(open = open, morph = 1f, forward = 1f)
                val toolbar = frame.toolbar
                val railX = docked.verticalStrip.left + frame.panelTranslationX
                assertEquals(railX, toolbar.verticalStrip.left, 0.001f)
                assertEquals(railX, toolbar.forward.left, 0.001f)
                assertEquals(open, toolbar.verticalStripAlpha, 0.001f)
                assertEquals(open, toolbar.forwardFactor, 0.001f)
                val handover = stage.frame(open = open, morph = 0.5f).toolbar
                assertEquals(handover.verticalStrip.left, handover.horizontalStrip.left, 0.001f)
                assertEquals(handover.verticalStrip.width, handover.horizontalStrip.width, 0.001f)
                val horizontal = stage.frame(open = open).toolbar
                assertEquals(horizontal.back.right + 6f, horizontal.horizontalStrip.left, 0.001f)
                assertEquals(horizontal.more.left - 6f, horizontal.horizontalStrip.right, 0.001f)
            }
            val closed = stage.frame().toolbar
            assertEquals(closed.back, stage.frame(morph = 1f).toolbar.back)
            assertEquals(closed.more, stage.frame(morph = 1f).toolbar.more)
        }
    }

    @Test fun forwardOnlyRetreatsTheRailTopAndNeverMovesTheLensOrTrack() {
        val wide = narrow.copy(width = 1100f, sidebarWidthDp = 380f)
        val baseline = wide.frame(open = 1f, morph = 1f).toolbar
        assertEquals(76f, baseline.columnWidthPx, 0f)
        assertEquals(60f, baseline.verticalStrip.width, 0f)
        assertEquals(0f, baseline.stripShellAlpha, 0f)
        val center = baseline.verticalStrip.top + baseline.lensCenterY
        for (fw in listOf(0f, 0.5f, 1f)) {
            val toolbar = wide.frame(open = 1f, morph = 1f, forward = fw).toolbar
            assertEquals(center, toolbar.verticalStrip.top + toolbar.lensCenterY, 0f)
            assertEquals(baseline.verticalStrip.bottom, toolbar.verticalStrip.bottom, 0f)
            assertEquals(baseline.verticalStrip.top + 54f * fw, toolbar.verticalStrip.top, 0f)
        }
        val landing = wide.frame(open = 1f, morph = 1f, pose = 0.25f)
        assertTrue(landing.toolbar.useVerticalStrip)
        assertTrue(landing.panelRect.left > 0f)
        assertEquals(285f, landing.webStartInsetPx, 0.001f)
    }

    @Test fun restingAndMinimizedShareOneTextCapWithSeparateDocumentInsets() {
        for (width in listOf(824f, 2200f)) for (position in AddressBarPosition.entries) {
            val stage = narrow.copy(
                width = width, height = 1800f, density = 2f, top = 80f, bottom = 72f,
                position = position, collapsed = true,
            )
            val rest = stage.frame()
            val mini = stage.frame(shrink = 1f)
            for (i in 0..20) assertEquals(rest.textSlotWidthPx, stage.frame(shrink = i / 20f).textSlotWidthPx, 0f)
            assertEquals(rest.restRect.width - 168f, rest.textSlotWidthPx, 0f)
            assertEquals(rest.textSlotWidthPx * MINI_TEXT_SCALE + 44f, mini.addressRect.width, 0.001f)
            val top = position == AddressBarPosition.Top
            assertEquals((if (top) 94 else 40) to 90, stage.documentInsets(0f))
            assertEquals(if (top) 72 to 36 else 40 to 68, stage.documentInsets(1f))
            if (stage.wide) {
                val docked = stage.copy(collapsed = false)
                assertEquals(40 to 36, docked.documentInsets(0f))
                assertEquals(40 to 36, docked.documentInsets(1f))
            }
        }
    }

    @Test fun onlyTheFullyOpenIntegratedPanelOwnsTheAddressOutsideEditing() {
        for (width in listOf(408f, 997f)) for (collapsed in listOf(true, false)) {
            val stage = narrow.copy(width = width, collapsed = collapsed, style = AddressBarStyle.Integrated)
            assertFalse(stage.frame(open = 0.99f).addressInPane)
            assertTrue(stage.frame(open = 1f).addressInPane)
            assertTrue(stage.frame(open = stage.highAnchor).addressInPane)
            assertFalse(stage.copy(style = AddressBarStyle.Independent).frame(open = 1f).addressInPane)
            assertFalse(stage.resolveLayout(1f, 0.01f, 0f, 0f, 0f, 0f, 0f, null, 128f).addressInPane)
        }
    }

    @Test fun narrowCapsulesUseOneMarginAndDoNotShrinkTheOpenPanel() {
        for (position in AddressBarPosition.entries) for (inset in listOf(0f, 10f, 24f, 36f)) {
            val stage = narrow.copy(position = position, bottom = inset)
            val toolbar = stage.frame().toolbar
            val margin = maxOf(14f, inset)
            assertEquals(margin, toolbar.back.left, 0f)
            assertEquals(margin, stage.width - toolbar.more.right, 0f)
            assertEquals(margin, stage.height - toolbar.more.bottom, 0f)
            assertEquals(stage.width, stage.frame(open = 1f).panelRect.width, 0f)
        }
    }

    @Test fun bottomMarginIsIndependentOfRotationAndAddressPosition() {
        for (position in AddressBarPosition.entries) for (width in listOf(1224f, 2992f)) {
            val stage = narrow.copy(width = width, height = 4216f - width, density = 3f,
                top = 144f, bottom = 72f, collapsed = true, position = position)
            val toolbar = stage.frame().toolbar
            assertEquals(72f, stage.height - toolbar.back.bottom, 0f)
            assertEquals(72f, stage.height - toolbar.more.bottom, 0f)
            if (!stage.wide) {
                assertEquals(72f, toolbar.back.left, 0f)
                assertEquals(72f, stage.width - toolbar.more.right, 0f)
            }
        }
    }

    @Test fun aRightCutoutDoesNotPadTheLeftSidebar() {
        for (left in listOf(0f, 130f)) {
            val stage = narrow.copy(width = 2992f, height = 1224f, density = 3f,
                safeLeftInsetPx = left, safeRightInsetPx = 130f - left)
            val open = stage.frame(open = 1f)
            assertEquals(30f + left, open.panelContentStartPaddingPx, 0f)
            assertEquals(852f + left, open.webStartInsetPx, 0f)
            assertEquals(852 + left.toInt(), stage.pageStart(1f, 0f, true))
            val rightCss = if (left == 0f) 44 else 0
            assertEquals(0 to rightCss, stage.documentSides(inspecting = false))
            assertEquals(0 to 0, stage.documentSides(inspecting = true))
            val collapsed = stage.copy(collapsed = true)
            assertEquals(0, collapsed.pageStart(0f, 1f, true))
            assertEquals((if (left > 0f) 44 else 0) to rightCss, collapsed.documentSides(inspecting = false))
        }
    }

    @Test fun directResizeDoesNotWaitForTheOpeningSpring() {
        val motion = BrowserMotionController()
        motion.syncAuxTargets(true, true, false)
        motion.beginSidebarResize()
        for (width in listOf(270f, 388f, 240f)) {
            assertFalse(motion.dragSidebarTo(width, true))
            assertEquals(1f, motion.drawerProgress, 0f)
            assertEquals(0f, motion.poseProgress, 0f)
            assertEquals(width, motion.sidebarWidthDp, 0f)
        }
        motion.endSidebarResize(false)
    }

    @Test fun railAndViewportShareTheSameLeadingEdgeDuringResize() {
        for (width in listOf(222f, 284f, 350f, 455f)) {
            val wide = narrow.copy(width = 1000f, sidebarWidthDp = width, safeLeftInsetPx = 43f)
            for (step in 0..10) {
                val open = step / 10f
                val frame = wide.frame(open = open, pose = 0f)
                assertEquals(frame.webStartInsetPx, wide.pageStart(open, 0f, true).toFloat(), 0.501f)
            }
        }
    }

    @Test fun liftedStopsIncludeControlsPinsAndThreeRowsInEitherOrientation() {
        for (width in listOf(408f, 997f)) for (height in listOf(408f, 997f)) {
            for (position in AddressBarPosition.entries) for (style in AddressBarStyle.entries) {
                val stage = narrow.copy(width = width, height = height, collapsed = true, position = position,
                    style = style, top = 28f, bottom = 24f)
                val low = stage.frame(open = 1f).panelRect
                val high = stage.frame(open = stage.highAnchor).panelRect
                val controls = if (position == AddressBarPosition.Top) 28f else 24f + 56f
                val address = if (style == AddressBarStyle.Integrated) 56f + 15f else 54f
                assertTrue(low.height - controls - 26f - address - 52f >= 3 * 44f + 6f)
                if (height > 900f) assertEquals(height * 0.4f, low.height, 0.001f)
                assertTrue(high.height >= low.height)
                if (position == AddressBarPosition.Top) assertEquals(height - 80f, high.bottom, 0.001f)
                else assertEquals(28f, high.top, 0.001f)
                val mid = stage.frame(open = (1f + stage.highAnchor) / 2f).panelRect
                assertEquals((low.height + high.height) / 2f, mid.height, 0.001f)
            }
        }
    }

    @Test fun liftedStopsSnapBothWaysAndCollapseWhenRoomRunsOut() {
        val motion = BrowserMotionController()
        motion.syncAuxTargets(false, false, false, high = 2.25f)
        fun release(from: Float, speed: Float, expected: Float) {
            motion.pull(from)
            motion.settleDrawer(speed)
            repeat(120) { motion.advance(1f / 60) }
            assertEquals(expected, motion.drawerProgress, 0f)
        }
        release(0.7f, 6f, 1f)
        release(1.8f, 0f, 2.25f)
        release(1.4f, 0f, 1f)
        release(1.9f, 0f, 2.25f)
        motion.syncAuxTargets(false, false, false, high = 1f)
        assertEquals(1f, motion.drawerProgress, 0f)
        release(0.3f, 0f, 0f)
    }

    @Test fun mergedDockedRowCutsOutItsWholeHeightBeforeTheFadeStarts() {
        assertEquals(EdgeMask(56f, 56f), edgeMask(200f, 56f, 24f, 0f))
        assertEquals(EdgeMask(56f, 57f), edgeMask(200f, 56f, 24f, 1f))
        assertEquals(EdgeMask(56f, 68f), edgeMask(200f, 56f, 24f, 12f))
        assertEquals(EdgeMask(56f, 80f), edgeMask(200f, 56f, 24f, 36f))
        assertEquals(88f, narrow.copy(addressLineHeightPx = 40f).mergedRowHeightPx, 0f)
        assertEquals(EdgeMask(0f, 8f), edgeMask(8f, 0f, 24f))
        assertEquals(EdgeMask(0f, 0f), edgeMask(0f, 0f, 24f))
    }

    @Test fun resizeWhileEditingExpandsInPlaceTowardPageNeverFlyingToWindowCenter() {
        val controller = BrowserMotionController()
        val wide = narrow.copy(width = 1024f)
        controller.updateChrome(wide.wide, false, false)
        assertEquals(WideDocked, controller.anchor.value)
        val dockedBox = wide.anchor(WideDocked).toBoxRect()

        controller.updateChrome(wide.wide, true, false)
        assertEquals(WideFocused, controller.anchor.value)
        val focusedBox = wide.anchor(WideFocused).toBoxRect()
        // Doc 07 §2.2: Editing expands in place toward the page; leading edge stays anchored in sidebar!
        assertEquals(dockedBox.left, focusedBox.left, 0.001f)
        assertTrue(focusedBox.width > dockedBox.width)
        assertNotEquals(512f, wide.anchor(WideFocused).x, 1f)

        controller.updateChrome(narrow.wide, true, false)
        assertEquals(NarrowFocused, controller.anchor.value)
        assertTrue(controller.canHandleBack.value)
        controller.updateChrome(narrow.wide, false, false)
        assertEquals(NarrowCapsule, controller.anchor.value)
        assertFalse(controller.canHandleBack.value)
        assertEquals(narrow.anchor(NarrowFocused).y, narrow.anchor(NarrowCapsule).y, 0f)
    }

    @Test fun roundedCornersAndSystemInsetsAreOutsideTheHitRegion() {
        val pill = narrow.anchor(NarrowCapsule)
        assertTrue(pill.contains(Offset(pill.x, pill.y)))
        assertFalse(pill.contains(Offset(pill.x - pill.width / 2, pill.y - pill.height / 2)))
        assertFalse(narrow.safe(Offset(23.99f, pill.y)))
        assertFalse(narrow.safe(Offset(381f, pill.y)))
        assertFalse(narrow.safe(Offset(pill.x, 865f)))
        assertTrue(narrow.safe(Offset(pill.x, pill.y + pill.height / 2 - 1f)))
    }

    @Test fun fourAddressBarCombinationsNarrowExposedStripAndKeyboardClearance() {
        for (style in AddressBarStyle.entries) {
            for (pos in AddressBarPosition.entries) {
                for (isWide in listOf(false, true)) {
                    val stage = Stage(
                        width = if (isWide) 1024f else 412f,
                        height = 900f,
                        density = 1f,
                        left = 24f,
                        right = 24f,
                        top = 40f,
                        bottom = 36f,
                        collapsed = false,
                        style = style,
                        position = pos,
                    )
                    // Narrow panel NEVER covers the full page (Doc 07 §1)
                    if (!isWide) {
                        val panelLayout = stage.resolveLayout(
                            panelOpenProgress = 1f,
                            editProgress = 0f,
                            shrinkProgress = 0f,
                            toolbarMorphProgress = 0f,
                            forwardProgress = 0f,
                            imeBottomPx = 0f,
                            suggestionsHeightPx = 0f,
                            activeMergedRowInRoot = if (style == AddressBarStyle.Integrated) {
                                BoxRect(14f, 320f, 384f, 56f)
                            } else null,
                            addressTextWidthPx = 140f,
                        )
                        assertTrue("Narrow panel must leave >= 78dp of exposed page", panelLayout.panelRect.height <= 900f - 40f - 78f)
                    }

                    // With IME keyboard open, address bar AND visible suggestions stay 100% unobstructed (Doc 07 §8.5)
                    val imeBottom = 340f
                    val sugH = 160f
                    val editingLayout = stage.resolveLayout(
                        panelOpenProgress = if (isWide) 1f else 0f,
                        editProgress = 1f,
                        shrinkProgress = 0f,
                        toolbarMorphProgress = 0f,
                        forwardProgress = 0f,
                        imeBottomPx = imeBottom,
                        suggestionsHeightPx = sugH,
                        activeMergedRowInRoot = null,
                        addressTextWidthPx = 140f,
                    )
                    val bar = editingLayout.addressRect
                    val keyboardTop = stage.height - (imeBottom + 8f)
                    assertTrue(bar.top >= stage.safeTopPx - 0.01f)
                    assertTrue(bar.bottom <= keyboardTop + 0.01f)
                    val actualSugH = minOf(sugH, editingLayout.suggestionsMaxHeightPx)
                    if (editingLayout.suggestionsAbove) {
                        val sugTop = bar.top - 8f - actualSugH
                        assertTrue(sugTop >= stage.safeTopPx - 0.01f)
                    } else {
                        val sugBottom = bar.bottom + 8f + actualSugH
                        assertTrue(sugBottom <= keyboardTop + 0.01f)
                    }
                }
            }
        }
    }

    @Test fun capsuleSlotSquashNeverLeavesSlotAndCentersContent() {
        val slotW = 280f
        val slotH = 46f
        val gap = 8f
        var d = -1.2f
        while (d <= 1.2f) {
            val slice = computeCapsuleSlotSlice(d, slotW, slotH, gap)
            assertTrue("Capsule left must never go < 0", slice.left >= 0f)
            assertTrue("Capsule right must never exceed slotWidth", slice.left + slice.visibleWidth <= slotW + 1e-4f)
            assertEquals((slice.visibleWidth - slotW) / 2f, slice.innerOffsetX, 1e-4f)
            d += 0.05f
        }
    }

    @Test fun toolbarHysteresisAndSeamlessHandoverAtMidpointWithFixedOuterSidebarEdge() {
        assertFalse(resolveVerticalToolbarTarget(349f, currentlyVertical = false))
        assertTrue(resolveVerticalToolbarTarget(350f, currentlyVertical = false))
        assertTrue(resolveVerticalToolbarTarget(330f, currentlyVertical = true))
        assertFalse(resolveVerticalToolbarTarget(324.9f, currentlyVertical = true))
        assertFalse(resolveVerticalToolbarTarget(380f, currentlyVertical = true, panelOpen = false))

        val wide = Stage(1100f, 800f, 1f, 24f, 24f, 32f, 24f, collapsed = false, sidebarWidthDp = 380f)
        val atZero = wide.resolveLayout(1f, 0f, 0f, 0f, 1f, 0f, 0f, null, 120f)
        val atMid = wide.resolveLayout(1f, 0f, 0f, 0.5f, 1f, 0f, 0f, null, 120f)
        val atOne = wide.resolveLayout(1f, 0f, 0f, 1f, 1f, 0f, 0f, null, 120f)

        // Outer edge of sidebar stays on the exact same pixel throughout transformation (Doc 07 §3 & §8.2)
        assertEquals(380f, atZero.panelRect.width, 0f)
        assertEquals(380f, atMid.panelRect.width, 0f)
        assertEquals(380f, atOne.panelRect.width, 0f)

        // Exact square handover at mv = 0.5: zero jump between horizontal strip end and vertical strip start!
        assertEquals(atMid.toolbar.horizontalStrip.left, atMid.toolbar.verticalStrip.left, 1e-3f)
        assertEquals(atMid.toolbar.horizontalStrip.top, atMid.toolbar.verticalStrip.top, 1e-3f)
        assertEquals(atMid.toolbar.horizontalStrip.width, atMid.toolbar.verticalStrip.width, 1e-3f)
        assertEquals(atMid.toolbar.horizontalStrip.height, atMid.toolbar.verticalStrip.height, 1e-3f)
    }

    @Test fun minimizedHitZoneSwipeSequenceInsecureDetectionAndEdgeDissolve() {
        // Minimized bottom capsule extends touch target UPWARD (away from OS bottom gesture inset)
        val bottomMini = BoxRect(140f, 840f, 132f, 24f)
        val bottomHit = minimizedCapsuleHitPill(bottomMini, AddressBarPosition.Bottom, 200f, 48f).toBoxRect()
        assertEquals(bottomMini.bottom, bottomHit.bottom, 1e-4f)
        assertEquals(bottomMini.bottom - 48f, bottomHit.top, 1e-4f)
        assertEquals(200f, bottomHit.width, 1e-4f)

        // Minimized top capsule extends touch target DOWNWARD (away from OS top status bar)
        val topMini = BoxRect(140f, 40f, 132f, 24f)
        val topHit = minimizedCapsuleHitPill(topMini, AddressBarPosition.Top, 200f, 48f).toBoxRect()
        assertEquals(topMini.top, topHit.top, 1e-4f)
        assertEquals(topMini.top + 48f, topHit.bottom, 1e-4f)

        // Active pinned tab joins head of swipe sequence; other pinned tabs excluded; trailing New Tab slot appended
        fun stubTab(id: String, pinned: Boolean) = TabNode(
            id = id, spaceId = "s1", orderKey = id, title = id, url = "https://example.com/$id",
            isPinned = pinned, isActive = false, isLoading = false, canGoBack = false, canGoForward = false,
            isMuted = false, isAudible = false, memoryTier = TabMemoryTier.Active, blockedCount = 0,
            isLocalProject = false, lastActiveUnixMs = 1L, depth = 0,
        )
        val space = Space(
            id = "s1", name = "Personal", iconGlyph = "", accentHex = "#4568C4", orderKey = "a",
            pinnedTabs = listOf(stubTab("p1", true), stubTab("p2", true)),
            treeTabs = listOf(stubTab("t1", false), stubTab("t2", false)),
        )
        assertEquals(listOf("s1", "s2"), buildSpaceSwipeSequence(listOf(space, space.copy(id = "s2"))))
        assertEquals(
            listOf("t1", "t2", "__wedged_new_tab__"),
            buildTabSwipeSequence(space, activeTabId = "t1"),
        )
        assertEquals(
            listOf("p2", "t1", "t2", "__wedged_new_tab__"),
            buildTabSwipeSequence(space, activeTabId = "p2"),
        )

        // Insecure HTTP detection & edge dissolve crispness at boundary
        assertTrue(isInsecureWebUrl("http://old-forum.example/thread"))
        assertFalse(isInsecureWebUrl("https://github.com"))
        assertFalse(isInsecureWebUrl("http://local.example", isLocalDocument = true))
        assertEquals(0f to 24f, computeEdgeDissolveDepths(0f, 80f, 24f))
        assertEquals(24f to 0f, computeEdgeDissolveDepths(120f, 0f, 24f))

        // Settings descriptor synthesis when running against pre-07 core settings list
        val merged = mergeAddressBarSettingDescriptors(emptyList(), AddressBarStyle.Integrated, AddressBarPosition.Top)
        assertEquals(2, merged.size)
        assertEquals("integrated", merged.first { it.key == ADDRESS_BAR_STYLE_KEY }.stringValue)
        assertEquals("top", merged.first { it.key == ADDRESS_BAR_POSITION_KEY }.stringValue)
    }

    @Test fun arrivingPillCanBeRegrabbedBeforeTheFlightFinishes() {
        val zones = HitZones()
        val pill = narrow.anchor(NarrowCapsule)
        for (i in -1..1) {
            zones.pills[i + 1] = pill.copy(x = narrow.tabs.center(i, .78f))
        }
        val point = Offset(pill.x, pill.y)
        assertFalse(zones.pills[1]!!.contains(point))
        assertTrue(zones.containsPill(point))
        assertFalse(zones.containsPill(Offset(pill.x, pill.y - pill.height)))
    }

    @Test fun acquireTabWithFallbackClosesPopupFirstThenDevToolsWhenAllSlotsAreProtected() = runBlocking {
        val owner = SurfaceOwner("Wedged", "tab-2", SurfaceRole.Tab)
        val expected = WebViewLease(owner, slot = 1, generation = 4L)

        // Case 1: Popup release alone frees a slot -> DevTools stays open.
        val orderPopupOnly = mutableListOf<String>()
        var popupOpen = true
        var devToolsOpen = true
        val fromPopup = acquireTabWithFallback(
            acquire = {
                orderPopupOnly += "acquire"
                if (!popupOpen) expected else null
            },
            hasPopup = { popupOpen },
            closePopup = {
                orderPopupOnly += "closePopup"
                popupOpen = false
            },
            hasDevTools = { devToolsOpen },
            closeDevTools = {
                orderPopupOnly += "closeDevTools"
                devToolsOpen = false
            },
            onExhausted = { fail("Should not report exhaustion when popup release frees a slot: $it") },
        )
        assertEquals(expected, fromPopup)
        assertEquals(listOf("acquire", "closePopup", "acquire"), orderPopupOnly)
        assertTrue("DevTools must remain untouched when closing Popup already freed a slot", devToolsOpen)

        // Case 2: Popup release still yields null -> closes DevTools next and succeeds.
        val orderBoth = mutableListOf<String>()
        popupOpen = true
        devToolsOpen = true
        val fromDevTools = acquireTabWithFallback(
            acquire = {
                orderBoth += "acquire"
                if (!popupOpen && !devToolsOpen) expected else null
            },
            hasPopup = { popupOpen },
            closePopup = {
                orderBoth += "closePopup"
                popupOpen = false
            },
            hasDevTools = { devToolsOpen },
            closeDevTools = {
                orderBoth += "closeDevTools"
                devToolsOpen = false
            },
            onExhausted = { fail("Should not report exhaustion when DevTools release frees a slot: $it") },
        )
        assertEquals(expected, fromDevTools)
        assertEquals(
            listOf("acquire", "closePopup", "acquire", "closeDevTools", "acquire"),
            orderBoth,
        )
    }

    @Test fun acquireTabWithFallbackReportsExplicitUserFeedbackWhenSlotsRemainExhausted() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val owner = SurfaceOwner("Wedged", "tab-4", SurfaceRole.Tab)
            val popupLease = MutableStateFlow<WebViewLease?>(
                WebViewLease(SurfaceOwner("Wedged", "ext", SurfaceRole.ExtensionPopup), 1, 1L),
            )
            val devToolsLease = MutableStateFlow<WebViewLease?>(
                WebViewLease(SurfaceOwner("Wedged", "tab-1", SurfaceRole.DevTools), 2, 1L),
            )
            val actions = mutableListOf<String>()
            val host = FakeWebViewHost {
                actions += "acquire"
                null
            }
            val extensions = FakeExtensionHost(popupLease) {
                actions += "closePopup"
                popupLease.value = null
            }
            val devTools = FakeDevToolsService(devToolsLease) {
                actions += "closeDevTools"
                devToolsLease.value = null
            }
            val vm = emptyViewModel()
            val session = BrowserSession(
                services = PlatformServices(
                    core = FakeCoreService(vm),
                    webViewHost = host,
                    extensions = extensions,
                    devTools = devTools,
                ),
                profile = "Wedged",
                motion = BrowserMotionController(),
                scope = scope,
                modelState = mutableStateOf(vm),
            )
            session.panel = Panel.Popup
            session.popupTarget = WebViewLease(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), 0, 1L)

            val acquired = session.acquireTabSurface(host, owner)
            assertNull(acquired)
            assertNull(session.panel)
            assertNull(session.popupTarget)
            assertEquals(
                listOf("acquire", "closePopup", "acquire", "closeDevTools", "acquire"),
                actions,
            )
            assertEquals(SURFACE_EXHAUSTED_MESSAGE, session.error)
        } finally {
            scope.cancel()
        }
    }

    @Test fun ruffleAndExtensionIdHelpersEnforceHttpsNonVirtualHostsAndValidIds() {
        val validId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        assertTrue(isValidExtensionPackageId(validId))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaa"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaA"))
        assertFalse(isValidExtensionPackageId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaq"))

        val ruffle = listOf(
            InstalledExtensionInfo(
                extensionId = validId,
                name = "Ruffle Flash Emulator",
                version = "0.2.0",
                description = "",
                enabled = true,
                unpackedDir = "/tmp/ruffle",
                hasBackground = false,
                targetProfile = "AndroidIsolated",
            ),
        )
        fun tab(url: String, local: Boolean = false) = TabNode(
            id = "t1",
            spaceId = "s1",
            orderKey = "a",
            title = "Page",
            url = url,
            isPinned = false,
            isActive = true,
            isLoading = false,
            canGoBack = false,
            canGoForward = false,
            isMuted = false,
            isAudible = false,
            memoryTier = TabMemoryTier.Active,
            blockedCount = 0,
            isLocalProject = local,
            lastActiveUnixMs = 1L,
            depth = 0,
        )

        assertTrue(isEligibleForRuffle(tab("https://example.com/archive.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("http://example.com/archive.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://example.com/archive.html", local = true), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://1234abcd.local.androidplatform.net/index.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://1234abcd.local.wedged.invalid/index.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://$validId.ext.wedged.local/popup.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://devtools.wedged.local/inspector.html"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://background.wedged.local/"), ruffle))
        assertFalse(isEligibleForRuffle(tab("https://example.com/archive.html"), ruffle.map { it.copy(enabled = false) }))
    }

    @Test fun externalHtmlIntentFilterAndRevokedProjectGrantCleanup() {
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "text/html"))
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "text/html; charset=utf-8"))
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", null))
        assertTrue(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "file", "text/html"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "https", "text/html"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_VIEW, "content", "image/png"))
        assertFalse(isExternalHtmlViewIntent(Intent.ACTION_MAIN, "content", "text/html"))

        val project = LocalProjectInfo(
            id = "proj-1",
            folderPath = "opaque",
            folderHash = "abcd1234",
            virtualHost = "abcd1234.local.androidplatform.net",
            entryUrl = "https://abcd1234.local.androidplatform.net/demos/main%20page.html",
            displayName = "Demo",
        )
        assertEquals("demos/main page.html", project.entryRelativePathOrDefault())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val leaseA = WebViewLease(SurfaceOwner("Wedged", "tab-a", SurfaceRole.Tab), 0, 1L)
            val leaseB = WebViewLease(SurfaceOwner("Wedged", "tab-b", SurfaceRole.Tab), 1, 1L)
            val localProjects = FakeLocalProjectService()
            val vm = emptyViewModel()
            val session = BrowserSession(
                services = PlatformServices(core = FakeCoreService(vm), localProjects = localProjects),
                profile = "Wedged",
                motion = BrowserMotionController(),
                scope = scope,
                modelState = mutableStateOf(vm),
            )
            var externalClosed = 0
            var grantAClosed = 0
            var grantBClosed = 0
            session.replaceExternalGrant(leaseA, AutoCloseable { externalClosed++ })
            // Upgrading to a parent-folder grant closes the single-file external HTML registration.
            session.replaceParentGrant(leaseA, AutoCloseable { grantAClosed++ }, projectId = "proj-1")
            assertEquals(1, externalClosed)
            assertEquals(0, grantAClosed)

            session.replaceParentGrant(leaseB, AutoCloseable { grantBClosed++ }, projectId = "proj-2")
            session.parentDismissed = leaseA to "index.html"

            val affected = session.clearRevokedGrants(setOf("proj-1"))
            assertEquals(setOf(leaseA), affected)
            assertEquals(1, grantAClosed)
            assertEquals(0, grantBClosed)
            assertNull(session.parentDismissed)

            session.releaseAllGrants(leaseB)
            assertEquals(1, grantBClosed)
        } finally {
            scope.cancel()
        }
    }
}

private fun emptyViewModel() = BrowserViewModel(
    activeSpaceId = "space-1",
    activeTabId = "tab-1",
    spaces = emptyList(),
    adblock = AdblockSummary(enabled = true, totalBlockedCount = 0L, ruleCount = 0, currentSiteAllowlisted = false),
    extensions = emptyList(),
    pwaApps = emptyList(),
    localProjects = emptyList(),
    syncPendingOpCount = 0L,
    deviceNodeId = "node-1",
)

private class FakeCoreService(initial: BrowserViewModel) : CoreService {
    override val viewModel: StateFlow<BrowserViewModel> = MutableStateFlow(initial)
    override suspend fun coreVersion() = "test"
    override suspend fun getViewModel() = viewModel.value
    override suspend fun createSpace(name: String, iconGlyph: String, accentHex: String) = viewModel.value
    override suspend fun switchSpace(spaceId: String) = viewModel.value
    override suspend fun deleteSpace(spaceId: String) = viewModel.value
    override suspend fun openTab(url: String, spaceId: String?, parentTabId: String?, activate: Boolean, pinned: Boolean): TabNode =
        error("unused")
    override suspend fun activateTab(tabId: String) = viewModel.value
    override suspend fun closeTab(tabId: String) = viewModel.value
    override suspend fun togglePinTab(tabId: String) = viewModel.value
    override suspend fun moveTab(tabId: String, targetSpaceId: String, newParentTabId: String?, targetIndex: Int) = viewModel.value
    override suspend fun updateTabNavigation(
        tabId: String, url: String, title: String, faviconUrl: String?,
        isLoading: Boolean, canGoBack: Boolean, canGoForward: Boolean, isAudible: Boolean,
    ) = viewModel.value
    override suspend fun evaluateMemoryPolicyTick(nowUnixMs: Long) = emptyList<MemoryRecommendation>()
    override suspend fun setTabMemoryTier(tabId: String, tier: TabMemoryTier) = viewModel.value
    override suspend fun saveTabHistorySnapshot(tabId: String, snapshot: NavigationHistorySnapshot) = Unit
    override suspend fun getTabHistorySnapshot(tabId: String): NavigationHistorySnapshot? = null
    override suspend fun saveTabNativeState(tabId: String, kind: String, payload: ByteArray) = Unit
    override suspend fun getTabNativeState(tabId: String, kind: String): ByteArray? = null
    override suspend fun deleteTabNativeState(tabId: String, kind: String) = Unit
    override suspend fun queryOmniBar(query: String, limit: Int) = emptyList<OmniBarSuggestion>()
    override suspend fun getSettings() = emptyList<SettingDescriptor>()
    override suspend fun getTabContextMenu(tabId: String) = emptyList<ContextMenuItem>()
    override suspend fun updateSetting(key: String, value: String) = viewModel.value
    override fun checkAdblockUrl(requestUrl: String, sourceUrl: String, resourceType: String) = AdblockCheckResult(false)
    override suspend fun getCosmeticFilters(pageUrl: String) = CosmeticFilterResult(emptyList(), "")
    override suspend fun recordBlockedRequest(tabId: String, pageUrl: String) = viewModel.value
    override suspend fun toggleSiteAllowlist(host: String) = viewModel.value
    override suspend fun setAdblockEnabled(enabled: Boolean) = viewModel.value
    override suspend fun importCustomFilterList(name: String, rawRules: String) = viewModel.value
    override suspend fun setExtensionEnabled(extensionId: String, enabled: Boolean) = viewModel.value
    override suspend fun removeExtension(extensionId: String) = viewModel.value
    override suspend fun listPwaApps() = emptyList<PwaAppInfo>()
    override suspend fun getSyncStatus() = SyncStatus("node-1", 0L, "0")
    override suspend fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String): InstalledExtensionInfo = error("unused")
    override suspend fun registerLocalProject(folderIdentity: String, displayName: String, entryRelativePath: String): LocalProjectInfo = error("unused")
    override suspend fun parsePwaManifest(manifestJson: String, pageUrl: String): PwaManifestCandidate = error("unused")
    override suspend fun preparePwaInstall(candidate: PwaManifestCandidate, iconsRootDir: String): PwaAppInfo = error("unused")
}

private class FakeWebViewHost(private val onAcquire: suspend (SurfaceOwner) -> WebViewLease?) : WebViewHost {
    override suspend fun acquire(owner: SurfaceOwner) = onAcquire(owner)
    override fun restoreTab(lease: WebViewLease) = Unit
    override suspend fun manifestLink(lease: WebViewLease, pageUrl: String): String? = null
    override val leases: StateFlow<List<WebViewLease>> = MutableStateFlow(emptyList())
    override suspend fun release(lease: WebViewLease) = Unit
    override fun currentLease(slot: Int): WebViewLease? = null
    override val missingFeatures: StateFlow<Set<String>> = MutableStateFlow(emptySet())
    @Composable override fun Viewport(lease: WebViewLease?, modifier: Modifier, onScroll: (ScrollDelta) -> Unit) = Unit
    override fun load(lease: WebViewLease, url: String) = Unit
    override fun navigate(lease: WebViewLease, action: Navigation) = Unit
    override fun preview(owner: SurfaceOwner): Bitmap? = null
    override fun registerGet(lease: WebViewLease, origin: Uri, handler: GetHandler) = AutoCloseable {}
    override fun registerNavigation(lease: WebViewLease, override: (String) -> Boolean) = AutoCloseable {}
    override fun registerScript(lease: WebViewLease, script: DocumentScript) = AutoCloseable {}
    override fun registerBridge(
        lease: WebViewLease, world: String, name: String, originRules: Set<String>,
        receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
    ) = AutoCloseable {}
    override suspend fun checkpoint(deadlineUptimeMs: Long) = Unit
}

private class FakeExtensionHost(
    override val popup: StateFlow<WebViewLease?>,
    private val onClosePopup: suspend () -> Unit,
) : ExtensionHost {
    override fun packagePickerIntent(): Intent = error("unused")
    override suspend fun importPackage(document: Uri): InstalledExtensionInfo = error("unused")
    override suspend fun attach(tab: WebViewLease) = Unit
    override suspend fun detach(tab: WebViewLease) = Unit
    override suspend fun setRuffleEnabled(tab: WebViewLease, enabled: Boolean) = Unit
    override suspend fun openPopup(extensionId: String, tab: WebViewLease) = Unit
    override suspend fun closePopup() = onClosePopup()
    override suspend fun setEnabled(extensionId: String, enabled: Boolean) = Unit
    override suspend fun remove(extensionId: String) = Unit
}

private class FakeDevToolsService(
    override val frontend: StateFlow<WebViewLease?>,
    private val onClose: () -> Unit,
) : DevToolsService {
    override suspend fun open(target: WebViewLease) = Unit
    override fun close() = onClose()
}

private class FakeLocalProjectService : LocalProjectService {
    override val folderPrompt = MutableStateFlow<FolderPrompt?>(null)
    override val revokedProjectIds = MutableStateFlow<Set<String>>(emptySet())
    override suspend fun authorize(tree: Uri, entryRelativePath: String): LocalProjectInfo = error("unused")
    override suspend fun attach(projectId: String, lease: WebViewLease) = AutoCloseable {}
    override fun dismissPrompt(prompt: FolderPrompt) { folderPrompt.compareAndSet(prompt, null) }
    override suspend fun authorizeAndReload(prompt: FolderPrompt, tree: Uri) = AutoCloseable {}
    override suspend fun revoke(projectId: String) { revokedProjectIds.value += projectId }
}
