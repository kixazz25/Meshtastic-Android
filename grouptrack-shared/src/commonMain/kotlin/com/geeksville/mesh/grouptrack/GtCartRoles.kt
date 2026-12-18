package com.geeksville.mesh.grouptrack

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.geeksville.mesh.convoy.CartPickerLauncher
import com.grouptrack.shared.log.gtLogger

/**
 * CARTVIEW-2026-12-04 -- VIEW CHECKED-IN CARTS (CartPickerPanel), CHANGE MY ROLE (RoleChangeDialog) and ROLE CONFLICT, ONE screen.
 * Moved VERBATIM from the Droid's GroupTrackScreen.kt (the button-bar block :2659-2752 and the two composables). The rules are
 * unchanged and keep their names: CARTLIST2, CARTPICKER, ROLECHANGE, ROLERETURN, ROLECONFLICT, CARTROLESTAP, ROLEMSG, CARTACTIVE.
 * The host hands over values only:
 *   nodes           the board's carts (Android: convoyState.nodes; iPad: the GtBoard state, as show / refreshed)
 *   myRole          my check-in role. CODE RULE 1: null = not checked in (Android: viewModel.checkIn.value == null)
 *   rideId          the checked-in ride. CODE RULE 1: null = not checked in, or "No scheduled ride"
 *   setMyRole       the check-in takes the role and the role reports restart (Android: checkIn.copy + startRoleReports)
 *   removed / onToggleActive   CARTACTIVE-2026-09-30: the platform's store and map marker
 *   toast, help     the platform's toast and HELP control (SEAMRULE-2026-11-19)
 */
