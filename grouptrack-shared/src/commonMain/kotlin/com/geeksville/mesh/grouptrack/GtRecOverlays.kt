package com.geeksville.mesh.grouptrack

// RECOVERLAYS-2026-12-06: three pieces of the RECORD screen MOVED AS IS from GroupTrackScreen.kt so the iPad runs the same ones --
// the distance odometer, the SLEEPING overlay (ZZZ25 / SLEEPCOMM) and the unnamed-track delete confirm. Screens only: what they DO is the
// caller's (Android: viewModel.sleepRadio / wakeRadio / wakeFromSleep / deleteTempTrack; the iPad: the same shared view model).
// One substitution for shared code: "%.2f".format(x) -> GtFmt.f(x, 2).

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.RecordingState
import com.grouptrack.shared.text.GtFmt

/** The distance odometer -- bottom right, only when recording (CHECKIN-2026-09-27: not before check-in). */
@Composable
fun BoxScope.GtRecDistance(recordingState: RecordingState, distanceMiles: Double) {
    if (recordingState != RecordingState.IDLE && recordingState != RecordingState.CHECK_IN) {   // CHECKIN-2026-09-27
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 64.dp),
            horizontalAlignment = Alignment.End
        ) {
            Text("Distance", color = Color(0xFFFF0000).copy(alpha = 0.75f), fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(GtFmt.f(distanceMiles, 2), color = Color(0xFFFF0000).copy(alpha = 0.75f),
                    fontSize = 48.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                    lineHeight = 48.sp)
                Text(" mi", color = Color(0xFFFF0000).copy(alpha = 0.75f), fontSize = 16.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(bottom = 6.dp))
            }
        }
    }
}

/** The SLEEPING overlay -- BLE disconnect on sleep ([onSleep]), reconnect + resume on the tap ([onWake]). SLEEPCOMM-2026-10-14 (P5.3). */
@Composable
fun BoxScope.GtRecSleeping(recordingState: RecordingState, onSleep: () -> Unit, onWake: () -> Unit) {
    LaunchedEffect(recordingState) {
        if (recordingState == RecordingState.SLEEPING) onSleep()
    }
    if (recordingState == RecordingState.SLEEPING) {
        val infiniteTransition = rememberInfiniteTransition(label = "sleep")
        val alpha by infiniteTransition.animateFloat(
            initialValue = 0.3f, targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(800), repeatMode = RepeatMode.Reverse
            ), label = "sleepAlpha"
        )
        Surface(
            modifier = Modifier.align(Alignment.Center)
                .clickable { onWake() },
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFFCC8800).copy(alpha = alpha),
            shadowElevation = 8.dp
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 24.dp)
            ) {
                Text("Sleeping",   // ZZZ25-2026-10-16: was "Track Recording Asleep"
                    color = Color.White, fontSize = 18.sp,
                    fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Recording paused, radio disconnected. Tap to wake.",   // ZZZ25-2026-10-16: was "Press to Resume"
                    color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
            }
        }
    }
}

/** The unnamed-track delete confirm. HARDENED: non-cancelable. YES deletes; NO goes back to naming (the track is NOT deleted). */
@Composable
fun GtTrackDeleteConfirm(onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        // HARDENED: non-cancelable.
        onDismissRequest = { },
        title = { Text("No name given") },
        text = { Text("Delete this track? This cannot be undone.") },
        confirmButton = {
            TextButton(onClick = onYes) { Text("YES, DELETE") }
        },
        dismissButton = {
            // Back to naming — track is NOT deleted.
            TextButton(onClick = onNo) { Text("NO, GO BACK") }
        }
    )
}
