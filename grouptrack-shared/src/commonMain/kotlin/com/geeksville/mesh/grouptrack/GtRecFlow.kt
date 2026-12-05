package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtConvoyNode
import com.geeksville.mesh.convoy.GtRec
import com.geeksville.mesh.convoy.RecordingState
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.settings.GtGroupMode

/**
 * RECSHARE-2026-12-05 (2.8b RESTART, patch 4b-2) -- WHAT THE RECORD CONTROL DOES, shared. GtRecordButton (IOSREC-2026-11-19) is how it
 * LOOKS; this is what each tap DOES. IOSREC's SEAMRULE-2026-11-19 line (the presentation shared, the transitions left to each platform) is
 * retired by Fred's 12-05 RESTART rule -- the iPad's transitions were its own code and skipped LEADCLEAN, the lead pick and CARTRESET.
 *
 * MOVED VERBATIM from app/.../grouptrack/GroupTrackScreen.kt (CHECKIN-2026-09-27, SOLOREC-2026-09-28, CHKIN1MAP-2026-10-22, LEADCART-2026-11-08):
 *   the REC button's onClick (CHECK_IN / IDLE / RECORDING / PAUSED / SLEEPING)  -> [tap]
 *   the menu's PAUSE / CONTINUE and END                                          -> [pause] / [end]
 *   the "Select Lead Cart" dialog and its pick                                   -> [GtLeadDialog] / [pickLead]
 * viewModel.setLeadCart / startGroupTrack / stopGroupTrack -> GtRec (shared, RECSHARE 4b-1). Each platform value is a [GtRecFlowHost] member:
 *   recordingState / showRecMenu                           -> h.recordingState / h.showRecMenu
 *   GrpAwarenessLauncher.connected / showCheckIn = true    -> h.radioConnected() / h.openCheckIn()
 *   ConvoyRideStore.checkIn(null, "", "rider")?.let{..}     -> h.soloCheckIn()
 *   ACCESS_BACKGROUND_LOCATION granted / the permission dialog -> h.backgroundLocationGranted() / h.askLocationPermission()
 *   viewModel.convoyState.value.nodes                      -> h.shownNodes()
 *   viewModel.startRecording / pauseRecording / resumeRecording / stopRecording -> the platform's recorder (h.*)
 *   pendingTrackName = ""; showNameDialog = true            -> h.askTrackName()       android.widget.Toast -> h.toast
 *   GroupMode.on.value                                     -> GtGroupMode.on.value   showLeadDialog -> [showLeadDialog]
 */
interface GtRecFlowHost {
    var recordingState: RecordingState
    var showRecMenu: Boolean
    fun radioConnected(): Boolean
    fun openCheckIn()
    fun soloCheckIn()
    fun backgroundLocationGranted(): Boolean
    fun askLocationPermission()
    fun shownNodes(): List<GtConvoyNode>
    fun startRecording()
    fun pauseRecording()
    fun resumeRecording()
    fun stopRecording()
    fun askTrackName()
    fun toast(msg: String)
}

object GtRecFlow {
    /** The "Select Lead Cart" dialog is up (GroupTrackScreen's showLeadDialog). */
    val showLeadDialog = mutableStateOf(false)

