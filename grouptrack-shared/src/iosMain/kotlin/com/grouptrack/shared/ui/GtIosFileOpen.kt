package com.grouptrack.shared.ui

import com.geeksville.mesh.convoy.GtFileOpen
import com.geeksville.mesh.convoy.GtFileOpenHost
import com.geeksville.mesh.convoy.RideImportLauncher
import com.geeksville.mesh.grouptrack.GtAiRecipe
import com.geeksville.mesh.grouptrack.GtOpenModule
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.IosImportPaths
import com.grouptrack.shared.platform.IosRecipes
import com.grouptrack.shared.platform.IosRideFiles
import com.grouptrack.shared.platform.IosRideImportPlatform
import com.grouptrack.shared.platform.iosStorage
import com.grouptrack.shared.ride.RideFiles

/**
 * FILEOPEN-2026-12-03 step B: the iPad's half of the SHARED file-open dispatch (GtFileOpen, commonMain, proven on
 * Droid 1 in step A). Each body is the iPad piece that already does the same job; the rules are all shared.
 */
internal object IosFileOpenHost : GtFileOpenHost {
    private val plat = IosRideImportPlatform()
    /** A map recipe that arrived from outside: Saved map recipes opens with it picked (Android GtRecipes.pick). */
    var pick: String = ""
    override fun rideFiles(): RideFiles = IosRideFiles()
    override fun recipesReceivedDir(): String = IosRecipes.receivedDir().toString()
    override fun recipePicked(path: String) { pick = path }
    /** Android: GroupTrackScreen builds it with GtRoute.buildFromRecipeJson; the iPad's shared build is GtAiRecipe. */
    override fun routeRecipeReceived(json: String) {
        GtOpenModule.closeTick.intValue++
        if (!GtAiRecipe.buildFromRecipeText(json, true)) RideImportLauncher.message.value = "Could not open the route recipe."
    }
    override fun convoyImportDir(name: String): String = (iosStorage().filesDir() / name).toString()
    override fun initMapSources() = plat.initMapSources()
    override fun offer(gpxPath: String) = plat.offer(gpxPath)
    override fun bringForward() = plat.bringForward()   // a logged no-op: iOS brings the app forward itself when it opens a file
}

/** Files that arrive before the app is up wait here until the map has opened (the seams and the import layer exist). */
internal object IosFileOpenInbox {
    private val log = gtLogger("ConvoyFileReceiver")
    private var ready = false
    private val waiting = ArrayList<Pair<String, String>>()

    /** Called once the map screen is up (GtIosPanels, after the startup jobs). */
    fun ready() {
        ready = true
        val w = ArrayList(waiting); waiting.clear()
        for ((n, c) in w) dispatch(n, c)
    }

    fun receive(name: String, content: String) {
        if (!ready) { log.i { "FILEOPEN-2026-12-03: $name waits for the app to open" }; waiting.add(name to content); return }
        dispatch(name, content)
    }

    private fun dispatch(name: String, content: String) {
        val outcome = try { GtFileOpen.receive(IosFileOpenHost, name, content, bringForward = true) }
        catch (e: Exception) { log.e { "FILEOPEN-2026-12-03: $name failed: ${e.message}" }; GtFileOpen.Outcome("Could not open the file: ${e.message}", null) }
        // ARCHIVE-2026-11-17 (Fred rule 2), as Android's receiver: a recognised arrival is kept in its family's folder.
        outcome.family?.let { fam ->
            try {
                val fs = okio.FileSystem.SYSTEM
                val dir = IosImportPaths().groupTrackRoot() / fam.dirName
                fs.createDirectories(dir)
                fs.write(dir / name) { writeUtf8(content) }
            } catch (e: Exception) { log.w { "FILEOPEN-2026-12-03: archive of $name failed: ${e.message}" } }
        }
        // FILEOPENTOAST-2026-12-03: a toast, as Android's receiver shows it -- not the ride import's alert (wrong title for a GPX or a recipe)
        if (outcome.message.isNotEmpty()) com.geeksville.mesh.grouptrack.GtRouteLaunch.toast(outcome.message)
    }
}

/** Swift's .onOpenURL hands the file over here (name + text). Kotlin file GtIosFileOpen.kt -> GtIosFileOpenKt. */
fun gtOpenFile(name: String, content: String) = IosFileOpenInbox.receive(name, content)

/** DRZIP-2026-12-04: a GTDR opened with GroupTrack -- Swift copies it to a local [path] (it is binary); the shared checklist unpacks it. */
fun gtOpenGtdr(name: String, path: String) {
    if (!com.geeksville.mesh.grouptrack.GtDrPack.arrived(path, name))   // DRLANE-2026-12-23: refused, not queued
        com.geeksville.mesh.grouptrack.GtRouteLaunch.toast(com.geeksville.mesh.convoy.GtImportLane.busyMessage())
}
