package app.doubao.wedged.ui

import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.SpringSpec
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.AndroidLocalDocuments
import app.doubao.wedged.localfiles.OpenRequest
import app.doubao.wedged.motion.*
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.Dispatchers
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
    parentEntry: String? = null,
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
        val session = remember { BrowserSession(services, profile, motion, scope, projection, documents) }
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
            Surface(modifier.fillMaxSize().preferredFrameRate(120f)) {
                session.Window(parentEntry, pwaCandidate)
            }
        }
    }
}

@Composable
private fun BrowserSession.Window(parentEntry: String?, candidate: PwaManifestCandidate?) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val gestures = WindowInsets.systemGestures.union(WindowInsets.displayCutout)
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val requester = remember { FocusRequester() }
    val scrollFactor = android.view.ViewConfiguration.get(LocalContext.current).scaledHorizontalScrollFactor
    val visual = motion.center
    val space = model.space
    val tabs = remember(space) { space?.tabs.orEmpty().map { it.id } }
    val spaces = remember(model.spaces) { model.spaces.map { it.id } }
    val drawerVisible by remember(motion) { derivedStateOf { motion.drawerProgress > 0f } }
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>() as? SpringSpec<Float>
    val screen = this
    LaunchedEffect(screen) { requester.requestFocus() }
    LaunchedEffect(motion) { motion.runFrames() }
    LaunchedEffect(screen) {
        for (event in motion.commits) {
            var selected: String? = null
            try {
                selected = withContext(Dispatchers.IO) {
                    when (event.track) {
                        MotionTrack.Tabs -> core.activateTab(event.id).activeTabId
                        MotionTrack.Spaces -> core.switchSpace(event.id).activeSpaceId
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

    BoxWithConstraints(Modifier.fillMaxSize().focusRequester(requester).onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.isCtrlPressed && it.key == Key.L) {
            closePanel()
            edit()
            true
        } else false
    }.focusable()) {
        val minEdge = with(density) { 24.dp.toPx() }
        val stage = Stage(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), density.density,
            maxOf(minEdge, gestures.getLeft(density, direction).toFloat()),
            maxOf(minEdge, gestures.getRight(density, direction).toFloat()),
            safe.getTop(density).toFloat(), maxOf(safe.getBottom(density), gestures.getBottom(density)).toFloat(),
            collapsed)
        val currentStage by rememberUpdatedState(stage)
        val editing = focused
        val handlesBack = panel != null || drawerVisible || model.tab?.canGoBack == true
        val selectedTab = model.activeTabId
        val selectedSpaceId = model.activeSpaceId
        SideEffect {
            if (spatialSpec != null) {
                motion.stiffness = spatialSpec.stiffness
                motion.dampingRatio = spatialSpec.dampingRatio
            }
            motion.density = density.density
            motion.bind(tabs, selectedTab, spaces, selectedSpaceId)
            motion.updateChrome(stage.wide, editing, handlesBack)
        }
        LaunchedEffect(stage.wide) {
            if (stage.wide) motion.pull(0f)
        }
        Box(Modifier.fillMaxSize().stageInput(motion, scrollFactor) { point ->
            val area = currentStage
            val onPill = zones.containsPill(point)
            when {
                focused || panel != null || !area.safe(point) -> null
                !area.wide && motion.drawerProgress < .99f && onPill ->
                    DragSite(MotionTrack.Tabs, area.tabs.stride, area.pullDistance)
                ((area.wide && !collapsed) || (!area.wide && motion.drawerProgress >= .99f)) &&
                    (area.inSpaceStrip(point) || zones.inSpace(point) || (!area.wide && onPill)) ->
                    DragSite(MotionTrack.Spaces, area.spaces.stride,
                        if (onPill && !area.wide) area.pullDistance else 0f)
                else -> null
            }
        }) {
            val center = visual?.takeIf { it.first == MotionTrack.Tabs }?.second ?: model.activeTabId
            val selectedSpace = visual?.takeIf { it.first == MotionTrack.Spaces }?.second ?: model.activeSpaceId
            Pages(stage, center, stage.wide && panel == Panel.Inspector)
            NavigationTree(stage, selectedSpace, drawerVisible)
            AddressBar(stage, center)
            Panels(stage, parentEntry, candidate)
            error?.let { message ->
                Snackbar(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
                    action = { TextButton({ error = null }) { Text("Dismiss") } }) { Text(message) }
            }
        }
    }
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
