package com.geeksville.mesh.grouptrack

import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.core.content.ContextCompat
import com.geeksville.mesh.convoy.ConvoyProfileStore
import com.geeksville.mesh.convoy.GrpAwarenessLauncher
import com.geeksville.mesh.convoy.GroupTrackConversion
import com.geeksville.mesh.convoy.RadioSetupState
import com.geeksville.mesh.convoy.RiderProfile
import com.geeksville.mesh.convoy.StartupHousekeeping
import com.grouptrack.shared.net.GtRiderProfile
import com.grouptrack.shared.platform.GtBuildInfo
import com.grouptrack.shared.settings.GtSettings
import com.grouptrack.shared.startup.GtStartupHousekeeping

/**
 * STARTUPSTD-2026-12-03: Android's PRIMITIVES for the shared startup process (GtStartup.kt). Facts and actions
 * only -- every rule and the order are in GtStartup. Each body is the call the 2.7f authority gate made.
 */
class GtStartupAndroid(private val ctx: Context) : GtStartupPrims {

    /** An update with no completed conversion record = data from before 2.6g. A fresh install still writes the
     *  record (recordFreshInstall), as the gate always did, so a later update is never mistaken for old data. */
    override fun legacyStorageData(): Boolean {
        if (GroupTrackConversion.isComplete(ctx)) return false
        if (GroupTrackConversion.isFreshInstall(ctx)) { GroupTrackConversion.recordFreshInstall(ctx); return false }
        return true
    }

    /** The existing entry: GtCertGuard check, then the shared container; then the gate's everyLaunch call. */
    override fun housekeeping(): GtStartupHousekeeping.Result {
        val r = StartupHousekeeping.run(ctx)
        StartupHousekeeping.everyLaunch(ctx)
        return GtStartupHousekeeping.Result(ran = r.ran, cleared = r.cleared, needsReload = r.needsReload, error = r.error)
    }

    override fun backgroundLocationGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    @Composable
    override fun rememberBackgroundLocationRequest(onAnswered: () -> Unit): () -> Unit {
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> onAnswered() }
        return {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                launcher.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            else onAnswered()
        }
    }

    override fun radioSetupSaved(): Boolean = RadioSetupState.hasSavedConfig(ctx)

    /** As the gate's YES: the session flag, then GRP Awareness (a Main.kt overlay, drawn above the NavHost). */
    override fun openRadioConnect() { RadioSetupState.markYes(); GrpAwarenessLauncher.open() }

    override fun settings(): GtSettings = GtSettingsAndroid(ctx)
    override fun build(): GtBuildInfo = GtBuildInfoAndroid()

    override fun profileLoad(): GtRiderProfile? = ConvoyProfileStore.load()?.let {
        GtRiderProfile(it.userId, it.firstName, it.lastName, it.callsign, it.email, it.cell, it.defaultRole, it.vehicleType, it.team)
    }
    override fun profileSave(p: GtRiderProfile): String? = ConvoyProfileStore.save(
        RiderProfile(p.userId, p.firstName, p.lastName, p.callsign, p.email, p.cell, p.defaultRole, p.vehicleType, p.team))

    // STARTUPJOBS-2026-12-03
    override fun releaseVersion(): String = com.geeksville.mesh.BuildConfig.VERSION_NAME
    /** MeshNavFold.docToShow's marker, read once so a rider updating from 2.7f gets the release notes, not the Quick Start. */
    override fun legacyLastShownVersion(): String = try {
        val f = java.io.File(com.geeksville.mesh.convoy.SpatialDbManager.dbDir(), "docs_shown_version")
        if (f.exists()) f.readText().trim() else ""
    } catch (e: Exception) { "" }
    override fun dbAudit() = GtDbAudit.repairNow(ctx)   // STARTJOBS-2026-12-23: synchronous, before the map
    override fun fileHome() { com.geeksville.mesh.convoy.GtFileHome.resetOnce(ctx) }

    override val canExit: Boolean = true
}
