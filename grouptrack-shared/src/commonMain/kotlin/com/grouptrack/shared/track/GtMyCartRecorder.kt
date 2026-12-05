package com.grouptrack.shared.track

import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.buffer
import kotlin.concurrent.Volatile
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * MYCARTREC2-2026-12-05 v3 (Fred 12-05 17:17-18:00, MYCARTREC patch 2 of 4): MY CART'S RECORD ROUTINE -- its own routine, shared by both
 * platforms, separate from the lead cart's (LeadCartProcess / TrackWriter). Fred 14:09: "my cart is always going to have GPS. It should
 * always be fixed to known tracks. It should never need or use an estimate." 17:33 "device requested by the app"; 17:59 option 3: 3 s, with the trail's shape between fixes.
 *
 *   device GPS (the platform's feed: Android fused, requested every 3 s; iPad Core Location)
 *     -> [onFix]   recording only; accuracy worse than 30 m dropped                         (JIGGLE -- ConvoyGpsService ONEFEED-2026-10-19)
 *   THE SWITCH (Fred 18:00 "write it both ways with a switch"): [GtMyCartJoin.mode] --
 *     TRAIL_SHAPE_3S (default, Fred 17:59 option 3): one fix per 3 s; two points on the same trail joined along the trail's shape
 *     STRAIGHT_2S    (option 1):                     one fix per 2 s; every join straight
 *   The platform feed asks for the mode's rate ([GtMyCartJoin.feedIntervalMs]: Android TabletPosition reads it in patch 3).
 *     -> worker    one fix per the mode's interval
 *                  SNAP: placed on the nearest TRAIL within 30 m, staying on the trail it was on at a fork; none in reach = as GPS put it
 *                                                                                           (Fred 17:35 trails only, 17:36 30 m)
 *                  BOUNCE: dropped when within 5 m of the last RECORDED point               (ConvoyGpsService ONEFEED, measured after the snap: Fred 17:38 B)
 *                  sleep after 25 min within 50 ft; the distance total                      (ConvoyGpsService ZZZ25 / RECSLEEP, as is)
 *                  TRAIL SHAPE (TRAIL_SHAPE_3S only -- Fred 17:59 option 3): two consecutive recorded points snapped to the SAME trail are joined ALONG that
 *                  trail's own vertices, not a straight chord -- both ends are real fixes; only the trail's shape is drawn between them.
 *                  Believed only when the way along the trail is at most 2 x the straight distance + 10 m (else straight): a loop
 *                  trail's start and end lie together, and the way round must never be drawn (the 12-05 double loop).
 *     -> the GPX, written and flushed POINT BY POINT, the fix's own time in true UTC       (ConvoyGpsService's GPX writer; the time was the
 *                                                                                            processing time, written as local time labelled Z)
 *     -> [GtMyCartHost.onRecorded] the same points: my track on the screen
 * NO gap test, NO fill, NO estimate -- the lead's TrackWriter is not used (MYCARTSNAP-2026-11-19 gave my cart its fill: the 12-05 double loop).
 * A tablet WITHOUT GPS records its radio's fixes ([onRadioPosition]) as ConvoyGpsService did (useRadioGps): no accuracy, 3 s or 5 m rule
 * on them (none applied before) -- they are snapped like every point.
 * Moved from ConvoyGpsService as is: the states, start / pause / resume / stop / wakeSleep, the sleep clock, the distance, the GPX text,
 * finalize's rename ([finalizeFile], with ConvoyViewModel.finalizeTrack's <trk><name> line). The work runs on ONE worker, in order, off the
 * caller's thread (ConvoyGpsService's trackExec): the snap reads the trail database.
 * NOT YET USED (MYCARTREC patches 3 and 4 switch Android and the iPad over). Patch 2b: the lead-trail trim fed from [onRecorded].
 */
