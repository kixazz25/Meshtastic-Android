package com.geeksville.mesh.grouptrack

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.grouptrack.shared.ride.GtRideCalendar

/**
 * T5CAL-2026-12-18 -- "Add to your calendar?": ONE popup for both platforms, shown while [GtRideCalendar.offer] is set (after SAVE,
 * after a start change, after an import). Each host draws it once, over everything -- beside GtGroupModeActivatePopup. Colours NAMED
 * (IOSGRP-2026-11-19: Material's defaults drew white on white on the iPad).
 */
@Composable
fun GtRideCalendarOfferPopup() {
    val o = GtRideCalendar.offer.value ?: return
    var fail by remember(o) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { GtRideCalendar.offer.value = null },
        title = { Text("Add to your calendar?") },
        text = {
            Text(o.why + "\n\n" + o.event.title + "\n" + o.event.whenText +
                (if (o.why == GtRideCalendar.CHANGED) "\n\n" + GtRideCalendar.UPDATE_NOTE else "") +
                (if (fail.isNotEmpty()) "\n\n" + fail else ""))
        },
        confirmButton = {
            TextButton(onClick = {
                if (GtRideCalendar.open(o.event)) GtRideCalendar.offer.value = null
                else fail = "No calendar app on this device took the entry."
            }) { Text("ADD TO CALENDAR") }
        },
        dismissButton = { TextButton(onClick = { GtRideCalendar.offer.value = null }) { Text("NOT NOW") } },
        containerColor = Gt.panel,
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
    )
}
