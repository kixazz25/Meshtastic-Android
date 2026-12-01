package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.Gt   // STD1-2026-10-24
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * RIDERTRAILS-2026-09-07 -- the visible run for ADD TRAILS FROM TRACKS.
 *
 * State is hoisted, matching SyncTracksDialog: the caller owns status, result
 * and running, and supplies onStart and onClose. Nothing here reaches the
 * database or decides anything.
 *
 * WHAT THE RUN DOES: walks every recorded track, finds the stretches where the
 * ride left the published trail network, and writes each one as an unnamed
 * trail. RIDERIDS-2026-10-09: every run RECONCILES -- unchanged rider trails keep their IDs, new ground is added,
 * ground no longer produced is removed -- so a repeat reports 0 added, 0 removed.
 *
 * A null [result] means NOT RUN. A result with zero trails means it ran and
 * found nothing new, which after a first successful pass is the expected
 * answer, not a failure. The dialog must be able to say which of the two
 * happened, or a rider cannot tell a working button from a broken one.
 */
@Composable
fun RiderTrailsDialog(
    status: String,
    result: com.grouptrack.shared.rider.GtRiderTrails.Result?,   // IMPMOVE-2026-12-01
    running: Boolean,
    onStart: () -> Unit,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!running) onClose() },
        containerColor = Gt.panel,
        title = {   // GTSTD-2026-10-23: the standard HELP and X (X off while the scan runs)
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("ADD TRAILS FROM TRACKS", color = Gt.accent,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                    fontSize = 14.sp, modifier = Modifier.weight(1f))
                run {   // IMPMOVEFIX-2026-12-01: help and issue from the common screen framework (HELP-2026-12-01)
                    val chrome = com.geeksville.mesh.grouptrack.LocalGtPanelChrome.current
                    androidx.compose.material3.TextButton(onClick = { chrome.openHelp("map.ridertrails") }) {
                        Text("HELP", color = Gt.accent, fontWeight = FontWeight.Bold) }
                    chrome.IssueButton("map.ridertrails", Gt.accent)
                }
                com.geeksville.mesh.grouptrack.GtCloseButton(onClose, enabled = !running)
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                val r = result
                when {
                    running -> {
                        CircularProgressIndicator(color = Gt.accent)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(status, color = Gt.accent,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    r != null -> {
                        // The number that matters, first and largest.
                        // RIDERIDS-2026-10-09: the TRUE adds first -- unchanged trails keep their IDs and dates.
                        Text("${r.trailsAdded} rider trail(s) added",
                            color = if (r.trailsAdded > 0) Gt.good
                                    else Gt.accent,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(fmt2(r.miles) + " miles added", color = Gt.accent,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Text("${r.trailsUnchanged} unchanged \u00b7 ${r.trailsRemoved} removed \u00b7 " +
                            "${r.trailsTotal} in all (" + fmt2(r.milesTotal) + " mi)",
                            color = Gt.accent,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Text("from ${r.tracksScanned} track(s)",
                            color = Gt.text,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        if (r.trailsTotal == 0) {
                            Spacer(modifier = Modifier.height(10.dp))
                            // Zero is the RIGHT answer on a second run, and a
                            // rider should not have to wonder.
                            Text("Every track stays on known trails. " +
                                "No rider trails needed.",
                                color = Gt.text,
                                fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        }
                    }
                    else -> {
                        Text("Adds rider trails from every recorded track: " +
                            "the ground you rode where no trail is published.",
                            color = Gt.accent,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Safe to run more than once.",
                            color = Gt.text,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onStart,
                enabled = !running && result == null
            ) {
                Text("START", color = if (running || result != null)
                    Gt.text else Gt.accent,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                    fontSize = 13.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!running) onClose() }) {
                Text("CLOSE",
                    color = if (running) Gt.text else Gt.accent,
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    )
}

/** IMPMOVEFIX-2026-12-01: %.2f in common code (String.format is JVM-only). Miles are never negative. */
private fun fmt2(x: Double): String { val t = kotlin.math.round(x * 100).toLong(); return (t / 100).toString() + "." + (t % 100).toString().padStart(2, '0') }