@Composable
fun GtCartRoles(
    nodes: List<com.geeksville.mesh.convoy.GtConvoyNode>,
    myRole: String?,
    rideId: String?,
    setMyRole: (String) -> Unit,
    removed: Map<String, String>,
    onToggleActive: (String, String) -> Unit,
    toast: (String) -> Unit,
    help: @Composable (String) -> Unit,
) {
    var showCartPicker by CartPickerLauncher.showing   // CARTLIST2-2026-09-28: shared -- CartPickerLauncher.open()/close() from anywhere
    // ROLECHANGE-2026-09-29 (Fred): CHANGE MY ROLE from the group panel -- MY OWN cart only; nobody changes anyone else's.
    // A special role someone holds is refused (released first); Rider releases mine. The Leader is the last assignment.
    var showRoleChange by remember { mutableStateOf(false) }
    if (showRoleChange) myRole?.let { rciRole ->
        RoleChangeDialog(
            currentRole = rciRole,
            heldBy = nodes
                .filter { !it.isMyCart && it.rideRole in setOf("leader", "middle", "tail_gunner") }
                .associate { it.rideRole to it.callsign.ifBlank { it.nodeId } },
            onApply = { newRole ->
                setMyRole(newRole)   // ROLEANYRIDE-2026-09-29 (Fred): broadcast on ANY ride, scheduled or not
                showRoleChange = false
                CartPickerLauncher.open()   // ROLERETURN-2026-10-06 (Fred): back to VIEW CART ROLES, showing the new role
            },
            onDismiss = { showRoleChange = false; CartPickerLauncher.open() },   // ROLERETURN-2026-10-06: Cancel returns there too
            help = help,
        )
    }
    // ROLECONFLICT-2026-10-15 (Fred 13:53): two carts claiming the same role -> BOTH back to Rider (the normal release, as RoleChangeDialog's
    // onApply), a red flashing conflict screen on each of the two devices, View Cart Roles opened behind it.
    val rcRoleNames = mapOf("leader" to "Leader", "middle" to "Middle", "tail_gunner" to "Tail gunner")
    val rcMyRole = myRole ?: ""
    val rcOther = if (rcMyRole in rcRoleNames.keys) nodes.firstOrNull { !it.isMyCart && it.rideRole == rcMyRole } else null
    var roleConflict by remember { mutableStateOf<Pair<String, String>?>(null) }   // CODE RULE 1: null = no conflict screen showing
    LaunchedEffect(rcOther?.nodeId, rcMyRole) {
        val other = rcOther ?: return@LaunchedEffect
        if (myRole == null) return@LaunchedEffect
        val otherName = other.callsign.ifBlank { other.nodeId }
        roleConflict = Pair(rcRoleNames[rcMyRole] ?: rcMyRole, otherName)
        setMyRole("rider")   // the normal release (as View Cart Roles' change to Rider)
        gtLogger("ROLEREPORT").i { "ROLECONFLICT-2026-10-15: " + rcMyRole + " also claimed by " + otherName + " -- this cart set back to Rider" }
        CartPickerLauncher.open()
    }
    roleConflict?.let { (rcRole, rcName) ->
        val rcBlink = androidx.compose.animation.core.rememberInfiniteTransition(label = "roleconflict")
        val rcAlpha = rcBlink.animateFloat(
            initialValue = 1f, targetValue = 0.25f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(500), androidx.compose.animation.core.RepeatMode.Reverse),
            label = "roleconflict").value
        AlertDialog(
            onDismissRequest = { },   // stays until OK
            title = { Text("ROLE CONFLICT — " + rcRole, color = Color(0xFFFF3B30).copy(alpha = rcAlpha), fontWeight = FontWeight.Bold, fontSize = 20.sp) },
            text = {
                Text("You and " + rcName + " both claimed " + rcRole + ".\n\n" +
                    "Only one rider can hold " + rcRole + ", so BOTH of you have been set back to Rider.\n\n" +
                    "Agree who takes " + rcRole + ", then that rider claims it again in View Cart Roles (open behind this message). " +
                    "A role can be claimed once nobody else holds it.",
                    color = Color.White, fontSize = 15.sp)
            },
            confirmButton = { TextButton(onClick = { roleConflict = null }) { Text("OK", color = Color(0xFF4AB8E8), fontWeight = FontWeight.Bold) } },
            containerColor = Color(0xFF3A0D0D)
        )
    }
    // ── Cart Picker Panel ──
    if (showCartPicker) {
        // CARTPICKER-2026-09-28: the ride and this tablet's role, from the check-in.
        val pickRide = remember(rideId) { rideId?.let { com.grouptrack.shared.ride.GtRideStore.rideForEdit(it) } }
        CartPickerPanel(
            removed = removed,   // CARTACTIVE-2026-09-30
            onToggleActive = onToggleActive,
            nodes = nodes,
            rideTitle = pickRide?.name ?: (if (myRole != null) "No scheduled ride" else ""),
            rideSub = pickRide?.let { r -> listOf(r.date, if (r.startTime.isNotBlank()) "rollout " + com.grouptrack.shared.ride.GtRideTime.display(r.startTime) else "")   // T5DATA
                .filter { it.isNotBlank() }.joinToString(" \u00b7 ") } ?: "",
            myRole = myRole ?: "",
            onSelect = { selectedNode ->
                // CARTROLESTAP-2026-10-06 (Fred): only MY OWN role can be changed here. Another cart -> say so and stay open.
                when {
                    selectedNode.isMyCart && myRole != null -> { showRoleChange = true; showCartPicker = false }
                    selectedNode.isMyCart -> toast("Check in first \u2014 tap CHECK IN at the top left.")
                    else -> {
                        // ROLEMSG-2026-10-06 (Fred): name the radio this tablet is connected to (a guest radio later on)
                        val mine = nodes.firstOrNull { it.isMyCart }?.callsign?.takeIf { it.isNotBlank() }
                        toast(if (mine != null) "You can only change the role of \"" + mine + "\"."
                            else "You can only change the role of the radio connected to this tablet.")
                    }
                }
            },
            onDismiss = { showCartPicker = false },
            onChangeMyRole = { showRoleChange = true; showCartPicker = false },   // ROLEBTN-2026-09-29
            help = help,
        )
    }
}

