package com.geeksville.mesh.convoy

import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtTime
import com.grouptrack.shared.track.MyCartProcess
import com.grouptrack.shared.track.TrackGrounds
import com.grouptrack.shared.track.TrackPoint
import com.grouptrack.shared.track.WPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.buffer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * RECORDERSHARE-2026-12-05 (Fred 12-05 19:31 "share the process code from a common source"; step 2 of the check-in / record move):
 * ConvoyGpsService's RECORD CODE, MOVED AS IS -- the same functions, names, order and tags: startTrack / pauseTrack / resumeTrack /
 * wakeSleep / stopTrack / finalizeTrack / onRadioPosition, the feed listener (RECORDING gate, ONEFEED 30 m, 5 m), onGpsUpdate (ZZZ25 sleep,
 * distance, TRACKRULES), the track worker (onTrackThread), writeTrackPoints, the KML and GPX writers, RECSLEEP, haversine, and the
 * callbacks ConvoyViewModel sets (onLocationUpdate, onTrackWritten, onSleepTriggered). ConvoyGpsService keeps Android's shell and hands
 * each call here; ConvoyViewModel is not touched by this step.
 *
 * What each platform supplies is [ConvoyRecorderHost]: device facts and actions only. WHAT THE MOVE CHANGED, and nothing else:
 *   - java.io.File / BufferedWriter / FileWriter / renameTo -> okio Path / BufferedSink / atomicMove; SimpleDateFormat -> host.clock;
 *     System.currentTimeMillis() -> host.clock.epochMs(); Math.* -> kotlin.math (the same functions).
 *   - The executor -> one coroutine reading a channel (the same single worker, in order). stopTrack hands the file to [done] on the worker;
 *     ConvoyGpsService still waits up to 5 s for it and returns it, as before.
 *   - The service's own state lived in its instance; here it is one object, so onKeepAliveDestroyed puts it back to a new service's state.
 *   - ConvoyConfig.TRACK_EXPORT_FORMAT moved here with the only code that reads it (ConvoyConfig's name reads and writes this one).
 *   - GPX <time>: as SimpleDateFormat with the device's default zone -- the local wall time labelled "Z" (kept; ⚠ a known defect).
 * Nothing else is cleaned up -- warts and all (Fred 12-05 19:06).
 */
interface ConvoyRecorderHost {
    /** epochMs() = System.currentTimeMillis(); localNow() = the device's local wall time (temp file name, GPX <time>). */
    val clock: GtClock
    /** MYTRACKS-2026-09-12: ⚠ recording writes here (Android: ConvoyTrackOps.tracksDir()). */
    fun tracksDir(): Path
    /** The device has GPS hardware (Android: LocationManager lists GPS_PROVIDER). false = my radio's position is recorded instead. */
    fun hasGps(): Boolean
    /** Start the app's ONE position feed (Android: TabletPosition); each fix -> [onFix](lat, lon, alt, accuracy m; null = not reported).
     *  false = it did not start (permission). */
    fun startFeed(onFix: (Double, Double, Double, Float?) -> Unit): Boolean
    fun stopFeed()
    /** Keep the recording alive with the screen off, for [state] (Android: the foreground service, its notification, the wake lock). */
    fun keepAlive(state: ConvoyRecorder.State)
}

object ConvoyRecorder {
    private val log = gtLogger("ConvoyGpsService")   // the same tag, so the logs read as before

    /** Set once at startup by each platform. */
    lateinit var host: ConvoyRecorderHost

    /** ConvoyConfig.TRACK_EXPORT_FORMAT, moved: GPX = default (Garmin/Strava/AllTrails), KML = Google Earth/route. */
    var TRACK_EXPORT_FORMAT = "GPX"

    // ── State (ConvoyGpsService) ─────────────────────────────────────────────
    enum class State { IDLE, RECORDING, PAUSED }
    var state: State = State.IDLE
        private set

    var currentTempFile: Path? = null
        private set

    // Callback to ViewModel for location updates (trail rendering on map)
    var onLocationUpdate: ((lat: Double, lon: Double, alt: Double) -> Unit)? = null

    // TRACKRULES-2026-10-19 (Fred 10-19): MY CART routine (TrackRules.kt) -- every point goes through the track rules; the points it WRITES are the
    // GPX and my track (onTrackWritten). One worker, in order: the rules read the trail database, never on the main thread.
    private val myCart = MyCartProcess(updateFrequency = 1)   // the update frequency: 1 = the whole written segment, one update
    var onTrackWritten: ((List<WPoint>) -> Unit)? = null
    private val trackJobs = Channel<() -> Unit>(Channel.UNLIMITED)
    private var trackShut = false
    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            for (job in trackJobs) try { job() } catch (e: Exception) { log.e { "TRACKRULES-2026-10-19 worker: " + e.message } }
        }
    }
    /** On the track worker, in order. After the keep-alive is destroyed nothing is queued (a late radio position is dropped, logged). */
    private fun onTrackThread(block: () -> Unit) {
        if (trackShut || trackJobs.trySend(block).isFailure) log.w { "TRACKRULES-2026-10-19 dropped: the recorder has stopped" }
    }

    var totalDistanceMiles: Double = 0.0
        private set

    private fun haversineMiles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val R = 3958.8
        val dLat = toRadians(lat2 - lat1)
        val dLon = toRadians(lon2 - lon1)
        val a = sin(dLat/2)*sin(dLat/2) + cos(toRadians(lat1))*cos(toRadians(lat2))*sin(dLon/2)*sin(dLon/2)
        return R * 2 * atan2(sqrt(a), sqrt(1-a))
    }
    private fun toRadians(d: Double) = d / 180.0 * kotlin.math.PI
    private fun haversineFeet(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        return haversineMiles(lat1, lon1, lat2, lon2) * 5280.0
    }

    // ── Internal ─────────────────────────────────────────────────────────────
    private var feedOn = false   // ONEFEED-2026-10-19: the recorder listens to the ONE feed (no request of its own)
    private var recLat = 0.0   // ONEFEED-2026-10-19: the last recorded feed position (0 = none) -- the 5 m rule
    private var recLon = 0.0
    var lastLat: Double? = null
        private set
    // ── Sleep detection ──────────────────────────────────────────────────
    private var lastMovementMs: Long = 0L
    private var lastMoveLat: Double = 0.0
    private var lastMoveLon: Double = 0.0
    private var isSleeping: Boolean = false
    var onSleepTriggered: (() -> Unit)? = null
    private val SLEEP_THRESHOLD_MS = 1_500_000L  // 25 minutes -- ZZZ25-2026-10-16 (was 10; Fred 10-15: auto-reconnection now exists)
    private val MOVE_THRESHOLD_FEET = 50.0
    /** RECSLEEP-2026-10-19: REC and RESUME start the sleep clock fresh (it was only set when the service was created). */
    private fun restartSleepClock(why: String) {
        isSleeping = false
        lastMovementMs = host.clock.epochMs()
        lastMoveLat = 0.0
        lastMoveLon = 0.0
        log.i { "RECSLEEP-2026-10-19: sleep clock restarted at " + why }
    }
    var lastLon: Double? = null
        private set

    // ── Public API (ConvoyGpsService) ────────────────────────────────────────

    /**
     * Start a new GPS track recording.
     * Creates temp KML file. GPS updates begin immediately.
     */
    fun startTrack() {
        // TRACKGROUNDS-2026-11-19 (Fred 11-19 10:52 "shouldn't the start recording button set track grounds?"): it ASSERTS,
        // it does not set -- CODE RULE 2, checked at the point of contact. MYCARTSNAP-2026-11-19 made my cart take the rules,
        // so an unset source now means the recorded track is written with every route / trail rule OFF while still looking
        // like a good ride. That must be loud at the moment recording starts, not discovered in the GPX afterwards.
        TrackGrounds.assertSet("ConvoyGpsService.startTrack")
        if (state != State.IDLE) return
        val isGpx = TRACK_EXPORT_FORMAT.uppercase() == "GPX"
        val tempFile = if (isGpx) createTempGpxFile() else createTempKmlFile()
        currentTempFile = tempFile
        if (isGpx) openGpxWriter(tempFile) else openKmlWriter(tempFile)
        trackShut = false
        onTrackThread { myCart.reset() }   // TRACKRULES-2026-10-19: a new recording, a new track
        restartSleepClock("REC")   // RECSLEEP-2026-10-19
        startLocationUpdates()
        state = State.RECORDING
        host.keepAlive(state)   // acquireWakeLock() + updateNotification()
        log.i { "Track recording started: ${tempFile.name}" }
    }

    /**
     * Pause recording. GPS updates stop. File stays open.
     */
    fun pauseTrack() {
        if (state != State.RECORDING) return
        stopLocationUpdates()
        state = State.PAUSED
        host.keepAlive(state)   // releaseWakeLock() + updateNotification()
        log.i { "Track recording paused" }
    }

    /**
     * Resume recording after pause.
     */
    fun resumeTrack() {
        if (state != State.PAUSED) return
        restartSleepClock("RESUME")   // RECSLEEP-2026-10-19
        startLocationUpdates()
        state = State.RECORDING
        host.keepAlive(state)   // acquireWakeLock() + updateNotification()
        log.i { "Track recording resumed" }
    }
    fun wakeSleep() {
        isSleeping = false
        lastMovementMs = host.clock.epochMs()
        lastMoveLat = 0.0
        lastMoveLon = 0.0
        log.i { "WAKE: sleep reset — resuming track on next GPS update" }
    }

    /**
     * Stop recording and finalize KML file.
     * [done] gets the completed temp file (on the track worker) — caller is responsible for renaming.
     * After this call, state returns to IDLE.
     */
    fun stopTrack(done: (Path?) -> Unit) {
        if (state == State.IDLE) { done(null); return }
        stopLocationUpdates()
        val file = currentTempFile
        // TRACKRULES-2026-10-19: after every queued point -- a point held at an intersection is written (its nearest place), then the file closes
        val isGpxStop = TRACK_EXPORT_FORMAT.uppercase() == "GPX"
        onTrackThread { writeTrackPoints(myCart.stop(host.clock.epochMs())); if (isGpxStop) closeGpx() else closeKml(); done(file) }
        currentTempFile = null
        lastLat = null
        lastLon = null
        totalDistanceMiles = 0.0
        state = State.IDLE
        host.keepAlive(state)   // releaseWakeLock() + updateNotification() (stopForeground + stopSelf)
        log.i { "Track recording stopped. File: ${file?.name}" }
    }

    /**
     * Rename the completed temp file to the user-provided name.
     * Called after stopTrack() once user has entered a name.
     */
    fun finalizeTrack(tempFile: Path, trackName: String): Path {
        return try {
            val safeName = trackName.trim().replace(Regex("[^a-zA-Z0-9_\\- ]"), "").replace(" ", "_")
            val ext = "gpx"  // GroupTrack writes GPX only (KML eliminated as a write option)
            val finalName = "${safeName}.$ext"  // clean name; hash-rename happens in ViewModel.finalizeTrack
            val finalFile = tempFile.parent!! / finalName
            val success = try { FileSystem.SYSTEM.atomicMove(tempFile, finalFile); true } catch (e: Exception) { false }
            if (success) {
                log.i { "Track finalized: $finalName" }
                finalFile
            } else {
                log.e { "Failed to rename temp file to $finalName" }
                tempFile // Return temp file if rename fails
            }
        } catch (e: Exception) {
            log.e { "finalizeTrack error: ${e.message}" }
            tempFile
        }
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    // Set to true when device has no GPS — ViewModel will feed radio position instead
    var useRadioGps: Boolean = false
        private set

    /**
     * Called by ViewModel on each tick when useRadioGps is true.
     * Feeds radio node position into the track recorder.
     */
    fun onRadioPosition(lat: Double, lon: Double, alt: Double) {
        if (state == State.RECORDING && useRadioGps) {
            onGpsUpdate(lat, lon, alt)
        }
    }

    private fun startLocationUpdates() {
        // Check if GPS hardware exists on this device
        if (!host.hasGps()) {
            log.w { "No GPS hardware — will use radio position from mesh" }
            useRadioGps = true
            return
        }
        useRadioGps = false
        // ONEFEED-2026-10-19 (Fred 10-19): the app's ONE position feed (TabletPosition: Google fused, 3 s). Recorded: accuracy within 30 m (a
        // worse one is a Wi-Fi/cell guess) and at least 5 m from the last recorded point (a parked cart adds nothing to the GPX).
        val started = host.startFeed { lat, lon, alt, accuracy ->
            if (state != State.RECORDING) return@startFeed
            if (accuracy != null && accuracy > 30f) return@startFeed   // ONEFEED-2026-10-19: worse than 30 m = a Wi-Fi/cell guess, not recorded
            if (recLat != 0.0 && haversineFeet(recLat, recLon, lat, lon) < 16.4) return@startFeed   // under 5 m
            recLat = lat; recLon = lon
            onGpsUpdate(lat, lon, alt)
        }
        feedOn = started
        if (!started) log.e { "ONEFEED-2026-10-19 the position feed did not start (permission?)" }
        log.i { "GPS updates started" }
    }

    private fun stopLocationUpdates() {
        try {
            if (feedOn) host.stopFeed()   // ONEFEED-2026-10-19
        } catch (e: Exception) {
            log.e { "stopLocationUpdates error: ${e.message}" }
        }
        feedOn = false; recLat = 0.0; recLon = 0.0   // ONEFEED-2026-10-19
    }

    private fun onGpsUpdate(lat: Double, lon: Double, alt: Double) {
        // ── Sleep detection: no movement for 25 min → trigger sleep ────   ZZZ25-2026-10-16
        if (isSleeping) return
        val distFeet = if (lastMoveLat != 0.0) haversineFeet(lastMoveLat, lastMoveLon, lat, lon) else 999.0
        if (distFeet > MOVE_THRESHOLD_FEET) {
            lastMovementMs = host.clock.epochMs()
            lastMoveLat = lat
            lastMoveLon = lon
        } else if (host.clock.epochMs() - lastMovementMs > SLEEP_THRESHOLD_MS) {
            isSleeping = true
            pauseTrack()
            log.i { "SLEEP: no movement for 25 min — pausing track" }   // ZZZ25-2026-10-16
            onSleepTriggered?.invoke()
            return
        }
        // Accumulate distance regardless of export format
        val prevLat = lastLat
        val prevLon = lastLon
        lastLat = lat
        lastLon = lon
        if (prevLat != null && prevLon != null) {
            totalDistanceMiles += haversineMiles(prevLat, prevLon, lat, lon)
        }

        // TRACKRULES-2026-10-19: the point goes through the track rules; what they WRITE (a gap filled along the route / trail) goes to the file
        val tMs = host.clock.epochMs()
        onTrackThread { writeTrackPoints(myCart.onPosition(TrackPoint(lat, lon), tMs, alt)) }
        onLocationUpdate?.invoke(lat, lon, alt)
    }

    /** TRACKRULES-2026-10-19: the written points -> the file (each with its own time) -> my track on the screen. On the worker only. */
    private fun writeTrackPoints(written: List<WPoint>) {
        if (written.isEmpty()) return
        val gpx = TRACK_EXPORT_FORMAT.uppercase() == "GPX"
        for (w in written) if (gpx) writeGpxPoint(w.lat, w.lon, w.alt, w.tMs) else writeKmlPoint(w.lat, w.lon, w.alt)
        onTrackWritten?.invoke(written)
    }

    // ── KML ───────────────────────────────────────────────────────────────────
    private var kmlWriter: BufferedSink? = null

    private fun createTempKmlFile(): Path {
        // MYTRACKS-2026-09-12: ⚠ recording writes here.
        val dir = host.tracksDir()
        val t = host.clock.localNow()   // SimpleDateFormat("yyyyMMdd_HHmmss") of now, the device's zone
        val stamp = p(t.year, 4) + p(t.month, 2) + p(t.day, 2) + "_" + p(t.hour, 2) + p(t.minute, 2) + p(t.second, 2)
        return dir / "convoy_track_temp_$stamp.kml"
    }

    private fun openKmlWriter(file: Path) {
        try {
            val writer = FileSystem.SYSTEM.sink(file).buffer()
            kmlWriter = writer
            writer.writeUtf8("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            writer.writeUtf8("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n")
            writer.writeUtf8("<Document>\n")
            writer.writeUtf8("<name>Convoy Track</name>\n")
            writer.writeUtf8("<Placemark><name>Track</name><LineString><coordinates>\n")
            writer.flush()
        } catch (e: Exception) {
            log.e { "Failed to open KML writer: ${e.message}" }
        }
    }

    private fun writeKmlPoint(lat: Double, lon: Double, alt: Double) {
        try {
            kmlWriter?.writeUtf8("$lon,$lat,$alt\n")
            kmlWriter?.flush()
        } catch (e: Exception) {
            log.e { "KML write error: ${e.message}" }
        }
    }

    private fun closeKml() {
        try {
            kmlWriter?.writeUtf8("</coordinates></LineString></Placemark>\n")
            kmlWriter?.writeUtf8("</Document>\n</kml>\n")
            kmlWriter?.flush()
            kmlWriter?.close()
        } catch (e: Exception) {
            log.e { "KML close error: ${e.message}" }
        }
        kmlWriter = null
    }

    // ── GPX ───────────────────────────────────────────────────────────────────
    private var gpxWriter: BufferedSink? = null

    private fun createTempGpxFile(): Path {
        // MYTRACKS-2026-09-12: ⚠ recording writes here.
        val dir = host.tracksDir()
        val t = host.clock.localNow()   // SimpleDateFormat("yyyyMMdd_HHmmss") of now, the device's zone
        val stamp = p(t.year, 4) + p(t.month, 2) + p(t.day, 2) + "_" + p(t.hour, 2) + p(t.minute, 2) + p(t.second, 2)
        return dir / "convoy_track_temp_$stamp.gpx"
    }
    private fun p(v: Int, n: Int) = v.toString().padStart(n, '0')

    private fun openGpxWriter(file: Path) {
        try {
            val writer = FileSystem.SYSTEM.sink(file).buffer()
            gpxWriter = writer
            writer.writeUtf8("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            writer.writeUtf8("<gpx version=\"1.1\" creator=\"GroupTrack\"\n")
            writer.writeUtf8("  xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
            writer.writeUtf8("<trk><name>Convoy Track</name><trkseg>\n")
            writer.flush()
        } catch (e: Exception) {
            log.e { "Failed to open GPX writer: ${e.message}" }
        }
    }

    private fun writeGpxPoint(lat: Double, lon: Double, alt: Double, tMs: Long) {   // TRACKRULES-2026-10-19: the point's own time (a road point's is interpolated)
        try {
            // SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'") in the device's default zone -- the local wall time labelled Z (as before)
            val ts = GtTime.formatUtcSeconds(tMs + localOffsetMs())
            gpxWriter?.writeUtf8("<trkpt lat=\"$lat\" lon=\"$lon\"><ele>$alt</ele><time>$ts</time></trkpt>\n")
            gpxWriter?.flush()
        } catch (e: Exception) {
            log.e { "GPX write error: ${e.message}" }
        }
    }
    /** The device zone's offset now, to the minute: local wall time read as UTC, minus the true time. */
    private fun localOffsetMs(): Long {
        val now = host.clock.epochMs(); val t = host.clock.localNow()
        val localAsUtc = (GtTime.gregorianEpochDay(t.year.toLong(), t.month, t.day) * 86400L + t.hour * 3600L + t.minute * 60L + t.second) * 1000L
        return ((localAsUtc - now) / 60_000.0).roundToLong() * 60_000L
    }

    private fun closeGpx() {
        try {
            gpxWriter?.writeUtf8("</trkseg></trk>\n</gpx>\n")
            gpxWriter?.flush()
            gpxWriter?.close()
        } catch (e: Exception) {
            log.e { "GPX close error: ${e.message}" }
        }
        gpxWriter = null
    }

    /** ConvoyGpsService.onDestroy: the file closes in order, after any queued point; nothing is queued after (the executor's shutdown). */
    fun onKeepAliveDestroyed() {
        stopLocationUpdates()
        val isGpxEnd = TRACK_EXPORT_FORMAT.uppercase() == "GPX"
        onTrackThread { if (isGpxEnd) closeGpx() else closeKml() }   // TRACKRULES-2026-10-19: in order, after any queued point
        trackShut = true
        // the service's state lived in the service: a new service started IDLE with nothing recorded
        state = State.IDLE; currentTempFile = null; lastLat = null; lastLon = null; totalDistanceMiles = 0.0
        useRadioGps = false; isSleeping = false
    }
}
