package com.grouptrack.shared.platform

import com.grouptrack.shared.imports.GtHttp
import com.grouptrack.shared.imports.GtHttpBytes        // IOSBYTES-2026-11-25
import com.grouptrack.shared.imports.GtBytesResponse    // IOSBYTES-2026-11-25
import kotlinx.cinterop.addressOf                       // IOSBYTES-2026-11-25
import kotlinx.cinterop.usePinned                       // IOSBYTES-2026-11-25
import platform.posix.memcpy                            // IOSBYTES-2026-11-25
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.mapsource.GtMapSpecEnv
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import okio.Path                                      // FILEHTTP-2026-11-30: dest is an okio Path, as GtIosOsmPlatform:8 and GtIosArtifactSink:23 already do
import com.grouptrack.shared.imports.GtHttpFile        // FILEHTTP-2026-11-30
import com.grouptrack.shared.imports.GtAbort           // FILEHTTP-2026-11-30
import com.grouptrack.shared.imports.GtFileResponse    // FILEHTTP-2026-11-30
import platform.Foundation.NSFileManager               // FILEHTTP-2026-11-30
import platform.Foundation.downloadTaskWithRequest     // FILEHTTP-2026-11-30
import platform.darwin.DISPATCH_TIME_FOREVER           // FILEHTTP-2026-11-30
import platform.darwin.dispatch_time

/**
 * GTIOSHTTP-2026-11-16: the iPad's two HTTP services.
 *
 * TWO IMPLEMENTATIONS, DELIBERATELY NOT MERGED. GtHttp.get and GtMapSpecEnv.httpGet look alike and are
 * not. Measured against their Android originals 2026-11-16, five behaviours differ, and one shared
 * helper would have erased all five:
 *
 *   GtHttp.get (GtHttpAndroid, HttpURLConnection)      GtMapSpecEnv.httpGet (GtMapSpecAndroid, OkHttp)
 *   - connect 15 s FIXED + read = the parameter        - ONE total callTimeout = the parameter
 *   - sends "User-Agent: GroupTrack/2.5"               - sends no User-Agent
 *   - on non-2xx READS AND LOGS the error body         - logs the code only
 *     (truncated at 2000 chars + " ...[truncated]")
 *   - tag "TrailImporter", 2.7e's own texts            - texts "TileJSON HTTP n" / "TileJSON: msg"
 *   - null only on non-2xx or throw                    - CAN RETURN NULL ON A 200 (body?.string())
 *
 * Callers and their budgets (measured): GtHttp.get at 60_000, and 180_000 for Overpass
 * (GtTrailImport:212/:251/:287); GtMapSpecEnv.httpGet at 6_000, once, for TileJSON (GtMapSpec:117).
 *
 * ================================================================================================
 * WHY THIS BLOCKS, AND THE ONE RULE THAT MAKES BLOCKING SAFE
 * ================================================================================================
 * Both interface members are SYNCHRONOUS (fun get(...): String?, not suspend) and NSURLSession is
 * asynchronous, so the actual must block on a dispatch semaphore. Android tolerates a mistake here
 * because HttpURLConnection throws NetworkOnMainThreadException and forces callers off the main
 * thread. iOS HAS NO SUCH GUARD: a 180 s Overpass call on the main thread freezes the app until the
 * watchdog kills it.
 *
 * So the main-thread check below THROWS rather than hanging -- per SVCFIRST-2026-11-16, a service
 * misused must announce itself instead of degrading into something that reads as a bug.
 *
 * Consequence to wire later, recorded now so it is not discovered: GtMapSpec's TileJSON fetch runs
 * from the map, and the spike's WKURLSchemeHandler is a MAIN-THREAD callback -- GtVecMap.ios.kt's
 * withTemplate fetches TileJSON asynchronously with a callback for exactly this reason. On iOS that
 * call must be moved to a background queue before it reaches httpGet.
 *
 * ================================================================================================
 * RE-ENTRANCY IS A REQUIREMENT, NOT AN ACCIDENT (Fred 2026-11-16 14:09)
 * ================================================================================================
 * "just know the download queue is submitting 4 http tasks at the same time."
 *
 * So fetch() holds NO shared mutable state: every call builds its own NSURLSession, its own request,
 * its own result holder and its own semaphore, and the session is invalidated when the call returns.
 * Four concurrent calls cannot see each other.
 *
 * A single shared NSURLSession was the obvious economy and is REJECTED: one session serialises its
 * own connection pool at HTTPMaximumConnectionsPerHost, which would throttle the queue behind the
 * very object meant to serve it.
 *
 * WIRING CONSTRAINT FOR WHOEVER DRIVES THE QUEUE ON iOS: four blocking calls occupy four threads.
 * Dispatch them on a queue (or dispatcher) at least four wide, or the queue starves itself.
 * ================================================================================================
 */