/** MYCARTREC2 v3 (Fred 18:00): THE SWITCH between the two ways of joining my cart's points -- one place, both platforms. */
enum class GtMyCartJoining { TRAIL_SHAPE_3S, STRAIGHT_2S }
object GtMyCartJoin {
    /** TRAIL_SHAPE_3S = Fred 17:59 option 3 (the default); STRAIGHT_2S = option 1. A var so a later setting can drive it; read per fix. */
    @Volatile var mode: GtMyCartJoining = GtMyCartJoining.TRAIL_SHAPE_3S
    /** The rate the platform's GPS feed is asked for (Android TabletPosition, patch 3). */
    fun feedIntervalMs(): Long = if (mode == GtMyCartJoining.STRAIGHT_2S) 2_000L else 3_000L
    /** One fix per interval: a fix this soon after the last kept one is dropped (a little under the feed rate, so an early fix is kept). */
    fun minIntervalMs(): Long = if (mode == GtMyCartJoining.STRAIGHT_2S) 1_500L else 2_500L
    fun trailShape(): Boolean = mode == GtMyCartJoining.TRAIL_SHAPE_3S
}

interface GtMyCartHost {
    /** The device clock: now (ms), and local time for the temp file's name. */
    val clock: GtClock
    /** my_tracks, created (Android: ConvoyTrackOps.tracksDir(); iPad: IosImportPaths().tracksDir()). */
    fun tracksDir(): Path
    /** Does this tablet have GPS hardware? false = its radio's fixes are recorded ([GtMyCartRecorder.onRadioPosition]). */
    fun hasGps(): Boolean
    /** The recorder's state changed: the platform starts / stops its GPS feed and its keep-alive (Android: TabletPosition, wake lock,
     *  notification). IDLE comes first at stop -- the feed stops, then the queued fixes are written. */
    fun onState(state: GtMyCartRecorder.State)
    /** Points just RECORDED (in the GPX): my track on the screen (GtRide.onTrackWritten). Called on the recorder's worker. */
    fun onRecorded(points: List<WPoint>)
    /** 25 minutes within 50 ft: the recorder paused itself (Android: RecordingState.SLEEPING, the radio rests). Called on the worker. */
    fun onSleep()
}

class GtMyCartRecorder(private val h: GtMyCartHost) {
    enum class State { IDLE, RECORDING, PAUSED }
    companion object {
        const val MAX_ACCURACY_M = 30f            // ONEFEED-2026-10-19: worse = a Wi-Fi/cell guess, not recorded
        const val SHAPE_FACTOR = 2.0              // TRAIL SHAPE believed when along <= 2 x straight + SHAPE_SLACK_M (never round a loop)
        const val SHAPE_SLACK_M = 10.0
        const val SNAP_M = 30.0                   // Fred 17:36: snapped within 30 m
        const val BOUNCE_FEET = 16.4              // ONEFEED-2026-10-19: under 5 m from the last recorded point
        const val SLEEP_THRESHOLD_MS = 1_500_000L // ZZZ25-2026-10-16: 25 minutes
        const val MOVE_THRESHOLD_FEET = 50.0
        private const val SNAP_BOX_DEG = 0.0004   // the trail lookup box: +/- ~44 m north-south (x 1.4 east-west) around the fix
    }
    private val log = gtLogger("MYCARTREC")
    private val lock = GtLock()
    private val fs = FileSystem.SYSTEM

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var totalDistanceMiles: Double = 0.0
        private set
    /** The recording's file while it is being written; null when IDLE. */
    @Volatile var currentTempFile: Path? = null
        private set
    /** The last recorded point (ConvoyGpsService's lastLat / lastLon -- the board reads them). CODE RULE 1: null = nothing recorded yet. */
    @Volatile var lastLat: Double? = null
        private set
    @Volatile var lastLon: Double? = null
        private set
    private var lastT = 0L      // the last recorded point's time and elevation (TRAIL SHAPE's proportions)
    private var lastAlt = 0.0

    private sealed class Item {
        class Fix(val lat: Double, val lon: Double, val alt: Double, val tMs: Long, val gated: Boolean) : Item()
        class Stop(val done: (Path?) -> Unit) : Item()
    }
    private val queue = Channel<Item>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    init {
        scope.launch { for (it in queue) try { handle(it) } catch (e: Exception) { log.e { "MYCARTREC2-2026-12-05 worker: " + e.message } } }
    }