    /** The REC button's onClick. */
    fun tap(h: GtRecFlowHost) {
        when (h.recordingState) {
            RecordingState.CHECK_IN -> {   // CHECKIN-2026-09-27: no recording before check-in
                // SOLOREC-2026-09-28 (Fred): THE BUTTON FOLLOWS THE RADIO. A radio -> the check-in. No radio -> a
                // solo ride: a silent "No scheduled ride" check-in (no survey, no sharing), then REC's own solo path.
                if (h.radioConnected() || GtGroupMode.on.value) h.openCheckIn()   // CHKIN1MAP-2026-10-22: ONE MAP follows GROUP mode, as its label does
                else {
                    h.soloCheckIn()
                    h.recordingState = RecordingState.IDLE
                    val soloBg = h.backgroundLocationGranted()
                    if (soloBg) {   // as REC does for one cart or none: auto-assign the lead and record
                        GtRec.setLeadCart(h.shownNodes().firstOrNull()?.nodeId ?: "!phone")
                        h.recordingState = RecordingState.RECORDING
                        h.startRecording()
                        GtRec.startGroupTrack()
                    }   // else it stays at REC: that tap asks for the permission, as always
                    gtLogger("ConvoyScreen").i { "SOLOREC: no radio -> solo ride (no check-in), recording=$soloBg" }
                }
            }
            RecordingState.IDLE -> {
                val bgGranted = h.backgroundLocationGranted()
                if (bgGranted) {
                    if (GtRec.leadLocked.value) {
                        // Lead already set via SET AS LEAD
                        h.recordingState = RecordingState.RECORDING
                        h.startRecording()
                        GtRec.startGroupTrack()
                    } else {
                        val meshNodes = h.shownNodes()
                        if (meshNodes.size <= 1) {
                            // Solo/standalone -- auto-assign and go
                            val soloNode = meshNodes.firstOrNull()
                            GtRec.setLeadCart(soloNode?.nodeId ?: "!phone")
                            h.recordingState = RecordingState.RECORDING
                            h.startRecording()
                            GtRec.startGroupTrack()
                        } else {
                            // Multiple carts -- show lead selection dialog
                            showLeadDialog.value = true
                        }
                    }
                } else {
                    h.askLocationPermission()
                }
            }
            RecordingState.RECORDING -> { h.showRecMenu = true }
            RecordingState.PAUSED -> h.showRecMenu = true
            RecordingState.SLEEPING -> { /* overlay handles wake */ }
        }
    }

    /** The menu's PAUSE / CONTINUE. */
    fun pause(h: GtRecFlowHost) {
        if (h.recordingState == RecordingState.PAUSED) {
            h.recordingState = RecordingState.RECORDING
            h.resumeRecording()
        } else {
            h.recordingState = RecordingState.PAUSED
            h.pauseRecording()
        }
        h.showRecMenu = false
    }

    /** The menu's END. */
    fun end(h: GtRecFlowHost) {
        h.recordingState = RecordingState.CHECK_IN   // CHECKIN-2026-09-27: each recording starts with its own check-in
        h.showRecMenu = false
        h.stopRecording()
        GtRec.stopGroupTrack()
        h.askTrackName()
    }

    /** A cart tapped in the "Select Lead Cart" dialog. */
    fun pickLead(h: GtRecFlowHost, node: GtConvoyNode) {
        GtRec.setLeadCart(node.nodeId)
        showLeadDialog.value = false
        h.recordingState = RecordingState.RECORDING
        h.startRecording()
        GtRec.startGroupTrack()
        h.toast(node.callsign + " set as Lead Cart")
    }
}

/** -- Lead Selection Dialog -- (GroupTrackScreen.kt, moved verbatim; RECSHARE-2026-12-05). [h] supplies the carts and the start. */
@Composable
fun GtLeadDialog(h: GtRecFlowHost) {
    if (!GtRecFlow.showLeadDialog.value) return
    val dialogNodes = h.shownNodes()
    AlertDialog(
        onDismissRequest = { GtRecFlow.showLeadDialog.value = false },
        title = {
            Text(
                "Select Lead Cart",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Tap the lead cart to start the ride:",
                    fontSize = 13.sp,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                dialogNodes.forEach { node ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { GtRecFlow.pickLead(h, node) },
                        shape = RoundedCornerShape(8.dp),
                        color = Gt.button,   // LEADCART-2026-11-08 (Fred): was Gt.text -- white text on a white button
                        shadowElevation = 2.dp
                    ) {
                        Text(
                            node.callsign,
                            color = Gt.buttonText,   // LEADCART-2026-11-08
                            fontSize = 15.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { GtRecFlow.showLeadDialog.value = false }) {
                Text("CANCEL")
            }
        },
        containerColor = Gt.text.copy(alpha = 0.10f)
    )
}
