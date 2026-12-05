package com.grouptrack.shared.platform

import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.imports.GtIds
import com.grouptrack.shared.queue.GtDownloadQueue
import com.grouptrack.shared.queue.GtDownloadQueueHost
import com.grouptrack.shared.queue.GtQueueEntry
import okio.FileSystem
import okio.Path

/**
 * DLQIOS-2026-12-05 (2.8b RESTART step 4, patch 3b): the iPad's download queue IS the shared engine -- GtDownloadQueue
 * (commonMain), the one Android runs (DLQSHARE-2026-12-05, 351e70d27). This object is only its iPad HOST, as Android's
 * DownloadQueueManager is its Android host. The iPad's own queue (IosDownloadQueue) is gone: Fred 12-05 RESTART -- the iOS
 * code is dead; Android's engine is the engine.
 *   launch     -> IosQueueRunner.start (Android: WorkManager.enqueue, the worker chosen by downloadType). A download
 *                 waits for the network as WorkManager's CONNECTED constraint makes it wait; a delete does not.
 *   cancelWork -> IosQueueRunner.stop; the work-request id IS the entry id (Android: WorkManager's request UUID)
 *   onInit     -> nothing: Android creates its progress-notification channel; the iPad shows progress in the queue panel
 *   certSkip   -> false: Android's GtCertGuard is the app's TEST-ONLY cert mode; the iPad app has none
 *   the file   -> <files>/download_queue/download_queue.json (IosImportPaths.filesDir), where the iPad queue always kept it
 */
object IosDownloads {
    val core = GtDownloadQueue()
    private val runner = IosQueueRunner()

    /** Android's DownloadQueueManager.init(context): load, flip interrupted jobs back to QUEUED, schedule if anything
     *  changed. Safe to call repeatedly -- the engine returns once it is initialized. */
    fun init(): GtDownloadQueue {
        runner.queue = core
        core.init(Host)
        return core
    }

    private object Host : GtDownloadQueueHost {
        override val ids: GtIds = IosIds
        override val clock: GtClock = IosClock
        override val fs: FileSystem = FileSystem.SYSTEM
        override fun filesDir(): Path = IosImportPaths().filesDir()
        override fun onInit() { }
        override fun certSkip(job: String): Boolean = false
        override fun launch(entry: GtQueueEntry): String { runner.start(entry); return entry.id }
        override fun cancelWork(workRequestId: String) { runner.stop(workRequestId) }
    }
}
