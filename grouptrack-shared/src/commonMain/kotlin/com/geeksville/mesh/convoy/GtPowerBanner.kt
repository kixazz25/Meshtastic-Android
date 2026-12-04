package com.geeksville.mesh.convoy

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grouptrack.comm.LinkHealth

/**
 * LINKRULES-2026-12-04: THE POWER-CYCLE BANNER, shared -- moved verbatim from the Droid's Main.kt with its rule:
 *  POWERMSG-2026-10-18 (Fred 10-18 14:21 / 15:05): the check-power message FIRST (radio silent, or a reconnect tried), only while riding
 *  with a group; after the 3rd try the advice changes and it shows once more; dismissed with OK; clears itself when the radio talks.
 *  BANNER-2026-10-04 (Fred): forget + re-pair is what fixed the stuck radio.
 * The host hands over: the comm side's [health], [talking] (the GRP light's own flag on the Droid), [ridingGroup] (other carts on the
 * board -- TICKSMALL-2026-10-15) and where it sits ([modifier]). Its own state (was GrpAwarenessLauncher.powerCycle / powerCycleDismissed
 * and Main's powerMsgStage3) lives here.
 */
@Composable
fun GtPowerBanner(health: LinkHealth, talking: Boolean, ridingGroup: Boolean, modifier: Modifier) {
    var powerCycle by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var stage3 by remember { mutableStateOf(false) }
    LaunchedEffect(health, ridingGroup) {
        if (health.talking) { powerCycle = false; dismissed = false; stage3 = false }
        else {
            if (health.attempts >= 3 && !stage3) { stage3 = true; dismissed = false }   // the advice changes -> shown once more
            if ((health.attempts >= 1 || health.reason == "RADIO_SILENT") && !dismissed && ridingGroup) powerCycle = true
        }
    }
    if (powerCycle && !talking) {
        Surface(modifier = modifier, color = Color(0xFFB3261E), shape = RoundedCornerShape(10.dp), shadowElevation = 6.dp) {
            Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (health.attempts < 3) "Your radio isn't answering. Check it is powered on."
                    else "Your radio isn't answering. Open GRP Awareness, FORGET the radio, then PAIR it again. Not in the list? Turn it off and on.",
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                TextButton(onClick = { powerCycle = false; dismissed = true }) { Text("OK", color = Color.White, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