/** One call's outcome. A class, not captured vars: the completion handler mutates an instance. */
private class HttpOut {
    var code: Long = 0L
    var body: String? = null
    var failure: String? = null      // transport-level failure text, null when the server answered
    var timedOut: Boolean = false
    var data: NSData? = null         // IOSBYTES-2026-11-25: the raw body, for the binary GET (IosHttpBytes)
    var retryAfter: String? = null   // IOSBYTES-2026-11-25: the Retry-After header, when the server sent one
}

/**
 * The MECHANISM, shared; every POLICY decision stays with the caller below.
 *
 * @param requestTimeoutMs  NSURLSession timeoutIntervalForRequest -- "wait for more data", the
 *                          closest analogue of HttpURLConnection's readTimeout.
 * @param resourceTimeoutMs NSURLSession timeoutIntervalForResource -- the whole transfer's budget,
 *                          the analogue of OkHttp's callTimeout.
 * @param waitMs            how long we block before abandoning the wait. A backstop only: the
 *                          session's own timeouts should fire first.
 */
// BetaInteropApi: NSString.create(data=, encoding=) is beta interop. Named explicitly rather
// than suppressed -- GtIosEnv.kt:68 carries the same kind of note for setAttributes.
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fetch(
    url: String,
    userAgent: String?,
    requestTimeoutMs: Int,
    resourceTimeoutMs: Int,
    waitMs: Long,
): HttpOut {
    if (NSThread.isMainThread()) {
        throw IllegalStateException(
            "GTIOSHTTP-2026-11-16: synchronous HTTP called on the MAIN THREAD for " + url +
                " -- GtHttp.get and GtMapSpecEnv.httpGet block; call them from a background queue."
        )
    }
    val out = HttpOut()
    val nsurl = NSURL.URLWithString(url)
    if (nsurl == null) { out.failure = "malformed URL"; return out }

    val req = NSMutableURLRequest.requestWithURL(nsurl)
    if (userAgent != null) req.setValue(userAgent, forHTTPHeaderField = "User-Agent")

    val cfg = NSURLSessionConfiguration.defaultSessionConfiguration()
    cfg.timeoutIntervalForRequest = requestTimeoutMs / 1000.0
    cfg.timeoutIntervalForResource = resourceTimeoutMs / 1000.0
    val session = NSURLSession.sessionWithConfiguration(cfg)

    val sem = dispatch_semaphore_create(0)
    session.dataTaskWithRequest(req) { data: NSData?, response: NSURLResponse?, error: NSError? ->
        out.code = (response as? NSHTTPURLResponse)?.statusCode ?: 0L
        if (error != null) out.failure = error.localizedDescription
        if (data != null) out.body = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
        out.data = data   // IOSBYTES-2026-11-25: kept raw as well; the text above is unchanged
        out.retryAfter = (response as? NSHTTPURLResponse)?.valueForHTTPHeaderField("Retry-After")
        dispatch_semaphore_signal(sem)
    }.resume()

    out.timedOut = dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, waitMs * 1_000_000L)) != 0L
    session.finishTasksAndInvalidate()
    return out
}

/**
 * GtHttpAndroid's behaviour, member for member. Tag "TrailImporter" is 2.7e's own, kept deliberately
 * so trail-import logs read the same on both platforms (the Android file records the same reason).
 */
