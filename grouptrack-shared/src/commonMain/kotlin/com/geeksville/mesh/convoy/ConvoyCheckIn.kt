package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.Gt   // STD1-2026-10-24
import com.grouptrack.comm.CommConfig   // CHECKINSHARE-2026-12-05
import com.grouptrack.shared.net.GtRiderProfile   // CHECKINSHARE-2026-12-05
import com.grouptrack.shared.ride.GtRideStore   // CHECKINSHARE-2026-12-05
import androidx.compose.foundation.layout.heightIn   // CHECKINTIGHT-2026-09-29
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll   // CHECKINORG-2026-09-28
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * CHECKIN-2026-09-27 (Fred) -- the PRE-RIDE CHECK-IN: the first state of the recording sequence (CHECK_IN). You cannot
 * record until you have checked in. Resolves, for THIS ride only: the ride, the callsign and the role (defaults from the
 * profile, overridable; the profile is never changed). Stored as the enrollment (created_by 'login').
 *  - The rides: open, recent rides on this tablet (dated today or earlier, not expired), today's first. Exactly one
 *    today -> pre-selected. "No scheduled ride" -> a normal recording: no survey, no sharing, the rider names the track.
 *  - The organizer of the chosen ride -> Leader pre-selected; others -> the profile's default role.
 *  - CHECKINAPPLY-2026-09-28: the radio is compared with the ride by NETWORK; when it is not set up for the ride,
 *    CHECK IN runs the configurator's own apply on that ride first, then checks in (or reopens, choices kept).
 * Completing the check-in does NOT start recording: the button then reads REC (a second tap records).
 */
/**
 * CHECKINSHARE-2026-12-05 (Fred 12-05 19:31 "share the screens ... share the process code from a common source"): THIS FILE MOVED AS IS from
 * app/.../convoy/ConvoyCheckIn.kt -- Android's check-in, the one both platforms draw. Only the platform's values changed:
 *   GrpAwarenessLauncher.connected / .myNodeNum / thenCheckIn + open()  -> radioOn / nodeNum / onOpenGrpAwareness (the platform's radio)
 *   lastAppliedRide(LocalContext, ..)                                   -> GtRadioApply.lastAppliedRide(config, ..) (the same rule, shared)
 *   ConvoyProfileStore.load()                                           -> loadProfile() (the platform's profile database)
 *   ConvoyRideStore.* (Android's front door)                            -> GtRideStore.* (what it called -- the same fields)
 *   java.time.LocalDate.now() / NetworkGenerator.DEFAULT_CHANNEL        -> GtRideStore.env.today() / .defaultChannel (the same values)
 *   GtHelpButton("record.checkin") (needs Android's context)            -> help()
 * The iPad's transcription (grouptrack/GtCheckInSheet.kt) retires when the iPad draws this one.
 */
/** CHECKINAPPLY-2026-09-28 (Fred): the check-in's switch, shared -- it closes while the radio is set up for the ride and
 *  reopens with the rider's choices if that setup fails. */