    // ── the worker's state (worker only) ─────────────────────────────────
    @Volatile private var sink: BufferedSink? = null
    private var lastKeptFixMs = 0L
    private var currentTrailId: String? = null   // CODE RULE 1: null = the last point was not on a trail
    private var lastSnap: Pair<Line, Line.Place>? = null   // TRAIL SHAPE: the last RECORDED point's place on its trail. CODE RULE 1: null = not on a trail
    private var lastMovementMs = 0L
    private var lastMoveLat = 0.0
    private var lastMoveLon = 0.0
    @Volatile private var isSleeping = false

    // ── Public API (ConvoyGpsService's) ──────────────────────────────────
    /** A new recording: a new GPX, the sleep clock fresh. TRACKGROUNDS-2026-11-19: loud when the known lines are not set (the snap would not see trails). */
    fun start() {
        TrackGrounds.assertSet("GtMyCartRecorder.start")
        val f = lock.withLock {
            if (state != State.IDLE) null else {
                val file = h.tracksDir() / ("convoy_track_temp_" + GtTime.local(h.clock.localNow(), "yyyyMMdd_HHmmss") + ".gpx")
                currentTempFile = file
                openFile(file)                 // the file is open before the first fix can be queued
                restartSleepClock("REC")       // RECSLEEP-2026-10-19
                state = State.RECORDING
                file
            }
        } ?: return
        h.onState(State.RECORDING)
        log.i { "Track recording started: " + f.name }
    }
    fun pause() {
        val did = lock.withLock { if (state != State.RECORDING) false else { state = State.PAUSED; true } }
        if (!did) return
        h.onState(State.PAUSED)
        log.i { "Track recording paused" }
    }
    fun resume() {
        val did = lock.withLock {
            if (state != State.PAUSED) false else { restartSleepClock("RESUME"); state = State.RECORDING; true }   // RECSLEEP-2026-10-19
        }
        if (!did) return
        h.onState(State.RECORDING)
        log.i { "Track recording resumed" }
    }
    fun wakeSleep() {
        isSleeping = false
        lastMovementMs = h.clock.epochMs(); lastMoveLat = 0.0; lastMoveLon = 0.0
        log.i { "WAKE: sleep reset — resuming track on next GPS update" }
    }
    /** Stop: the feed stops first ([GtMyCartHost.onState] IDLE), then every queued fix is written, the GPX is closed and [done] gets the
     *  completed file (null when nothing was recording). [done] runs on the recorder's worker. */
    fun stop(done: (Path?) -> Unit) {
        val was = lock.withLock { state }
        if (was == State.IDLE) { done(null); return }
        h.onState(State.IDLE)
        queue.trySend(Item.Stop(done))
    }

    /** The device's GPS fix. Recording only; accuracy worse than 30 m dropped (CODE RULE 1: accuracyM null = the fix carries none -> kept).
     *  A tablet without GPS ignores these: its radio's fixes are recorded instead ([onRadioPosition]). */
    fun onFix(lat: Double, lon: Double, alt: Double, accuracyM: Float?, fixMs: Long) {
        if (state != State.RECORDING || !h.hasGps()) return
        if (accuracyM != null && accuracyM > MAX_ACCURACY_M) return   // ONEFEED-2026-10-19: a Wi-Fi/cell guess, not recorded
        queue.trySend(Item.Fix(lat, lon, alt, fixMs, true))
    }
    /** RADIOTRACK-2026-10-15: my radio's fix, on a tablet WITHOUT GPS (ConvoyGpsService.onRadioPosition / useRadioGps). */
    fun onRadioPosition(lat: Double, lon: Double, alt: Double) {
        if (state != State.RECORDING || h.hasGps()) return
        queue.trySend(Item.Fix(lat, lon, alt, h.clock.epochMs(), false))
    }

    /** ConvoyGpsService.finalizeTrack + ConvoyViewModel.finalizeTrack's name line: the completed file renamed to the rider's name
     *  (characters other than letters, digits, _ - and space removed, spaces to _), and the name written into <trk><name>. Returns the
     *  final file, or [tempFile] when the rename failed (as before). The database add stays with the caller (patches 3 / 4). */
    fun finalizeFile(tempFile: Path, trackName: String): Path = try {
        val safeName = trackName.trim().replace(Regex("[^a-zA-Z0-9_\\- ]"), "").replace(" ", "_")
        val finalFile = (tempFile.parent ?: tempFile) / (safeName + ".gpx")
        fs.atomicMove(tempFile, finalFile)
        val esc = trackName.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val text = fs.read(finalFile) { readUtf8() }.replace("<trk><name>Convoy Track</name>", "<trk><name>$esc</name>")
        fs.write(finalFile) { writeUtf8(text) }
        log.i { "Track finalized: " + finalFile.name }
        finalFile
    } catch (e: Exception) {
        log.e { "finalizeTrack error: " + e.message }
        tempFile
    }