object IosHttp : GtHttp {
    private val log = gtLogger("TrailImporter")

    override fun get(url: String, readTimeoutMs: Int): String? {
        val r = fetch(
            url = url,
            userAgent = "GroupTrack/2.5",
            requestTimeoutMs = readTimeoutMs,
            // Android's connect timeout is a FIXED 15 s on top of the read budget; NSURLSession has no
            // separate connect timeout, so the total gets the same 15 s of headroom.
            resourceTimeoutMs = readTimeoutMs + 15_000,
            waitMs = (readTimeoutMs + 15_000).toLong(),
        )
        if (r.timedOut || r.failure != null) {
            val why = if (r.timedOut) "timed out" else (r.failure ?: "unknown")
            log.e { "HTTP FAILED [NSError] " + why }
            log.e { "HTTP FAILED for URL: " + url }
            return null
        }
        val code = r.code.toInt()
        if (code !in 200..299) {
            // NSURLSession delivers a non-2xx body in `data`, where Java split it onto errorStream.
            val body = r.body ?: "(no error body)"
            val trimmed = if (body.length > 2000) body.substring(0, 2000) + " ...[truncated]" else body
            log.e { "HTTP " + code + " " + NSHTTPURLResponse.localizedStringForStatusCode(r.code) + " -- server said: " + trimmed }
            log.e { "HTTP " + code + " for URL: " + url }
            return null
        }
        val text = r.body ?: ""
        log.i { "HTTP " + code + " OK, " + text.length + " chars" }
        return text
    }
}

/**
 * IOSBYTES-2026-11-25: the iPad's binary GET for map tiles -- 2.7e ConvoyTileDownloader's OkHttp call
 * (connect 10 s, read 15 s) over the SAME fetch mechanism IosHttp uses. Answers only what the server said;
 * retry, backoff and Retry-After are the shared downloader's (2.7e fetchTileBytes), not this.
 * A 2xx with no body is an empty array, as OkHttp's body?.bytes() is.
 */
/**
 * TILESERVE-2026-12-05 (Fred 12-05 07:33, choice 1): the map's QUICK GET for the shared GtVecServe -- Android's VecOnline
 * OkHttp call (connect 5 s, read 8 s, call 6 s total). NSURLSession has no separate connect timeout: the request
 * (stall) timeout carries the 8 s read limit and the resource timeout the 6 s total. No retry -- the shared code backs
 * off 30 s on a failure, as 2.7e. Synchronous: called from the vector server's background requests, never main.
 */
object IosHttpQuick {
    fun get(url: String): com.grouptrack.shared.mapsource.GtVecFetch {
        val r = fetch(
            url = url,
            userAgent = null,
            requestTimeoutMs = 8_000,
            resourceTimeoutMs = 6_000,
            waitMs = 6_000L,
        )
        if (r.timedOut || r.failure != null) {
            return com.grouptrack.shared.mapsource.GtVecFetch(0, null, if (r.timedOut) "timed out" else r.failure)
        }
        val code = r.code.toInt()
        return com.grouptrack.shared.mapsource.GtVecFetch(code, if (code in 200..299) (r.data?.toByteArray() ?: ByteArray(0)) else null, null)
    }
}

object IosHttpBytes : GtHttpBytes {
    override fun getBytes(url: String, userAgent: String): GtBytesResponse {
        val r = fetch(
            url = url,
            userAgent = userAgent,
            requestTimeoutMs = 15_000,
            resourceTimeoutMs = 25_000,
            waitMs = 25_000L,
        )
        if (r.timedOut || r.failure != null) {
            return GtBytesResponse(0, null, null, if (r.timedOut) "timed out" else r.failure)
        }
        val code = r.code.toInt()
        val bytes = if (code in 200..299) (r.data?.toByteArray() ?: ByteArray(0)) else null
        return GtBytesResponse(code, bytes, r.retryAfter?.trim()?.toLongOrNull(), null)
    }
}

