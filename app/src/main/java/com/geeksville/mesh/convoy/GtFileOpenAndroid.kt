package com.geeksville.mesh.convoy

import android.content.Context
import android.content.Intent
import com.geeksville.mesh.grouptrack.GtPathsAndroid
import com.geeksville.mesh.grouptrack.GtRecipes
import com.grouptrack.shared.ride.RideFiles

/** FILEOPEN-2026-12-03: Android's half of the shared file-open dispatch (GtFileOpen.kt, commonMain). Each body is
 *  the call the Android dispatch made before the move. */
class GtFileOpenAndroid(private val context: Context) : GtFileOpenHost {
    override fun rideFiles(): RideFiles = GtRidesAndroid.Files(context)
    override fun recipesReceivedDir(): String = GtRecipes.receivedDir(context).path
    override fun recipePicked(path: String) { GtRecipes.pick.value = path }
    override fun routeRecipeReceived(json: String) { GtRecipes.routeRecipe.value = json }
    override fun convoyImportDir(name: String): String = java.io.File(GtPathsAndroid.files(context), name).path
    override fun initMapSources() { MapSourceManager.init(context.applicationContext) }   // MAPINIT-2026-09-24
    override fun offer(gpxPath: String) { RideImportLauncher.offer(gpxPath) }               // RIDEIMPORT4-2026-12-01
    override fun bringForward() {
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(launch)
        }
    }
}
