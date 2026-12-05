package com.grouptrack.shared.queue

import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.imports.GtIds
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.settings.GtSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okio.FileSystem
import okio.Path

/**
 * DLQSHARE-2026-12-05 (2.8b RESTART step 4): the download-queue ENGINE -- 2.7e DownloadQueueManager's state, file,
 * scheduler and worker callbacks (convoy/ConvoyDownloadQueue.kt), MOVED here verbatim so Android and the iPad run ONE
 * queue. Not one rule changed. What was Android-only is the host ([GtDownloadQueueHost]); Android's DownloadQueueManager
 * keeps its front doors (enqueue*, submit*, corridor, recipe) and is the Android host.
 *   @Synchronized            -> [lock] (GtLock: reentrant and blocking, as @Synchronized is)
 *   System.currentTimeMillis -> host.clock.epochMs()      UUID.randomUUID -> host.ids (GtQueueJson.fromJson's fallback)
 *   SharedPreferences        -> GtSettings ("convoy_queue" / "max_concurrent", the same file and key)
 *   File + org.json          -> okio + GtQueueJson (certified: the same text as JSONArray.toString(2))
 *   WorkManager              -> host.launch / host.cancelWork      createChannel -> host.onInit     GtCertGuard -> host.certSkip
 * ⛔ IOSDLQ-2026-11-17 ("a shared runtime ... do not reintroduce it") is RETIRED by Fred's 12-05 RESTART rule: the iOS
 * queue is dead code; Android's engine is the engine.
 */
interface GtDownloadQueueHost {
    val ids: GtIds
    val clock: GtClock
    val fs: FileSystem
    /** GtPathsAndroid.files(appCtx) -- the queue file lives in <files>/download_queue/download_queue.json */
    fun filesDir(): Path
    /** 2.7e init: ConvoyDownloadNotification.createChannel(appCtx) */
    fun onInit()
    /** STEP15A-2026-11-08 cert mode (TEST-ONLY): true = no tile job starts */
    fun certSkip(job: String): Boolean
    /** 2.7e launchWorker's worker: build and start the job for [entry]; answers its work-request id. */
    fun launch(entry: GtQueueEntry): String
    /** 2.7e WorkManager.cancelWorkById(UUID.fromString(workRequestId)). May throw; the caller logs it as 2.7e did. */
    fun cancelWork(workRequestId: String)
}

class GtDownloadQueue {

    // QEVAL-2026-08-08I: was a compile-time constant of 2.
    // [V2.6b] 2 queues (2 beat 3 on balanced segments 07-11) -- but that was
    // measured against ESRI at ~11 tiles/sec. Google Hybrid runs ~25, a
    // different server characteristic, so the conclusion does not carry over.
    // Runtime-settable 1..4 so it can be re-measured without a rebuild.
    // ⚠ RAISING takes effect as jobs finish (startNextIfAvailable fills the new
    // slots on the next completion). LOWERING does not pull running jobs back;
    // it drifts down as they finish. Correct, not a bug.
    // QTRUTH-2026-08-08L: default 2 -> 3. Measured 08-08, per slot: 2 slots
    // 13.1 t/s, 3 slots 10.0, 4 slots 8.3 -- aggregate 26.2 / 30.0 / 33.2,
    // zero failures at any setting. Rising with shrinking increments, so 3 is
    // most of the available gain with one fewer connection per source.
    // ⚠ CONFOUNDED: those three jobs hit three DIFFERENT sources, so part of
    // the gain is parallelism across hosts rather than concurrency against
    // one. A clean test is several SAT-only jobs at 2, 3 and 4.
    private var maxConcurrent: Int = 4
    val MAX_CONCURRENT: Int get() = maxConcurrent

    /** QUEUELOCK-2026-11-12: the queue list is read-changed-written under ONE lock (2.7e: @Synchronized on the object). */
    private val lock = GtLock()
    /** The platform front doors' locked read-change-write (2.7e: synchronized(this) { ... }). */
    fun <T> locked(block: () -> T): T = lock.withLock(block)

