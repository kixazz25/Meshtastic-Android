package com.geeksville.mesh.convoy

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.grouptrack.Gt

// GRPSHARE-2026-12-04 (Fred 10:41): GRP AWARENESS -- ONE panel, both platforms, moved from the Droid's GrpAwareness.kt.
// Every button on both, same words and places; each platform's act behind a button is the host's (Fred: "take them to the
// iOS [place] where that work is performed"). The iPad's own copy (GtIosGrpAwareness, IOSGRP2-2026-11-22) is retired.

/**
 * GRPAWARE2-2026-09-28 (Fred): the GRP Awareness panel -- design v8. COMMRADIOS-2026-10-11 (2.7b P2b): GroupTrack draws its
 * OWN rows from the comm side's radio list (paired first, then new radios nearby) -- Meshtastic's scanner screen is no longer
 * embedded. Same look and words as before.
 *  - The title red until a radio is connected, then green.
 *  - CONNECTED TO: the radio's name with DISCONNECT, and "Last applied: <ride> . <date>"; empty when not connected.
 *  - AVAILABLE RADIOS: paired ones with CONNECT and FORGET; new ones marked NEW TO THIS ANDROID with PAIR. One radio at a
 *    time: CONNECT and PAIR are greyed while a radio is in use (DISCONNECT first). The radio in use is only in its box.
 *  - FORGET, confirmed: removed from GroupTrack and from Android's Bluetooth pairings.
 *  - Three actions side by side: SELECT A RIDE AND APPLY SETTINGS TO THE RADIO . RADIO SETTINGS . MESHTASTIC SIDE MENU.
 */
