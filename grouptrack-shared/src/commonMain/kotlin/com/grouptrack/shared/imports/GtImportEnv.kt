package com.grouptrack.shared.imports

import com.grouptrack.shared.text.GtLocalTime
import okio.FileSystem
import okio.Path

/**
 * STEP15A-2026-11-08 (2.8 step 15): everything the shared import code needs from the platform -- INTERFACES ONLY. Android's
 * implementation is app-side (GtImportAndroid.kt); the iPad's comes with the iPad app; the certification gives a fixed one so a NEW run
 * repeats exactly (as GtRides' env did in step 14). The database connections are NOT here: they are passed per call (the Android front
 * door wraps SpatialDbManager's CURRENT handles with GtAppDb.wrap, so the certification's handle swap applies).
 */
interface GtImportEnv {
    val clock: GtClock
    val ids: GtIds
    val files: GtFiles
    val paths: GtImportPaths
    val http: GtHttp
    val trailClass: GtTrailClass
    val platform: GtImportPlatform
}

/** Time. 2.7e: Instant.now().toString(), LocalDateTime.now(), System.currentTimeMillis(). */
interface GtClock {
    /** java.time.Instant.now().toString() -- row timestamps (ingested_at, created_at). The iPad: GtTime.instantTextMs(epochMs()). */
    fun nowInstant(): String
    /** The device's local wall-clock time now (ledger "created", area file names, manifest names, the trail batch date). */
    fun localNow(): GtLocalTime
    /** System.currentTimeMillis(). */
    fun epochMs(): Long
}

/** java.util.UUID.randomUUID().toString(). */
interface GtIds {
    fun newId(): String
}

/**
 * Files through okio, plus what okio cannot do or does differently.
 *  - [setLastModified] / [lastModified]: java.io.File's -- okio has no way to SET a file's time (2.7e keeps a track's earliest <time> as
 *    its file time). lastModified = 0 when the file is missing, as java.io.File.
 *  - [list]: a directory's entries IN THE PLATFORM'S ORDER. okio's FileSystem.list() SORTS; java.io.File.listFiles() does not, and the
 *    track resync's order decides which of two same-geometry files becomes the track and which an alias (INVENTORY T8). Android = the
 *    listFiles order; the iPad = sorted (owner decision 11). Empty for a missing directory (listFiles() == null in 2.7e).
 */
interface GtFiles {
    val fs: FileSystem
    fun setLastModified(path: Path, epochMs: Long): Boolean
    fun lastModified(path: Path): Long
    fun list(dir: Path): List<Path>
}

/** Where GroupTrack keeps things -- resolved on each call (Android's GroupTrackStorage can change root per session). */
interface GtImportPaths {
    /** GroupTrackStorage.root(): Documents/GroupTrack or its internal twin. */
    fun groupTrackRoot(): Path
    /** ConvoyTrackOps.tracksDir(): my_tracks, a SIBLING of the root, created. */
    fun tracksDir(): Path
    /** GroupTrackStorage.dir(name): a named child of the root ("data/trail_areas", "osm", "imports", "config"). Not created. */
    fun dir(name: String): Path
    /** The app's cache directory (convert_staging, import_convert). */
    fun cacheDir(): Path
    /** The app's private files directory (gpx_staging). */
    fun filesDir(): Path
}

/** HTTP. Android = TrailImporter.httpGet's body (timeouts, User-Agent, error body logged, catch Throwable). Downloads come in step 16. */
interface GtHttp {
    /** GET [url]; the body text, or null on any failure (2.7e logs the reason). Connect timeout 15 s, read timeout [readTimeoutMs]. */
    fun get(url: String, readTimeoutMs: Int): String?
}

/**
 * BYTESHTTP-2026-11-25: the BINARY GET map tiles need (PBF, PNG) -- GtHttp returns text only. A SECOND service
 * beside GtHttp, not a member on it (Fred 11-21: "build a second service for that use case rather than retouching
 * all existing service consumers"), so GtHttp's implementers are untouched.
 * BLOCKING: call it from the host's io dispatcher, never the main thread.
 * Android: 2.7e ConvoyTileDownloader's OkHttp call (connect 10 s, read 15 s). iPad: GtIosHttp's NSURLSession fetch.
 * POLICY (retry, backoff, Retry-After) is the CALLER's -- the shared tile downloader, 2.7e's fetchTileBytes.
 */
interface GtHttpBytes {
    fun getBytes(url: String, userAgent: String): GtBytesResponse
}

