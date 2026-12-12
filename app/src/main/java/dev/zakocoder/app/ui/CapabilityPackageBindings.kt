package dev.zakocoder.app.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zakocoder.app.Workbench
import dev.zakocoder.app.capabilities.CapabilityPackage

/** UI delegates IO, permissions and network to the native controllers. */
@Composable
internal fun CapabilityPackageBindings(workbench: Workbench, projectId: String?, projectName: String, fullPage: Boolean = false, contentPadding: PaddingValues = PaddingValues(0.dp), onDismiss: () -> Unit) {
    // Read in this composition, not only inside packagesContent. Otherwise only that
    // child lambda is invalidated, leaving its captured capability values stale.
    val packages = workbench.capabilityPackages.state.collectAsStateWithLifecycle().value
    val deviceAccess by workbench.deviceAccess.state.collectAsStateWithLifecycle()
    var details by remember { mutableStateOf<CapabilityPackage?>(null) }
    var permissionsOpen by remember { mutableStateOf(false) }
    val screenOn = workbench.capabilityPackages.enabled(projectId, CapabilityPackage.Screen)
    LaunchedEffect(screenOn) {
        if (details == CapabilityPackage.Screen && !screenOn) details = null
    }
    val packagesContent: @Composable () -> Unit = {
        CapabilityPackagesSheet(CapabilityPackagesUiModel(screenEnabled = screenOn,
            busy = !packages.loaded || packages.busy, error = packages.error, browserEnabled = packages.browserEnabled,
            deviceShellEnabled = packages.deviceShellEnabled, rootReady = deviceAccess.mode == dev.zakocoder.app.device.DeviceMode.Root && deviceAccess.rootGranted),
            onScreenEnabled = workbench.capabilityPackages::setScreenEnabled,
            onScreenDetails = { if (screenOn) details = CapabilityPackage.Screen },
            onDeviceShellEnabled = workbench.capabilityPackages::setDeviceShellEnabled,
            onPermissions = { permissionsOpen = true },
            onBrowserEnabled = workbench.capabilityPackages::setBrowserEnabled,
            onBrowserDetails = workbench::openBrowser, onDismiss = onDismiss, fullPage = fullPage, contentPadding = contentPadding)
    }
    Box(if (fullPage) Modifier.fillMaxSize() else Modifier) {
    // Preserve the full capability list, including its viewport, under its child window.
    // Replacing the list would expose the unrelated page below the capability destination.
    if (fullPage) WorkbenchRetainedPage(covered = details != null || permissionsOpen, content = packagesContent)
    // Child dialogs must retain the actual capability sheet, not reveal Settings
    // or place an embedded destination into the caller's local layout slot.
    else packagesContent()
    when (details) {
        CapabilityPackage.Browser -> AgentBrowserPage(workbench.browser) { details = null }
        CapabilityPackage.Screen -> VirtualScreenPage(workbench, embedded = fullPage) { details = null }
        CapabilityPackage.DeviceShell -> Unit
        null -> Unit
    }
    if (permissionsOpen) {
        val app by workbench.state.collectAsStateWithLifecycle()
        DevicePermissionsPage(workbench, onBack = { permissionsOpen = false }, embedded = fullPage,
            backgroundServiceRunning = app.backgroundServiceRunning,
            backgroundServiceError = app.backgroundServiceError)
    }
    }
}