    /** QEVAL-2026-08-08I: clamped 1..4 and persisted. */
    fun setMaxConcurrent(settings: GtSettings, value: Int) {
        val v = GtQueueRules.clampConcurrent(value)   // DROIDQRULES-2026-11-25: the shared rule
        maxConcurrent = v
        try {
            settings.store("convoy_queue").edit { putInt("max_concurrent", v) }
        } catch (e: Exception) {
            log.w { "setMaxConcurrent persist failed: ${e.message}" }
        }
        log.i { "QEVAL-2026-08-08I maxConcurrent=$v" }
        startNextIfAvailable()
    }

    /** QEVAL-2026-08-08I: restore the saved value. Safe to call repeatedly. */
    fun loadMaxConcurrent(settings: GtSettings) {
        maxConcurrent = try {
            settings.store("convoy_queue")
                .getInt("max_concurrent", GtQueueRules.MAX_CONCURRENT_DEFAULT).let { GtQueueRules.clampConcurrent(it) }   // DROIDQRULES-2026-11-25
        } catch (e: Exception) { GtQueueRules.MAX_CONCURRENT_DEFAULT }
    }

    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: the same tag, so the logs read as 2.7e's

    /** 2.7e _queue. Public so a platform front door can do its locked read-change-write; write it only inside [locked]. */
    val state = MutableStateFlow<List<GtQueueEntry>>(emptyList())
    /** QHELDVIEW-2026-12-05: HOLD / RESUME, published so a panel redraws the moment it changes (was a plain var a panel read once). */
    val held = MutableStateFlow(false)
    private var queuePaused: Boolean
        get() = held.value
        set(v) { held.value = v }
    val queue: StateFlow<List<GtQueueEntry>> = state.asStateFlow()

    private var host: GtDownloadQueueHost? = null   // CODE RULE 1: null = init has not run (2.7e: lateinit appCtx + initialized)
    private var initialized = false
    private fun h(): GtDownloadQueueHost = host ?: throw IllegalStateException("GtDownloadQueue used before init")

    // -- Init: create channel, load persisted queue --------
    fun init(h: GtDownloadQueueHost) = lock.withLock {
        if (initialized) return@withLock
        host = h
        initialized = true
        h.onInit()
        loadQueue()
        // Resume any entries that were DOWNLOADING when app was killed
        val current = state.value.toMutableList()
        var changed = false
        for (i in current.indices) {
            if (current[i].status == GtQueueStatus.DOWNLOADING) {
                current[i] = current[i].copy(status = GtQueueStatus.QUEUED)
                changed = true
            }
        }
        if (changed) {
            state.value = current
            saveQueue()
            startNextIfAvailable()
        }
    }

    /** QUEUE-SCHEMA-2026-07-24: move ONE entry to priority 1 (runs next).
     *  Per ENTRY, not per submission - a 3-source track is 3 rows and 3 taps.
     *  Promotion is ADDITIVE: a second promoted job simply becomes another 1
     *  rather than displacing the first, so nothing is demoted behind the
     *  user's back. Only affects QUEUED entries; a running job is already
     *  past the decision. */
    fun promote(entryId: String) = lock.withLock {
        val next = GtQueueRules.promote(state.value, entryId) ?: return@withLock   // DROIDQRULES-2026-11-25
        state.value = next
        saveQueue()
        log.i { "Promoted to priority 1: ${next.first { it.id == entryId }.label}" }
        startNextIfAvailable()
    }

    // -- Cancel a queued or active download -----------------
    fun cancel(entryId: String) = lock.withLock {
        val entry = state.value.find { it.id == entryId } ?: return@withLock
        if (entry.workRequestId != null) {
            try {
                h().cancelWork(entry.workRequestId)
            } catch (e: Exception) {
                log.e { "Cancel WorkManager failed: ${e.message}" }
            }
        }
        // Remove from queue entirely — cancelled jobs don't come back
        state.value = GtQueueRules.remove(state.value, entryId) ?: return@withLock   // DROIDQRULES-2026-11-25
        saveQueue()
        log.i { "Cancelled and removed: ${entry.label} id=$entryId" }
        startNextIfAvailable()
    }

