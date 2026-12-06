package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.Gt   // STD1-2026-10-24
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.bluetooth.BluetoothManager
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState   // COMMRADIOS-2026-10-11: our own rows (the Nordic scanner screen is gone)
import androidx.compose.foundation.verticalScroll
import org.json.JSONObject
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * GRPAWARE-2026-09-28 / GRPAWARE2-2026-09-28 (Fred): GRP AWARENESS -- replaces the "Mesh" button on both maps.
 *  - The label: always shown; green when the radio is connected, red when not; it PULSES each time the group's radio
 *    traffic arrives (every update of the ride map's node list).
 *  - Tap -> this panel, callable from anywhere (open()/close()), hosted in Main beside the other shared overlays:
 *    SYNC (Fred): Android's paired list is the source of truth -- only radios Android has paired are shown, and a saved
 *    radio Android no longer has paired is dropped (no ghosts), all the time, not only while the panel is open.
 *    OUR OWN CONNECTION SECTION on Meshtastic's scanner functions: the radios paired with this tablet (Bluetooth + USB)
 *    with CONNECT / DISCONNECT / "Connecting..." and FORGET (the app's saved radio + Android's pairing); ADD A RADIO
 *    (Android's Bluetooth settings do the live search and pairing -- as for Meshtastic itself) · CLOSE ·
 *    SETTINGS -- experienced mesh operators only (internet -> the Meshtastic web client, after the rider disconnects the
 *    radio; no internet -> the settings built into the app) · APPLY RIDE TO RADIO · MESHTASTIC (temporary: today's
 *    unfold of the Meshtastic rail, kept until we are sure nothing else is needed from it).
 */
// GRPLAUNCHSHARE-2026-12-05: GrpAwarenessLauncher MOVED AS IS to grouptrack-shared (convoy/GrpAwarenessLauncher.kt, same package) -- one copy, both platforms.

// GRPLAUNCHSHARE-2026-12-05: grpAwarenessColor() MOVED AS IS to grouptrack-shared (convoy/GrpAwarenessLauncher.kt, same package).

// GRPSHARE-2026-12-04: hasInternet() removed -- no caller since NOWEBCLIENT-2026-09-29 (RADIO SETTINGS always opens the built-in settings).

// COMMLINKREQ-2026-10-11: forgetPairing() moved to the comm side (MeshCommLink.forget).

// COMMBOND-2026-10-11: the pairedMacs helper is removed -- the paired list handed to the panel is kept current by the comm side.

// COMMHEALTH2-2026-10-11: the ghost check (isGhostSelection) moved to the comm side (MeshCommLink).

internal fun openBluetoothSettings(ctx: Context) {   // GRPSHARE-2026-12-04: handed to the shared panel by Main
    // BTPROMPT-2026-10-26 (Fred 18:25): Android's simple "Turn on Bluetooth? Allow / Deny" first; the settings page only if that cannot be shown.
    val asked = runCatching {
        ctx.startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
    if (!asked) runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

// COMMRADIOS-2026-10-11: radioLongName removed -- each radio's name arrives in the comm side's list (RadioEntry.name, the name table).

/** BTOFF-2026-10-27: TURN BLUETOOTH OFF -- no app may switch Bluetooth off (API 33+), so Android's Bluetooth page (moved out of the panel). */
internal fun openBluetoothPage(ctx: Context) { runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }

internal fun openAppSettings(ctx: Context) {   // GRPSHARE-2026-12-04: handed to the shared panel by Main   // COMMRADIOS-2026-10-11: where Android grants the Nearby devices permission
    runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/**
 * GRPAWARE2-2026-09-28 (Fred): "Last applied" for the connected radio -- the most recent APPLY the configurator recorded
 * for it (convoy_backups/<radio>/<...>.json: title = the ride, appliedAt). "" = no radio; "none" = never applied by
 * GroupTrack.
 */
/** CHECKINAPPLY-2026-09-28: the ride LAST APPLIED to this radio -- (rideId, title) from the configurator's records.
 *  CODE RULE 1: null = nothing applied by GroupTrack (or no radio); rideId null = GroupTrack default / not a ride. */
fun lastAppliedRide(ctx: Context, nodeNum: Int?): Pair<String?, String>? {   // COMMSAVES-2026-10-14: through the Comm API
    if (nodeNum == null || nodeNum == 0) return null
    val best = com.geeksville.mesh.comm.CommAccess.config(ctx).appliedHistory(nodeNum.toString()).firstOrNull { it.title != "As found" } ?: return null
    return Pair(best.rideId, best.title.ifBlank { "a saved configuration" })
}

// GRPSHARE-2026-12-04: the line is shared (GtRadioApply.lastAppliedLine) -- the iPad shows the same one.
fun lastAppliedLine(ctx: Context, nodeNum: Int?): String =   // COMMSAVES-2026-10-14: through the Comm API
    com.grouptrack.shared.comm.GtRadioApply.lastAppliedLine(com.geeksville.mesh.comm.CommAccess.config(ctx), nodeNum)

// GRPSHARE-2026-12-04: GrpAwarenessPanel MOVED to grouptrack-shared (GrpAwarenessPanel.kt, same package) -- one panel, both platforms.
