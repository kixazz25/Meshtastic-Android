package com.geeksville.mesh.convoy

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * DROIDQPANEL-2026-11-25 -- Android's HOST for the shared download queue panel (release 2.8b, map.queues).
 *
 * The panel's body moved to commonMain as GtDownloadQueuePanel (QUEUEPANEL-2026-11-25), unchanged. This is
 * what Android hands it: DownloadQueueManager's queue and operations, Android's clock, and the date format
 * the panel always used. Same name and signature as before, so GroupTrackScreen and GtQueueSummary are
 * untouched. QHOSTSHARE-2026-12-05: the wiring itself is the ONE shared host, GtQueuePanelHost -- one screen, one host.
 */
private val dateFmt = SimpleDateFormat("MMM d h:mm a", Locale.US)

@Composable
fun DownloadQueuePanel(
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    // QHOSTSHARE-2026-12-05: the wiring is the ONE shared host (GtQueueHost.kt); Android passes its engine, settings, clock and format
    GtQueuePanelHost(
        q = DownloadQueueManager.core,
        settings = com.geeksville.mesh.grouptrack.GtSettingsAndroid(LocalContext.current),
        nowMs = { System.currentTimeMillis() },
        fmtDate = { ms -> dateFmt.format(Date(ms)) },
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
    )
}
