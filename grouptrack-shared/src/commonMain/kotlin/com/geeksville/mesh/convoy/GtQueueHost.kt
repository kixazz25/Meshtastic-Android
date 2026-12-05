package com.geeksville.mesh.convoy

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import com.grouptrack.shared.queue.GtDownloadQueue
import com.grouptrack.shared.settings.GtSettings

/**
 * QHOSTSHARE-2026-12-05 -- the ONE host for the shared download queue panel and summary (map.queues).
 * MOVED from Android's host (app/.../convoy/ConvoyDownloadQueuePanel.kt DownloadQueuePanel, DROIDQPANEL-2026-11-25, and
 * grouptrack/MapScreens.kt GtQueueSummary, DROIDQSUM-2026-11-25), so the engine's calls are wired once:
 *   DownloadQueueManager.queue / core.held / MAX_CONCURRENT / loadMaxConcurrent(ctx) / setMaxConcurrent(ctx, v) / holdQueue /
 *   resumeQueue / cancel / cancelAll / promote / removeEntry  ->  [q]'s same members ([q] = the engine instance, GtDownloadQueue)
 *   GtSettingsAndroid(ctx)                                   ->  [settings] (Android: GtSettingsAndroid(LocalContext); iPad: IosSettings())
 *   System.currentTimeMillis() / SimpleDateFormat("MMM d h:mm a", Locale.US) -> [nowMs] / [fmtDate] (the platform's clock and format)
 * The iPad's IosQueuePanel / QueueSummary carried the same wiring as a second copy; both platforms now call these.
 */
@Composable
fun GtQueuePanelHost(
    q: GtDownloadQueue,
    settings: GtSettings,
    nowMs: () -> Long,
    fmtDate: (Long) -> String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = q.queue.collectAsState().value
    GtDownloadQueuePanel(
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
        entries = entries,
        paused = q.held.collectAsState().value,   // QHELDVIEW-2026-12-05: watched, so HOLD shows at once
        maxConcurrent = q.MAX_CONCURRENT,
        onLoadMaxConcurrent = { q.loadMaxConcurrent(settings) },
        onSetMaxConcurrent = { v -> q.setMaxConcurrent(settings, v) },
        onHold = { q.holdQueue() },
        onResume = { q.resumeQueue() },
        onCancel = { id -> q.cancel(id) },
        onCancelAll = { q.cancelAll() },
        onPromote = { id -> q.promote(id) },
        onRemove = { id -> q.removeEntry(id) },
        nowMs = nowMs,
        fmtDate = fmtDate,
    )
}

/** GTQSUM-2026-10-23 (Fred 11:04): the downloads summary, ALWAYS shown -- the existing summary while maps download, else "No maps
 *  downloading". Tapping either opens the downloads panel (onOpen). [panel] = the platform's collapsed queue panel. */
@Composable
fun GtQueueSummaryHost(q: GtDownloadQueue, onOpen: () -> Unit, modifier: Modifier, panel: @Composable () -> Unit) {
    val entries = q.queue.collectAsState().value
    GtDownloadQueueSummary(entries = entries, onOpen = onOpen, modifier = modifier, panel = panel)
}
