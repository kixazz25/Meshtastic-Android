package com.grouptrack.shared.platform

import com.geeksville.mesh.grouptrack.GtOffGridHost
import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.mbtiles.GtMBTiles
import com.grouptrack.shared.queue.GtQueueEntry
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue

/**
 * OFFGRIDSHARE-2026-12-05: the iPad's PRIMITIVES for the shared GtOffGrid -- nothing else.
 * The store is the same <GroupTrack>/maps/tiles the downloads write (its own connection, guarded: the view runs off the
 * main thread). The queue is the shared engine's live state (IosDownloads, DLQIOS-2026-12-05).
 */
class IosOffGridHost(private val queue: com.grouptrack.shared.queue.GtDownloadQueue) : GtOffGridHost {
    private val store = GtMBTiles(IosTileEnv(IosImportPaths()))
    private val lock = GtLock()
    /** Android answers GtMapEngine.isVectorCached() = true (VECONE-2026-11-01); the iPad has only the vector map. */
    override fun isVector(): Boolean = true
    override fun xyAtZoom(slot: String, z: Int): List<Pair<Long, Long>> = lock.withLock { store.xyAtZoom(slot, z) }
    override fun pending(): List<GtQueueEntry> = queue.queue.value
    override fun background(work: () -> Unit) {
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { work() }
    }
    override fun onMain(work: () -> Unit) { dispatch_async(dispatch_get_main_queue()) { work() } }
}
