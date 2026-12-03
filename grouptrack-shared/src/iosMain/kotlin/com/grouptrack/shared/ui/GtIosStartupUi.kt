package com.grouptrack.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import com.geeksville.mesh.grouptrack.GtOpenModule
import com.geeksville.mesh.grouptrack.GtStartup
import com.geeksville.mesh.grouptrack.GtStartupPrims
import com.geeksville.mesh.grouptrack.GtStartupScreen
import com.geeksville.mesh.grouptrack.GtTheme
import com.geeksville.mesh.grouptrack.LocalGtPanelChrome
import com.grouptrack.shared.net.GtRiderProfile
import com.grouptrack.shared.platform.GtBuildInfo
import com.grouptrack.shared.platform.GtIosLocation
import com.grouptrack.shared.platform.GtIosStartup
import com.grouptrack.shared.platform.IosBuildInfo
import com.grouptrack.shared.platform.IosSettings
import com.grouptrack.shared.settings.GtSettings
import com.grouptrack.shared.startup.GtStartupHousekeeping
import platform.CoreLocation.CLLocationManager
import platform.UIKit.UIViewController
import kotlinx.coroutines.launch

/**
 * STARTUPSTD-2026-12-03: the iPad's PRIMITIVES for the shared startup process (GtStartup.kt) and the controller the
 * app opens first (StartupRoad.swift). Facts and actions only -- every rule and the order are in GtStartup.
 */
internal object IosStartupPrims : GtStartupPrims {
    /** No iPad version ever stored data outside the app, so the storage check runs here and never fires. */
    override fun legacyStorageData(): Boolean = false

    /** The existing iPad entry -- the same shared container Android runs. */
    override fun housekeeping(): GtStartupHousekeeping.Result {
        val r = GtIosStartup.run()
        GtIosStartup.everyLaunch()
        return GtStartupHousekeeping.Result(ran = r.ran, cleared = r.cleared, needsReload = r.needsReload, error = r.error)
    }

    override fun backgroundLocationGranted(): Boolean = GtIosLocation.backgroundGranted()

    /** Held for the life of the app: iOS shows the prompt for the manager that asked. */
    private val askMgr by lazy { CLLocationManager() }

    /** iOS answers the "Always" prompt asynchronously and may show it later, so the step is not repeated in this
     *  session after asking: the rider's answer is read again on the next launch. */
    @Composable
    override fun rememberBackgroundLocationRequest(onAnswered: () -> Unit): () -> Unit = {
        askMgr.requestAlwaysAuthorization()
        GtStartup.skipBackground()
        onAnswered()
    }

    /** No radio setup is saved on the iPad until its comm container is complete (C28-26455 IOSCOMM2). */
    override fun radioSetupSaved(): Boolean = false

    /** GRP Awareness opens through the shared module request, as CHECK IN's onOpenGrpAwareness does. */
    override fun openRadioConnect() { GtOpenModule.req.value = "grp" }

    override fun settings(): GtSettings = IosSettings()
    override fun build(): GtBuildInfo = IosBuildInfo()
    override fun profileLoad(): GtRiderProfile? = IosProfile.store.load()
    override fun profileSave(p: GtRiderProfile): String? = IosProfile.store.save(p)

    // STARTUPJOBS-2026-12-03
    override fun releaseVersion(): String =
        (platform.Foundation.NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String) ?: "?"
    /** No iPad release ever showed a document before the ledger existed. */
    override fun legacyLastShownVersion(): String = ""
    /** The same shared repair Android runs, scheduled with a coroutine where Android uses a thread. */
    override fun dbAudit() {
        com.grouptrack.shared.startup.GtDbAuditPort.repair(com.grouptrack.shared.platform.IosHkEnv(tag = "DbAudit")) { delayMs, body ->
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                kotlinx.coroutines.delay(delayMs)
                try { body() } catch (e: Exception) { com.grouptrack.shared.log.gtLogger("DbAudit").e { "DBREPAIR failed: ${e.message}" } }
            }
        }
    }
    /** The iPad makes each file-home folder where it writes (GtIosArtifactSink); there is no one-time reset to run. */
    override fun fileHome() {}

    /** Apple does not allow an app to close itself. */
    override val canExit: Boolean = false
}

/** The first thing the iPad app shows. [onDone] opens the app. Chrome and theme as gtGroupTrackController. */
fun gtStartupController(onDone: () -> Unit): UIViewController =
    ComposeUIViewController(configure = { enforceStrictPlistSanityCheck = false }) {
        CompositionLocalProvider(LocalGtPanelChrome provides GtPanelChromeIos) {
            GtTheme { StartupHost(onDone) }
        }
    }

@Composable
private fun StartupHost(onDone: () -> Unit) {
    // Before GtStartup.begin can read the install ledger or count trails (Android: MainActivity.onCreate).
    remember { installIosStateImportSeams(); true }
    // HELP on a startup panel opens the manual here; GtGroupTrackScreen takes the opener over once the app opens.
    val doc = remember { mutableStateOf("") }
    remember { GtPanelChromeIos.opener = { k -> doc.value = k }; true }
    // IOSSAFEAREA-2026-12-03: the host ignores the safe area (StartupRoad.swift), so keep the panels out of the status bar
    // and the home indicator; paint the strip behind them in the panel colour.
    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()
        .then(androidx.compose.ui.Modifier.background(com.geeksville.mesh.grouptrack.Gt.panel))
        .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing)) {
        GtStartupScreen(IosStartupPrims, onProceed = onDone, onExit = {})
    }
    if (doc.value.isNotEmpty()) androidx.compose.ui.window.Dialog(onDismissRequest = { doc.value = "" },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        IosDocView(doc.value) { doc.value = "" }
    }
}
