package com.geeksville.mesh.grouptrack

import com.grouptrack.shared.help.GtHelpLinks   // SCAFFOLD-2026-11-19: the shared help table, directly

import androidx.compose.foundation.border
import androidx.compose.foundation.background   // GRPONEMAP-2026-10-22
import androidx.compose.foundation.clickable   // GRPONEMAP-2026-10-22
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding   // RIGHTTOP-2026-10-23
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Adjust
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Navigation   // VECCOMPASS-2026-10-30
import androidx.compose.ui.draw.rotate   // VECCOMPASS-2026-10-30
import androidx.compose.foundation.layout.size   // VECCOMPASS-2026-10-30
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState   // MAPTARGET4-2026-10-23
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * SHELL-2026-10-22 (2.7c ONE MAP, Fred 10-22): the launch layer -- the new start screen's scaffolding, drawn over the map.
 *
 * Fred 09:30: "remove everything from the convoy screen as a launch point -- a blank panel essentially -- add all final navigation
 * items and launch points as placeholders, then attach the placeholders to the new scaffolding." Fred 09:33: "a module for each
 * launch point; items move as modules called into the scaffolding"; the last step retires ConvoyScreen.kt and GroupTrack.kt
 * becomes the start screen.
 *
 * FOR NOW the map, recording, radio and dialogs still run in ConvoyScreen; with Settings > Layout = ONE MAP it hides its own
 * controls and draws this layer instead (GtLayout). Layout (the prototype's final design, 10-21):
 *   top centre  -- GPS / zoom information, RECORD under it
 *   left        -- MENU, then zoom + / -
 *   right       -- MODE (ANDROID ONLY / GROUP), INTERNET, KEY, FILTER, CENTRE ON ME
 *   bottom left -- the readout; bottom bar -- Map, Rides, Search, Group (Group layout only)
 * Landscape = riding (panels open from the right edge); portrait = panning (panels open above the bottom bar). Both workable.
 *
 * @param onHelp      opens the docs viewer at a document key ("manual#m-checkin") -- ConvoyScreen's docsOpen.
 * @param onZoom      +1 / -1 to the map (attached in the shell: the map's own zoom).
 * @param mapType     the map type showing (SAT, TOPO, ...) -- sets the colours (SHELL2-2026-10-22).
 * @param online      the ride map's internet check -- the INTERNET button reads Status: Online / Offline (SHELL4-2026-10-22).
 */
/** CORRRETIRE-2026-11-13 (Fred 13:32-13:38): FUNCTIONS RETIRED BY THE VECTOR CONVERSION (VECONE-2026-11-01).
 *  Listed and greyed, NOT removed -- the rows, their code and their manual sections come out during the iPad
 *  certification pass. The value is the suffix the greyed row carries: a retired row must NOT read
 *  "not attached yet" (ATTACH1-2026-10-22's wording for a row still waiting to be wired). These were attached
 *  and are finished, which is the opposite thing, and the manual still describes them.
 *  ⛔ A row listed here must also have NO entry in the `actions` bridge, or it stays live. The bridge is what
 *  decides; this map only words it. */
val GT_RETIRED: Map<String, String> = mapOf(
    // EXPORTONE-2026-11-18: "map.rm_track" was here. The ROW is gone from LaunchModules now, so there is
    // nothing left to grey or to word -- a retired row needs this entry, a removed one does not.
    // CORRCREDITS-2026-11-13: map.sources is NOT retired. Verified in ConvoyMapSourceScreen -- selectedSlot is
    // never set non-null and optTracks is never set true, so the source picker and the migration were ALREADY
    // unreachable; the screen is a credits page, and manual#map.sources tells the reader to open it. There was
    // no function to retire, and greying the row only hid the credits. map.rm_track above is the real retirement.
)

/** MAPTEXT-2026-10-23 (Fred 11:42): one line of the Map menu -- plain text, left-aligned, no box; a full-width tap target.
 *  Not attached = grey with "not attached yet". */
@Composable
private fun GtMenuLine(label: String, live: Boolean, indent: Boolean, overviewId: String, onTap: () -> Unit) {   // MENUOVERVIEW-2026-11-04: + overviewId (CODE RULE 1: required; the row's id)
    val s = GtScheme.current.value
    // SCAFFOLD-2026-11-19: the help table is loaded ONCE by the host, not per menu row.
    // BODIES-2026-11-19: GtMenuLine is its own composable, so it reads the chrome itself.
    val chrome = LocalGtPanelChrome.current
    androidx.compose.foundation.layout.Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            // CORRRETIRE-2026-11-13: a retired row says so; only a never-wired row says "not attached yet".
            if (live) label else "$label  \u00b7  " + (GT_RETIRED[overviewId] ?: "not attached yet"),
            color = if (live) s.panelText else Gt.dim,
            fontSize = 16.sp, fontWeight = if (live) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f).clickable(enabled = live, onClick = onTap)
                .padding(start = if (indent) 20.dp else 2.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
        )
        // MENUOVERVIEW-2026-11-04 (Fred 09:40): read before running -- opens the manual at this function; does NOT run it.
        if (GtHelpLinks.has(overviewId)) Text("OVERVIEW", color = s.panelText, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.border(androidx.compose.foundation.BorderStroke(1.dp, s.panelText.copy(alpha = 0.6f)),
                    androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                .clickable { chrome.openHelp(overviewId) }.padding(horizontal = 8.dp, vertical = 5.dp))
    }
}

@Composable
fun GroupTrackLaunchLayer(
    onHelp: (String) -> Unit,
    onZoom: (Int) -> Unit,
    mapType: String,
    /** GTMAP-2026-10-22: the map bar's map-type slots, and the change it makes. Required. */
    mapTypes: List<String>,
    onMapType: (String) -> Unit,
    online: Boolean,
    /** HUDHIDE-2026-11-01: the View button's label -- "View: Group" / "View: My Cart" / "View: No HUD". Required -- the only caller is ConvoyScreen (CODE RULE 1). */
    viewLabel: String,
    /** SHELL11-2026-10-22: true once checked in (Group) or recording (Android only). Required (CODE RULE 1). */
    onRide: Boolean,
    /** ATTACH1-2026-10-22 THE BRIDGE: process id -> today's function. A row with no entry stays "not attached yet". Required. */
    actions: Map<String, () -> Unit>,
    /** GRPONEMAP-2026-10-22: GRP Awareness's live status colour (green talking / red / grey off, pulsing). Required. */
    grpColor: androidx.compose.ui.graphics.Color,
    /** GTFILTER-2026-10-22: FILTER's link to the map's display state. Required. */
    filter: GtFilterBridge,
    /** GTKEY-2026-10-22: the map redraws its lines after a STYLE change in MAP KEY. Required. */
    keyStyleChanged: () -> Unit,
    /** ATTACH4-2026-10-22: CENTRE ON ME's label -- says whether the map is following. Required. */
    centreLabel: String,
    /** GTSEARCH-2026-10-22: the one-box search's link to the map. Required. */
    search: GtSearchBridge,
    onToggleView: () -> Unit,
    /** VIEWSTATE-2026-11-19: the map view's own state, PASSED IN rather than read from GtMapView
     *  (MapEngine.kt is Android-only). Required (CODE RULE 1) -- the host always knows these. */
    bearing: Float,
    tilt: Boolean,
    headingUp: Boolean,
    /** GTROUTE1-2026-10-23: Add Route checks BEFORE opening its choices. Required (CODE RULE 1) --
     *  GtRoute is 1,884 lines of Android, so the host owns the check. */
    /** SCAFFOLDDEPS-2026-11-19: GRP Awareness is ON. GroupMode persists to SharedPreferences and
     *  reads RadioSetupState, so the HOST owns it and the shell is only told the answer.
     *  Required (CODE RULE 1) -- the host always knows, and both values are legitimate. */
    group: Boolean,
    /** SCAFFOLDDEPS-2026-11-19: a map download is running or queued -- the MENU row says so.
     *  DownloadQueueManager is 1,358 lines of Android download machinery (J.Map), so the host
     *  derives the one Boolean the shell needs. Required (CODE RULE 1). */
    mapsDownloading: Boolean,
    modifier: Modifier = Modifier,
) {
    // SCAFFOLD-2026-11-19: no Context here. The host loads the help table and owns every
    // Android service this layer used to reach for; see the removals below.
    val chrome = LocalGtPanelChrome.current
    GtScheme.current.value = GtScheme.forMap(mapType)   // SHELL2-2026-10-22: buttons and panels follow the map type
    var open by rememberSaveable { mutableStateOf("") }   // the open module's id; "" = none (CODE RULE 1: no null)
    // AIFAIL-2026-11-03: another screen asks for a module (the failed AI build's OPEN FILTER) -- "" = no request
    val openReq = GtOpenModule.req.value
    androidx.compose.runtime.LaunchedEffect(openReq) { if (openReq.isNotEmpty()) { open = openReq; GtOpenModule.req.value = "" } }
    // AIFAIL-2026-11-03 v4: another screen changed FILTER (SHOW ALL LAND AND SEARCH AGAIN) -- redraw the trails as FILTER itself does
    // SCAFFOLD-2026-11-19: the host asks the shell to CLOSE its panel the same way it already asks
    // it to OPEN one. This is what lets the relocated effects keep today's behaviour exactly.
    androidx.compose.runtime.LaunchedEffect(GtOpenModule.closeTick.intValue) {
        if (GtOpenModule.closeTick.intValue > 0) open = ""
    }
    val trailsTick = GtOpenModule.trailsTick.intValue
    androidx.compose.runtime.LaunchedEffect(trailsTick) { if (trailsTick > 0) filter.trailsChanged() }
    // MAPRECIPES-2026-11-03: an AI route recipe opened from an email / Downloads -> the AI build at its summary, its FILTER applied
    // BACKUP-2026-11-03 (Fred 11:41), rewritten DRFILE-2026-11-18: every start with internet -- a CHANGED
    // (or week-old) backup WRITES its five files to the DR directory. No offer and no dialog: Fred 11-18
    // "no more email", and nothing is asked of the rider for a file written to their own folder.
    // SCAFFOLD-2026-11-19 / C28-26333: three STARTUP jobs used to run from this composable --
    // GtDbAudit.repair, GtFileHome.resetOnce, GtBackup.autoCheck. None of them is in housekeeping
    // on either platform, so on the iPad (which reaches the map through the startup road) they
    // would never have run and nothing would have said so. They are the HOST's now, and the card
    // moves them into GtStartupHousekeeping where they belong.
    // RESTOREQUEUE-2026-11-03: a recipe restore was queued -> the download queue
    // SCAFFOLD-2026-11-19: GtRecipes/GtRoute wiring moved to the host (see GtOpenModule.closeTick).
    var sub by rememberSaveable { mutableStateOf("") }   // MAPTARGET-2026-10-23: the open submenu's id; "" = the module's top level
    val openModule = LaunchModules.all.firstOrNull { it.id == open }
    // GTROUTE1-2026-10-23: the in-progress picker's "+ Plan a new route" -> the Route panel's choices.
    // RIDESEARCH-2026-10-24: Rides > Create a ride opens Search first.
    androidx.compose.runtime.LaunchedEffect(GtRideStart.wantSearch.value) { if (GtRideStart.wantSearch.value) { GtRideStart.wantSearch.value = false; open = "search" } }
    // RIDESEARCH3-2026-10-24: Search's PROCEED TO RIDE CREATION.
    androidx.compose.runtime.LaunchedEffect(GtRideStart.wantProceed.value) { if (GtRideStart.wantProceed.value) { GtRideStart.wantProceed.value = false; open = ""; actions["rides.ride.form"]?.invoke() } }
    // MAPTARGET4-2026-10-23 (Fred 09:54): maps downloading -> the Map button is GREEN with a dot; the menu's summary says so.
    // ATTACH1-2026-10-22 ONE-OPTION RULE (Fred 11:09): one process, attached -> the button runs it; otherwise it opens the panel.
    fun tap(m: LaunchModule) {
        val act = m.processes.singleOrNull()?.let { actions[it.id] }
        if (act != null) { open = ""; act() } else open = m.id
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight

        // ── top centre: drawn by ConvoyScreen (SHELL2-2026-10-22, Fred 10:08) ─────
        // RECORD is RE-POINTED: ConvoyScreen's own REC control moves to the top centre in ONE MAP (larger, red with white letters),
        // with the GPS light beside N · Z<zoom> above it -- one RECORD, no duplicate, the full check-in / REC / PAUSE / END logic.

        // ── left: MENU, zoom ───────────────────────────────────────────────────
        Column(
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // VECCOMPASS-2026-10-30 (Fred 17:36): the compass to the right of MENU (replaces the fixed "N" in front of the zoom)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                LaunchModules.bySlot(LaunchSlot.LEFT, group).forEach { m -> GtButton(m.label, { tap(m) }) }
                GtCompass(bearing, { actions["view.north"]?.invoke() })
            }
            GtButton("+", { onZoom(1) })
            GtButton("−", { onZoom(-1) })
        }

        // ── right: MODE, INTERNET, KEY, FILTER, CENTRE ON ME ─────────────────
        Column(
            // RIGHTTOP-2026-10-23 (Fred 11:15): level with RECORD (status bar + 8 dp + the GPS / N·Z row) -- was centred (SHELL10).
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 38.dp, end = 8.dp, bottom = 8.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LaunchModules.bySlot(LaunchSlot.RIGHT, group).forEach { m ->
                // SHELL3-2026-10-22 (Fred 10:12): KEY with a key, FILTER with a funnel, CENTRE ON ME with a bullseye -- icon AND label.
                when (m.id) {
                    "grp" -> Box(   // GRPONEMAP-2026-10-22: its own status box, NOT the map scheme -- the colour IS the message
                        modifier = Modifier
                            .background(grpColor, androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                            .clickable { tap(m) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) { Text(m.label, color = androidx.compose.ui.graphics.Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold) }   // GRPSTATUS-2026-10-24: white on the status colour
                    // MYDEVICE-2026-11-19 (Fred 09:48): was "Mode: Android only". Shared code drawing on BOTH
                    // platforms since e365479ec, so Android-specific wording was wrong on the iPad and
                    // imprecise on the Droid -- the mode means ONE RIDER, NO RADIO, not an operating system.
                    "mode" -> GtButton(if (group) "Mode: Group" else "Mode: My device", { tap(m) })   // SHELL4 (Fred 10:21)
                    "internet" -> GtButton(if (online) "Status: Online" else "Status: Offline", { tap(m) })   // SHELL4 (Fred 10:21)
                    // VIEWHOUSE-2026-10-30 (Fred 14:02/14:16): one source, nothing to pick -- the map button becomes 3D and orientation
                    "maptype" -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GtButton(if (tilt) "3D" else "2D", { actions["view.3d"]?.invoke() })
                        GtButton(if (headingUp) "My dir" else "N up", { actions["view.heading"]?.invoke() })
                    }
                    "key" -> GtIconButton(m.label, Icons.Filled.Key, { tap(m) })
                    "filter" -> GtIconButton(m.label, Icons.Filled.FilterAlt, { tap(m) })
                    "centre" -> GtIconButton(centreLabel, Icons.Filled.Adjust, { tap(m) })   // ATTACH4-2026-10-22
                    else -> GtButton(m.label, { tap(m) })
                }
            }
        }

        // ── bottom: readout (left) and the bottom bar ───────────────────────
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // SHELL7-2026-10-22: no READOUT placeholder -- ConvoyScreen's HUD (GPS line + MY CART / GROUP) is the readout, bottom left.
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                // SHELL11-2026-10-22 (Fred 11:19): Add Route and View SHARE one slot -- Add Route before the ride, View once on it.
                LaunchModules.bySlot(LaunchSlot.BOTTOM_BAR, group).forEach { m ->
                    if (m.id == "route") {
                        // MANUALRECHECK-2026-11-24 (Fred 12:45: "we do the recheck in the manual route
                        // start process. nothing to do with the menu"): NO CHECK HERE. The four-item menu
                        // always opens. GTROUTE1-2026-10-23 checked on this button, so one pending draft
                        // hid the menu and took BOTH route methods with it.
                        if (!onRide) GtButton("Add Route", { tap(m) })
                        else if (group) GtButton(viewLabel, onToggleView)   /* HUDHIDE-2026-11-01 */
                    } else if (m.id == "map" && mapsDownloading) GtButton(m.label + "  \u25cf", { tap(m) }, emphasis = androidx.compose.ui.graphics.Color(0xFF35C46A))   /* GRPSTATUS-2026-10-24: downloading = green */   // MAPTARGET4
                    else GtButton(m.label, { tap(m) })
                }
            }
        }

        chrome.DownloadSettingsPanel()   // DLDEFAULTS-2026-10-24: drawn by the host (BODIES-2026-11-19)
        chrome.UtahPrivatePanel()   // UTAHPRIV-2026-10-24: drawn by the host (SCAFFOLD-2026-11-19)
        // MAPCREDITS-2026-12-02: Map > Map source credits -- one shared panel, both platforms
        if (GtMapCredits.open.value) GtMapCreditsPanel { GtMapCredits.open.value = false }
        // RIDESEARCH-2026-10-24: step 2 of Create a ride -- Search has closed and the map shows the area; the form lists its routes.
        if (GtRideStart.pending.value && open != "search") {
            val rs = GtScheme.current.value
            androidx.compose.foundation.layout.Column(Modifier.align(Alignment.BottomCenter).padding(start = 8.dp, end = 8.dp, bottom = 76.dp)
                    .background(rs.panel, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .border(1.dp, rs.edge, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.Text("Create a ride: move the map to where you will ride", color = rs.panelText,
                    fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    GtButton("SEARCH", { open = "search" })
                    GtButton("PROCEED TO RIDE CREATION", { actions["rides.ride.form"]?.invoke() })   // RIDESEARCH3-2026-10-24
                    GtButton("CANCEL", { GtRideStart.cancel() })
                }
            }
        }

        // ── the open module's panel ──────────────────────────────────────────
        if (openModule != null) {
            // MAPFULL-2026-10-23 (Fred 21:50): the MAP menu opens FULL SCREEN (both orientations); every other panel as before.
            val mapFull = openModule.id == "map"
            val panelWidth = if (mapFull) maxWidth - 16.dp else if (landscape) 380.dp else maxWidth - 16.dp
            val panelMax = if (mapFull) maxHeight - 16.dp
                           else if (openModule.id == "search") maxHeight - 130.dp   // SEARCHTOP: from under RECORD down
                           else if (landscape) maxHeight - 96.dp else maxHeight * 0.55f
            Box(
                // SEARCHTOP-2026-10-22 (Fred 13:36): SEARCH opens at the TOP (under RECORD) so the keyboard never covers it.
                modifier = if (mapFull) Modifier.align(Alignment.Center)
                           else if (openModule.id == "search") Modifier.align(Alignment.TopCenter).padding(top = 110.dp)
                           else if (landscape) Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)
                           else Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp)
            ) {
                val rows = openModule.processes   // MAPTARGET4-2026-10-23: sections open in place (twisties), no submenu level
                    // RIDESORDER-2026-10-26 (Fred 10:27): Rides' checked-in carts row shows only once checked in (Group, on a ride).
                    .filter { !(it.id == "rides.carts" && !(group && onRide)) }
                GtPanel(
                    title = openModule.label,
                    helpId = openModule.id,
                    onHelp = onHelp,
                    onDone = { open = "" },   // MAPTARGET4: the menu reopens on the last section used
                    stays = openModule.stays,
                    width = panelWidth,
                    maxHeight = panelMax,
                ) {
                    // MAPTARGET4-2026-10-23 (Fred 10:04): the queue summary FIRST -- DETAILS opens the downloads panel. MAP TYPE left the
                    // menu (Fred 10:09): it is the Map: TYPE button on the map.
                    if (openModule.id == "map") {
                        chrome.QueueSummary(onOpen = { open = ""; actions["map.queues"]?.invoke() }, modifier = Modifier.fillMaxWidth())   // GTQSUM-2026-10-23: always
                        // MENUHINT-2026-11-04 (Fred 09:49): how the menu works, where it is used
                        Text("Tap a function's name to run it.\nTap OVERVIEW first to see what it does and how to use it.",   // MENUHINTFIX-2026-11-04
                            color = GtScheme.current.value.panelText, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
                                .border(androidx.compose.foundation.BorderStroke(2.dp, GtScheme.current.value.panelText),
                                    androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp))   // framed (Fred 09:50)
                    }
                    // GTFILTER-2026-10-22: FILTER draws its own body; SELECT steps the panel aside for the list.
                    if (openModule.id == "filter") GtFilterBody(filter, onSelect = { t -> open = ""; filter.openSelect(t) })
                    else if (openModule.id == "key") GtKeyBody(keyStyleChanged)   // GTKEY-2026-10-22
                    else if (openModule.id == "search") GtSearchBody(search, close = { open = "" }, autoFocus = true)   // GTSEARCH-2026-10-22
                    else rows.forEach { pr ->
                        if (pr.children.isNotEmpty()) {   // MAPOPEN-2026-10-23 (Fred 11:08): a section TITLE in plain text, its options always open below
                            Text(pr.label, color = GtScheme.current.value.panelDim, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 6.dp))
                            pr.children.forEach { ch ->   // MAPTEXT-2026-10-23 (Fred 11:42): a plain text line, left, indented -- no box
                                GtMenuLine(ch.label, actions[ch.id] != null, indent = true, overviewId = ch.id) {   // MENUOVERVIEW-2026-11-04
                                    actions[ch.id]?.let { act -> if (!openModule.stays) open = ""; act() } }
                            }
                            return@forEach
                        }
                        if (openModule.id == "map") {   // MAPTEXT-2026-10-23: the Map menu is plain text -- Map source too, not indented
                            GtMenuLine(pr.label, actions[pr.id] != null, indent = false, overviewId = pr.id) {   // MENUOVERVIEW-2026-11-04
                                actions[pr.id]?.let { act -> if (!openModule.stays) open = ""; act() } }
                            return@forEach
                        }
                        GtButton(
                            // CORRRETIRE-2026-11-13: same wording rule as GtMenuLine above.
                            if (actions[pr.id] != null) pr.label else "${pr.label}  ·  " + (GT_RETIRED[pr.id] ?: "not attached yet"),   // ATTACH1-2026-10-22: the bridge decides
                            { actions[pr.id]?.let { act -> if (!openModule.stays) open = ""; act() } },
                            modifier = Modifier.fillMaxWidth(),
                            emphasis = if (actions[pr.id] != null) androidx.compose.ui.graphics.Color.Unspecified else Gt.dim,
                            enabled = actions[pr.id] != null
                        )
                    }
                    // CLASSICOFF-2026-10-23: MENU > Classic layout removed -- ONE MAP is the only layout.
                    // CORRRETIRE-2026-11-13: a retired row is not an unattached one -- without this, greying
                    // map.sources (the Map menu's only childless top-level row) would put the 2.7c shell notice on the Map menu.
                    if (rows.any { it.children.isEmpty() && actions[it.id] == null && it.id !in GT_RETIRED } && openModule.id !in setOf("filter", "key", "search")) Text("Placeholder — 2.7c shell (SHELL-2026-10-22). Rows are attached one module at a time.",   // GTFILTER: only while rows are unattached
                        color = GtScheme.current.value.panelDim, fontSize = 12.sp, fontWeight = FontWeight.Normal)
                }
            }
        }
    }
}