@Composable
fun GrpAwarenessPanel(
    radios: List<com.grouptrack.comm.RadioEntry>,   // COMMRADIOS-2026-10-11: paired first, then new radios nearby
    scanProblem: String?,   // COMMRADIOS-2026-10-11: CODE RULE 1: null = scanning; PERMISSION_MISSING / BLUETOOTH_OFF = say so
    selectedAddress: String,
    connected: Boolean,
    unpairedNote: Boolean,   // COMMHEALTH2-2026-10-11: the comm side cleared a radio Android no longer has paired (RADIO_UNPAIRED)
    lastApplied: String,   // lastAppliedLine(): "" no radio, "none" never applied, else "<ride> . <date>"
    network: String?,   // RADIONET-2026-10-12: the radio's network (CommConfig.currentNetwork). CODE RULE 1: null = not read yet -> record line only
    onDisconnect: () -> Unit,
    onConnect: (String, (String) -> Unit) -> Unit,   // COMMRADIOS-2026-10-11: CONNECT or PAIR by id; the callback gets a failure reason
    onForget: (String, (Boolean) -> Unit) -> Unit,   // COMMLINKREQ-2026-10-11: true = forgotten; false = Android refused
    menus: Set<String>,   // COMMSETTINGS-2026-10-12: the comm-side screens offered (CommMenus.items) -- a button shows only when offered
    onLocalSettings: () -> Unit,
    onApplyRide: () -> Unit,
    onMeshtastic: () -> Unit,
    onClose: () -> Unit,
    // GRPSHARE-2026-12-04 (Fred 10:41: the same buttons; each goes where the platform does that job) -- the host's acts:
    onBluetooth: () -> Unit,       // BLUETOOTH and FORGET's fallback (Android: BTPROMPT's prompt, else its Bluetooth page; iPad: iOS Settings)
    onAppSettings: () -> Unit,     // ALLOW (Android: the app's details page; iPad: iOS Settings)
    onBluetoothPage: () -> Unit,   // TURN BLUETOOTH OFF (BTOFF-2026-10-27: Android's Bluetooth page; iPad: iOS Settings)
    onScanAgain: () -> Unit,       // RESCAN-2026-11-18 (Fred): SCAN AGAIN -- a fresh list
    onConnected: () -> Unit,       // GRPCLOSE-2026-12-04 (Fred 10:04): the link turned CONNECTED -> the host closes the panel
    connectToCheckIn: Boolean,     // CHECKINCONNECT-2026-09-28: opened by CHK IN with no radio (the host's flag)
    platformName: String,          // "Android" / "iPad" in the panel's words (on the Droid the words are unchanged)
    help: @Composable (String) -> Unit,   // SEAMRULE-2026-11-19: the host draws HELP
) {
    var message by remember { mutableStateOf("") }
    var forgetting by remember { mutableStateOf<com.grouptrack.comm.RadioEntry?>(null) }
    val busy = connected || (selectedAddress.isNotBlank() && selectedAddress != "n")   // one radio at a time
    val btOff = scanProblem == "BLUETOOTH_OFF"   // COMMBTOFF-2026-10-11 (Fred 10-11): Bluetooth off -> NO radio status, only the message
    val current = radios.firstOrNull { it.id == selectedAddress }
    // GRPCLOSE-2026-12-04 (Fred 10:04 "close on connect, both"): the moment the link turns CONNECTED while the panel is open.
    // Opened while already connected (to DISCONNECT) it stays open.
    var wasConnected by remember { mutableStateOf(connected) }
    LaunchedEffect(connected) { if (connected && !wasConnected) onConnected(); wasConnected = connected }
    val green = Gt.accent; val red = Gt.bad; val dim = Gt.dim
    fun failWords(reason: String): String = when (reason) {
        "PERMISSION_MISSING" -> "GroupTrack OG needs the Nearby devices permission to pair a radio."
        "BLUETOOTH_OFF" -> "Bluetooth is off — turn it on to connect your radio."   // COMMBTOFF-2026-10-11
        "RADIO_NOT_FOUND" -> "That radio is no longer nearby — turn it on and try again."
        "PAIR_FAILED" -> "Pairing did not finish — try PAIR again and enter the radio's PIN (123456, or the code on its screen)."
        // GRPSHARE-2026-12-04: the iPad comm side's reasons (were GtIosGrpAwareness's failWords)
        "BLUETOOTH_UNAVAILABLE" -> "This " + platformName + " cannot reach Bluetooth."
        "GROUP_AWARENESS_OFF" -> "Group awareness is off \u2014 turn it on to use a radio."
        "CONNECT_TIMEOUT" -> "The radio did not answer. Turn it off and on, then try again."
        else -> "The radio could not be connected ($reason)."
    }
    // GRPFLOAT-2026-12-04 (Fred 11:11): no full-screen background -- the map shows around the panel (as CARTPICKER2-2026-09-28).
    // The card stays solid and readable, with a shadow off the map and a width cap (a panel on the iPad, not a full-width band).
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Surface(modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(14.dp), color = Gt.panel,
            shadowElevation = 12.dp) {
            Column(modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {   // TOUCHSTD-2026-10-22: scrolls
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("GRP Awareness", color = if (connected) green else red, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    help("grp")   // TOUCHSTD-2026-10-22
                    TextButton(onClick = onClose) { Text("✕", color = Gt.accent, fontSize = 18.sp) }
                }
                // CHECKINCONNECT-2026-09-28: opened by CHK IN with no radio
                if (connectToCheckIn) Text("Connect your radio to check in.", color = Gt.warn, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                if (unpairedNote) Text("Your radio was forgotten by " + platformName + " — PAIR it again.", color = Gt.warn, fontSize = 13.sp, fontWeight = FontWeight.Bold)   // COMMHEALTH2-2026-10-11
                // CONNECTED TO -- empty when nothing is connected; not shown at all while Bluetooth is off (COMMBTOFF-2026-10-11)
                if (!btOff) Surface(shape = RoundedCornerShape(10.dp), color = if (busy) Gt.text.copy(alpha = 0.18f) else Gt.text.copy(alpha = 0.18f)) {
                    Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(if (connected) "● CONNECTED TO" else if (busy) "◌ CONNECTING TO" else "CONNECTED TO",
                                color = if (busy) Gt.good else Gt.dim, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            if (busy) {
                                Text(current?.name ?: "your radio", color = Gt.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                // RADIONET-2026-10-12 (Fred 10-12): set up for GroupTrack = the RADIO is on a "Group..." network; this
                                // tablet's record (by radio id) is the second line. Amber only for a radio on another network.
                                if (connected && network != null) {
                                    val shown = network.ifBlank { "the radio's default" }
                                    if (network.startsWith(com.grouptrack.shared.net.GtNetworkGenerator.CHANNEL_PREFIX))
                                        Text("GroupTrack network " + shown, color = Gt.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    else Text("Not set up for GroupTrack (network " + shown + ")", color = Gt.warn, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                if (connected && lastApplied.isNotBlank()) Text(
                                    if (lastApplied == "none") "Not applied from this tablet before" else "Last applied here: " + lastApplied,
                                    color = Gt.accent, fontSize = 12.sp)
                            }
                        }
                        if (busy) TextButton(onClick = { onDisconnect(); message = "" }) { Text("DISCONNECT", color = Gt.bad, fontWeight = FontWeight.Bold) }
                    }
                }
                if (!btOff) Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {   // RESCAN-2026-11-18 (Fred): SCAN AGAIN
                    Text("AVAILABLE RADIOS", color = Gt.dim, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { message = ""; onScanAgain() }) { Text("SCAN AGAIN", fontWeight = FontWeight.Bold) }
                }
                if (btOff) Unit else if (!busy) Text("Select a radio from the list to connect.", color = Gt.warn, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                else Text("One radio at a time — DISCONNECT the one above to connect or pair another.", color = dim, fontSize = 12.sp)
                // COMMRADIOS-2026-10-11: why no radios can be found, in GroupTrack's words, with the way to fix it
                when (scanProblem) {
                    "BLUETOOTH_OFF" -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Bluetooth is off — turn it on to find your radio.", color = Gt.warn, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onBluetooth() }) { Text("BLUETOOTH") }
                    }
                    "BLUETOOTH_UNAVAILABLE" -> Row(verticalAlignment = Alignment.CenterVertically) {   // GRPSHARE-2026-12-04: the iPad's scan answer
                        Text("This " + platformName + " cannot reach Bluetooth \u2014 check Bluetooth is on and GroupTrack may use it.", color = Gt.warn, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onBluetooth() }) { Text("BLUETOOTH") }
                    }
                    "PERMISSION_MISSING" -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("GroupTrack OG needs the Nearby devices permission to find radios.", color = Gt.warn, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onAppSettings() }) { Text("ALLOW") }
                    }
                    else -> {}
                }
                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    val rows = radios.filter { !(it.id == selectedAddress && busy) }   // the radio in use lives in its box
                    if (rows.isEmpty() && scanProblem == null) Text("Looking for radios nearby…", color = dim, fontSize = 12.sp)
                    rows.forEach { radio ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(radio.name, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                Text(if (radio.paired) radio.id.drop(1) else "NEW TO THIS " + platformName.uppercase() + " · " + radio.id.drop(1),
                                    color = if (radio.paired) dim else Gt.warn, fontSize = 12.sp)
                            }
                            TextButton(enabled = !busy, onClick = {
                                message = if (radio.paired) "" else "Pairing " + radio.name + " — enter the radio's PIN when " + platformName + " asks."
                                onConnect(radio.id) { reason -> message = failWords(reason) }
                            }) { Text(if (radio.paired) "CONNECT" else "PAIR") }
                            if (radio.paired) TextButton(onClick = { forgetting = radio }) { Text("FORGET", color = Gt.bad) }
                        }
                    }
                }
                // BTOFF-2026-10-27 (Fred 10:30): a way to turn Bluetooth OFF, under the radio list -- only while no radio is connected or
                // connecting (DISCONNECT first). No app may switch Bluetooth off (API 33+), so it opens Android's Bluetooth page: switch at the top.
                if (!btOff && !busy) Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Bluetooth is on.", color = dim, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        message = "Turn Bluetooth off with the switch at the top, then come back."
                        onBluetoothPage()
                    }) { Text("TURN BLUETOOTH OFF", color = Gt.bad, fontWeight = FontWeight.Bold) }
                }
                if (message.isNotBlank()) Text(message, color = Gt.warn, fontSize = 13.sp)
                // Three actions, side by side
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(modifier = Modifier.weight(1f).clickable { onApplyRide() }, shape = RoundedCornerShape(8.dp), color = Gt.button, border = androidx.compose.foundation.BorderStroke(1.dp, com.geeksville.mesh.grouptrack.GtScheme.current.value.edge))   /* GRPBUTTONS-2026-11-04 */ {
                        Text("SELECT A RIDE AND APPLY SETTINGS TO THE RADIO", color = Gt.accent, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
                    }
                    // NOWEBCLIENT-2026-09-29 (Fred): RADIO SETTINGS always opens the Meshtastic app's own radio settings -- the web
                    // client left the radio disconnected, and the internet check was unreliable (said online with it off).
                    if ("radio-settings" in menus) Surface(modifier = Modifier.weight(1f).clickable { message = ""; onLocalSettings() },   // COMMSETTINGS-2026-10-12
                        shape = RoundedCornerShape(8.dp), color = Gt.button, border = androidx.compose.foundation.BorderStroke(1.dp, com.geeksville.mesh.grouptrack.GtScheme.current.value.edge))   /* GRPBUTTONS-2026-11-04 */ {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text("RADIO SETTINGS", color = Gt.warn, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Text("⚠ experienced mesh operators only", color = Gt.warn, fontSize = 12.sp)
                        }
                    }
                    if ("nodes" in menus) Surface(modifier = Modifier.weight(1f).clickable { message = ""; onMeshtastic() }, shape = RoundedCornerShape(8.dp), color = Gt.button, border = androidx.compose.foundation.BorderStroke(1.dp, com.geeksville.mesh.grouptrack.GtScheme.current.value.edge))   /* GRPBUTTONS-2026-11-04 */ {   // COMMSETTINGS-2026-10-12
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text("NODES", color = Gt.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)   // NODESMENU-2026-10-15 (Fred): replaces the side menu
                            Text("radios heard", color = Gt.dim, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
    // FORGET, confirmed: from GroupTrack and from Android's Bluetooth pairings.
    forgetting?.let { r ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text("Forget " + r.name + "?") },
            text = { Text("It will be removed from GroupTrack OG and from this tablet's " + platformName + " Bluetooth pairings. To use it again it " +
                "reappears as new to this " + platformName + " while the panel scans — PAIR it with the radio's PIN.") },
            confirmButton = { TextButton(onClick = {
                if (r.id == selectedAddress) onDisconnect()
                val rName = r.name
                onForget(r.id) { ok ->   // COMMLINKREQ-2026-10-11: the comm side forgets; GroupTrack says what happened
                    message = if (ok) rName + " is forgotten." else platformName + " needs you to do it: tap " + rName + " → Forget, then come back."
                    if (!ok) onBluetooth()
                }
                forgetting = null
            }) { Text("FORGET") } },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text("CANCEL") } },
        )
    }
}