    // ── the worker ───────────────────────────────────────────────────────
    private fun handle(it: Item) {
        when (it) {
            is Item.Fix -> onFixWorker(it)
            is Item.Stop -> {
                closeFile()
                val file = currentTempFile
                lock.withLock {
                    currentTempFile = null; lastLat = null; lastLon = null; totalDistanceMiles = 0.0
                    lastKeptFixMs = 0L; currentTrailId = null; lastSnap = null
                    state = State.IDLE
                }
                log.i { "Track recording stopped. File: " + file?.name }
                it.done(file)
            }
        }
    }

    private fun onFixWorker(f: Item.Fix) {
        if (state != State.RECORDING || isSleeping) return
        if (f.gated) {
            if (lastKeptFixMs != 0L && f.tMs - lastKeptFixMs < GtMyCartJoin.minIntervalMs()) return   // one fix per the mode's interval (THE SWITCH)
            lastKeptFixMs = f.tMs
        }
        val raw = TrackPoint(f.lat, f.lon)
        val snapped = snap(raw)
        val p = snapped?.let { it.first.pointAt(it.second) } ?: raw
        val ll = lastLat; val lo = lastLon
        if (f.gated && ll != null && lo != null && haversineFeet(ll, lo, p.lat, p.lon) < BOUNCE_FEET) return   // ONEFEED-2026-10-19: under 5 m
        // TRAIL SHAPE (TRAIL_SHAPE_3S, Fred 17:59): the same trail as the last recorded point -> its vertices between them, when believable
        val shape = ArrayList<TrackPoint>()
        val prev = lastSnap
        if (GtMyCartJoin.trailShape() && snapped != null && prev != null && prev.first.id == snapped.first.id && ll != null && lo != null) {
            val way = snapped.first.along(prev.second, snapped.second)
            val straight = TrackGeo.metres(TrackPoint(ll, lo), p)
            if (way.size > 2 && TrackGeo.length(way) <= SHAPE_FACTOR * straight + SHAPE_SLACK_M) shape.addAll(way.subList(1, way.size - 1))
        }
        lastSnap = snapped
        record(p, f.alt, f.tMs, if (snapped != null) "SNAP" else "RAW", shape)
    }

    /** SNAP (Fred 17:35-17:38): the nearest TRAIL within 30 m -- the trail the last point was on first (a fork never switches branch while
     *  that trail is still in reach). CODE RULE 1 (return): null = no trail within 30 m (the point stays as GPS put it). */
    private fun snap(p: TrackPoint): Pair<Line, Line.Place>? {
        val d = SNAP_BOX_DEG
        val lines = TrackGrounds.source.trailsNear(p.lat - d, p.lon - d * 1.4, p.lat + d, p.lon + d * 1.4)
        fun nearest(l: Line): Line.Place? = l.places(p).minByOrNull { it.off }?.takeIf { it.off <= SNAP_M }
        val cur = currentTrailId?.let { id -> lines.firstOrNull { it.id == id } }?.let { l -> nearest(l)?.let { Pair(l, it) } }
        val pick = cur ?: lines.mapNotNull { l -> nearest(l)?.let { Pair(l, it) } }.minByOrNull { it.second.off }
        if (pick == null) { currentTrailId = null; return null }
        currentTrailId = pick.first.id
        return pick
    }

