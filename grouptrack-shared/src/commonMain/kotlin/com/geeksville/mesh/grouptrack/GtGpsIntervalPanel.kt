package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.ConvoyViewModelShared
import com.geeksville.mesh.convoy.GpsPresets
import com.grouptrack.shared.settings.GtGroupMode

/**
 * GPSPANELSHARE-2026-12-18 -- T1 step 3 (Fred 13:31-13:41): THE GPS INTERVAL PANEL, ONE screen for both platforms (was Android's
 * GpsIntervalDialog in GroupTrackScreen.kt; the iPad said "not built on the iPad yet"). Android's panel, as it was, over the SHARED view
 * model: APPLY calls vm.applyLocationInterval(secs, preset) -> the GroupTrackComm API's applyRadioChange (Fred 13:41: "an api call to
 * grouptrack comm module which insulates us from mesh commands").
 * DROPPED: the "Reconnect timing" twistie (GPSTIMING-2026-09-30) -- its values were written and read by NOTHING since the apply moved into
 * the radio setup (PRESETPANEL-2026-10-20); the setup writer has its own waits.
 * HELP is the host's (GtHelpButton is not in commonMain yet -- T2b), as every shared screen takes it.
 */
object GtGpsPanel {
    val showing = mutableStateOf(false)

    /** The GPS readout's tap (GRPMODE-2026-10-13): group awareness off -> the shared "turn it on" popup; else a fresh panel. */
    fun open(vm: ConvoyViewModelShared) {
        if (!GtGroupMode.on.value) GtGroupMode.askToActivate()
        else { vm.clearGpsApplyStatus(); showing.value = true }
    }
}

/** Each host draws this once, over everything (beside GtGroupModeActivatePopup). */
@Composable
fun GtGpsPanelHost(vm: ConvoyViewModelShared, help: @Composable (String) -> Unit) {
    if (!GtGpsPanel.showing.value) return
    val secsNow = vm.reportingNowSecs.collectAsState().value ?: 0   // REPORTNOW-2026-10-13: 0 = not read yet
    val presetNow = vm.reportingPreset.collectAsState().value        // PRESETPANEL-2026-10-20: null = not read yet
    val util = vm.avgChannelUtil.collectAsState().value
    val carts = vm.convoyState.collectAsState().value.nodes.size
    val status = vm.gpsApply.collectAsState().value
    val busy = vm.gpsApplyBusy.collectAsState().value
    GtGpsIntervalPanel(secsNow, presetNow, util, carts, status, busy, help,
        onApply = { s, p -> vm.applyLocationInterval(s, p) },
        onDismiss = { GtGpsPanel.showing.value = false; vm.clearGpsApplyStatus() })
}

@Composable
fun GtGpsIntervalPanel(
    currentSecs: Int, currentPreset: String?, channelUtil: Float, carts: Int, status: String?, busy: Boolean,
    help: @Composable (String) -> Unit, onApply: (Int, String) -> Unit, onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(if (currentSecs in 3..10) currentSecs.toString() else "") }
    // PRESETPANEL-2026-10-20: the preset choice. CODE RULE 1: null = nothing chosen yet (the radio's preset not read, or custom settings).
    var preset by remember { mutableStateOf(currentPreset?.takeIf { p -> GpsPresets.choices.any { it.first == p } }) }
    val secs = text.trim().toIntOrNull()
    val valid = secs != null && secs in 3..10
    val done = status?.startsWith("Done") == true
    val c = gtGpsChColor(channelUtil)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {   // GPSSTD-2026-10-23 (Fred 12:49): HELP and X (X off while applying, as CANCEL is)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Sent every " + (if (currentSecs > 0) "$currentSecs" else "--") + " seconds \u00b7 " + GpsPresets.label(currentPreset),
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                help("readout.gps")
                GtCloseButton(onDismiss, enabled = !busy)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {   // GPSSTD: scrolls
                Text("Now: every " + (if (currentSecs > 0) "$currentSecs s" else "--") + " while moving \u00b7 " + GpsPresets.label(currentPreset))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Channel use ")
                    Text(kotlin.math.round(channelUtil).toInt().toString() + "%", color = c, fontWeight = FontWeight.Black)
                    Text("  \u00b7  $carts carts")
                }
                Text("Green: leave it.  Yellow: send less often (a higher number).  Red: congestion.", fontSize = 12.sp)
                OutlinedTextField(
                    value = text,
                    onValueChange = { v -> text = v.filter { it.isDigit() }.take(2) },
                    label = { Text("Seconds (3 to 10)") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                if (text.isNotEmpty() && !valid) Text("Enter a number from 3 to 10.", color = GtScheme.current.value.bad)
                // PRESETPANEL-2026-10-20 (Fred 10-20): the channel preset -- Long Fast reaches further, each message is on air ~3-4x longer.
                Text("Preset", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GpsPresets.choices.forEach { (key, words) ->
                        val on = preset == key
                        Box(modifier = Modifier
                                .background(Gt.text.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                                .border(1.5.dp, Gt.line, RoundedCornerShape(8.dp))
                                .clickable(enabled = !busy) { preset = key }
                                .padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text((if (on) "\u2713 " else "") + words + (if (key == currentPreset) "  (now)" else ""), color = Gt.text,
                                fontWeight = if (on) FontWeight.Black else FontWeight.Normal)
                        }
                    }
                }
                Text("Every radio in the group must be on the same preset -- a radio on another preset hears nobody. " +
                    "This changes YOUR radio only, until your next check-in. The radio restarts and is checked.", fontSize = 12.sp, color = Color(0xFFFFAA00))
                if (status != null) Text(status, fontWeight = FontWeight.Bold)
            }
        },
        confirmButton = {
            TextButton(onClick = { val p = preset; if (secs != null && p != null) onApply(secs, p) },
                enabled = valid && preset != null && !busy && !done && (secs != currentSecs || preset != currentPreset)) { Text("APPLY") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(if (done) "CLOSE" else "CANCEL") }
        },
        // IOSGRP-2026-11-19: NAMED colours -- Material's defaults drew white on white on the iPad; on Android GtTheme already makes these.
        containerColor = Gt.panel,
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
    )
}
