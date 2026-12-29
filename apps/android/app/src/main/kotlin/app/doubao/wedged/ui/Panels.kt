package app.doubao.wedged.ui

import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.DocumentSource

@Composable
internal fun BrowserSession.Panels(stage: Stage, parentEntry: String?, candidate: PwaManifestCandidate?) {
    val projects = services.localProjects
    val prompt = projects?.folderPrompt?.collectAsState()?.value
    val revokedIds = projects?.revokedProjectIds?.collectAsState()?.value.orEmpty()
    var entry by remember { mutableStateOf("index.html") }
    var requested by remember { mutableStateOf<Pair<WebViewLease?, String>?>(null) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform { openIncoming(DocumentSource.Location(uri.toString())) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val request = requested
        requested = null
        if (projects != null && request != null && uri != null) perform {
            val (target, path) = request
            if (target != null && target != current()) return@perform
            val activePrompt = projects.folderPrompt.value
            if (target != null && activePrompt?.lease == target) {
                val registration = projects.authorizeAndReload(activePrompt, uri)
                if (target != current()) {
                    runCatching { registration.close() }
                    return@perform
                }
                val matchedProject = core.viewModel.value.localProjects.find {
                    it.entryRelativePathOrDefault(activePrompt.entry) == activePrompt.entry
                }
                replaceParentGrant(target, registration, matchedProject?.id)
                return@perform
            }
            val project = projects.authorize(uri, path)
            if (target == null) {
                closePanel()
                open(project.entryUrl)
            } else if (target == current()) {
                val registration = projects.attach(project.id, target)
                if (target != current()) {
                    runCatching { registration.close() }
                    return@perform
                }
                replaceParentGrant(target, registration, project.id)
                parentDismissed = target to path
                services.webViewHost?.load(target, project.entryUrl)
            }
        }
    }
    fun authorize(path: String, target: WebViewLease?, initial: Uri? = null) {
        requested = target to path
        picker.launch(initial?.takeIf { it != Uri.EMPTY })
    }
    val selected = panel
    Box(Modifier.fillMaxSize()) {
        if (selected == null) {
            val page = current()
            val failed = localDocument(model.tab)?.failed?.collectAsState()?.value
            if (!focused && page != null && failed == true) {
                FilledTonalButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
                ) { Text("选择文件打开") }
            }
            val activePrompt = prompt?.takeIf { it.lease == page }
            val grantEntry = activePrompt?.entry ?: parentEntry
            if (projects != null && grantEntry != null && page != null && parentDismissed != (page to grantEntry)) {
                Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
                    shape = RoundedCornerShape(20.dp), tonalElevation = 8.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({
                            authorize(grantEntry, page, activePrompt?.initial?.takeIf { it != Uri.EMPTY })
                        }) { Text("Grant parent folder and reload") }
                        IconButton({
                            parentDismissed = page to grantEntry
                            activePrompt?.let(projects::dismissPrompt)
                        }) { Text("×") }
                    }
                }
            }
            return@Box
        }
        if (selected == Panel.Inspector) {
            Inspector(stage)
            return@Box
        }
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = .32f))
            .clickable { closePanel() })
        Surface(Modifier.align(if (stage.wide) Alignment.CenterEnd else Alignment.BottomCenter)
            .safeDrawingPadding().imePadding().padding(12.dp).widthIn(max = 440.dp).fillMaxWidth()
            .fillMaxHeight(if (stage.wide) .94f else .78f).graphicsLayer {
                alpha = 1f - motion.backProgress * .45f
                translationY = size.height * motion.backProgress * .28f
            }, shape = RoundedCornerShape(28.dp), tonalElevation = 6.dp) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(selected.label, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton({ closePanel() }) { Text("Close") }
                }
                if (selected == Panel.Popup) {
                    val page = current()
                    LaunchedEffect(page) {
                        if (page == null || page != popupTarget) closePanel()
                    }
                    Auxiliary(services.extensions?.popup?.collectAsState()?.value, SurfaceRole.ExtensionPopup)
                } else key(selected) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        when (selected) {
                            Panel.Menu -> Menu()
                            Panel.Settings -> Settings()
                            Panel.Extensions -> Extensions()
                            Panel.Shield -> Shield()
                            Panel.Projects -> {
                                OutlinedTextField(entry, { entry = it }, label = { Text("Relative entry file") })
                                Button({ authorize(entry, null) }, enabled = projects != null && entry.isNotBlank()) {
                                    Text("Authorize local project folder")
                                }
                                for (project in model.localProjects) key(project.id) {
                                    val revoked = project.id in revokedIds
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (revoked) {
                                            Text(
                                                "${project.displayName} (Revoked)",
                                                Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            TextButton(
                                                onClick = {
                                                    val projectEntry = project.entryRelativePathOrDefault(entry)
                                                    val activePage = current()?.takeIf {
                                                        model.tab?.url?.startsWith("https://${project.virtualHost}/") == true
                                                    }
                                                    authorize(projectEntry, activePage)
                                                },
                                                enabled = projects != null,
                                            ) { Text("Reauthorize") }
                                        } else {
                                            TextButton({ closePanel(); open(project.entryUrl) }, Modifier.weight(1f)) {
                                                Text(project.displayName)
                                            }
                                            TextButton({ perform { projects?.revoke(project.id) } }, enabled = projects != null) {
                                                Text("Revoke")
                                            }
                                        }
                                    }
                                }
                            }
                            Panel.Apps -> Apps(candidate)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.Menu() {
    val tab = model.tab
    val lease = current()
    Row {
        TextButton({ navigate(Navigation.Back) }, enabled = lease != null && tab?.canGoBack == true) { Text("Back") }
        TextButton({ navigate(Navigation.Forward) }, enabled = lease != null && tab?.canGoForward == true) { Text("Forward") }
        TextButton({ navigate(if (tab?.isLoading == true) Navigation.Stop else Navigation.Reload) },
            enabled = lease != null) { Text(if (tab?.isLoading == true) "Stop" else "Reload") }
    }
    if (tab != null) {
        Row {
            TextButton({ perform { core.togglePinTab(tab.id) } }) { Text(if (tab.isPinned) "Unpin" else "Pin") }
            TextButton({ closePanel(); perform { core.closeTab(tab.id) } }) { Text("Close tab") }
        }
    }
    for (item in listOf(Panel.Shield, Panel.Settings, Panel.Extensions, Panel.Projects, Panel.Apps, Panel.Inspector)) {
        val enabled = item != Panel.Inspector || (services.devTools != null && lease != null)
        FilledTonalButton({ panel = item }, Modifier.fillMaxWidth(), enabled = enabled) { Text(item.label) }
    }
    var name by remember { mutableStateOf("") }
    OutlinedTextField(name, { name = it }, label = { Text("Space name") }, singleLine = true)
    Button({ perform { core.createSpace(name.trim(), "●", "#4568C4"); closePanel() } },
        enabled = name.isNotBlank()) { Text("Create space") }
    services.webViewHost?.missingFeatures?.collectAsState()?.value?.takeIf { it.isNotEmpty() }?.let {
        Text("Update Android System WebView for " + it.joinToString())
    }
}

@Composable
private fun BrowserSession.Shield() {
    val summary = model.adblock
    val host = model.tab?.url?.let { Uri.parse(it).host }
    Text("${model.tab?.blockedCount ?: 0} blocked here · ${summary.totalBlockedCount} total")
    Text("${summary.ruleCount} filter rules", style = MaterialTheme.typography.bodySmall)
    Toggle("Block ads and trackers", summary.enabled) { perform { core.setAdblockEnabled(it) } }
    if (host != null) Toggle("Allow $host", summary.currentSiteAllowlisted) {
        perform { core.toggleSiteAllowlist(host) }
    }
}

@Composable
private fun Toggle(title: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(value, change)
    }
}

