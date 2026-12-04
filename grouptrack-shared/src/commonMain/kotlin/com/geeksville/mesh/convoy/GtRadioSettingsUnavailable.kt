package com.geeksville.mesh.convoy

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.geeksville.mesh.grouptrack.Gt

/** RADIOSETNOTE-2026-12-04: the switch for the panel below (as CartPickerLauncher). */
object RadioSettingsNoteLauncher {
    val showing = mutableStateOf(false)
    fun open() { showing.value = true }
    fun close() { showing.value = false }
}

/**
 * RADIOSETNOTE-2026-12-04 (Fred 12:21): RADIO SETTINGS where the platform has no radio-settings screen (the iPad) -- says so and points
 * to the two ways that exist: the app's own apply tool, or, for experienced mesh operators, Meshtastic's web tools from a PC or Mac.
 * Floats over the map like GRP Awareness (GRPFLOAT-2026-12-04). Display only.
 */
@Composable
fun GtRadioSettingsUnavailable(onApplyRide: () -> Unit, onClose: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().zIndex(6f), contentAlignment = Alignment.Center) {
        Surface(modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(14.dp), color = Gt.panel,
            shadowElevation = 12.dp) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("RADIO SETTINGS", color = Gt.warn, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("Radio settings are not available on iOS.", color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text("We recommend applying the radio configuration with the app's apply tool: SELECT A RIDE AND APPLY SETTINGS TO THE RADIO.",
                    color = Gt.text, fontSize = 14.sp)
                Text("Experienced mesh operators can use Meshtastic's web-based radio configuration tools from a PC or Mac.",
                    color = Gt.dim, fontSize = 13.sp)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onApplyRide) { Text("SELECT A RIDE AND APPLY SETTINGS", color = Gt.accent, fontWeight = FontWeight.Bold) }
                    TextButton(onClick = onClose) { Text("CLOSE", color = Gt.accent, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}
