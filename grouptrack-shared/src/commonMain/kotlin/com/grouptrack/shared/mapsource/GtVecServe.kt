package com.grouptrack.shared.mapsource

import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.log.gtLogger
import kotlin.concurrent.Volatile
import okio.Buffer
import okio.GzipSource
import okio.buffer

/**
 * TILESERVE-2026-12-05 (Fred 12-05 07:33, RESTART1205 step 1): the vector page's TILE ANSWERS -- ONE copy, both platforms.
 *
 * MOVED VERBATIM from Android (app/.../grouptrack/VectorMapTest.kt): VecMapServer.serve's /t/ and /d/ branches
 * (VECMAP-2026-10-30, VECNODATA-2026-10-31, VEC3D-2026-10-30, ONLINEFILL-2026-11-03) and the VecOnline object
 * (VECONLINE-2026-10-31, VECONLINE2-2026-10-31, VECONE-2026-11-01). Android's VecMapServer and the iPad's GtVecServer
 * are ADAPTERS: they parse the request, call this, and write their platform's response object.
 *
 * Fred 07:33: the online GET is its own primitive with VecOnline's timeouts (host.quickGet -- connect 5 s, read 8 s,
 * total 6 s on Android); the two-fetch limit is SHARED code here (only the wait itself, host.sleepMs, is the platform's).
 */
class GtVecFetch(val code: Int, val bytes: ByteArray?, val failure: String?)

/** One /t/ answer: what the page is handed (an empty tile is empty bytes, never null) and X-GT-Held. */
class GtVecTile(val bytes: ByteArray, val held: Boolean)

/** The primitives -- each platform's, nothing else. */
interface GtVecServeHost {
    /** The stored tile, or null when not held. Android: MBTilesStore.readTile -> shared GtMBTiles.readTile. */
    fun readTile(slot: String, z: Int, x: Int, y: Int): ByteArray?
    /** Fred 08:04 (10-31): OFFLINE MODE, the STATUS toggle -- stored maps only, even with internet. */
    fun localOnly(): Boolean
    /** Validated internet now. Android: ConnectivityManager INTERNET + VALIDATED. */
    fun hasInternet(): Boolean
    /** VecOnline's short GET. failure != null = the transport failed (2.7e's catch branch). */
    fun quickGet(url: String): GtVecFetch
    /** The TileJSON / elevation URL source (GtMapSpec owns the cache). */
    fun mapSpec(): GtMapSpecEnv
    fun nowMs(): Long
    /** The limiter's wait, between tries for a free slot. */
    fun sleepMs(ms: Long)
}

class GtVecServe(private val h: GtVecServeHost) {
    private val log = gtLogger("VecOnline")
    private val mapLog = gtLogger("VecMap")
    @Volatile private var downUntil = 0L
    @Volatile private var served = 0
    /** ONLINEFILL-2026-11-03: why the last tile was not fetched / not found -- for the log. */
    @Volatile var lastWhy = ""
        private set
    private val slots = GtLock()
    private var inFlight = 0

    // ---- VecMapServer.serve /t/ ------------------------------------------------------------------------------------

    /** Stored first, then the internet (VECONLINE-2026-10-31); X-GT-Held tells the page whether this tile is held
     *  (VECNODATA-2026-10-31: the zoom-back and its note). */
    fun tile(z: Int, x: Int, y: Int): GtVecTile {
        val raw = h.readTile(GtMapSpec.VEC_SLOT, z, x, y)
        // VECMAPDIAG-2026-10-30: what the map is actually given
        mapLog.i { ("VECMAPDIAG tile z$z/$x/$y " + (if (raw == null) "NOT HELD" else
            "held ${raw.size} B head=" + hex8(raw))) }
        val bytes = raw ?: vector(z, x, y)   // VECONLINE-2026-10-31: stored first, then the internet
        if (raw == null) mapLog.i { "VECMAPDIAG tile z$z/$x/$y online " + (bytes?.let { "${it.size} B" } ?: "NONE ($lastWhy)") }   // ONLINEFILL-2026-11-03
        return GtVecTile(bytes?.let { gunzipIfNeeded(it) } ?: ByteArray(0), bytes != null)
    }

    // ---- VecMapServer.serve /d/ ------------------------------------------------------------------------------------

