package com.grouptrack.shared.platform

import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.mapsource.GtMapSpec
import com.grouptrack.shared.mbtiles.GtMBTiles
import com.grouptrack.shared.queue.GtDownloadType
import com.grouptrack.shared.queue.GtQueueEntry
import com.grouptrack.shared.queue.GtTileDownloader
import com.grouptrack.shared.queue.GtTileJobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay   // DLQIOS-2026-12-05

/**
 * IOSQRUN-2026-11-25: the iPad's WORKER for the download queue -- what WorkManager + ConvoyDownloadWorker /
 * ConvoyDeleteWorker are on Android. The JOBS are the SHARED GtTileJobs (download, delete) over the SHARED
 * GtTileDownloader, the same Android's workers now run. This class is only the iPad's host for them:
 *   HTTP          IosHttpBytes (NSURLSession)          io      Dispatchers.Default (IO is internal on native)
 *   store         GtMBTiles(IosTileEnv) -- <GroupTrack>/maps/tiles/<slot>.mbtiles, the store the map reads
 *   sources       GtMapSpec VEC / DEM over IosMapSpecEnv -- the iPad has the one vector map, so those are its slots
 *   stores        the slot alone -- VEC and DEM are single-layer, which is what 2.7e's rule gives for them
 * 2.7e launchWorker's dispatch: DELETE_AREA_TILES -> delete; AREA / MAP_SOURCE_REFRESH (and vector corridors,
 * queued as area squares) -> download.
 * ASYNC, so the queue's throttle is real: start() (DLQIOS-2026-12-05: the shared engine's host.launch) starts the job in the background; the
 * entry stays DOWNLOADING and holds its slot until the job reports, on the main thread, through the queue's own
 * updateProgress / markComplete / markFailed -- the calls 2.7e's workers make. stop() is the queue's cancelWork:
 * 2.7e's WorkManager.cancelWorkById. A job that throws marks nothing, as a 2.7e worker that throws marks nothing.
 */
class IosQueueRunner {
    private val log = gtLogger("DownloadQueue")

    /** DLQIOS-2026-12-05: set once by IosDownloads.init -- the shared engine this runner reports to. */
    lateinit var queue: com.grouptrack.shared.queue.GtDownloadQueue

    /** 2.7e ConvoyConfig.DOWNLOAD_ZOOM: 18 and never assigned (measured 11-17, IosQueuePlatform's note). */
    var downloadZoom: Int = 18

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = HashMap<String, Job>()   // touched on the main thread only
    private val store = GtMBTiles(IosTileEnv(IosImportPaths()))
    // IOSSTORELOCK-2026-11-25: the iPad's store connections (BundledSQLiteDriver) are ONE THREAD AT A TIME; Android's
    // (AndroidSQLiteDriver) are safe across threads. The jobs run on background threads and share a connection per
    // store, so every store call they make is taken under this lock. Fetching is untouched; only the database waits.
    private val storeLock = platform.Foundation.NSRecursiveLock()
    private fun <T> locked(block: () -> T): T { storeLock.lock(); try { return block() } finally { storeLock.unlock() } }

    private val jobs = GtTileJobs(
        downloader = GtTileDownloader(
            http = IosHttpBytes,
            io = Dispatchers.Default,
            hasTile = { t, z, x, y -> locked { store.hasTile(t, z, x, y) } },
            // every live iPad slot (VEC, DEM) is "overlay": stored as received, as 2.7e TileCodec passes overlays through
            insertTile = { t, z, x, y, b, _ -> locked { store.insertTile(t, z, x, y, b) } },
            downloadZoom = { downloadZoom },
        ),
        downloadZoom = { downloadZoom },
        sourcesFor = { slot ->
            when (slot) {
                GtMapSpec.VEC_SLOT -> GtMapSpec.vectorDownloadSources(IosMapSpecEnv)
                GtMapSpec.DEM_SLOT -> GtMapSpec.elevationDownloadSources(IosMapSpecEnv)
                else -> emptyList()
            }
        },
        storesFor = { slot -> listOf(slot) },
        storeExists = { t -> locked { store.storeExists(t) } },
        deleteTileRange = { t, z, x0, x1, y0, y1 -> locked { store.deleteTileRange(t, z, x0, x1, y0, y1) } },
        reclaimableBytes = { t -> locked { store.reclaimableBytes(t) } },
    )

    private fun onMain(block: () -> Unit) {
        scope.launch(Dispatchers.Main) { block() }
    }

    /** DLQIOS-2026-12-05: the shared engine's host.launch -- 2.7e's WorkManager.enqueue(workRequest). Starts the job in
     *  the background; it reports through the engine's updateProgress / markComplete / markFailed, on the main thread. */
    fun start(e: GtQueueEntry) {
        running[e.id] = scope.launch {
            try {
                if (e.downloadType == GtDownloadType.DELETE_AREA_TILES) {
                    jobs.delete(
                        e,
                        onProgress = { removed, _ -> onMain { queue.updateProgress(e.id, removed, 0) } },
                        onComplete = { removed -> onMain { queue.markComplete(e.id, removed, 0) } },
                        onFailed = { msg -> onMain { queue.markFailed(e.id, msg) } },
                    )
                } else {
                    // 2.7e launchWorker: a download is NetworkType.CONNECTED -- WorkManager starts it only when the device
                    // is online and holds it until then (a delete is NOT_REQUIRED, above). The iPad has no WorkManager;
                    // this is that wait. stop() cancels it like any running job.
                    while (!IosReachability.online()) delay(NET_WAIT_MS)
                    jobs.download(
                        e,
                        onProgress = { d, _, f -> onMain { queue.updateProgress(e.id, d, f) } },
                        onComplete = { d, f -> onMain { queue.markComplete(e.id, d, f) } },
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (x: Exception) {
                log.e { "IOSQRUN-2026-11-25: job threw for " + e.id + ": " + x.message }
            } finally {
                onMain { running.remove(e.id) }
            }
        }
    }

    private companion object { const val NET_WAIT_MS = 5_000L }

    /** The queue's cancelWork -- 2.7e's WorkManager.cancelWorkById. */
    fun stop(entryId: String) {
        running.remove(entryId)?.cancel()
    }
}