object CheckInLauncher {
    val showing = androidx.compose.runtime.mutableStateOf(false)
    /** The rider's choices kept while the radio is set up. CODE RULE 1: null = none kept (a fresh check-in). */
    var pending: Pending? = null
    data class Pending(val rideId: String?, val callsign: String, val role: String, val showOnMap: Boolean, val error: String)
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CheckInSheet(onDone: (GtRideStore.CheckIn, Boolean) -> Unit, onCancel: () -> Unit,
                 heldBy: Map<String, String>,
                 // CHECKINSHARE-2026-12-05: the platform's values -- device facts and actions, no rules
                 radioOn: Boolean, nodeNum: Int?, config: CommConfig, loadProfile: () -> GtRiderProfile?,
                 onOpenGrpAwareness: () -> Unit, help: @Composable () -> Unit) {   // HELDROLE-2026-09-29: special role -> the callsign of ANOTHER cart holding it (as SELECT CART shows)   // CHECKINMAP: + show on the ride map
    val me = remember { loadProfile() }
    val rides = remember { GtRideStore.openRecentRides() }
    val today = remember { GtRideStore.env.today() }
    val todays = rides.filter { it.date == today }
    val roles = listOf("leader" to "Leader", "rider" to "Rider", "middle" to "Middle", "tail_gunner" to "Tail gunner")
    fun defaultRole(r: GtRideStore.RideChoice?): String {
        if (r != null && me != null && r.organizerId == me.userId) return "leader"
        val d = (me?.defaultRole ?: "rider").lowercase().replace(' ', '_')
        return if (roles.any { it.first == d }) d else "rider"
    }
    // CODE RULE 1: null is a real choice -- "No scheduled ride".
    // CHECKINAPPLY-2026-09-28: a check-in reopened after a failed radio setup comes back with the rider's choices.
    val kept = remember { CheckInLauncher.pending.also { CheckInLauncher.pending = null } }
    var chosen by remember { mutableStateOf(kept?.let { k -> rides.firstOrNull { it.rideId == k.rideId } } ?: todays.singleOrNull()) }
    var picked by remember { mutableStateOf(kept != null || todays.size == 1) }   // otherwise the rider must choose
    var callsign by remember { mutableStateOf(kept?.callsign ?: me?.callsign ?: "") }
    var role by remember { mutableStateOf(kept?.role ?: defaultRole(chosen)) }
    // CHECKINMAP-2026-09-28 (Fred): show the checked-in ride's route and trailhead on the ride map (rides only).
    var showOnMap by remember { mutableStateOf(kept?.showOnMap ?: true) }
    // CHECKINAPPLY-2026-09-28 (Fred): is the connected radio on THIS ride's network? Compared by NETWORK -- a radio
    // applied from another ride on the same network (e.g. the organizer's own) is already right.
    // CHECKINSHARE-2026-12-05: radioOn / nodeNum are the platform's (Android: GRP Awareness's connected flag and node number)
    val last = remember(nodeNum, radioOn) { com.grouptrack.shared.comm.GtRadioApply.lastAppliedRide(config, nodeNum) }   // (rideId, title), or null
    val chosenNet = remember(chosen?.rideId) { chosen?.rideId?.let { GtRideStore.rideForEdit(it)?.configId } }
    val lastNet = remember(last) { last?.first?.let { GtRideStore.rideForEdit(it)?.configId } }
    // DEFAULTNET-2026-10-10: a ride on the GroupTrack default network needs setup only if this radio was moved to
    // another ride's network; a radio never applied (lastNet null) is on the default from install.
    val onDefault = chosenNet == GtRideStore.env.defaultChannel
    val needsSetup = chosen != null && radioOn &&
        (if (onDefault) (lastNet != null && lastNet != chosenNet) else (lastNet == null || lastNet != chosenNet))
    // NORIDEDEFAULT-2026-10-10 (Fred): "No scheduled ride" uses the GroupTrack default config unless the rider asks
    // otherwise. The radio is on the default if it was never applied (install) or last got the default / a default ride.
    val radioOnDefault = last == null || lastNet == GtRideStore.env.defaultChannel ||
        (last.first == null && (last.second == "GroupTrack default" || last.second.startsWith("GroupTrack default \u2014 for ")))   // CHECKINRADIO2-2026-12-06: the default given under a " — for <radio>" title is the default
    var keepRadioAsIs by remember { mutableStateOf(false) }
    val noRideNeedsDefault = picked && chosen == null && radioOn && !radioOnDefault && !keepRadioAsIs
    val dim = Gt.dim

    AlertDialog(
        onDismissRequest = onCancel,
        // COSMETICS-2026-10-06 (Fred): narrower, and SOLID black -- the map must never show through text you have to read.
        // CHECKINWIDTH-2026-10-06 (Fred): original width -- 340 dp made the role buttons wrap (Tail gunner vertical).
        containerColor = Gt.panel,   // STD1I-2026-10-24: was solid black (10-06); panels are solid now
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
        tonalElevation = 0.dp,
        title = {   // CHKINSTD-2026-10-22 (Fred 12:19): the standard top bar -- HELP ✕ top right
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("Check in", modifier = Modifier.weight(1f))
                help()
                com.geeksville.mesh.grouptrack.GtCloseButton(onCancel)
            }
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text("Which ride?", fontWeight = FontWeight.Bold)
                // CHECKINRIDES-2026-09-28 (Fred): one list by date, newest first (upcoming above today, past below), in its own
                // scrolling box that opens POSITIONED AT TODAY: scroll up or down.
                // CHECKINORG-2026-09-28 (Fred): All, or one organizer -- the organizers taken from the rides themselves.
                var rideFilter by remember { mutableStateOf("") }   // "" = All; otherwise an organizer's name
                val organizers = remember(rides) { rides.map { it.organizerName }.filter { it.isNotBlank() }.distinct().sorted() }
                if (organizers.isNotEmpty()) Row(modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(selected = rideFilter.isEmpty(), onClick = { rideFilter = "" }, label = { Text("All") })
                    organizers.forEach { o -> FilterChip(selected = rideFilter == o, onClick = { rideFilter = o }, label = { Text(o) }) }
                }
                val shown = rides.filter { r -> rideFilter.isEmpty() || r.organizerName == rideFilter }
                val todayAt = shown.indexOfFirst { it.date <= today }.let { if (it < 0) (shown.size - 1).coerceAtLeast(0) else it }
                val rideList = androidx.compose.foundation.lazy.rememberLazyListState()
                androidx.compose.runtime.LaunchedEffect(rideFilter, shown.size) {
                    if (shown.isNotEmpty()) rideList.scrollToItem(todayAt)   // CHECKINORG: always at today
                }
                if (shown.isEmpty()) Text(if (rides.isEmpty()) "No rides on this tablet." else "No rides here.", color = dim, fontSize = 12.sp)
                else androidx.compose.foundation.lazy.LazyColumn(state = rideList, modifier = Modifier.fillMaxWidth().heightIn(max = 170.dp)) {   // CHECKINTIGHT-2026-09-29: sizes to its rides
                    items(shown.size) { i ->
                        val r = shown[i]
                        FilterChip(selected = picked && chosen?.rideId == r.rideId,
                            onClick = { chosen = r; picked = true; role = defaultRole(r) },
                            label = { Text((if (r.date == today) "TODAY \u00b7 " else "") + r.name + " \u00b7 " + r.date +
                                (if (r.startTime.isNotBlank()) " " + com.grouptrack.shared.ride.GtRideTime.display(r.startTime) else "") +   // T5DATA
                                (if (r.organizerName.isNotBlank()) " \u00b7 " + r.organizerName else "")) })
                    }
                }
                FilterChip(selected = picked && chosen == null, onClick = { chosen = null; picked = true },
                    label = { Text("No scheduled ride") })
                if (picked && chosen == null)
                    Text("A normal recording: no survey and no sharing \u2014 you name the track at the end.", color = dim, fontSize = 12.sp)
                if (picked && chosen == null && radioOn && !radioOnDefault) {   // NORIDEDEFAULT-2026-10-10
                    if (!keepRadioAsIs) Text("\u26A0 Your radio is set up for " + (last?.second ?: "another network") +
                        " \u2014 it will be set back to the GroupTrack default when you check in.", color = Gt.warn, fontSize = 13.sp)
                    Row {
                        androidx.compose.material3.Checkbox(checked = keepRadioAsIs, onCheckedChange = { keepRadioAsIs = it })
                        Text("Keep my radio as it is", modifier = Modifier.padding(top = 12.dp), fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(4.dp))   // CHECKINTIGHT-2026-09-29
                OutlinedTextField(value = callsign, onValueChange = { callsign = it.take(39) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), label = { Text("Callsign for this ride") })
                if (me != null && callsign.trim() != me.callsign)
                    Text("For this ride only \u2014 your profile is not changed.", color = dim, fontSize = 12.sp)
                // CHECKINFIX2-2026-09-27 (Fred): the role is ALWAYS on this panel -- No scheduled ride included.
                Spacer(Modifier.height(4.dp))   // CHECKINTIGHT-2026-09-29
                Text("Role", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {   // CHECKINTIGHT-2026-09-29: all four roles in ONE row
                    roles.forEach { (v, l) -> FilterChip(selected = role == v, onClick = { role = v }, label = { Text(l) }) }
                }
                // HELDROLE-2026-09-29 (Fred): ONE Leader, ONE Middle, ONE Tail gunner. A special role another cart already holds
                // cannot be taken here; only a Leader, Middle or Tail gunner can reassign it. Rider is never limited.
                // HELDROLE2-2026-09-29 (Fred): shown as a RED WINDOW across the screen (the inline line fell below the visible
                // panel). Chosen or pre-selected, a held role goes back to Rider and the check-in continues -- choose again.
                var heldWarn by remember { mutableStateOf<String?>(null) }
                androidx.compose.runtime.LaunchedEffect(role, heldBy) {
                    if (heldBy[role] != null) { heldWarn = role; role = "rider" }
                }
                heldWarn?.let { w ->
                    val label = roles.firstOrNull { it.first == w }?.second ?: w
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { heldWarn = null },
                        containerColor = Gt.badFill(0.22f),
                        titleContentColor = Gt.text,
                        textContentColor = Gt.text,
                        title = { Text("\u26D4 " + label + " is taken", fontWeight = FontWeight.Black, fontSize = 22.sp) },
                        text = { Text(label + " is already held by " + (heldBy[w] ?: "another cart") + ".\n\n" +
                            "A Leader, Middle or Tail gunner can reassign it.\n\nChoose another role to check in.", fontSize = 17.sp) },
                        confirmButton = { TextButton(onClick = { heldWarn = null }) {
                            Text("CHOOSE ANOTHER ROLE", color = Gt.text, fontWeight = FontWeight.Black) } }
                    )
                }
                if (chosen != null) Row {   // CHECKINMAP-2026-09-28
                    androidx.compose.material3.Checkbox(checked = showOnMap, onCheckedChange = { showOnMap = it })
                    Text("Show this ride's route and trailhead on the ride map", modifier = Modifier.padding(top = 12.dp), fontSize = 13.sp)
                }
                // CHECKINRADIO-2026-09-28 (Fred): NO RADIO, NO CHECK-IN -- every check-in, No scheduled ride included.
                if (!radioOn) {
                    Text("\u26D4 You can't check in without a radio. Connect it in GRP Awareness.", color = Gt.bad, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = { onCancel(); onOpenGrpAwareness() }) { Text("OPEN GRP AWARENESS") }   // GRPSHARE-2026-12-04: CHECKINCONNECT was dead -- nothing set the flag
                }
                // CHECKINAPPLY-2026-09-28 (Fred): the radio against this ride -- CHECK IN sets it up when needed.
                if (radioOn) chosen?.let { c ->
                    when {
                        needsSetup && last == null -> Text("\u26A0 Your radio has no GroupTrack OG configuration \u2014 it will be set up for " + c.name + " when you check in.", color = Gt.warn, fontSize = 13.sp)
                        needsSetup -> Text("\u26A0 Your radio is set up for " + last!!.second + " \u2014 it will be set up for " + c.name + " when you check in.", color = Gt.warn, fontSize = 13.sp)
                        else -> Text("\u2713 Radio ready for this ride", color = Gt.good, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
                kept?.error?.takeIf { it.isNotBlank() }?.let { Text(it, color = Gt.bad, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = picked && callsign.isNotBlank() && radioOn && heldBy[role] == null /* HELDROLE-2026-09-29 */, onClick = {   // CHECKINRADIO: a radio is required
                if (noRideNeedsDefault) {
                    // NORIDEDEFAULT-2026-10-10: the radio back to the GroupTrack default FIRST (the configurator's own apply),
                    // then check in with no ride -- or reopen with the choices kept if the setup fails.
                    CheckInLauncher.pending = CheckInLauncher.Pending(null, callsign, role, false, "")
                    RadioConfigLauncher.autoRideId = GtRideStore.env.defaultChannel
                    RadioConfigLauncher.onAutoResult = { ok ->
                        val p = CheckInLauncher.pending
                        if (ok && p != null) {
                            CheckInLauncher.pending = null
                            GtRideStore.checkIn(null, p.callsign, p.role)?.let { onDone(it, false) }
                        } else {
                            CheckInLauncher.pending = p?.copy(error = "The radio was not set back to the GroupTrack default \u2014 CHECK IN to try again, or tick Keep my radio as it is.")
                            CheckInLauncher.showing.value = true
                        }
                    }
                    onCancel()
                    RadioConfigLauncher.open()
                } else if (needsSetup) {
                    // CHECKINAPPLY-2026-09-28 (Fred): set the radio up for this ride FIRST (the configurator's own apply,
                    // straight away), then check in -- or reopen with the choices kept if the setup fails.
                    val c = chosen!!
                    CheckInLauncher.pending = CheckInLauncher.Pending(c.rideId, callsign, role, showOnMap, "")
                    RadioConfigLauncher.autoRideId = c.rideId
                    RadioConfigLauncher.onAutoResult = { ok ->
                        val p = CheckInLauncher.pending
                        if (ok && p != null) {
                            CheckInLauncher.pending = null
                            GtRideStore.checkIn(c, p.callsign, p.role)?.let { onDone(it, p.showOnMap) }
                        } else {
                            CheckInLauncher.pending = p?.copy(error = "The radio was not set up for " + c.name + " \u2014 CHECK IN to try again.")
                            CheckInLauncher.showing.value = true
                        }
                    }
                    onCancel()                 // the check-in closes while the radio is set up
                    RadioConfigLauncher.open()
                } else GtRideStore.checkIn(chosen, callsign, role)?.let { onDone(it, chosen != null && showOnMap) }
            }) { Text("CHECK IN") }
        },
        // CHKINSTD-2026-10-22: the bottom Cancel is gone -- ✕ at the top replaces it.
    )
}