    /** ConvoyGpsService.onGpsUpdate, as is (sleep, distance), then the point to the GPX and the screen. [shape] = the trail's own vertices
     *  between the last recorded point and this one (TRAIL SHAPE; empty = a straight join): written first, each with a time and elevation
     *  in proportion along the way (real = false, rule TRAILSHAPE -- the trail's shape, not a fix). */
    private fun record(p: TrackPoint, alt: Double, tMs: Long, rule: String, shape: List<TrackPoint> = emptyList()) {
        // ── Sleep detection: no movement for 25 min → trigger sleep ────   ZZZ25-2026-10-16
        val now = h.clock.epochMs()
        val distFeet = if (lastMoveLat != 0.0) haversineFeet(lastMoveLat, lastMoveLon, p.lat, p.lon) else 999.0
        if (distFeet > MOVE_THRESHOLD_FEET) {
            lastMovementMs = now; lastMoveLat = p.lat; lastMoveLon = p.lon
        } else if (now - lastMovementMs > SLEEP_THRESHOLD_MS) {
            isSleeping = true
            pause()
            log.i { "SLEEP: no movement for 25 min — pausing track" }   // ZZZ25-2026-10-16
            h.onSleep()
            return
        }
        // Accumulate distance (along the written points -- the trail's shape included)
        val out = ArrayList<WPoint>()
        val prevLat = lastLat; val prevLon = lastLon; val prevT = lastT; val prevAlt = lastAlt
        if (shape.isNotEmpty() && prevLat != null && prevLon != null) {
            val all = listOf(TrackPoint(prevLat, prevLon)) + shape + listOf(p)
            val total = TrackGeo.length(all)
            var run = 0.0
            for (k in 1 until all.size - 1) {
                run += TrackGeo.metres(all[k - 1], all[k])
                val f = if (total < 0.05) 1.0 else run / total
                out.add(WPoint(all[k].lat, all[k].lon, prevT + ((tMs - prevT) * f).toLong(), prevAlt + (alt - prevAlt) * f, false, "TRAILSHAPE"))
            }
        }
        out.add(WPoint(p.lat, p.lon, tMs, alt, true, rule))
        var aLat = prevLat; var aLon = prevLon
        for (w in out) {
            if (aLat != null && aLon != null) totalDistanceMiles += haversineMiles(aLat, aLon, w.lat, w.lon)
            aLat = w.lat; aLon = w.lon
            writeGpxPoint(w.lat, w.lon, w.alt, w.tMs)
        }
        lastLat = p.lat; lastLon = p.lon; lastT = tMs; lastAlt = alt
        h.onRecorded(out)
    }

    /** RECSLEEP-2026-10-19: REC and RESUME start the sleep clock fresh. */
    private fun restartSleepClock(why: String) {
        isSleeping = false
        lastMovementMs = h.clock.epochMs(); lastMoveLat = 0.0; lastMoveLon = 0.0
        log.i { "RECSLEEP-2026-10-19: sleep clock restarted at " + why }
    }

    // ── GPX (ConvoyGpsService's text, as is) ─────────────────────────────
    private fun openFile(f: Path) {
        try {
            val s = fs.sink(f).buffer()
            sink = s
            s.writeUtf8("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            s.writeUtf8("<gpx version=\"1.1\" creator=\"GroupTrack\"\n")
            s.writeUtf8("  xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
            s.writeUtf8("<trk><name>Convoy Track</name><trkseg>\n")
            s.flush()
        } catch (e: Exception) {
            log.e { "Failed to open GPX writer: " + e.message }
        }
    }
    /** The point's own time, true UTC (GtTime.formatUtcSeconds = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'"), UTC). */
    private fun writeGpxPoint(lat: Double, lon: Double, alt: Double, tMs: Long) {
        try {
            val ts = GtTime.formatUtcSeconds(tMs)
            sink?.writeUtf8("<trkpt lat=\"$lat\" lon=\"$lon\"><ele>$alt</ele><time>$ts</time></trkpt>\n")
            sink?.flush()
        } catch (e: Exception) {
            log.e { "GPX write error: " + e.message }
        }
    }
    private fun closeFile() {
        try {
            sink?.writeUtf8("</trkseg></trk>\n</gpx>\n")
            sink?.flush()
            sink?.close()
        } catch (e: Exception) {
            log.e { "GPX close error: " + e.message }
        }
        sink = null
    }

    // ConvoyGpsService's distance, as is
    private fun haversineMiles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 3958.8
        val dLat = rad(lat2 - lat1)
        val dLon = rad(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) + cos(rad(lat1)) * cos(rad(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }
    private fun haversineFeet(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double = haversineMiles(lat1, lon1, lat2, lon2) * 5280.0
    private fun rad(d: Double) = d * kotlin.math.PI / 180.0
}