/** VECCOMPASS-2026-10-30 (Fred 17:36): the compass beside MENU -- a red needle with "N", turned by the map's bearing
 *  (it points where north is on the screen). Tap = north up. */
/** COMPASS4X-2026-12-04 (Fred 13:27): the compass's size -- 1 = the 10-30 original. */
private const val COMPASS_SCALE = 3   // COMPASS3X-2026-12-04 (Fred 14:07): 4 was too big

@Composable
private fun GtCompass(bearing: Float, onClick: () -> Unit) {
    val s = GtScheme.current.value
    val red = androidx.compose.ui.graphics.Color(0xFFD32F2F)
    Box(
        modifier = Modifier
            .background(s.bg, androidx.compose.foundation.shape.RoundedCornerShape((10 * COMPASS_SCALE).dp))
            .border(androidx.compose.foundation.BorderStroke(1.dp, s.edge), androidx.compose.foundation.shape.RoundedCornerShape((10 * COMPASS_SCALE).dp))
            .clickable(onClick = onClick)
            .padding(horizontal = (10 * COMPASS_SCALE).dp, vertical = (3 * COMPASS_SCALE).dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.rotate(-bearing)) {
            Text("N", color = red, fontSize = (11 * COMPASS_SCALE).sp, fontWeight = FontWeight.Bold)
            androidx.compose.material3.Icon(Icons.Filled.Navigation,
                contentDescription = "Compass -- tap for north up", tint = red,
                modifier = Modifier.size((18 * COMPASS_SCALE).dp))
        }
    }
}

/** AIFAIL-2026-11-03: a module another screen asks the shell to open ("" = none). */
object GtOpenModule {
    val req = androidx.compose.runtime.mutableStateOf("")
    /** SCAFFOLD-2026-11-19: bumped when another screen wants the shell's panel CLOSED. 0 = never.
     *  The counterpart of [req]: the host can now ask for close as well as open, which is what the
     *  recipe and route effects need after they moved out of the layer. */
    val closeTick = androidx.compose.runtime.mutableIntStateOf(0)
    /** AIFAIL-2026-11-03 v4: bumped when another screen changes FILTER -- the shell redraws the trails. 0 = never. */
    val trailsTick = androidx.compose.runtime.mutableIntStateOf(0)
}
