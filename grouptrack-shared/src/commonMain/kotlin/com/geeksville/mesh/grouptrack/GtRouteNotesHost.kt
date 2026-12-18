package com.geeksville.mesh.grouptrack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.geeksville.mesh.convoy.HomeStateImportController
import com.geeksville.mesh.convoy.gtNotesFromNarrative
import com.grouptrack.shared.spatial.GtRead

/*
 * ROUTENOTESHOST-2026-12-17 (Fred 16:02-16:05: "shared screens, shared processes -- fix root cause"; "primitives are the only
 * seams; differences should be in software, not in services").
 *
 * THE ROOT CAUSE: the route-details panel (GtNotesPanel) was shared, but each platform had its OWN HOST deciding what its buttons
 * do -- Android RouteModule.kt:580-604, the iPad GtIosPanels.kt:2416-2430 -- and the iPad's never got BUILD FROM RECIPE, CREATE A
 * RIDE or HELP. This is the ONE host. Both platforms call GtRouteNotesHost(backHandler) and hold no copy of their own.
 *
 * Everything here is shared software over shared services: the shared reader (GtRead) on the platform's database CONNECTION (the
 * primitive, HomeStateImportController.spatialConn / extConn, installed at start-up on both), the shared notes builder, the shared
 * recipe build (GtAiRecipe), the shared ride form (RideFormLauncher, now carrying the route); HELP / ISSUE / close come from the panel standard itself
 * (GtStdHelpIssueClose, STDCHROME-2026-12-17 -- Fred 16:07: "help is a global standard process for common screen design").
 * The only thing passed in is the platform back key -- a primitive (Android: BackHandler; the iPad has none).
 */

/** The saved route whose route-details panel is open; "" = closed. Android's GtRoute.savedNotesRouteId and the iPad's notesRouteId
 *  ARE this state, so every place that opened the panel before still opens it. */
object GtRouteNotes {
    val routeId = mutableStateOf("")
    fun close() { routeId.value = "" }
}

/** The details card to open, asked for by shared code (ROUTE DETAILS here). Each platform's card host takes it and clears it --
 *  until the card's host is shared too (ROUTEHOSTS-2026-12-17 step 2), when the card reads it directly. */
object GtDetailOpen {
    val type = mutableStateOf("")
    val id = mutableStateOf("")
    fun open(t: String, i: String) { type.value = t; id.value = i }
    fun clear() { type.value = ""; id.value = "" }
}

@Composable
fun GtRouteNotesHost(backHandler: @Composable (Boolean, () -> Unit) -> Unit) {
    val rid = GtRouteNotes.routeId.value
    if (rid.isEmpty()) return
    backHandler(true) { GtRouteNotes.close() }
    // CODE RULE 1: a null connection is a real state (no spatial database) -- the panel then shows the route id and no sections.
    val read = remember(rid) { HomeStateImportController.spatialConn()?.let { GtRead(it, HomeStateImportController.extConn()) } }
    val title = remember(rid) {
        val nm = read?.routeNameById(rid)
        val also = read?.getAliasesFor("route", rid)?.mapNotNull { it["alias"] }?.filter { it != nm } ?: emptyList()
        if (nm == null) "Route details" else nm + (if (also.isEmpty()) "" else " (also: " + also.joinToString(", ") + ")") + " \u2014 route details"
    }
    val sections = remember(rid) { gtNotesFromNarrative(read?.routeNarrative(rid)) }
    val recipe = remember(rid) { read?.routeRecipeText(rid)?.takeIf { GtAiRecipe.isRecipe(it) } }   // RECIPETEST-2026-12-18: a real recipe, not a trailhead alone
    GtNotesPanel(
        title = title,
        sections = sections,
        onClose = { GtRouteNotes.close() },
        // As Android RouteModule.buildFromRecipe: the route's recipe into the shared AI flow, opening at the SUMMARY (filter applied).
        onBuildFromRecipe = if (recipe != null) ({
            GtRouteNotes.close()
            if (!GtAiRecipe.buildFromRecipeText(recipe, true)) GtRouteLaunch.toast("That is not a GroupTrack route recipe.")
        }) else null,
        onRouteDetails = { GtRouteNotes.close(); GtDetailOpen.open("Routes", rid) },
        // HELP / ISSUE / close are the panel standard's own (GtStdHelpIssueClose inside GtNotesPanel) -- nothing to wire here.
        onCreateRide = { GtRouteNotes.close(); RideFormLauncher.open(rid) },   // the shared ride form, starting with this route
    )
}