/**
 * FILEHTTP-2026-11-30: the iPad's FILE download -- NSURLSession downloadTaskWithRequest, which streams to
 * disk. ⛔ NOT dataTaskWithRequest (what fetch() above uses): that buffers the whole body in memory
 * and a 332 MB state file would reproduce the OOM this service exists to avoid.
 *
 * ⚠ PROGRESS BY POLLING, not by NSURLSessionDownloadDelegate. There is no delegate-based session
 *   anywhere in this module, and polling NSURLSessionTask.progress keeps the dispatch_semaphore
 *   shape every other member here uses. The trade: progress ticks at the poll interval rather than
 *   per chunk, which the caller's "n MB of m MB" display cannot tell apart.
 * ⚠ The main-thread check THROWS, per GTIOSHTTP-2026-11-16 -- this member is synchronous and iOS
 *   has no NetworkOnMainThreadException to catch the mistake for us.
 */
@OptIn(ExperimentalForeignApi::class)
object IosHttpFile : GtHttpFile {
    private val log = gtLogger("TrailImporter")
    private const val POLL_MS = 250L   // DOWNLOAD_PROGRESS_INTERVAL's 250, so both platforms tick alike

    override fun getToFile(
        url: String,
        dest: Path,
        userAgent: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onOpen: (GtAbort) -> Unit,
        isStopped: () -> Boolean,
        onProgress: (got: Long, expected: Long) -> Unit,
    ): GtFileResponse {
        if (NSThread.isMainThread()) {
            throw IllegalStateException(
                "FILEHTTP-2026-11-30: getToFile called on the MAIN THREAD for " + url +
                    " -- it blocks; call it from a background queue."
            )
        }
        val nsurl = NSURL.URLWithString(url)
            ?: return GtFileResponse(0, 0L, null, false, "malformed URL")
        val req = NSMutableURLRequest.requestWithURL(nsurl)
        req.setValue(userAgent, forHTTPHeaderField = "User-Agent")
        val cfg = NSURLSessionConfiguration.defaultSessionConfiguration()
        cfg.timeoutIntervalForRequest = readTimeoutMs / 1000.0   // the STALL limit = Android's readTimeout
        // IOSFILETIMEOUT-2026-12-01: NO whole-transfer cap. It was read + connect (75 s), which cut every large file (the 322 MB
        // GeoPackage) mid-transfer and restarted it from zero. Android has no total limit on a file download, only the
        // 60 s stall limit above, so timeoutIntervalForResource stays at NSURLSession's default (7 days).
        // REDIRECT307-2026-12-03: no AUTOMATIC redirects -- iOS would follow Geofabrik's 307 to http:// and App Transport
        // Security would refuse it. The redirect comes back to the shared rule instead, as on Android.
        val session = NSURLSession.sessionWithConfiguration(cfg, delegate = GtNoAutoRedirect(), delegateQueue = null)

        var code = 0
        var location: String? = null
        var failure: String? = null
        var tmpPath: String? = null
        val sem = dispatch_semaphore_create(0)
        val task = session.downloadTaskWithRequest(req) { loc: NSURL?, response: NSURLResponse?, error: NSError? ->
            val http = response as? NSHTTPURLResponse
            code = (http?.statusCode ?: 0L).toInt()
            location = http?.valueForHTTPHeaderField("Location")
            if (error != null) failure = error.localizedDescription
            // ⚠ The downloaded file is deleted when this handler returns, so it is MOVED here.
            tmpPath = loc?.path
            if (tmpPath != null && code in 200..299) {
                val target = dest.toString() + ".tmp"
                val fm = NSFileManager.defaultManager
                fm.removeItemAtPath(target, null)
                if (!fm.moveItemAtPath(tmpPath!!, toPath = target, error = null))
                    failure = "could not move the downloaded file into place"
            }
            dispatch_semaphore_signal(sem)
        }
        onOpen(GtAbort { task.cancel() })
        task.resume()

        // Poll: report progress, and end the transfer the moment the rider stops it.
        var stopped = false
        while (true) {
            val done = dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, POLL_MS * 1_000_000L)) == 0L
            if (done) break
            if (isStopped()) { stopped = true; task.cancel(); dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER); break }
            // countOfBytesReceived/Expected rather than NSProgress: bound since iOS 7, and
            // it needs no NSNumber unwrap. Expected is NSURLSessionTransferSizeUnknown (-1)
            // when the server sent no Content-Length -- which is the contract already.
            val exp = task.countOfBytesExpectedToReceive
            onProgress(task.countOfBytesReceived, if (exp > 0L) exp else -1L)
        }
        session.finishTasksAndInvalidate()

        if (stopped) {
            NSFileManager.defaultManager.removeItemAtPath(dest.toString() + ".tmp", null)
            log.i { "Download stopped by the rider: " + url }
            return GtFileResponse(code, 0L, null, true, null)
        }
        if (failure != null) {
            log.e { "Download failed: " + url + " -- " + failure }
            return GtFileResponse(code, 0L, null, false, failure)
        }
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)   // REDIRECT307-2026-12-03
            return GtFileResponse(code, 0L, location, false, null)
        if (code !in 200..299) {
            log.e { "Download HTTP " + code + " for " + url }
            return GtFileResponse(code, 0L, null, false, null)
        }
        // the .tmp is in place -- rename it, so dest appears only when COMPLETE
        val fm = NSFileManager.defaultManager
        val tmp = dest.toString() + ".tmp"
        val size = task.countOfBytesReceived
        fm.removeItemAtPath(dest.toString(), null)
        if (!fm.moveItemAtPath(tmp, toPath = dest.toString(), error = null))
            return GtFileResponse(code, 0L, null, false, "could not rename the completed file")
        onProgress(size, size)
        log.i { "Download complete: " + dest.name + " (" + (size / 1_048_576) + " MB)" }
        return GtFileResponse(code, size, null, false, null)
    }
}