    /** VEC3D-2026-10-30: elevation for 3D / hillshade from the DEM store, as received; null = not stored -> 404 (flat there). */
    fun dem(z: Int, x: Int, y: Int): ByteArray? {
        val b = h.readTile(GtMapSpec.DEM_SLOT, z, x, y)
        val d = b ?: elevation(z, x, y)   // VECONLINE-2026-10-31
        mapLog.i { "VECMAPDIAG dem z$z/$x/$y " + (if (b != null) "held ${b.size} B" else if (d != null) "online ${d.size} B" else "NOT HELD") }   // VECWATCH-2026-10-31
        return d
    }

    // ---- VecOnline -------------------------------------------------------------------------------------------------
    // VECONLINE-2026-10-31 (Fred 08:03): a tile NOT STORED comes from the internet when online (OpenFreeMap for the map,
    // AWS Terrain Tiles for elevation). Shown, never stored. Offline = nothing tried (connection checked first; 30 s
    // back-off after a failure). Called on a request thread (blocking is fine there).

    private fun online(): Boolean {
        if (h.localOnly() || h.nowMs() < downUntil) return false
        return h.hasInternet()
    }

    /** VECONLINE2-2026-10-31: at most two internet fetches at once -- stored tiles always get a thread.
     *  VECONE-2026-11-01: wait up to 4 s for a slot (was 1 s -- tiles drawn empty while downloads ran). */
    private fun acquire(): Boolean {
        val deadline = h.nowMs() + 4_000
        while (true) {
            if (slots.withLock { if (inFlight < 2) { inFlight++; true } else false }) return true
            if (h.nowMs() >= deadline) return false
            h.sleepMs(25)
        }
    }

    private fun get(url: String, kind: String): ByteArray? {
        if (!acquire()) {
            log.w { "VECONLINE $kind busy 4 s -- two fetches already running, drawn empty: $url" }; return null
        }
        try { return getNow(url, kind) } finally { slots.withLock { inFlight-- } }
    }

    private fun getNow(url: String, kind: String): ByteArray? {
        val r = h.quickGet(url)
        if (r.failure != null) {
            downUntil = h.nowMs() + 30_000
            log.w { "VECONLINE $kind fetch failed (${r.failure}) -- stored tiles only for 30 s" }
            return null
        }
        if (r.code in 200..299) {
            val n = ++served
            if (n == 1 || n % 200 == 0) log.i { "VECONLINE $kind tile from the internet ($n so far): $url" }
            return r.bytes
        }
        if (r.code >= 500) downUntil = h.nowMs() + 30_000
        return null   // 404 = no tile there (open sea, outside the source) -- drawn empty / flat
    }

    private fun fill(t: String, z: Int, x: Int, y: Int) = t.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")

    fun vector(z: Int, x: Int, y: Int): ByteArray? {
        if (z > GtMapSpec.VEC_Z_MAX) { lastWhy = "above z${GtMapSpec.VEC_Z_MAX}"; return null }
        if (!online()) {   // ONLINEFILL-2026-11-03: say which
            lastWhy = when { h.localOnly() -> "not tried: OFFLINE MODE"; h.nowMs() < downUntil -> "not tried: 30 s back-off after a failure"
                else -> "not tried: no validated internet" }
            return null
        }
        lastWhy = "tried: the server had none, busy, or failed (see VECONLINE)"
        val t = GtMapSpec.vectorTileTemplate(h.mapSpec()) ?: run { downUntil = h.nowMs() + 30_000; return null }
        return get(fill(t, z, x, y), "map")
    }

    fun elevation(z: Int, x: Int, y: Int): ByteArray? {
        if (z > GtMapSpec.DEM_Z_MAX || !online()) return null
        val t = GtMapSpec.elevationUrlTemplate(h.mapSpec()) ?: return null
        return get(fill(t, z, x, y), "elevation")
    }

    // ---- VecMapServer helpers --------------------------------------------------------------------------------------

    /** OpenFreeMap may hand over gzip bytes; the page needs them plain. */
    private fun gunzipIfNeeded(b: ByteArray): ByteArray {
        if (!(b.size > 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte())) return b
        val s = GzipSource(Buffer().write(b)).buffer()
        try { return s.readByteArray() } finally { s.close() }
    }

    private fun hex8(b: ByteArray): String =
        b.take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
