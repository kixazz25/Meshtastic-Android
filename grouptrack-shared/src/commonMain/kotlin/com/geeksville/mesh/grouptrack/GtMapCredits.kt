package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** MAPCREDITS-2026-12-02 (Fred 12:50): "Map source credits" -- ONE panel for both platforms. The words are Android's
 *  ConvoyMapSourceScreen slot overview (SRCCREDITS-2026-11-13 / VECONE-2026-11-01), verbatim. */
object GtMapCredits {
    val open = mutableStateOf(false)
}

@Composable
fun GtMapCreditsPanel(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { GtDialogHead("Map source credits", "map.sources", onClose) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("THE MAP", color = Gt.text, fontSize = 13.sp)
                Text("GroupTrack OG has one map: a vector map drawn on your tablet, with the shape of the ground underneath for 3D. " +
                    "Downloads store it to zoom 14; it is drawn sharp to zoom 20. Online, areas you have not downloaded come from the internet.",
                    color = Gt.text, modifier = Modifier.padding(top = 4.dp))
                Text("SOURCES AND CREDITS", color = Gt.text, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                listOf("Map: OpenFreeMap \u2014 \u00a9 OpenMapTiles, data \u00a9 OpenStreetMap contributors (open data)",
                       "Elevation: USGS 3DEP, SRTM, GMTED2010 (AWS Terrain Tiles)").forEach {
                    Text(it, color = Gt.text, modifier = Modifier.padding(top = 4.dp))
                }
                Text("The credits also show at the bottom of the map (tap the i).", color = Gt.dim, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("CLOSE") } },
        containerColor = Gt.panel,
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
    )
}
