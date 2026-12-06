package com.geeksville.mesh.convoy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.grouptrack.shared.log.gtLogger

/**
 * ConvoyGpsService
 *
 * Foreground service for GPS track recording.
 * Survives screen off, app backgrounded, and Android Doze mode.
 *
 * States: IDLE → RECORDING → PAUSED → RECORDING → STOPPED
 *
 * Notification actions mirror the on-screen REC button:
 *   RECORDING: PAUSE | END
 *   PAUSED:    RESUME | END
 *
 * File naming:
 *   Recording starts with temp file: convoy_track_temp_{timestamp}.kml
 *   On END: file is complete and ready. Caller renames via finalizeTrack().
 *
 * Communication: bound service pattern. ConvoyViewModel binds and calls
 * startTrack / pauseTrack / resumeTrack / stopTrack directly.
 */
class ConvoyGpsService : Service(), ConvoyRecorderHost {   // RECORDERSHARE-2026-12-05

    // ── Binder ───────────────────────────────────────────────────────────────
    inner class LocalBinder : Binder() {
        fun getService(): ConvoyGpsService = this@ConvoyGpsService
    }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent): IBinder = binder

    // ── State ────────────────────────────────────────────────────────────────
    // RECORDERSHARE-2026-12-05: the record code (state, fixes, sleep, distance, the track rules, the KML / GPX files) MOVED AS IS to the shared
    // ConvoyRecorder -- the code both platforms run. This service is Android's shell: binder, notification, wake lock, the position feed,
    // and the values ConvoyViewModel reads, each read from the recorder. ConvoyViewModel is unchanged.
    enum class State { IDLE, RECORDING, PAUSED }
    val state: State get() = State.valueOf(ConvoyRecorder.state.name)

    val currentTempFile: File? get() = ConvoyRecorder.currentTempFile?.let { File(it.toString()) }

    // Callback to ViewModel for location updates (trail rendering on map)
    var onLocationUpdate: ((lat: Double, lon: Double, alt: Double) -> Unit)?
        get() = ConvoyRecorder.onLocationUpdate
        set(v) { ConvoyRecorder.onLocationUpdate = v }
    // TRACKRULES-2026-10-19 (Fred 10-19): MY CART routine -- the points the recorder WRITES are the GPX and my track (onTrackWritten).
    var onTrackWritten: ((List<WPoint>) -> Unit)?
        get() = ConvoyRecorder.onTrackWritten
        set(v) { ConvoyRecorder.onTrackWritten = v }
    var onSleepTriggered: (() -> Unit)?
        get() = ConvoyRecorder.onSleepTriggered
        set(v) { ConvoyRecorder.onSleepTriggered = v }

    val totalDistanceMiles: Double get() = ConvoyRecorder.totalDistanceMiles
    val lastLat: Double? get() = ConvoyRecorder.lastLat
    val lastLon: Double? get() = ConvoyRecorder.lastLon
    // Set to true when device has no GPS — ViewModel will feed radio position instead
    val useRadioGps: Boolean get() = ConvoyRecorder.useRadioGps

    // ── Android's primitives for the shared recorder (ConvoyRecorderHost): device facts and actions, no rules ──
    private var wakeLock: PowerManager.WakeLock? = null
    override val clock: com.grouptrack.shared.imports.GtClock = object : com.grouptrack.shared.imports.GtClock {   // GtImportAndroid's clock, as is
        override fun nowInstant(): String = java.time.Instant.now().toString()
        override fun localNow(): com.grouptrack.shared.text.GtLocalTime {
            val t = java.time.LocalDateTime.now()
            return com.grouptrack.shared.text.GtLocalTime(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
        }
        override fun epochMs(): Long = System.currentTimeMillis()
    }
    // MYTRACKS-2026-09-12: ⚠ recording writes here.
    override fun tracksDir(): okio.Path = with(okio.Path.Companion) { ConvoyTrackOps.tracksDir().toOkioPath() }
    // Check if GPS hardware exists on this device (the old startLocationUpdates' check)
    override fun hasGps(): Boolean = try {
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).allProviders.contains(LocationManager.GPS_PROVIDER)
    } catch (e: SecurityException) { log.e { "GPS permission not granted: ${e.message}" }; false }
    private var feedListener: TabletPosition.Listener? = null   // ONEFEED-2026-10-19: the recorder listens to the ONE feed (no request of its own)
    override fun startFeed(onFix: (Double, Double, Double, Float?) -> Unit): Boolean = try {
        val listener = TabletPosition.Listener { loc -> onFix(loc.latitude, loc.longitude, loc.altitude, if (loc.hasAccuracy()) loc.accuracy else null) }
        feedListener = listener
        TabletPosition.add(this, listener)
    } catch (e: SecurityException) { log.e { "GPS permission not granted: ${e.message}" }; false }
    override fun stopFeed() {
        feedListener?.let { TabletPosition.remove(this, it) }   // ONEFEED-2026-10-19
        feedListener = null
    }
    // the wake lock and the notification follow the state, as startTrack / pauseTrack / resumeTrack / stopTrack did them
    override fun keepAlive(state: ConvoyRecorder.State) {
        if (state == ConvoyRecorder.State.RECORDING) acquireWakeLock() else releaseWakeLock()
        updateNotification()
    }

    companion object {
        private const val TAG = "ConvoyGpsService"
        private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
        const val CHANNEL_ID = "convoy_gps_recording"
        const val NOTIFICATION_ID = 1001

        // Intent actions for notification buttons
        const val ACTION_PAUSE  = "com.geeksville.mesh.convoy.GPS_PAUSE"
        const val ACTION_RESUME = "com.geeksville.mesh.convoy.GPS_RESUME"
        const val ACTION_END    = "com.geeksville.mesh.convoy.GPS_END"

        fun start(context: Context) {
            val intent = Intent(context, ConvoyGpsService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConvoyGpsService::class.java))
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────
    override fun onCreate() {
        super.onCreate()
        ConvoyRecorder.host = this   // RECORDERSHARE-2026-12-05: the shared recorder's primitives are this service's
        createNotificationChannel()
        log.i { "ConvoyGpsService created" }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE  -> pauseTrack()
            ACTION_RESUME -> resumeTrack()
            ACTION_END    -> stopTrack()
        }
        // Start as foreground immediately to avoid ANR
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        ConvoyRecorder.onKeepAliveDestroyed()   // RECORDERSHARE-2026-12-05: the feed stops, the file closes in order, nothing queued after (moved as is)
        log.i { "ConvoyGpsService destroyed" }
    }

    // ── Public API ────────────────────────────────────────────────────────────
    // RECORDERSHARE-2026-12-05: unchanged for ConvoyViewModel -- each hands off to the shared ConvoyRecorder.

    /** Start a new GPS track recording. Creates the temp file. GPS updates begin immediately. */
    fun startTrack() = ConvoyRecorder.startTrack()

    /** Pause recording. GPS updates stop. File stays open. */
    fun pauseTrack() = ConvoyRecorder.pauseTrack()

    /** Resume recording after pause. */
    fun resumeTrack() = ConvoyRecorder.resumeTrack()
    fun wakeSleep() = ConvoyRecorder.wakeSleep()

    /**
     * Stop recording and finalize the file.
     * Returns the completed temp file — caller is responsible for renaming. Waits up to 5 s, as before.
     * After this call, state returns to IDLE.
     */
    fun stopTrack(): File? {
        val out = java.util.concurrent.atomic.AtomicReference<okio.Path?>(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        ConvoyRecorder.stopTrack { f -> out.set(f); latch.countDown() }
        if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) log.e { "TRACKRULES-2026-10-19 stop: the file was not closed within 5 s" }
        return out.get()?.let { File(it.toString()) }
    }

    /**
     * Rename the completed temp file to the user-provided name.
     * Called after stopTrack() once user has entered a name.
     */
    fun finalizeTrack(tempFile: File, trackName: String): File? =
        File(ConvoyRecorder.finalizeTrack(with(okio.Path.Companion) { tempFile.toOkioPath() }, trackName).toString())

    /**
     * Called by ViewModel on each tick when useRadioGps is true.
     * Feeds radio node position into the track recorder.
     */
    fun onRadioPosition(lat: Double, lon: Double, alt: Double) = ConvoyRecorder.onRadioPosition(lat, lon, alt)

    // ── Wake Lock ─────────────────────────────────────────────────────────────

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ConvoyTracker::GpsRecording"
            ).also {
                it.acquire(4 * 60 * 60 * 1000L) // 4 hour max safety timeout
            }
            log.i { "Wake lock acquired" }
        } catch (e: Exception) {
            log.e { "Failed to acquire wake lock: ${e.message}" }
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                log.i { "Wake lock released" }
            }
        } catch (e: Exception) {
            log.e { "Failed to release wake lock: ${e.message}" }
        }
        wakeLock = null
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "GPS Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Convoy GPS track recording"
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pauseIntent = PendingIntent.getService(
            this, 0,
            Intent(this, ConvoyGpsService::class.java).apply { action = ACTION_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val resumeIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ConvoyGpsService::class.java).apply { action = ACTION_RESUME },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val endIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ConvoyGpsService::class.java).apply { action = ACTION_END },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        when (state) {
            State.RECORDING -> {
                builder.setContentTitle("GroupTrack OG — GPS Recording Active")
                builder.setContentText("Track recording in progress")
                builder.addAction(Notification.Action.Builder(null, "PAUSE", pauseIntent).build())
                builder.addAction(Notification.Action.Builder(null, "END", endIntent).build())
            }
            State.PAUSED -> {
                builder.setContentTitle("GroupTrack OG — GPS Recording Paused")
                builder.setContentText("Tap RESUME to continue recording")
                builder.addAction(Notification.Action.Builder(null, "RESUME", resumeIntent).build())
                builder.addAction(Notification.Action.Builder(null, "END", endIntent).build())
            }
            State.IDLE -> {
                builder.setContentTitle("GroupTrack OG")
                builder.setContentText("GPS recording stopped")
            }
        }
        return builder.build()
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
        if (state == State.IDLE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
}
