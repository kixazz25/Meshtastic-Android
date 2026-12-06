package com.geeksville.mesh.convoy

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.grouptrack.shared.settings.GtGroupMode
import kotlinx.coroutines.delay

/** GRPLAUNCHSHARE-2026-12-05 (Fred 12-05 19:31 "share the process code from a common source"): MOVED AS IS from app/.../convoy/GrpAwareness.kt --
 *  GRP Awareness's launcher (the radio link's state: showing / connected / talking / pulse / node number / power-cycle / riding
 *  group) and its status colour, the one copy both platforms read. Only these changed: GroupMode (Android's face) -> GtGroupMode
 *  (the shared setting it fronts); System.currentTimeMillis() -> the shared nowMillis. Android's own actions (Bluetooth and app
 *  settings) and its applied-history readers stay in app/.../convoy/GrpAwareness.kt. */
object GrpAwarenessLauncher {
    val showing = mutableStateOf(false)
    val connected = mutableStateOf(false)
    /** The time of the last radio traffic -- the label pulses when it changes. */
    val pulseAt = mutableStateOf(0L)
    fun open() {   // GRPMODE-2026-10-13: group awareness off -> the popup instead of the panel
        if (!GtGroupMode.on.value) { GtGroupMode.askToActivate(); return }
        showing.value = true
    }
    /** CHECKINCONNECT-2026-09-28 (Fred): opened by CHK IN with no radio -- once a radio connects, the check-in opens. */
    var thenCheckIn = false
    fun close() { showing.value = false; thenCheckIn = false }
    fun pulse() { pulseAt.value = com.grouptrack.shared.nodes.nowMillis }
    /** CHECKINAPPLY-2026-09-28: the connected radio's node number (set from Main). CODE RULE 1: null = no radio. */
    val myNodeNum = mutableStateOf<Int?>(null)
    /** LINKFIX-2026-10-03 (Fred): the radio is TALKING. COMMHEALTH2-2026-10-11: from the comm side's link health, set by the tick. */
    val talking = mutableStateOf(false)
    /** LINKFIX-2026-10-03: the automatic reconnects failed -- ask the rider to turn the radio off and on. */
    val powerCycle = mutableStateOf(false)
    var powerCycleDismissed = false
    /** LINKHB-2026-10-05: other carts in the tick array -- the power-cycle banner only shows while riding with a group. */
    val ridingGroup = mutableStateOf(false)
}

/** The label's colour: green / red by connection, brightening briefly on each pulse. */
@Composable
fun grpAwarenessColor(): Color {
    // LINKFIX-2026-10-03 (Fred): green only while the radio is TALKING; a connected-but-silent radio is red.
    // GRPSTATUS-2026-10-24 (Fred 12:08): a STATUS light keeps its own colours -- green / red / grey, never the scheme's text colour.
    val base = if (!GtGroupMode.on.value) Color(0xFF5A6470)   // GRPMODE-2026-10-13: greyed while group awareness is off
        else if (GrpAwarenessLauncher.connected.value && GrpAwarenessLauncher.talking.value) Color(0xFF35C46A) else Color(0xFFE0453A)
    var lit by remember { mutableStateOf(false) }
    val at = GrpAwarenessLauncher.pulseAt.value
    LaunchedEffect(at) { if (at > 0L) { lit = true; delay(400); lit = false } }
    val alpha by animateFloatAsState(if (lit) 1f else 0.62f, label = "grpPulse")
    return base.copy(alpha = alpha)
}