/** IOSBYTES-2026-11-25: NSData's bytes as a Kotlin ByteArray (one copy). */
@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val n = length.toInt()
    val out = ByteArray(n)
    if (n > 0) out.usePinned { memcpy(it.addressOf(0), bytes, length) }
    return out
}

/**
 * GtMapSpecAndroid.Env's behaviour, member for member.
 *
 * readAsset goes through iosBundleAsset -- the ONE bundle reader, shared with the JSON asset socket,
 * so there is a single place where "asset not in the bundle" is decided. Android throws here too
 * (assets.open) and GtMapSpec catches, so the throw is the contract, not a defect.
 */
object IosMapSpecEnv : GtMapSpecEnv {
    private val log = gtLogger("GtIosMapSpec")

    override fun readAsset(name: String): String = iosBundleAsset(name)

    override fun httpGet(url: String, timeoutMs: Int): String? {
        val r = fetch(
            url = url,
            userAgent = null,                 // OkHttp sent none; do not add one
            requestTimeoutMs = timeoutMs,
            resourceTimeoutMs = timeoutMs,    // callTimeout is a TOTAL budget
            waitMs = timeoutMs.toLong(),
        )
        if (r.timedOut || r.failure != null) {
            log.e { "TileJSON: " + (if (r.timedOut) "timed out" else (r.failure ?: "unknown")) }
            return null
        }
        val code = r.code.toInt()
        if (code !in 200..299) {
            log.e { "TileJSON HTTP " + code }
            return null
        }
        // Android returns r.body?.string(), which is nullable EVEN ON A 200. Mirrored: no "" default.
        return r.body
    }
}

/** REDIRECT307-2026-12-03: declines every automatic redirect, so getToFile reports a 3xx with its Location (Android's
 *  behaviour) and the shared HomeStateImportController.redirectTarget decides where to go. */
@OptIn(ExperimentalForeignApi::class)
private class GtNoAutoRedirect : platform.darwin.NSObject(), platform.Foundation.NSURLSessionTaskDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        task: platform.Foundation.NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: platform.Foundation.NSURLRequest,
        completionHandler: (platform.Foundation.NSURLRequest?) -> Unit,
    ) { completionHandler(null) }
}