    // -- Queue control ------------------------------------
    fun holdQueue() {
        queuePaused = true
        log.i { "Queue PAUSED" }
    }
    fun resumeQueue() {
        queuePaused = false
        log.i { "Queue RESUMED" }
        startNextIfAvailable()
    }
    fun isQueuePaused(): Boolean = queuePaused
    fun cancelAll() = lock.withLock {
        val current = state.value.toMutableList()
        for (entry in current) {
            if (entry.workRequestId != null && entry.status == GtQueueStatus.DOWNLOADING) {
                try {
                    h().cancelWork(entry.workRequestId)
                } catch (e: Exception) {
                    log.e { "CancelAll worker failed: ${e.message}" }
                }
            }
        }
        val completed = GtQueueRules.cancelAll(current)   // DROIDQRULES-2026-11-25
        state.value = completed  // keep completed for history, remove rest
        saveQueue()
        log.i { "Cancelled all: ${current.size - completed.size} removed, ${completed.size} complete kept" }
    }
    fun removeEntry(entryId: String) = lock.withLock {
        val entry = state.value.find { it.id == entryId } ?: return@withLock
        if (entry.workRequestId != null && entry.status == GtQueueStatus.DOWNLOADING) {
            try {
                h().cancelWork(entry.workRequestId)
            } catch (e: Exception) {
                log.e { "Remove worker cancel failed: ${e.message}" }
            }
        }
        state.value = GtQueueRules.remove(state.value, entryId) ?: return@withLock   // DROIDQRULES-2026-11-25
        saveQueue()
        log.i { "Removed: ${entry.label} id=$entryId" }
        startNextIfAvailable()
    }
    // -- Clear completed/cancelled/failed entries ----------
    fun clearCompleted() = lock.withLock {
        state.value = GtQueueRules.clearCompleted(state.value)   // DROIDQRULES-2026-11-25
        saveQueue()
    }

    // -- Progress update from Worker -----------------------
    // ⚠ sets the state and does NOT save (markComplete / markFailed do): progress fires per batch.
    fun updateProgress(entryId: String, downloaded: Int, failed: Int) = lock.withLock {
        val current = state.value.toMutableList()
        val idx = current.indexOfFirst { it.id == entryId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(downloadedTiles = downloaded, failedTiles = failed)
            state.value = current
        }
    }

    // -- Mark complete from Worker -------------------------
    fun markComplete(entryId: String, downloaded: Int, failed: Int) {
        // SHOWALLCOMPLETE-2026-08-05: the refreshMode branch used to SILENTLY REMOVE the entry --
        // no COMPLETE status, no completedAt stamp, no row on the panel. But
        // refreshMode is ALSO the replace-tiles flag, so every REPLACE download
        // deleted its own completion (two Google corridor runs, 561 and 681 tiles,
        // both flawless and both invisible, 08-05). Only FAILED entries survived,
        // which is the opposite of useful. ALL completions are now visible.
        updateEntry(entryId) {
            it.copy(
                // COMPLETEDAT-STAMP-2026-07-24: without this stamp completedAt stays
                // 0L forever, estimateRemaining() finds no usable samples,
                // and the summary's duration / completion-time line never
                // renders. With createdAt this is the elapsed time behind
                // the observed rate (downloadedTiles / elapsed).
                completedAt = h().clock.epochMs(),
                status = GtQueueStatus.COMPLETE,
                downloadedTiles = downloaded,
                failedTiles = failed,
                // THROUGHPUT-2026-08-08C: computed here, where duration and
                // tile count are both known and both final. Falls back to
                // createdAt only for an entry that predates the startedAt
                // field -- a stale-but-present number beats none, and the
                // panel can tell the difference because startedAt is 0.
                tilesPerSec = run {
                    val began = if (it.startedAt > 0L) it.startedAt else it.createdAt
                    val sec = (h().clock.epochMs() - began) / 1000.0
                    if (sec > 0.0) downloaded / sec else 0.0
                }
            )
        }
        log.i { "Complete: id=$entryId downloaded=$downloaded failed=$failed" }
        startNextIfAvailable()
    }

    // -- Mark failed from Worker ---------------------------
    fun markFailed(entryId: String, message: String) {
        updateEntry(entryId) {
            it.copy(status = GtQueueStatus.FAILED, retryCount = it.retryCount + 1)
        }
        log.e { "Failed: id=$entryId reason=$message" }
        startNextIfAvailable()
    }

