package com.geeksville.mesh.grouptrack

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.grouptrack.shared.settings.GtGroupMode

/**
 * MENUSHAREC-2026-12-18 -- "Group awareness is off": ONE popup for both platforms (was Android's GroupModeActivatePopup in the app
 * module, and a second copy on the iPad). Shown while [GtGroupMode.askActivate] is set -- by GRP Awareness's launcher with group mode
 * off, and by any greyed group control (GtGroupMode.askToActivate). Android's dialog, verbatim. Each host draws it once, over everything.
 */
@Composable
fun GtGroupModeActivatePopup() {
    if (GtGroupMode.askActivate.value) AlertDialog(
        onDismissRequest = { GtGroupMode.askActivate.value = false },
        title = { Text("Group awareness is off") },
        text = { Text(GtGroupMode.ACTIVATE_MESSAGE) },
        confirmButton = { TextButton(onClick = { GtGroupMode.askActivate.value = false }) { Text("OK") } },
        // IOSGRP-2026-11-19 (Fred 11-19 13:34): the colours are NAMED -- Material's default drew white on white on the iPad; on
        // Android GtTheme makes colorScheme.surface equal Gt.panel, so these are what Android already shows.
        containerColor = Gt.panel,
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
    )
}