// ── CART PICKER PANEL ─────────────────────────────────────────────────────────
// CARTPICKER-2026-09-28 (Fred): SELECT CART design v4 -- the ride on top; the radios on this network, each with its
// status dot, callsign and role. Everything shown comes from each radio's own reports; until the roles piece, only THIS
// tablet's check-in is known, so this cart is green with its role and every other radio is red, "not checked in", Rider.
@Composable
fun CartPickerPanel(
    nodes: List<com.geeksville.mesh.convoy.GtConvoyNode>,
    rideTitle: String,   // the checked-in ride's name, "No scheduled ride", or "" when not checked in
    rideSub: String,     // its date and rollout, or ""
    myRole: String,      // this tablet's check-in role ("leader"...), or "" when not checked in
    onSelect: (com.geeksville.mesh.convoy.GtConvoyNode) -> Unit,
    onDismiss: () -> Unit,
    removed: Map<String, String>,              // CARTACTIVE-2026-09-30: nodeId -> callsign, removed on this tablet today
    onToggleActive: (String, String) -> Unit,  // CARTACTIVE-2026-09-30: one tap -- Active <-> Removed
    onChangeMyRole: () -> Unit,   // ROLEBTN-2026-09-29 (Fred): opens "Change my role" -- my own cart only
    help: @Composable (String) -> Unit,   // CARTVIEW-2026-12-04 / SEAMRULE-2026-11-19: the HOST draws HELP (GtHelpButton is app-side)
) {
    fun roleLabel(r: String) = when (r) { "leader" -> "Leader"; "middle" -> "Middle"; "tail_gunner" -> "Tail gunner"; else -> "Rider" }
    val dim = Gt.text   // CARTSCOLOUR2-2026-10-26 (Fred 10:58): no fixed colours -- panel text outside boxes; inside a box, the panel colour
    var listOpen by remember { mutableStateOf(true) }   // CARTPICKER3-2026-09-28 (Fred): the twistie -- opens unfolded
    // CARTPICKER2-2026-09-28 (Fred): shown OVER the map -- no dark curtain, a semi-transparent panel, and the map stays
    // usable (taps outside the panel reach the map); the list closes with CLOSE or REC.
    Box(
        modifier = Modifier
            .zIndex(5f)   // PANELTOP-2026-11-01: above the HUD
            .fillMaxSize()   // CARTBTN-2026-09-30: fill the screen so BottomCenter places it above the bar
            .padding(bottom = 96.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 360.dp)   // CARTROLES-2026-10-06 (Fred): narrower
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            color = Gt.panel   // CARTROLES-2026-10-06 (Fred): SOLID black -- was ~55% see-through and unreadable over the map
        ) {
            Column(modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {   // STDSCROLL-2026-10-22: the cart list scrolls
                // The ride, on top.
                if (rideTitle.isNotBlank()) {
                    Text(rideTitle, color = Gt.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    if (rideSub.isNotBlank()) Text(rideSub, color = dim, fontSize = 12.sp)
                } else Text("Not checked in yet \u2014 tap CHECK IN at the top left to choose your ride.",   // CARTROLES-2026-10-06
                    color = Gt.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                // ROLEBTN-2026-09-29 (Fred): change MY role from here -- whether or not my own cart is in the list.
                // CARTSCOLOUR2-2026-10-26 (Fred 10:54): CHANGE MY ROLE in a box -- yellow text with no box was unreadable on white.
                if (rideTitle.isNotBlank()) Surface(modifier = Modifier.fillMaxWidth().padding(top = 8.dp).clickable { onChangeMyRole() },
                    shape = RoundedCornerShape(10.dp), color = Gt.text) {
                    Text("CHANGE MY ROLE \u00b7 now " + roleLabel(myRole), color = Gt.panel, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                }
                // The title and the list's own CLOSE (tapping outside still closes it too).
                Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (listOpen) "\u25BE" else "\u25B8", color = Gt.text, fontSize = 18.sp,   // CARTPICKER3
                        modifier = Modifier.clickable { listOpen = !listOpen }.padding(end = 8.dp))
                    Text("CART ROLES \u00b7 ${nodes.size} radio" + (if (nodes.size == 1) "" else "s") + " on this network",   // CARTROLES
                        color = Gt.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    help("rides.carts")   // GTRIDES-2026-10-22: the standard HELP ✕ (was CLOSE)
                    com.geeksville.mesh.grouptrack.GtCloseButton({ onDismiss() })
                }
                if (listOpen) {   // CARTPICKER3: the radios and the legend fold away
                if (nodes.isEmpty()) {
                    Text("No radios heard yet", color = Gt.dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                } else {
                    // CARTPICKER5-2026-09-28 (Fred): Leader, Middle, Tail gunner first, then Riders -- checked-in Riders before bare
                    // radios; alphabetical within each. (Until the roles piece only this cart can show a special role.)
                    fun rank(n: com.geeksville.mesh.convoy.GtConvoyNode): Int {
                        val r = n.rideRole.ifBlank { if (n.isMyCart) myRole else "" }   // TICKDATA: the node's own role
                        val ci = r.isNotBlank()
                        return when (if (ci) r else "rider") { "leader" -> 0; "middle" -> 1; "tail_gunner" -> 2; else -> if (ci) 3 else 4 }
                    }
                    nodes.sortedWith(compareBy<com.geeksville.mesh.convoy.GtConvoyNode>({ rank(it) }, { it.callsign.lowercase() })).forEach { node ->
                        // TICKDATA-2026-09-28 (Fred): each cart's OWN role, from the tick (your own cart falls back to your check-in).
                        val nodeRole = node.rideRole.ifBlank { if (node.isMyCart) myRole else "" }
                        val checkedIn = nodeRole.isNotBlank()
                        val role = if (checkedIn) roleLabel(nodeRole) else "Rider"
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                                .clickable { onSelect(node) },
                            shape = RoundedCornerShape(8.dp),
                            color = Gt.text   // CARTROLES-2026-10-06: solid. CARTSCOLOUR2-2026-10-26: the box; its text is the panel colour
                        ) {
                            Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (checkedIn) "\u2714" else "\u25CF", color = Gt.panel, fontSize = 16.sp,   // CARTROLES: check / dot
                                    fontWeight = FontWeight.Black, modifier = Modifier.padding(end = 10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(node.callsign, color = Gt.panel, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                    Text((if (checkedIn) "checked in" else if (node.isMyCart) "not checked in" else "bare radio") + (if (node.isMyCart) " \u00b7 you" else ""),
                                        color = Gt.panel, fontSize = 12.sp)
                                }
                                Text(role.uppercase(), color = Gt.panel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                if (!node.isMyCart) {   // CARTACTIVE-2026-09-30 (Fred): one tap -- Active -> Removed (my own cart: never)
                                    Text("REMOVE", color = Gt.panel, fontSize = 12.sp, fontWeight = FontWeight.Bold,   // CARTBTN-2026-09-30: the action
                                        modifier = Modifier.padding(start = 10.dp).border(1.dp, Gt.panel, RoundedCornerShape(6.dp))
                                            .clickable { onToggleActive(node.nodeId, node.callsign) }.padding(horizontal = 10.dp, vertical = 5.dp))
                                }
                            }
                        }
                    }
                }
                // CARTACTIVE-2026-09-30 (Fred): carts removed on this tablet -- off the map and out of the group; one tap reactivates.
                removed.filterKeys { k -> nodes.none { it.nodeId == k } }.toList().sortedBy { it.second.lowercase() }.forEach { (rid, rcall) ->
                    Surface(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), shape = RoundedCornerShape(8.dp), color = Gt.text) {   // CARTROLES: solid
                        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("\u25CB", color = Gt.panel, fontSize = 16.sp, modifier = Modifier.padding(end = 10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rcall, color = Gt.panel, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                Text("removed \u00b7 off the map", color = Gt.panel, fontSize = 12.sp)
                            }
                            Text("ACTIVATE", color = Gt.panel, fontSize = 12.sp, fontWeight = FontWeight.Bold,   // CARTBTN-2026-09-30: the action
                                modifier = Modifier.padding(start = 10.dp).border(1.dp, Gt.panel, RoundedCornerShape(6.dp))
                                    .clickable { onToggleActive(rid, rcall) }.padding(horizontal = 10.dp, vertical = 5.dp))
                        }
                    }
                }
                Text("\u2714 checked in    \u25CF not checked in \u2014 a bare radio, or a rider who has not checked in yet: " +   // CARTROLES
                    "counted as Rider.", color = dim, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp))
                }   // CARTPICKER3: end of the folding list
            }
        }
    }
}

// === ROLECHANGE-2026-09-29 (Fred): "Change my role" -- opened from MY OWN cart in SELECT CART ===
@Composable
fun RoleChangeDialog(currentRole: String, heldBy: Map<String, String>, onApply: (String) -> Unit, onDismiss: () -> Unit,
                     help: @Composable (String) -> Unit) {   // CARTVIEW-2026-12-04: the HOST draws HELP
    val roles = listOf("leader" to "Leader", "rider" to "Rider", "middle" to "Middle", "tail_gunner" to "Tail gunner")
    val now = currentRole.ifBlank { "rider" }
    var role by remember { mutableStateOf(now) }
    var heldWarn by remember { mutableStateOf<String?>(null) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {   // GTRIDES-2026-10-22: HELP ✕ top right
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Change my role", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                help("rides.carts")
                com.geeksville.mesh.grouptrack.GtCloseButton(onDismiss)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {   // STDSCROLL-2026-10-22
                Text("Now: " + (roles.firstOrNull { it.first == now }?.second ?: "Rider"))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    roles.forEach { (v, l) ->
                        androidx.compose.material3.FilterChip(selected = role == v,
                            onClick = { if (heldBy[v] != null) heldWarn = v else role = v }, label = { Text(l) })
                    }
                }
                Text("To give up a role, choose Rider. A role someone holds must be released first. The Leader is changed last.",
                    fontSize = 12.sp, color = Color(0xFF8899AA))
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(enabled = role != now, onClick = { onApply(role) }) { Text("APPLY") }
        },
        // GTRIDES-2026-10-22: the bottom CANCEL is gone -- ✕ at the top
    )
    heldWarn?.let { w ->
        val label = roles.firstOrNull { it.first == w }?.second ?: w
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { heldWarn = null },
            containerColor = Color(0xFFB3261E),
            titleContentColor = Color.White,
            textContentColor = Color.White,
            title = { Text("\u26D4 " + label + " is taken", fontWeight = FontWeight.Black, fontSize = 22.sp) },
            text = { Text(label + " is held by " + (heldBy[w] ?: "another cart") + ".\n\n" +
                "It must be released first: its holder changes to Rider.", fontSize = 17.sp) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { heldWarn = null }) {
                Text("OK", color = Color.White, fontWeight = FontWeight.Black) } }
        )
    }
}
