package app.doubao.wedged.ui

import android.content.Context
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.SpringSpec
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.AndroidLocalDocuments
import app.doubao.wedged.localfiles.OpenRequest
import app.doubao.wedged.motion.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Install directly under setContent. Bind Back to the same controller as the browser chrome.
 * The caller supplies the actual pool profile and optional document/manifest metadata.
 */
@Composable
internal fun BrowserScreen(
    services: PlatformServices,
    profile: String,
    modifier: Modifier = Modifier,
    pwaCandidate: PwaManifestCandidate? = null,
    documents: AndroidLocalDocuments,
    pending: ReceiveChannel<OpenRequest>,
) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    val expressive = remember { MotionScheme.expressive() }
    key(services, profile) {
        val scope = rememberCoroutineScope()
        val motion = remember {
            val provided = services.motion
            require(provided == null || provided is BrowserMotionController)
            provided ?: BrowserMotionController()
        }
        val projection = services.core.viewModel.collectAsState()
        val session = remember {
            BrowserSession(services, profile, motion, scope, projection, documents).also { s ->
                val prefs = context.getSharedPreferences("wedged_chrome_prefs_$profile", Context.MODE_PRIVATE)
                s.attachPreferencesMirror(prefs)
            }
        }
        LaunchedEffect(session) {
            try { session.refreshSettingsFromCore() } catch (_: Exception) {}
        }
        LaunchedEffect(session, pending) {
            for (request in pending) {
                try { session.openIncoming(request) } catch (e: Exception) { session.report(e) }
            }
        }
        LaunchedEffect(session, documents) {
            services.core.viewModel.collect { state ->
                if (documents.tabs.isNotEmpty()) {
                    val live = state.spaces.flatMap { it.tabs }.mapTo(HashSet()) { it.id }
                    for (id in documents.tabs.keys.toList()) if (id !in live) documents.tabs.remove(id)
                }
            }
        }
        MaterialTheme(colorScheme = colors, motionScheme = expressive) {
            Surface(
                modifier = modifier.fillMaxSize().preferredFrameRate(120f),
                color = MaterialTheme.colorScheme.background,
            ) {
                session.Window(pwaCandidate)
            }
        }
    }
}

