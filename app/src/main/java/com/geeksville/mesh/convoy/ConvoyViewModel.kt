// SEAM2PATHS-2026-11-16: Context.cacheDir/filesDir -> the shared storage socket
package com.geeksville.mesh.convoy

import android.content.Context
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtPathsAndroid

/**
 * VMSHARE-2026-12-05: ConvoyViewModel MOVED AS IS to grouptrack-shared (convoy/ConvoyViewModelShared.kt) -- the one both platforms run.
 * This is Android's face of it: the Hilt injection, the kept web view, Android's primitives (AndroidVmPlatform), the Context overloads
 * GroupTrackScreen calls, and two calls into OTHER processes that move with those processes: the raster tile-download bridge
 * (DownloadQueueManager) and the start-up .convoy import (ConvoyEventStore) -- both verbatim.
 */
@HiltViewModel
class ConvoyViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    settingsRepository: ConvoySettingsRepository,
    commConfig: com.grouptrack.comm.CommConfig, // COMMCONFIG-2026-10-12: the radio configurator, through the Comm API
    commMessaging: com.grouptrack.comm.CommMessaging, // COMMSEND-2026-10-08: TAK out through the Comm API
    commMenus: com.grouptrack.comm.CommMenus, // COMMMENUS-2026-10-08: Meshtastic menus opened by request
    commIdentity: com.grouptrack.comm.CommIdentity, // COMMIDENT-2026-10-09: this radio through the Comm API
    commLink: com.grouptrack.comm.CommLink, // COMMLINK-2026-10-11: the radio link through the Comm API
) : ConvoyViewModelShared(AndroidVmPlatform(appContext), settingsRepository, commConfig, commMessaging, commMenus, commIdentity, commLink) {

    private val _activeRide = MutableStateFlow<ConvoyEventConfig?>(null)
    val activeRide: StateFlow<ConvoyEventConfig?> = _activeRide.asStateFlow()

    var persistentWebView: android.webkit.WebView? = null

    init { viewModelScope.launch(Dispatchers.IO) { scanImportDirectory() } }   // as before, the last start-up step

    suspend fun scanImportDirectory() {
        try {
            val importDir = java.io.File(GtPathsAndroid.files(appContext), "convoy_import").also { it.mkdirs() }
            // MediaStore.Downloads query removed — was legacy code replaced by ConvoyFileReceiver.
            // The query blocked main thread on devices with large Downloads (tiles/tracks).
            if (!importDir.exists()) return
            val files = importDir.listFiles { f -> f.extension == "convoy" || f.extension == "json" } ?: return
            var importCount = 0
            var lastImportedName = ""
            for (file in files) {
                try {
                    val json = org.json.JSONObject(file.readText())
                    val docType = json.optString("convoyDocType", "convoy_ride")
                    when (docType) {
                        "convoy_ride" -> {
                            val event = ConvoyEventConfig.fromJson(json)
                            ConvoyEventStore.save(appContext, event)
                            lastImportedName = event.eventName
                            importCount++
                        }
                        else -> gtLogger("ConvoyImport").w { "Unknown convoy doc type: $docType" }
                    }
                    file.delete()
                } catch (e: Exception) {
                    gtLogger("ConvoyImport").e { "Failed to process ${file.name}: ${e.message}" }
                    file.delete()
                }
            }
            if (importCount > 0) {
                val msg = if (importCount == 1) "NEW RIDE IMPORTED: $lastImportedName" else "$importCount NEW RIDES IMPORTED"
                _pendingImportBanner.value = msg
            }
        } catch (e: Exception) {
            gtLogger("ConvoyImport").e { "Import scan failed: ${e.message}" }
        }
    }

    // GroupTrackScreen's calls, as before (the Context is no longer needed: the recorder's service is bound on the app context)
    fun startRecording(context: Context) = startRecording()
    fun resumeRecording(context: Context) = resumeRecording()
    fun wakeFromSleep(context: Context) = wakeFromSleep()
    fun finalizeTrack(name: String, context: Context) = finalizeTrack(name)

    sealed class DownloadState {
        object Idle : DownloadState()
        data class Downloading(val downloaded: Int, val total: Int, val failCount: Int) : DownloadState()
        data class Complete(val summary: DownloadSummary) : DownloadState()
        object Cancelled : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    data class PendingDownload(
        val tileCount: Int, val sizeMB: Float, val withinCeiling: Boolean,
        val north: Double, val south: Double, val east: Double, val west: Double,
        val sourceName: String, val sourceUrl: String
    )

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()
    private val _pendingDownload = MutableStateFlow<PendingDownload?>(null)
    val pendingDownload: StateFlow<PendingDownload?> = _pendingDownload.asStateFlow()
    private var activeEntryId: String? = null
    var downloadStartTime: Long = 0L

    fun setPendingDownload(pending: PendingDownload) { _pendingDownload.value = pending }
    fun clearPendingDownload() { _pendingDownload.value = null }

    fun startDownload(context: android.content.Context, pending: PendingDownload) {
        clearPendingDownload()
        downloadStartTime = System.currentTimeMillis()
        // Enqueue to background download queue instead of inline coroutine
        val entry = DownloadQueueManager.enqueue(
            context, pending.north, pending.south, pending.east, pending.west,
            label = pending.sourceName
        )
        activeEntryId = entry.id
        observeQueueEntry(entry.id)
    }

    /** Observe a queue entry and bridge its progress to the existing DownloadState flow. */
    private fun observeQueueEntry(entryId: String) {
        viewModelScope.launch {
            DownloadQueueManager.queue.collect { entries ->
                val entry = entries.find { it.id == entryId } ?: return@collect
                _downloadState.value = when (entry.status) {
                    QueueStatus.QUEUED -> DownloadState.Downloading(0, entry.totalTiles, 0)
                    QueueStatus.DOWNLOADING -> DownloadState.Downloading(
                        entry.downloadedTiles, entry.totalTiles, entry.failedTiles
                    )
                    QueueStatus.COMPLETE -> {
                        val avgBytes = 15_360L
                        val mb = (entry.downloadedTiles * avgBytes) / (1024f * 1024f)
                        DownloadState.Complete(DownloadSummary(entry.downloadedTiles, entry.failedTiles, mb))
                    }
                    QueueStatus.FAILED -> DownloadState.Error("Download failed after ${entry.retryCount} retries")
                    QueueStatus.CANCELLED -> DownloadState.Cancelled
                    QueueStatus.PAUSED -> DownloadState.Downloading(
                        entry.downloadedTiles, entry.totalTiles, entry.failedTiles
                    )
                }
            }
        }
    }

    fun cancelDownload() {
        activeEntryId?.let { DownloadQueueManager.cancel(it) }
        _downloadState.value = DownloadState.Cancelled
        viewModelScope.launch {
            kotlinx.coroutines.delay(2_000L)
            _downloadState.value = DownloadState.Idle
        }
    }
}

/** VMSHARE-2026-12-05: ANDROID'S PRIMITIVES for the shared view model -- each the call the view model made before it moved. */
class AndroidVmPlatform(private val appContext: Context) : ConvoyViewModelPlatform {
    override fun loadGroupMode() { GroupMode.load(appContext) }
    override fun setGroupMode(on: Boolean) { GroupMode.set(appContext, on) }
    override fun tabletHasGps(): Boolean = TabletPosition.hasGps(appContext)
    override fun satsInFix(): Int = TabletPosition.satsInFix()
    private val feeds = java.util.concurrent.ConcurrentHashMap<(TabletLocation) -> Unit, TabletPosition.Listener>()
    private fun tl(l: android.location.Location) = TabletLocation(l.latitude, l.longitude, l.provider, l.hasAccuracy(), l.accuracy,
        GtBoardFix(l.latitude, l.longitude, l.altitude, l.hasAltitude(), l.speed, l.bearing, l.hasSpeed() && l.hasBearing(), l.time))   // BOARDA2's boardFix, as is
    override fun addTabletListener(l: (TabletLocation) -> Unit): Boolean {
        val listener = TabletPosition.Listener { loc -> l(tl(loc)) }
        feeds[l] = listener
        return TabletPosition.add(appContext, listener).also { ok -> if (!ok) feeds.remove(l) }
    }
    override fun removeTabletListener(l: (TabletLocation) -> Unit) { feeds.remove(l)?.let { TabletPosition.remove(appContext, it) } }
    override fun lastKnownGps(): TabletLocation? = try {
        val lm = appContext.getSystemService(android.content.Context.LOCATION_SERVICE) as? android.location.LocationManager
        lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)?.let { tl(it) }
    } catch (e: SecurityException) { null }
    override fun hasFineLocation(): Boolean = androidx.core.content.ContextCompat.checkSelfPermission(
        appContext, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    override fun deviceModel(): String = android.os.Build.MODEL
    override fun profileCallsign(): String? = ConvoyProfileStore.load()?.callsign
    override fun toast(msg: String) { android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_LONG).show() }
    // android.util.Log, NOT gtLogger -- gtLogger output does not reach logcat (proven 11-20).
    override fun logcat(tag: String, msg: String) { android.util.Log.i(tag, msg) }
    // ── File logger (moved from the view model, as is) ──
    private val convoyLogFile: java.io.File by lazy {
        java.io.File(GtPathsAndroid.files(appContext), "convoy_debug.log").also {
            it.writeText("=== GroupTrack Debug Log ${System.currentTimeMillis()} ===\n")
        }
    }
    override fun convoyLog(msg: String) {
        try { convoyLogFile.appendText("${System.currentTimeMillis() % 100000} $msg\n") }
        catch (e: Exception) { /* ignore */ }
    }
    override fun callers(drop: Int, take: Int): String =   // FOLLOWLOG-2026-11-03: + 1 for this frame
        Throwable().stackTrace.drop(drop + 1).take(take).joinToString(" < ") { it.fileName + ":" + it.lineNumber }
    override fun localNow(): com.grouptrack.shared.text.GtLocalTime {
        val t = java.time.LocalDateTime.now()
        return com.grouptrack.shared.text.GtLocalTime(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
    }
    override fun zoneOffsetMs(epochMs: Long): Int = java.util.TimeZone.getDefault().getOffset(epochMs)
    override fun <K, V> concurrentMap(): MutableMap<K, V> = java.util.concurrent.ConcurrentHashMap()
    // the recorder's keep-alive: the view model's bindGpsService / ConvoyGpsService.start / unbindService, as they were
    private var gpsServiceConn: android.content.ServiceConnection? = null
    override fun startRecorderService() { ConvoyGpsService.start(appContext) }
    override fun bindRecorder(onConnected: () -> Unit, onDisconnected: () -> Unit) {
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) { onConnected() }
            override fun onServiceDisconnected(name: android.content.ComponentName) { onDisconnected() }
        }
        gpsServiceConn = conn
        val intent = android.content.Intent(appContext, ConvoyGpsService::class.java)
        appContext.bindService(intent, conn, android.content.Context.BIND_AUTO_CREATE)
    }
    override fun unbindRecorder() {
        gpsServiceConn?.let { appContext.unbindService(it) }
        gpsServiceConn = null
    }
    override fun resolveTrackAdd(name: String, file: okio.Path): com.grouptrack.shared.track.GtTracks.AddOutcome =
        com.grouptrack.shared.track.GtTracks.AddOutcome.valueOf(SpatialDbManager.resolveTrackAdd(name, java.io.File(file.toString())).name)
    override fun trackIdForGpxText(text: String): String? = SpatialDbManager.trackIdForGpxText(text)
}
