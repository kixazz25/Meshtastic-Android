package com.geeksville.mesh.grouptrack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.geeksville.mesh.convoy.ArtifactDetailPanel
import com.geeksville.mesh.convoy.GtArtifactOps
import com.geeksville.mesh.convoy.HomeStateImportController
import com.geeksville.mesh.convoy.RouteTrailhead
import com.grouptrack.shared.artifact.GtArtifactFiles
import com.grouptrack.shared.artifact.GtArtifactResult
import com.grouptrack.shared.artifact.GtTrackFileReader
import com.grouptrack.shared.mapstate.GtMapState
import com.grouptrack.shared.spatial.GtRead
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * CARDHOST-2026-12-17 -- ROUTEHOSTS step 2 part B (Fred 16:29: "route details should be a shared panel with shared processes.
 * nothing should be missing"; 16:47: "complete part b tonight").
 *
 * THE ROOT CAUSE it removes: the details card (ArtifactDetailPanel) was shared, but Android (GroupTrackScreen.kt) and the iPad
 * (GtIosPanels.kt) each wired its 24 actions themselves, and the iPad's lacked RENAME, CHANGE TYPE, CREATE A RIDE, create a ride
 * from a track, the trailhead functions, and wired SAVE MAPS to "not built". This is the ONE host: every action is shared code --
 * GtArtifactOps (part A), the shared reader, the shared recipe build, the shared ride form, the shared share/export service with
 * the platform's installed sink (GtFolderService.sink), the shared corridor download (GtArea "corridor" -> GtMapLaunch).
 *
 * What the platform passes -- primitives only:
 *  [js]        run JS on the map (the redraw after a change).
 *  [onDeleted] the host's own list bookkeeping after a delete (Android drops the row from its open SELECT list).
 *  [onDismiss] close the card: (type, id) = FIT that item, (null, null) = just close. The map's LAYER STATE (which layers are on,
 *              which items are selected) is still each host's own -- FIT writes it -- so it stays the host's until the map-layer
 *              state is shared (the next root cause, ROUTEHOSTS step 3).
 */
@Composable
fun GtArtifactDetailHost(
    artifactType: String,
    id: String,
    js: (String) -> Unit,
    onDeleted: (String) -> Unit,
    onDismiss: (String?, String?) -> Unit,
) {
    val scope = GtArtifactOps.ui   // CARDSCOPE-2026-12-17: outlives the card, so the result is always shown (was rememberCoroutineScope)
    val io = GtMapHost.io()
    val refresh = { js("try{if(window.triggerViewportUpdate)triggerViewportUpdate()}catch(e){}") }
    val say: (String) -> Unit = { m -> GtRouteLaunch.toast(m) }
    // CODE RULE 1: null = no spatial database open -- reads then return nothing and the card shows what it can.
    fun read(): GtRead? = HomeStateImportController.spatialConn()?.let { GtRead(it, HomeStateImportController.extConn()) }
    fun files(): GtArtifactFiles? = read()?.let { r ->
        val env = HomeStateImportController.env()
        GtArtifactFiles(r, GtTrackFileReader { h ->
            val f = env.paths.tracksDir() / (h + ".gpx")
            try { if (env.files.fs.exists(f)) env.files.fs.read(f) { readUtf8() } else null } catch (e: Exception) { null }
        }, com.geeksville.mesh.convoy.GtFolderService.sink())
    }
    val recipe = remember(artifactType, id) { if (artifactType == "Routes") read()?.routeRecipeText(id)?.takeIf { GtAiRecipe.isRecipe(it) } else null }   // RECIPETEST-2026-12-18: a real recipe, not a trailhead alone
    fun close() = onDismiss(null, null)

    ArtifactDetailPanel(
        artifactType = artifactType,
        id = id,
        mapKey = GtMapState.rideKey(),
        onRefreshMap = { refresh() },
        trackStart = { tid -> GtArtifactOps.trackStart(tid) },
        trailheadsNear = { lat, lon, mi -> read()?.trailheadsNear(lat, lon, mi)?.map { RouteTrailhead(it.name, it.lat, it.lon, false) } ?: emptyList() },
        insertTrailhead = { nm, lat, lon -> GtArtifactOps.insertTrailhead(nm, lat, lon) },
        routeNameExists = { n -> read()?.routeNameExists(n) ?: false },
        onLoadDetail = { t, d -> read()?.getArtifactDetail(t, d) ?: emptyMap() },
        onLoadAliases = { t, d -> read()?.getAliasesFor(t, d) ?: emptyList() },
        onRename = { aid, nm -> scope.launch { withContext(io) { GtArtifactOps.rename(artifactType, aid, nm) }?.let(say); refresh() } },
        onDelete = { aid -> scope.launch {
            val msg = withContext(io) { GtArtifactOps.delete(artifactType, aid) }
            if (msg != null) say(msg) else { onDeleted(aid); refresh() }
        } },
        onShare = { aid -> scope.launch {
            val r = withContext(io) { files()?.share(artifactType, aid) }
            say(when (r) {
                null -> "The database will not open \u2014 nothing was shared."
                is GtArtifactResult.Mailed -> "Saved to GroupTrack Map Features \u2014 pick your mail app"
                is GtArtifactResult.NoMailApp -> "No email app \u2014 the file is in GroupTrack Map Features."
                is GtArtifactResult.Failed -> "Share failed: " + r.why
                else -> "Shared"
            })
        } },
        onExport = { aid -> scope.launch {
            val r = withContext(io) { files()?.export(artifactType, aid) }
            say(when (r) {
                null -> "The database will not open \u2014 nothing was exported."
                is GtArtifactResult.Ok -> "Exported to GroupTrack Map Features"
                is GtArtifactResult.Failed -> "Export failed: " + r.why
                else -> "Exported"
            })
        } },
        onShowNotes = if (artifactType == "Routes") ({ rid -> close(); GtRouteNotes.routeId.value = rid }) else null,
        onAddRide = { _, rid -> close(); RideFormLauncher.open(rid) },   // the shared ride form, starting with this route
        onCreateRideFromTrack = { tid, name, desc, th -> scope.launch {
            val rid = withContext(io) { GtArtifactOps.trackToRoute(tid, name, desc, th) }
            if (rid == null) say("Could not make a route from this track") else { close(); RideFormLauncher.open(rid) }
        } },
        onBuildFromRecipe = if (recipe != null) ({ _ ->
            close()
            if (!GtAiRecipe.buildFromRecipeText(recipe, true)) say("That is not a GroupTrack route recipe.")
        }) else null,
        // SAVE MAPS on the card is the CORRIDOR download (the area button is retired on the panel itself): the shared confirm and the
        // shared corridor queue, as Map > download maps by corridor (GtMapLaunch "corridor").
        onDownloadCorridor = { hash ->
            val box = GtArtifactOps.corridorBox(hash)
            if (box == null) say("No geometry stored for this item")
            else { close(); GtArea.corridorHash.value = hash; GtArea.box.value = box; GtArea.ready.value = "corridor" }
        },
        onChangeType = { wid, t -> scope.launch { withContext(io) { GtArtifactOps.changeType(wid, t) }?.let(say); refresh() } },
        onDeleteAlias = { aliasId -> GtArtifactOps.deleteAlias(aliasId)?.let(say) },   // in order: the panel reloads its names right after
        onDismiss = onDismiss,
    )
}