/**
 * BYTESHTTP-2026-11-25: one answer, as 2.7e's fetchTileBytes reads an OkHttp Response.
 * [code] the HTTP status, 0 when the server never answered. [bytes] the body on a 2xx, else null.
 * [retryAfterSec] the Retry-After header in seconds -- null when absent (2.7e: toLongOrNull() ?: 0).
 * [failure] transport failure text, null when the server answered -- 2.7e's catch branch (retry with backoff).
 */
class GtBytesResponse(val code: Int, val bytes: ByteArray?, val retryAfterSec: Long?, val failure: String?)

/**
 * FILEHTTP-2026-11-30: the THIRD HTTP service -- a file STREAMED to disk, with byte progress and cancel.
 *
 * ⛔ WHY A THIRD ONE. Neither existing service can carry a state import. GtHttp.get returns TEXT.
 * GtHttpBytes.getBytes returns the whole body as a ByteArray, and its own header says what it is
 * for -- "the BINARY GET map tiles need (PBF, PNG)". Tiles are small. The state import pulls
 * 167 MB and 332 MB files (HomeStateImportController:724); a 332 MB ByteArray on a 256 MB heap is
 * the same failure measured on Droid 1 this morning at 116 MB.
 * ⭐ A SECOND SERVICE RATHER THAN A MEMBER (Fred 11-21: "build a second service for that use case
 * rather than retouching all existing service consumers") -- GtImportEnv is NOT widened, so no
 * existing implementer changes. Same shape BYTESHTTP-2026-11-25 used for tiles.
 * BLOCKING: call it from the host's io dispatcher, never the main thread.
 * POLICY IS THE CALLER'S -- retry, backoff, redirect DEPTH and the "n MB of m MB" wording all
 * stay where they are today (HomeStateImportController.downloadFile).
 */
interface GtHttpFile {
    /**
     * GET [url] into [dest], streaming -- never into memory.
     *
     * The implementation writes "<dest>.tmp" and renames on success, so [dest] exists only when
     * the file is COMPLETE. ⛔ That is load-bearing: the callers skip a download when dest.exists()
     * and its kind-check passes (verifyPbf / verifyZip / length), so a partial file left at [dest]
     * would be read as a finished download for ever.
     *
     * @param onOpen     handed the live transfer as soon as it starts, so the caller can kill a read
     *                   blocked on a dead network. ⛔ Polling [isStopped] CANNOT do this -- it is
     *                   only read between reads, which is why STOPNOW-2026-11-02 keeps the open
     *                   connection per row.
     * @param isStopped  polled inside the read loop; true ends the transfer and leaves no file.
     * @param onProgress (bytes written, bytes expected). expected is -1 when the server sent no
     *                   Content-Length. The caller does the formatting.
     * @return what the server said. A 301/302 is REPORTED, never followed: the caller carries the
     *         redirect depth so a loop terminates.
     */
    fun getToFile(
        url: String,
        dest: Path,
        userAgent: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onOpen: (GtAbort) -> Unit,
        isStopped: () -> Boolean,
        onProgress: (got: Long, expected: Long) -> Unit,
    ): GtFileResponse
}

/** FILEHTTP-2026-11-30: a transfer in flight. abort() ends it at once -- Android disconnect(), iPad task.cancel(). */
fun interface GtAbort {
    fun abort()
}

/**
 * FILEHTTP-2026-11-30: one file transfer's outcome, shaped as GtBytesResponse is.
 * [code] the HTTP status, 0 when the server never answered. [bytes] written to disk.
 * [location] the Location header on a 301/302, else null -- the caller follows it, carrying its depth.
 * [stopped] the rider stopped it. [failure] transport failure text, null when the server answered.
 */
class GtFileResponse(
    val code: Int,
    val bytes: Long,
    val location: String?,
    val stopped: Boolean,
    val failure: String?,
)

/** TrailClassifier.useOf(category) (owner decision 9: injected now, ported with step 8 in step 16). */
interface GtTrailClass {
    fun useOf(category: String): String
}

/** The platform's own actions the import calls at 2.7e's points. */
interface GtImportPlatform {
    /** A bundled asset's text (trail_sources.json, trailhead GeoJSON, osm_layers.json). */
    fun readAsset(name: String): String
    /** DownloadQueueManager.enqueueCorridor(context, geomHash, slot, replaceExisting): tiles queued. */
    fun enqueueCorridor(geomHash: String, slot: String, replaceExisting: Boolean): Int
    /** ImportConverter.saveToDownloads: the converted GPX copied to Download; returns the name it got. Throws as 2.7e throws. */
    fun saveToDownloads(file: Path): String
    /** RiderTrailWriter.trailsChanged.value = now: the maps reload their trails. */
    fun onTrailsChanged()
}