@Composable
private fun BrowserSession.Settings() {
    var settings by remember { mutableStateOf(emptyList<SettingDescriptor>()) }
    LaunchedEffect(Unit) {
        try { settings = core.getSettings() } catch (e: Exception) { report(e) }
    }
    for ((index, item) in settings.withIndex()) key(item.key) {
        fun save(value: String) {
            perform {
                core.updateSetting(item.key, value)
                settings = core.getSettings()
            }
        }
        if (settings.getOrNull(index - 1)?.section != item.section) {
            Text(item.section, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
        when (item.kind) {
            SettingItemKind.Section -> Text(item.title, style = MaterialTheme.typography.titleMedium)
            SettingItemKind.Toggle -> Toggle(item.title, item.boolValue) { save(it.toString()) }
            SettingItemKind.Choice -> {
                Text(item.title)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    item.choices.forEach { choice ->
                        FilterChip(item.stringValue == choice, { save(choice) }, { Text(choice) })
                    }
                }
            }
            SettingItemKind.Text -> {
                var draft by remember(item.stringValue) { mutableStateOf(item.stringValue) }
                OutlinedTextField(draft, { draft = it }, label = { Text(item.title) })
                TextButton({ save(draft) }, enabled = draft != item.stringValue) { Text("Save") }
            }
            SettingItemKind.Action -> Button({ save(item.stringValue) }) { Text(item.title) }
        }
        Text(item.description, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BrowserSession.Extensions() {
    val runtime = services.extensions
    val import = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (runtime != null && uri != null && result.resultCode == android.app.Activity.RESULT_OK)
            perform { runtime.importPackage(uri) }
    }
    if (runtime == null) Text("Extension service unavailable")
    Button(
        onClick = { runtime?.let { import.launch(it.packagePickerIntent()) } },
        enabled = runtime != null,
    ) { Text("Import .crx or .zip") }
    if (runtime?.supportsRemotePackageInstall == true) {
        var packageId by remember { mutableStateOf("") }
        OutlinedTextField(
            value = packageId,
            onValueChange = { packageId = it.trim() },
            singleLine = true,
            label = { Text("Extension ID") },
        )
        Button(
            enabled = isValidExtensionPackageId(packageId),
            onClick = {
                val requested = packageId
                perform { runtime.installRemotePackage(requested) }
            },
        ) { Text("Install by extension ID") }
    }
    val page = current()
    if (runtime != null && page != null && isEligibleForRuffle(model.tab, model.extensions)) {
        TextButton({ perform {
            runtime.setRuffleEnabled(page, true)
            if (current() == page) navigate(Navigation.Reload)
        } }) { Text("Reload this page with relaxed CSP for Ruffle") }
    }
    for (ext in model.extensions) {
        val id = ext.extensionId
        Text(ext.name + "  " + ext.version, style = MaterialTheme.typography.titleMedium)
        Text(ext.description)
        if (runtime != null) {
            Toggle("Enabled", ext.enabled) { perform { runtime.setEnabled(id, it) } }
            val target = current()
            Row {
                if (target != null && ext.enabled && ext.defaultPopupPath != null) {
                    TextButton({
                        perform {
                            runtime.openPopup(id, target)
                            if (current() == target && panel == Panel.Extensions) {
                                popupTarget = target
                                panel = Panel.Popup
                            } else runtime.closePopup()
                        }
                    }) { Text("Open") }
                }
                TextButton({ perform { runtime.remove(id) } }) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun BrowserSession.Apps(provided: PwaManifestCandidate?) {
    val pwa = services.pwa
    val page = current()
    val url = model.tab?.url
    var discovered by remember(page, url) { mutableStateOf<PwaManifestCandidate?>(null) }
    LaunchedEffect(page, url, provided, model.tab?.isLoading) {
        if (provided == null && page != null && url != null && pwa != null && model.tab?.isLoading == false) {
            try {
                val link = services.webViewHost?.manifestLink(page, url) ?: return@LaunchedEffect
                discovered = pwa.discover(url, link)
            } catch (e: Exception) { report(e) }
        }
    }
    val candidate = provided ?: discovered
    if (pwa == null) Text("Web app service unavailable")
    if (candidate == null) Text("No installable manifest for this page")
    Button({
        if (candidate != null && pwa != null) perform { pwa.install(candidate) }
    }, enabled = pwa != null && candidate != null) { Text("Install web app") }
    for (app in model.pwaApps) key(app.id) {
        Text(app.name, style = MaterialTheme.typography.titleMedium)
        if (pwa != null) {
            var state by remember { mutableStateOf<PinState?>(null) }
            LaunchedEffect(app.id) {
                try { state = pwa.pinState(app.id) } catch (e: Exception) { report(e) }
            }
            Row {
                TextButton({ perform { pwa.launch(app.id) } }) { Text("Launch") }
                TextButton({ perform { state = pwa.requestPin(app.id) } }, enabled = state == PinState.Unpinned) {
                    Text(when (state) {
                        PinState.Requested -> "Pin requested"
                        PinState.Confirmed -> "Pinned"
                        else -> "Pin shortcut"
                    })
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.Auxiliary(surface: WebViewLease?, role: SurfaceRole) {
    val host = services.webViewHost
    if (surface != null && surface.owner.role == role && surface.owner.profile == profile && host?.isCurrent(surface) == true) {
        host.Viewport(surface, Modifier.fillMaxSize()) {}
    } else Text("Waiting for available surface…")
}

@Composable
private fun BrowserSession.Inspector(stage: Stage) {
    val tools = services.devTools ?: return
    val target = current()
    val lifecycle = (LocalActivity.current as? androidx.lifecycle.LifecycleOwner)?.lifecycle
    DisposableEffect(tools, target, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) closePanel()
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            tools.close()
        }
    }
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect closePanel()
        try {
            tools.open(target)
            if (target != current()) closePanel()
        } catch (e: Exception) {
            tools.close()
            report(e)
            closePanel()
        }
    }
    var fraction by remember { mutableFloatStateOf(.5f) }
    var dragging by remember { mutableStateOf(false) }
    val settled by animateFloatAsState(fraction, MaterialTheme.motionScheme.defaultSpatialSpec())
    Box(Modifier.fillMaxSize()) {
        val wide = stage.wide
        val width = if (wide) Modifier.fillMaxWidth(.42f) else Modifier.fillMaxWidth()
        val visible = if (wide) 1f else (if (dragging) fraction else settled).coerceIn(0f, 1f)
        Surface(width.fillMaxHeight(visible).align(Alignment.BottomEnd).graphicsLayer {
            if (wide) translationX = motion.backProgress * size.width
            else translationY = motion.backProgress * size.height
        }, tonalElevation = 8.dp) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().draggable(rememberDraggableState {
                    fraction = (fraction - it / stage.height).coerceIn(0f, 1f)
                }, Orientation.Vertical, enabled = !wide, onDragStarted = { dragging = true },
                    onDragStopped = { velocity ->
                        dragging = false
                        val projected = fraction - .18f * velocity / stage.height
                        if (projected < .25f) closePanel()
                        else fraction = if (projected > .75f) 1f else .5f
                    }), verticalAlignment = Alignment.CenterVertically) {
                    Text("DevTools", Modifier.weight(1f).padding(start = 16.dp))
                    if (!wide) TextButton({ fraction = if (fraction > .75f) .5f else 1f }) {
                        Text(if (fraction > .75f) "Half" else "Full")
                    }
                    TextButton({ closePanel() }) { Text("Close") }
                }
                Auxiliary(tools.frontend.collectAsState().value, SurfaceRole.DevTools)
            }
        }
    }
}
