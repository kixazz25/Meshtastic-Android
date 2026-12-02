package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grouptrack.shared.settings.GtSettings

/** GTRADIUS-2026-10-23 (Fred 12:46-12:48), shared ARERADIUS2-2026-12-01: the zoom a place search opens at -- the same store and key
 *  as Android's SharedPreferences, so a saved value carries over. */
object GtSearchZoom {
    private const val STORE = "grouptrack_search"
    private const val KEY = "fly_zoom"
    fun get(s: GtSettings): Int = s.store(STORE).getInt(KEY, 13).coerceIn(12, 18)
    fun set(s: GtSettings, z: Int) { s.store(STORE).edit { putInt(KEY, z.coerceIn(12, 18)) } }
}

/** Area Search Radius -- how much of the map a search shows around a place. */
@Composable
fun GtAreaRadiusScreen(onDone: () -> Unit) {
    val z = remember { mutableFloatStateOf(GtSearchZoom.get(GtMapHost.settings()).toFloat()) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { GtDialogHead("Area Search Radius", "map.flyover", onDone) },
        text = {
            Column {
                Text("How much of the map a search shows around the place it finds. A lower number shows a wider area, " +
                    "a higher number a closer one.", color = Gt.text, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Text("Z" + z.floatValue.toInt() + (if (z.floatValue.toInt() == 13) "  (standard)" else ""),
                    color = Gt.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Slider(value = z.floatValue, onValueChange = { z.floatValue = it }, valueRange = 12f..18f, steps = 5,
                    colors = SliderDefaults.colors(thumbColor = Gt.accent, activeTrackColor = Gt.accent))
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text("Z12  wider", color = Gt.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text("Z18  closer", color = Gt.text, fontSize = 12.sp)
                }
            }
        },
        confirmButton = { GtButton("SAVE", { GtSearchZoom.set(GtMapHost.settings(), z.floatValue.toInt()); onDone() }) },
        dismissButton = { TextButton(onClick = onDone) { Text("CANCEL", color = Gt.accent) } },
        containerColor = Gt.panel,
    )
}