@Composable
private fun BrowserSession.Window(candidate: PwaManifestCandidate?) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val gestures = WindowInsets.systemGestures.union(WindowInsets.displayCutout)
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val ime = WindowInsets.ime
    val requester = remember { FocusRequester() }
    val scrollFactor = android.view.ViewConfiguration.get(LocalContext.current).scaledHorizontalScrollFactor
    val textMeasurer = rememberTextMeasurer()

    val visual = motion.center
    val space = model.space
    val swipeTabs = remember(space, model.activeTabId) { buildTabSwipeSequence(space, model.activeTabId) }
    val swipeSpaces = remember(model.spaces) { buildSpaceSwipeSequence(model.spaces) }
    val drawerVisible by remember(motion) { derivedStateOf { motion.lifted && motion.drawerProgress > 0f } }
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>() as? SpringSpec<Float>
    val screen = this

    var measuredSuggestionsHeightPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(screen) { requester.requestFocus() }
    LaunchedEffect(motion) { motion.runFrames() }
    LaunchedEffect(services.downloads) {
        services.downloads?.notifications?.collect { infoBanner = it }
    }
    LaunchedEffect(infoBanner) {
        if (infoBanner != null) {
            delay(2000)
            infoBanner = null
        }
    }
    LaunchedEffect(screen) {
        for (event in motion.commits) {
            var selected: String? = null
            try {
                when (event.track) {
                    MotionTrack.Tabs -> {
                        if (event.id == NEW_TAB_SENTINEL_ID) {
                            val activeSpace = model.activeSpaceId
                            withContext(Dispatchers.IO) {
                                core.openTab("about:blank", activeSpace, null, true, false)
                            }
                            selected = NEW_TAB_SENTINEL_ID
                        } else {
                            selected = withContext(Dispatchers.IO) {
                                core.activateTab(event.id).activeTabId
                            }
                        }
                    }
                    MotionTrack.Spaces -> {
                        selected = withContext(Dispatchers.IO) { core.switchSpace(event.id).activeSpaceId }
                    }
                }
            } catch (e: Exception) {
                report(e)
            } finally {
                motion.acknowledge(event, selected)
            }
        }
    }
    DisposableEffect(screen) {
        motion.dismiss = ::back
        onDispose {
            motion.dismiss = {}
            motion.updateChrome(false, false, false)
        }
    }
    PredictiveBack(motion)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(requester)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.isCtrlPressed && it.key == Key.L) {
                    closePanel()
                    floatingMenu = null
                    edit()
                    true
                } else false
            }
            .focusable(),
    ) {
        val minEdge = with(density) { 24.dp.toPx() }
        val stage = Stage(
            width = constraints.maxWidth.toFloat(),
            height = constraints.maxHeight.toFloat(),
            density = density.density,
            left = maxOf(minEdge, gestures.getLeft(density, direction).toFloat()),
            right = maxOf(minEdge, gestures.getRight(density, direction).toFloat()),
            top = safe.getTop(density).toFloat(),
            bottom = safe.getBottom(density).toFloat(),
            collapsed = collapsed,
            style = addressBarStyle,
            position = addressBarPosition,
            sidebarWidthDp = motion.sidebarWidthDp,
            safeLeftInsetPx = safe.getLeft(density, direction).toFloat(),
            safeRightInsetPx = safe.getRight(density, direction).toFloat(),
            addressLineHeightPx = with(density) { addressLineHeight.toPx() },
        )

        val activeTab = model.tab
        val label = localLabel(activeTab)
        val displayAddr = remember(activeTab?.url, label) {
            formatDisplayAddress(activeTab?.url, label).ifBlank { "输入网址或搜索" }
        }
        val textStyle = remember(activeTab?.url, label) {
            addressTextStyle(isInsecureWebUrl(activeTab?.url, label != null))
        }
        val addressTextWidthPx = remember(displayAddr, textStyle, textMeasurer) {
            textMeasurer.measure(displayAddr, style = textStyle, maxLines = 1).size.width.toFloat()
        }
        val frame = remember(stage, addressTextWidthPx, ime, density) {
            derivedStateOf {
                val predictingDrawer = stage.lifted && !focused && !findVisible && panel == null && floatingMenu == null
                val initialDock = !motion.initialized && !stage.lifted
                val open = if (initialDock) 1f else
                    motion.drawerProgress * (if (predictingDrawer) 1f - motion.backProgress else 1f)
                stage.resolveLayout(
                    panelOpenProgress = open,
                    poseProgress = if (initialDock) 0f else motion.poseProgress,
                    editProgress = motion.editProgress,
                    shrinkProgress = motion.shrink,
                    toolbarMorphProgress = motion.toolbarMorphProgress,
                    forwardProgress = motion.forwardProgress,
                    imeBottomPx = if (focused) ime.getBottom(density).toFloat() else 0f,
                    suggestionsHeightPx = if (focused) measuredSuggestionsHeightPx else 0f,
                    activeMergedRowInRoot = if (open > 0f && (open < 1f || focused || motion.editProgress > 0f)) {
                        mergedRowBounds?.invoke()
                    } else null,
                    addressTextWidthPx = addressTextWidthPx,
                )
            }
        }

        val currentStage by rememberUpdatedState(stage)
        val currentLayout by rememberUpdatedState(frame)
        val editing = focused
        val handlesBack = floatingMenu != null || findVisible || panel != null || drawerVisible || model.tab?.canGoBack == true
        val selectedTab = model.activeTabId
        val selectedSpaceId = model.activeSpaceId
        val canForward = current() != null && model.tab?.canGoForward == true

        SideEffect {
            if (spatialSpec != null) {
                motion.stiffness = spatialSpec.stiffness
                motion.dampingRatio = spatialSpec.dampingRatio
            }
            motion.density = density.density
            motion.bind(swipeTabs, selectedTab, swipeSpaces, selectedSpaceId)
            motion.updateChrome(!stage.lifted, editing, handlesBack)
            motion.syncAuxTargets(stage.wide, collapsed, canForward, stage.highAnchor)
        }
        // Unified root coordinate gesture routing per Doc 07 §4 & §5
        Box(
            modifier = Modifier
                .fillMaxSize()
                .stageInput(motion, scrollFactor) { point ->
                    val area = currentStage
                    if (focused || panel != null || floatingMenu != null || findVisible) return@stageInput null
                    val panelOpen = motion.drawerProgress > 0.5f
                    val onPill = zones.containsPill(point)
                    val onHorizStrip = zones.horizontalSpaceStrip.contains(point)
                    val onVertStrip = zones.verticalSpaceStrip.contains(point)
                    val onGrabber = area.lifted && panelOpen && zones.panelGrabber.contains(point)
                    val layout = currentLayout.value
                    val pagerStride = layout.pagerStridePx
                    val safe = if (!area.lifted && panelOpen) {
                        point.x >= maxOf(18f * area.density, area.safeLeftInsetPx) &&
                            point.x < area.width - area.right && point.y in area.top..(area.height - area.bottom)
                    } else area.safe(point)

                    when {
                        onVertStrip -> DragSite(
                            track = MotionTrack.Spaces,
                            stride = 40f * area.density,
                            multiStep = true,
                            verticalTrack = true,
                            acceptWheel = true,
                        )
                        onHorizStrip -> DragSite(
                            track = MotionTrack.Spaces,
                            stride = 58f * area.density,
                            multiStep = true,
                            acceptWheel = true,
                        )
                        onGrabber -> DragSite(
                            track = MotionTrack.Spaces,
                            stride = pagerStride,
                            pullDistance = area.pullDistance,
                            pullSign = area.pullSign,
                        )
                        area.wide && zones.sidebarHandle.contains(point) -> null
                        !safe -> null
                        onPill -> DragSite(
                            track = if (panelOpen) MotionTrack.Spaces else MotionTrack.Tabs,
                            stride = if (panelOpen) pagerStride else layout.restRect.width + area.gapPx,
                            pullDistance = if (area.lifted) area.pullDistance else 0f,
                            pullSign = area.pullSign,
                            acceptWheel = true,
                        )
                        // Blank sidebar area obeys Doc 07 §5: touch & precision touchpad switch Spaces, mouse drag excluded on blank.
                        panelOpen && zones.inSpace(point) -> {
                            val onListOrPins = zones.spaces.any { it.list.contains(point) || it.pins.contains(point) }
                            DragSite(
                                track = MotionTrack.Spaces,
                                stride = pagerStride,
                                acceptWheel = true,
                                allowMouseDrag = onListOrPins,
                            )
                        }
                        else -> null
                    }
                },
        ) {
            val center = visual?.takeIf { it.first == MotionTrack.Tabs }?.second ?: model.activeTabId
            val selectedSpace = visual?.takeIf { it.first == MotionTrack.Spaces }?.second
                ?: model.activeSpaceId

            Pages(stage, swipeTabs, center, inspecting = panel == Panel.Inspector)
            ChromeLayer(stage, frame, selectedSpace, swipeTabs, center) { measuredSuggestionsHeightPx = it }
            if (activeTab != null && activeTab.url != "about:blank") {
                StatusBarProtection(services.webViewHost, current(), stage)
            }
            Panels(stage, candidate)

            infoBanner?.let { text ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 12.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    shadowElevation = 6.dp,
                ) {
                    Text(
                        text = text,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            error?.let { message ->
                Snackbar(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(12.dp),
                    action = { TextButton({ error = null }) { Text("关闭") } },
                ) { Text(message) }
            }
        }
    }
}

@Composable
private fun BrowserSession.ChromeLayer(
    stage: Stage,
    frame: State<ChromeLayout>,
    selectedSpace: String,
    swipeTabs: List<String>,
    center: String?,
    onSuggestionsMeasured: (Float) -> Unit,
) {
    // Keep motion reads out of the WebView, dialogs and session effects.
    val layout = frame.value
    NavigationTree(stage, frame, selectedSpace)
    ToolbarAndSpaces(stage, frame)
    AddressBar(stage, layout, swipeTabs, center, layout.openProgress, onSuggestionsMeasured)
}

@Composable
private fun PredictiveBack(motion: BrowserMotionController) {
    val dispatcher = LocalActivity.current?.onBackInvokedDispatcher ?: return
    if (!motion.canHandleBack.collectAsState().value) return
    DisposableEffect(dispatcher, motion) {
        val callback = object : OnBackAnimationCallback {
            override fun onBackStarted(backEvent: BackEvent) = motion.onBackProgress(0f)
            override fun onBackProgressed(backEvent: BackEvent) = motion.onBackProgress(backEvent.progress)
            override fun onBackCancelled() = motion.onBackCancelled()
            override fun onBackInvoked() = motion.onBackInvoked()
        }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        onDispose { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }
}