    // -- Launch next queued entry if under concurrency cap --
    // VECONE-2026-11-01: one picker at a time -- 10-31 18:14 14 jobs got 22 worker launches (the lock).
    // RULEMOD-2026-11-17's "the rule lives HERE and in the other platform's copy" is no longer true: this is the only copy.
    fun startNextIfAvailable() = lock.withLock {
        if (!initialized) return@withLock
        if (h().certSkip("DownloadQueueManager start")) return@withLock   // STEP15A-2026-11-08 cert mode (TEST-ONLY): no tile job starts
        if (queuePaused) return@withLock
        val current = state.value
        val running = current.count { it.status == GtQueueStatus.DOWNLOADING }
        if (running >= MAX_CONCURRENT) return@withLock

        val slotsAvailable = MAX_CONCURRENT - running
        // QUEUE-SCHEMA-2026-07-24: there was NO ordering here before - it took
        // whatever came first in list order, which is why refreshes appeared
        // to "run ahead" (they were simply enqueued first). sortedBy is
        // STABLE, so equal priorities keep their relative list order and a
        // promoted job runs ahead of its peers without reshuffling them.
        val queued = current.filter { it.status == GtQueueStatus.QUEUED }
            .sortedBy { it.priority }
        for (next in queued.take(slotsAvailable)) {
            launchWorker(next)
        }
    }

    private fun launchWorker(entry: GtQueueEntry) {
        // THROUGHPUT-2026-08-08C: the job starts HERE. Without this stamp the
        // observed rate is measured from enqueue time and is wrong by however
        // long the job waited. Written before the worker is built so it is set
        // even if WorkManager defers the actual start by a moment.
        updateEntry(entry.id) { it.copy(startedAt = h().clock.epochMs()) }
        val workRequestId = h().launch(entry)   // the worker: the platform's (Android: WorkManager, by downloadType)
        updateEntry(entry.id) {
            it.copy(
                status = GtQueueStatus.DOWNLOADING,
                workRequestId = workRequestId
            )
        }
        log.i { "Launched worker for: ${entry.label} id=${entry.id}" }
    }

    // -- Internal: update a single entry -------------------
    private fun updateEntry(entryId: String, transform: (GtQueueEntry) -> GtQueueEntry) = lock.withLock {   // VECONE-2026-11-01
        val current = state.value.toMutableList()
        val idx = current.indexOfFirst { it.id == entryId }
        if (idx >= 0) {
            current[idx] = transform(current[idx])
            state.value = current
            saveQueue()
        }
    }

    // -- Persistence: save queue to JSON -------------------
    fun saveQueue() = lock.withLock {
        try {
            val fs = h().fs
            val dir = h().filesDir() / QUEUE_DIR
            fs.createDirectories(dir)
            val file = dir / QUEUE_FILE
            val text = GtQueueJson.fileText(state.value)
            val tmp = dir / (QUEUE_FILE + ".tmp")
            fs.write(tmp) { writeUtf8(text) }
            if (fs.exists(file)) try { fs.delete(file) } catch (_: Exception) { }   // 2.7e file.delete(): false, not a throw
            try { fs.atomicMove(tmp, file) } catch (_: Exception) { try { fs.delete(tmp) } catch (_: Exception) { } }   // 2.7e: if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            log.e { "Save queue failed: ${e.message}" }
        }
    }

    // -- Persistence: load queue from JSON -----------------
    private fun loadQueue() = lock.withLock {
        val fs = h().fs
        val file = h().filesDir() / QUEUE_DIR / QUEUE_FILE
        try {
            if (!fs.exists(file)) return@withLock
            val entries = GtQueueJson.parseFile(fs.read(file) { readUtf8() }, h().ids, h().clock)
            state.value = entries
            log.i { "Loaded ${entries.size} queue entries from disk" }
        } catch (e: Exception) {
            log.e { "Load queue failed: ${e.message} - quarantining" }
            try {
                if (fs.exists(file)) {
                    val quarantine = h().filesDir() / QUEUE_DIR / (QUEUE_FILE + ".corrupt")
                    if (fs.exists(quarantine)) try { fs.delete(quarantine) } catch (_: Exception) { }
                    try { fs.atomicMove(file, quarantine) } catch (_: Exception) { try { fs.delete(file) } catch (_: Exception) { } }
                    log.w { "Quarantined corrupt queue file" }
                }
            } catch (q: Exception) {
                log.e { "Quarantine failed: " + q.message }
            }
            state.value = emptyList()
        }
    }

    companion object {
        const val QUEUE_DIR = "download_queue"
        const val QUEUE_FILE = "download_queue.json"
        private const val TAG = "DownloadQueue"
    }
}
