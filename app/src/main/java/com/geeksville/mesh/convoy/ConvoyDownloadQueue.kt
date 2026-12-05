// SEAM2PATHS-2026-11-16: Context.cacheDir/filesDir -> the shared storage socket
package com.geeksville.mesh.convoy

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import okio.Path.Companion.toOkioPath   // STEP16D-2026-11-11
import com.grouptrack.shared.queue.GtQueueRules   // DROIDQRULES-2026-11-25: the shared queue rules
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtPathsAndroid

// ===========================================================
// QueueEntry -- one download request (region x all layers)
// ===========================================================
// DLQSHARE-2026-12-05: the record is the SHARED one -- commonMain queue/GtQueueEntry.kt, which STEP16B-2026-11-10 ported
// from here AS IS (same fields, order, JSON keys in put order, defaults; QUEUE-SCHEMA-2026-07-24 / THROUGHPUT-2026-08-08C /
// CORRIDOR-QUEUE-2026-07-24 rules unchanged). These names keep every Android caller as it was. QueueEntry's two platform
// defaults -- UUID.randomUUID() (id) and System.currentTimeMillis() (createdAt) -- are passed at each construction site.
typealias QueueStatus = com.grouptrack.shared.queue.GtQueueStatus
typealias DownloadType = com.grouptrack.shared.queue.GtDownloadType
typealias DownloadPriority = com.grouptrack.shared.queue.GtDownloadPriority
typealias QueueEntry = com.grouptrack.shared.queue.GtQueueEntry

// ===========================================================
// DownloadQueueManager -- 2.7e's Android front doors + the Android host of the SHARED queue engine (DLQSHARE-2026-12-05)
// ===========================================================
object DownloadQueueManager {

    // DLQSHARE-2026-12-05 (2.8b RESTART step 4): the queue ENGINE -- state, file, scheduler, worker callbacks -- is the SHARED
    // com.grouptrack.shared.queue.GtDownloadQueue (commonMain), moved there verbatim with its comments (QEVAL, QTRUTH, QUEUELOCK,
    // VECONE, THROUGHPUT, SHOWALLCOMPLETE ...). This object keeps 2.7e's Android front doors below and is the engine's host.
    val core = com.grouptrack.shared.queue.GtDownloadQueue()
    val MAX_CONCURRENT: Int get() = core.MAX_CONCURRENT

    /** QEVAL-2026-08-08I: clamped 1..4 and persisted -- SharedPreferences "convoy_queue" / "max_concurrent" through GtSettingsAndroid. */
    fun setMaxConcurrent(context: Context, value: Int) = core.setMaxConcurrent(com.geeksville.mesh.grouptrack.GtSettingsAndroid(context), value)

    /** QEVAL-2026-08-08I: restore the saved value. Safe to call repeatedly. */
    fun loadMaxConcurrent(context: Context) = core.loadMaxConcurrent(com.geeksville.mesh.grouptrack.GtSettingsAndroid(context))
    private const val TAG = "DownloadQueue"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's

    /** 2.7e _queue -- the engine's list. The front doors below write it only inside core.locked (their old synchronized(this)). */
    private val _queue: MutableStateFlow<List<QueueEntry>> get() = core.state
    val queue: StateFlow<List<QueueEntry>> get() = core.queue

    private lateinit var appCtx: Context

    // -- Init: create channel, load persisted queue (the engine's init; the host brings the context) --------
    fun init(context: Context) {
        core.locked { if (!::appCtx.isInitialized) appCtx = context.applicationContext }
        core.init(host)
    }

    /** DLQSHARE-2026-12-05: the engine's Android host -- 2.7e's own platform calls, verbatim. */
    private val host = object : com.grouptrack.shared.queue.GtDownloadQueueHost {
        override val ids: com.grouptrack.shared.imports.GtIds = object : com.grouptrack.shared.imports.GtIds {
            override fun newId(): String = UUID.randomUUID().toString()
        }
        override val clock: com.grouptrack.shared.imports.GtClock = object : com.grouptrack.shared.imports.GtClock {
            override fun nowInstant(): String = java.time.Instant.now().toString()
            override fun localNow(): com.grouptrack.shared.text.GtLocalTime = throw UnsupportedOperationException("not used by the queue")
            override fun epochMs(): Long = System.currentTimeMillis()
        }
        override val fs: okio.FileSystem = okio.FileSystem.SYSTEM
        override fun filesDir(): okio.Path = GtPathsAndroid.files(appCtx).toOkioPath()
        override fun onInit() { ConvoyDownloadNotification.createChannel(appCtx) }
        override fun certSkip(job: String): Boolean = com.geeksville.mesh.grouptrack.GtCertGuard.skip(job)   // STEP15A-2026-11-08 (TEST-ONLY)
        override fun cancelWork(workRequestId: String) {
            WorkManager.getInstance(appCtx)
                .cancelWorkById(UUID.fromString(workRequestId))
        }
        /** 2.7e launchWorker's worker part, verbatim: input data, constraints, the worker chosen by downloadType, enqueue. */
        override fun launch(entry: QueueEntry): String {
            val inputData = Data.Builder()
                .putString("entry_id", entry.id)
                .putDouble("north", entry.north)
                .putDouble("south", entry.south)
                .putDouble("east", entry.east)
                .putDouble("west", entry.west)
                .putString("label", entry.label)
                .putBoolean("refresh_mode", entry.refreshMode)
                .putString("refresh_slot", entry.refreshSlot)
                .putString("download_type", entry.downloadType.name)   // REPLACEFIX-2026-11-03: the worker tells a refresh from a replace
                // CORRIDOR-QUEUE-2026-07-24: the corridor worker re-derives its tiles from
                // this. Empty for every non-corridor entry, which ignores it.
                .putString("geom_hash", entry.geomHash)
                // DELETE-BANDING-2026-07-25: the delete worker reports progress against
                // the REAL on-disk count computed at enqueue time, not a geometry
                // estimate it would never reach.
                .putInt("total_expected", entry.totalTiles)
                .build()

            // DELETE-AREA-2026-07-25: a delete needs NO network. Requiring CONNECTED
            // for every job would make freeing storage impossible offline -
            // which is exactly when a user needs to free storage.
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (entry.downloadType == DownloadType.DELETE_AREA_TILES)
                        NetworkType.NOT_REQUIRED
                    else
                        NetworkType.CONNECTED
                )
                .build()

            // CORRIDOR-WORKER-2026-07-24: the QUEUE TYPE selects the worker. Corridor and
            // delete are their OWN code paths, not branches inside the area
            // worker - delete in particular REMOVES tiles rather than fetching.
            // This `when` is EXHAUSTIVE on purpose: a 5th DownloadType later
            // becomes a COMPILE ERROR here rather than a silent fallthrough.
            val builder = when (entry.downloadType) {
                // Unchanged. Refresh already rides this worker via refreshMode;
                // how source-refresh replaces map data end to end is a SEPARATE
                // question, out of scope (2.6 task).
                DownloadType.AREA,
                DownloadType.MAP_SOURCE_REFRESH ->
                    OneTimeWorkRequestBuilder<ConvoyDownloadWorker>()

                DownloadType.CORRIDOR ->
                    OneTimeWorkRequestBuilder<ConvoyCorridorWorker>()

                // DELETE-AREA-2026-07-25: wired. Its own worker, not a branch inside
                // the area worker - it REMOVES tiles rather than fetching them.
                DownloadType.DELETE_AREA_TILES ->
                    OneTimeWorkRequestBuilder<ConvoyDeleteWorker>()
            }
            val workRequest = builder
                .setInputData(inputData)
                .setConstraints(constraints)
                .addTag("grouptrack_tile_download")
                .addTag(entry.id)
                .build()

            WorkManager.getInstance(appCtx).enqueue(workRequest)
            return workRequest.id.toString()
        }
    }

    // -- Enqueue a new region download ---------------------
    fun enqueue(
        context: Context,
        north: Double, south: Double,
        east: Double, west: Double,
        label: String = ""
    ): QueueEntry {
        init(context)
        val tiles = ConvoyTileCalculator.calculateTiles(north, south, east, west)
        MapSourceManager.init(context)
        // THROUGHPUT-2026-08-08C: was an UNFILTERED sumOf over getDownloadSources
        // -- the layer count of EVERY download source added together (its own
        // log line below says layerCountAllSlots, slot=ALL). Under Esri that
        // summed to 3 and happened to match what one Esri download wrote, so it
        // looked right. Under Google Hybrid one layer is written and the
        // estimate stayed at 3x: measured 08-08, a job estimated 19,000 and
        // finished at 6,463 (2.94x).
        // ⚠ NOT a blanket removal of the multiplier. A slot back on Esri must
        // still count its 3 layers. This takes the layer count of the slot
        // being written, matching enqueueArea's segmented path (:257) and the
        // workers (ConvoyCorridorWorker:114, ConvoyDownloadWorker:83).
        val layerCount = MapSourceManager.getDownloadSources()
            .filter { it.first == "SAT" }.sumOf { it.second.size }
        val totalTiles = tiles.size * Math.max(1, layerCount)

        val entry = QueueEntry(
            id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
            north = north, south = south, east = east, west = west,
            totalTiles = totalTiles, label = label,
            // QUEUE-SCHEMA-2026-07-24
            downloadType = DownloadType.AREA,
            priority = DownloadPriority.AREA
        )

        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
            val current = _queue.value.toMutableList()
            current.add(entry)
            _queue.value = current
            saveQueue()
        }
        // SIZECALC-LOG-2026-07-23: unsegmented path - no sizeTiles, no split.
        gtLogger("SIZECALC").i { ("src=enqueue label='${entry.label}' slot=ALL " +
            "N=$north S=$south E=$east W=$west " +
            "dLat=${north - south} dLon=${east - west} " +
            "oneLayer=${tiles.size} slotLayers=NA satLayers=NA " +
            "layerCountAllSlots=$layerCount " +
            "sizeTiles=NONE segments=NONE entryTiles=${entry.totalTiles} " +
            "id=${entry.id}") }
        log.i { "Enqueued: ${entry.label} (${entry.totalTiles} tiles) id=${entry.id}" }
        startNextIfAvailable()
        return entry
    }

    /** Enqueue grid-based refresh: multiple small jobs per ~12 mile cell.
     *  Returns number of cells enqueued. Call from background thread. */
    // ---- STEP16D-2026-11-11 (2.8 step 16d): the VEC / DEM save-by-area path is the SHARED code (GtVectorQueue, certified at 16c, eaa913f54:
    // Droid OLD = NEW 0 DIFF; iPad = Droid 6,399 SAME, 0 DIFF, cross-device COMPARED). This is its Android platform -- 2.7e's own steps:
    //   append      = the end of 2.7e's enqueueArea: the entries added to the queue in order, saveQueue(), startNextIfAvailable();
    //   satLayers   = MapSourceManager's SAT layer count (feeds the SIZECALC log line only). The shared enqueueArea calls it FIRST (after a
    //                 pure tile count), so init(context) runs there -- once per enqueueArea, as 2.7e's enqueueArea ran it;
    //   downloadZoom= ConvoyConfig.DOWNLOAD_ZOOM (a var, read at each call, as 2.7e's default argument); recipesDir = GroupTrackStorage.dir("recipes");
    //   ids / clock = UUID.randomUUID() / System.currentTimeMillis() -- QueueEntry's own defaults, in the same order (id, then createdAt).
    // The SAT / TOPO branch of enqueueArea, saveQueue / loadQueue and every worker are 2.7e's, unchanged.
    @Volatile private var vecCtx: Context? = null   // CODE RULE 1: null = no queuing front door has run yet (nothing can be appended before one does)
    private val vecPlatform = object : com.grouptrack.shared.queue.GtQueuePlatform {
        override fun append(entries: List<com.grouptrack.shared.queue.GtQueueEntry>) {
            core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
                val current = _queue.value.toMutableList()
                for (e in entries) current.add(e)   // DLQSHARE-2026-12-05: the record is the shared one
                _queue.value = current
                saveQueue()
            }
            startNextIfAvailable()
        }
        override fun downloadZoom(): Int = ConvoyConfig.DOWNLOAD_ZOOM
        override fun satLayers(): Int? {
            vecCtx?.let { init(it) }   // 2.7e enqueueArea's init(context)
            return MapSourceManager.getDownloadSources().find { it.first == "SAT" }?.second?.size
        }
        override fun recipesDir(): okio.Path = vecCtx?.let { com.geeksville.mesh.grouptrack.GtStorageAndroid.of(it).dir("recipes") }   // SWITCH17G2A-2026-11-12
            ?: GroupTrackStorage.dir("recipes").toOkioPath()   // CODE RULE 1: no front door has run yet -- 2.7e's own answer, as before
    }
    private val vecFiles = object : com.grouptrack.shared.imports.GtFiles {
        override val fs: okio.FileSystem = okio.FileSystem.SYSTEM
        override fun setLastModified(path: okio.Path, epochMs: Long): Boolean = File(path.toString()).setLastModified(epochMs)
        override fun lastModified(path: okio.Path): Long = File(path.toString()).lastModified()
        /** java.io.File.listFiles() ?: empty -- GtImportAndroid's contract (2.7e recipeBoxes: listFiles() ?: null) */
        override fun list(dir: okio.Path): List<okio.Path> = File(dir.toString()).listFiles()?.map { it.toOkioPath() } ?: emptyList()
    }
    private val vecShared = com.grouptrack.shared.queue.GtVectorQueue(
        object : com.grouptrack.shared.imports.GtIds { override fun newId(): String = UUID.randomUUID().toString() },
        object : com.grouptrack.shared.imports.GtClock {
            override fun nowInstant(): String = java.time.Instant.now().toString()
            override fun localNow(): com.grouptrack.shared.text.GtLocalTime = throw UnsupportedOperationException("not used by the queue")
            override fun epochMs(): Long = System.currentTimeMillis()
        },
        vecFiles, vecPlatform)
    /** STEP16D-2026-11-11: the shared save-by-area code for a front door that may QUEUE -- it brings the context 2.7e's enqueueArea had. */
    fun vecQueueFor(context: Context): com.grouptrack.shared.queue.GtVectorQueue { vecCtx = context; return vecShared }
    /** STEP16D-2026-11-11: the same, for the parts that never queue (recipe boxes, the z12 squares). */
    fun vecQueue(): com.grouptrack.shared.queue.GtVectorQueue = vecShared

    /** Unified area download: one slot, broken into grid cells */
    fun enqueueArea(
        context: Context,
        slotName: String,
        north: Double, south: Double, east: Double, west: Double,
        replaceExisting: Boolean = false
    ): Int = enqueueArea(context, slotName, north, south, east, west, replaceExisting, what = "")   // VECTRACKNAMES-2026-10-31: no label suffix

    /** VECTRACKNAMES-2026-10-31: [what] is added to each job's label ("DL VEC 1/2 \u00b7 Bar 10"); "" = none. CODE RULE 1: required here,
     *  the form above states "" for every caller that has nothing to add. */
    fun enqueueArea(
        context: Context,
        slotName: String,
        north: Double, south: Double, east: Double, west: Double,
        replaceExisting: Boolean,
        what: String
    ): Int {
        init(context)
        if (slotName == VectorTiles.SLOT || slotName == ElevationTiles.SLOT)   // STEP16D-2026-11-11: the VEC / DEM branch = the shared code (certified 16c)
            return vecQueueFor(context).enqueueArea(slotName, north, south, east, west, replaceExisting, what)
        val sfx = if (what.isBlank()) "" else " \u00b7 $what"   // VECTRACKNAMES-2026-10-31
        // VECSOURCE-2026-10-30: VEC is not in getDownloadSources (not a map-bar slot) -- it is one layer.
        val slotLayers = if (slotName == VectorTiles.SLOT || slotName == ElevationTiles.SLOT) 1   // DEMSOURCE-2026-10-30: DEM is one layer too
            else MapSourceManager.getDownloadSources().filter { it.first == slotName }.sumOf { it.second.size }
        // SEGMENTATION (2026-07-11): size off REAL job volume = 1-layer estimate * slotLayers.
        //   SAT = 3 layers over same geography, so slotLayers=3 -> ~24.7K*3 = ~74K -> 2 segments.
        //   (Bug history: sizing off the bare 1-layer estimate under-segmented; caught by dry-run JSON.)
        // VECENQUEUE-2026-10-30: VEC is counted z0-z14 and sized on its OWN volume (a recipe box on the SAT z18 grid OOMed).
        val isVec = slotName == VectorTiles.SLOT || slotName == ElevationTiles.SLOT   // DEMSOURCE-2026-10-30: elevation rides the vector path
        val vecZ = if (slotName == ElevationTiles.SLOT) ElevationTiles.Z_MAX else VectorTiles.Z_MAX   // DEMSOURCE-2026-10-30: DEM z0-12, VEC z0-14
        val oneLayerTiles = if (isVec) ConvoyTileCalculator.quickEstimate(north, south, east, west, zMin = 0, zMax = vecZ).tileCount
            else ConvoyTileCalculator.quickEstimate(north, south, east, west).tileCount
        // ALL SOURCES RIDE THE SAT-SIZED GRID (design: "SAT sizes the grid, all ride it").
        // enqueueArea is called once per slot from submitDownload's loop; without this,
        // SAT (3 layers ~74K) split into 2 but TOPO/TOPO+ (~24K) stayed 1 -> mismatched grids.
        // So size off the SAT slot's layer count REGARDLESS of which slot is enqueuing:
        val satLayers = MapSourceManager.getDownloadSources()
            .find { it.first == "SAT" }?.second?.size ?: slotLayers
        val sizeTiles = if (isVec) oneLayerTiles else oneLayerTiles * Math.max(1, satLayers)
        val cells = ConvoyTileDownloader.segmentCells(north, south, east, west, sizeTiles)
        // SIZECALC-LOG-2026-07-23: every term of the sizing decision on one line.
        run {
            val entryTilesWhole =   // VECENQUEUE-2026-10-30: VEC never lists the box
                (if (isVec) oneLayerTiles else ConvoyTileCalculator.calculateTiles(north, south, east, west).size) * slotLayers
            gtLogger("SIZECALC").i { ("src=enqueueArea label='DL $slotName' slot=$slotName " +
                "N=$north S=$south E=$east W=$west " +
                "dLat=${north - south} dLon=${east - west} " +
                "oneLayer=$oneLayerTiles slotLayers=$slotLayers satLayers=$satLayers " +
                "sizeTiles=$sizeTiles segments=${cells.size} " +
                "entryTilesWholeBox=$entryTilesWhole " +
                "perCellApprox=${entryTilesWhole / Math.max(1, cells.size)} " +
                "replace=$replaceExisting") }
        }
        if (cells.isEmpty()) {
            // Small area — single job
            val entry = QueueEntry(
                id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
                north = north, south = south, east = east, west = west,
                totalTiles = (if (isVec) oneLayerTiles else ConvoyTileCalculator.calculateTiles(north, south, east, west).size) * slotLayers,
                label = "DL $slotName" + sfx,   // VECTRACKNAMES-2026-10-31
                refreshMode = replaceExisting,
                refreshSlot = slotName,
                // QUEUE-SCHEMA-2026-07-24: this branch is UNREACHABLE - segmentCells
                // floors at Math.max(1,..) so cells is never empty. Typed
                // anyway so it cannot become a silent AREA-default if the
                // floor ever changes.
                downloadType = if (isVec) DownloadType.MAP_SOURCE_REFRESH else DownloadType.AREA,   // VECRFSH-2026-10-30: a recipe rebuild
                priority = if (isVec) DownloadPriority.REFRESH else DownloadPriority.AREA
            )
            core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
                val current = _queue.value.toMutableList()
                current.add(entry)
                _queue.value = current
                saveQueue()
            }
            startNextIfAvailable()
            return 1
        }
        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write (inner lines keep their old indent)
        val current = _queue.value.toMutableList()
        cells.forEachIndexed { i, cell ->
            val entry = QueueEntry(
                id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
                north = cell[0], south = cell[1], east = cell[2], west = cell[3],
                totalTiles = (if (isVec) ConvoyTileCalculator.quickEstimate(cell[0], cell[1], cell[2], cell[3], zMin = 0, zMax = vecZ).tileCount   // VECENQUEUE-2026-10-30
                    else ConvoyTileCalculator.calculateTiles(cell[0], cell[1], cell[2], cell[3]).size) * slotLayers,
                label = "DL $slotName ${i + 1}/${cells.size}" + sfx,   // VECTRACKNAMES-2026-10-31
                refreshMode = replaceExisting,
                refreshSlot = slotName,
                // QUEUE-SCHEMA-2026-07-24
                downloadType = if (isVec) DownloadType.MAP_SOURCE_REFRESH else DownloadType.AREA,   // VECRFSH-2026-10-30: a recipe rebuild
                priority = if (isVec) DownloadPriority.REFRESH else DownloadPriority.AREA
            )
            // SIZECALC-LOG-2026-07-23: per-cell entry as queued.
            gtLogger("SIZECALC").i { ("  cell ${i + 1}/${cells.size} src=enqueueArea slot=$slotName " +
                "label='${entry.label}' entryTiles=${entry.totalTiles} " +
                "N=${cell[0]} S=${cell[1]} E=${cell[2]} W=${cell[3]} " +
                "id=${entry.id}") }
            current.add(entry)
        }
        _queue.value = current
        saveQueue()
        }   // QUEUELOCK-2026-11-12
        log.i { "Enqueued area: $slotName ${cells.size} cells replace=$replaceExisting" }
        startNextIfAvailable()
        return cells.size
    }

    /**
     * BOX 2 - shared enqueue processor. No UI. Callable from any working body,
     * attended or unattended (area / track engine / import loop / sync loop).
     * Takes a bbox + sources chosen up front (box 1); enqueues one divided
     * area-download per source. enqueueArea handles large + small boxes.
     */
    fun submitDownload(
        context: Context,
        north: Double, south: Double, east: Double, west: Double,
        selectedSlots: List<String>,
        replaceExisting: Boolean = false
    ) {
        // VECDL-2026-10-31: on the vector map an area download is vector + elevation (one box; enqueueArea segments it)
        if (com.geeksville.mesh.grouptrack.GtMapEngine.isVector(context)) {
            if (selectedSlots.isNotEmpty()) VectorTiles.enqueueWithElevation(context, north, south, east, west, replaceExisting)
            log.i { "VECDL-2026-10-31 area N=$north S=$south E=$east W=$west -> vector + elevation, replace=$replaceExisting" }
            return
        }
        for (slotName in selectedSlots) {
            enqueueArea(context, slotName, north, south, east, west, replaceExisting)
        }
    }

    /** DELETE-AREA-2026-07-25: queue a tile DELETE for one bbox, one slot.
     *
     *  Mirrors enqueueArea's shape (one entry per slot, submitted from a loop)
     *  but deliberately does NOT segment. Segmentation exists because a
     *  download runs for HOURS and must survive interruption; a delete of the
     *  same area is ~18 indexed statements and completes in under a second.
     *  Segmenting would multiply queue rows for no benefit.
     *
     *  ⚠ refreshMode is LEFT FALSE ON PURPOSE. It is the replace-tiles flag,
     *  but markComplete() still reads it as "is a refresh" and SILENTLY
     *  REMOVES such entries from the queue. A delete entry with refreshMode
     *  set would vanish on completion with no completion row and no stamp.
     *
     *  totalTiles is the GEOMETRY count (tiles in the box x layers) -- what
     *  COULD be there. The worker reports what actually WAS there. */
    fun enqueueDelete(
        context: Context,
        slotName: String,
        north: Double, south: Double, east: Double, west: Double
    ): Int {
        init(context)
        MapSourceManager.init(context)
        val slotLayers = MapSourceManager.getDownloadSources()
            .filter { it.first == slotName }.sumOf { it.second.size }
        // DELETE-BANDING-2026-07-25: count what is ACTUALLY on disk, not what the
        // box could hold. Patch M used the geometry count (tiles in box x
        // layers), which showed "1,500,000 tiles" for an area that held a
        // fraction of that - and left the progress bar with a denominator it
        // could never reach, so a finished job looked permanently stuck.
        //
        // These are indexed COUNT(*)s over tile_index, ~18 per store, and this
        // runs on the background thread submitDelete already uses.
        val zr = ConvoyTileCalculator.zoomRanges(north, south, east, west)   // REMOVEAREA-2026-11-03: no tile list
        val storeNames: List<String> = run {
            val layers = MapSourceManager.getSourceByKey(slotName)?.layers ?: emptyList()
            if (layers.isEmpty()) listOf(slotName)
            else layers.mapIndexed { i, l -> if (i == 0) slotName else l.cacheDir }
        }
        var totalTiles = 0
        for (store in storeNames) {
            if (!MBTilesStore.storeExists(store)) continue
            for (r in zr) totalTiles += MBTilesStore.countTileRange(store, r[0], r[1], r[2], r[3], r[4])
        }
        val boxTiles = zr.sumOf { (it[2] - it[1] + 1).toLong() * (it[4] - it[3] + 1) }

        val entry = QueueEntry(
            id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
            north = north, south = south, east = east, west = west,
            totalTiles = totalTiles,
            label = "DEL $slotName",
            refreshMode = false,
            refreshSlot = slotName,
            downloadType = DownloadType.DELETE_AREA_TILES,
            priority = DownloadPriority.DELETE
        )
        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
            val current = _queue.value.toMutableList()
            current.add(entry)
            _queue.value = current
            saveQueue()
        }
        log.i { ("DELETE queued: slot=$slotName box=$boxTiles geom-tiles, stores=$storeNames, " +
            "ACTUALLY ON DISK=$totalTiles id=${entry.id}") }
        if (totalTiles == 0) {
            log.i { "DELETE $slotName: nothing on disk in this area" }
        }
        startNextIfAvailable()
        return totalTiles
    }

    /** DELETE-AREA-2026-07-25: submit a delete for EVERY download source.
     *  Fred: "assume deleting all three sources and skip the screen prompt.
     *  Delete is a delete. Clear the area of tiles." One entry per slot so
     *  progress is per-source and cancelling SAT leaves TOPO -- matching how
     *  area jobs already appear in the panel. */
    fun submitDelete(
        context: Context,
        north: Double, south: Double, east: Double, west: Double
    ): Int {
        init(context)
        MapSourceManager.init(context)
        var total = 0
        // REMOVEAREA-2026-11-03 (#6): THE VECTOR MAP AND ELEVATION -- getDownloadSources() is the old raster list (SAT), so nothing on
        // 2.7e was ever removed. An old raster store still on the phone is removed too; a slot with no store is not queued.
        val slots = (listOf(VectorTiles.SLOT, ElevationTiles.SLOT) + MapSourceManager.getDownloadSources().map { it.first }).distinct()
        for (slotName in slots) {
            if (slotName != VectorTiles.SLOT && slotName != ElevationTiles.SLOT && !MBTilesStore.storeExists(slotName)) continue
            // AREARM-2026-11-25: the vector map and its elevation go through the SHARED builder (GtVectorQueue.enqueueDelete, as the iPad);
            // an old raster store keeps Android's own enqueueDelete, whose layers come from MapSourceManager.
            total += if (slotName == VectorTiles.SLOT || slotName == ElevationTiles.SLOT)
                vecQueueFor(context).enqueueDelete(slotName, north, south, east, west,
                    { t -> MBTilesStore.storeExists(t) }, { t, z, x0, x1, y0, y1 -> MBTilesStore.countTileRange(t, z, x0, x1, y0, y1) })
            else enqueueDelete(context, slotName, north, south, east, west)
        }
        log.i { "REMOVEAREA-2026-11-03 remove by area: slots=$slots, $total tile(s) on disk in the box" }
        return total
    }

        fun enqueueRefresh(
        context: Context,
        slotName: String,
        sourceName: String
    ): Int {
        init(context)
        val bounds = ConvoyTileDownloader.tileBoundsLatLon(slotName) ?: return 0
        // [2026-07-22] segmentation parity with enqueueArea: SAT sizes the grid, all ride it
        val slotLayers = MapSourceManager.getDownloadSources()
            .filter { it.first == slotName }.sumOf { it.second.size }
        val oneLayerTiles = ConvoyTileCalculator
            .quickEstimate(bounds[0], bounds[1], bounds[2], bounds[3]).tileCount
        val satLayers = MapSourceManager.getDownloadSources()
            .find { it.first == "SAT" }?.second?.size ?: slotLayers
        val sizeTiles = oneLayerTiles * Math.max(1, satLayers)
        val cells = ConvoyTileDownloader.segmentCells(
            bounds[0], bounds[1], bounds[2], bounds[3], sizeTiles
        )
        if (cells.isEmpty()) return 0

        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write (inner lines keep their old indent)
        val current = _queue.value.toMutableList()
        cells.forEachIndexed { i, cell ->
            val entry = QueueEntry(
                id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
                north = cell[0], south = cell[1], east = cell[2], west = cell[3],
                totalTiles = ConvoyTileCalculator
                    .calculateTiles(cell[0], cell[1], cell[2], cell[3]).size * Math.max(1, slotLayers),
                label = "REFRESH $slotName ${i + 1}/${cells.size}",
                refreshMode = true,
                refreshSlot = slotName,
                // QUEUE-SCHEMA-2026-07-24: refreshMode stays as the REPLACE-TILES
                // behaviour flag; downloadType now carries the KIND. Do not
                // let the two drift into meaning the same thing.
                downloadType = DownloadType.MAP_SOURCE_REFRESH,
                priority = DownloadPriority.REFRESH
            )
            current.add(entry)
        }
        _queue.value = current
        saveQueue()
        }   // QUEUELOCK-2026-11-12
        log.i { "Enqueued refresh: $slotName ${cells.size} grid cells" }
        startNextIfAvailable()
        return cells.size
    }

    /** CORRIDOR-QUEUE-2026-07-24: queue a CORRIDOR download for ONE track, ONE source.
     *
     *  Call once per selected slot - one entry per source (matching how
     *  submitDownload/enqueueArea already produce one row per slot), so the
     *  panel needs no special case, progress is per-source, and cancelling
     *  SAT leaves TOPO running.
     *
     *  The corridor is derived HERE for `totalTiles` and AGAIN in the worker
     *  when it runs. Deliberate: without the enqueue-time derivation the panel
     *  shows 0 tiles until the job starts and the ETA has nothing to work
     *  with. Cost is one extra derivation; benefit is the size is visible
     *  immediately - which is what the bbox-vs-corridor comparison needs.
     *
     *  The bbox fields ARE populated, but ONLY for display/progress. The
     *  corridor worker does not download from them.
     *
     *  MUST be called from a background thread (DB read + tile derivation).
     *  @return tiles queued, or 0 if the track has no usable geometry. */
    /** CORRIDORBATCH-2026-08-05: what a corridor batch queued.
     *  jobs    = queue entries created (tracks x slots, minus skips)
     *  tiles   = summed tile count across those entries, for the ETA
     *  skipped = tracks with no usable geometry -- reported, never silent */
    data class CorridorBatchResult(
        val jobs: Int = 0,
        val tiles: Int = 0,
        val skipped: Int = 0
    )

    /** CORRIDORBATCH-2026-08-05: queue corridor downloads for MANY tracks across MANY slots.
     *
     *  Gives corridor the same contract enqueueArea already has: the caller hands
     *  over the work, this owns the decomposition. Three callers share it --
     *  the artifact panel (one track), the download picker (selected tracks), and
     *  refresh (all tracks, ONE map column, replace = true).
     *
     *  ONE ENTRY PER TRACK PER SLOT, matching CORRIDOR-WIRING-2026-07-24: progress
     *  stays per-source and cancelling SAT leaves TOPO running.
     *
     *  A track with no usable geometry is SKIPPED AND COUNTED. enqueueCorridor
     *  returns 0 for those; across a large batch that would otherwise be silent.
     *
     *  ⛔ MUST be called from a background thread -- enqueueCorridor reads the DB
     *  and derives the corridor per call (~50-100 ms per track per slot).
     *
     *  Does NOT clear any store. A clear is destructive and belongs in its own
     *  queued job ordered ahead of this one. */
    /** CORRMIGRATE-2026-08-07H: write a COMPLETED row for a delete that ran
     *  INLINE rather than through the queue.
     *
     *  The corridor delete deliberately does not enter the queue -- it runs
     *  while the queue is held, so it cannot race anything. But the user still
     *  needs to see it happened, and the queue is where this app records work.
     *  markComplete() cannot be used: it expects an entry that was queued and
     *  dispatched. This writes a terminal row directly.
     *
     *  Written AFTER the delete with the ACTUAL removed count, so the row is
     *  truthful. A row written before would claim a completion that had not
     *  happened yet if the app died mid-delete.
     *
     *  Uses the EXISTING DownloadType.DELETE_AREA_TILES. The name says "area"
     *  and this is a corridor, but the behaviour is right (priority 0, sorts
     *  with deletes) and the LABEL carries the distinction to the user. Adding
     *  an enum value would re-trigger the exhaustive `when` at :797 -- the
     *  build-breaking window this whole design exists to avoid. */
    fun recordCompletedDelete(
        context: Context,
        label: String,
        tilesRemoved: Int,
        // CORRMIGRATE-SCOPE-2026-08-07J: NOT nullable. QueueEntry.geomHash is
        // non-null, and the only caller is the corridor delete loop, which
        // reaches this call solely for tracks whose hash came back non-null
        // from allTrackGeomHashes(). No caller legitimately has nothing to
        // pass, so a nullable here would be a shortcut rather than a state.
        geomHash: String
    ) {
        init(context)
        val now = System.currentTimeMillis()
        val entry = QueueEntry(
            id = java.util.UUID.randomUUID().toString(),   // DLQSHARE-2026-12-05: QueueEntry's 2.7e id default
            status = QueueStatus.COMPLETE,
            totalTiles = tilesRemoved,
            downloadedTiles = tilesRemoved,
            label = label,
            downloadType = DownloadType.DELETE_AREA_TILES,
            priority = DownloadPriority.DELETE,
            createdAt = now,
            completedAt = now,
            geomHash = geomHash
        )
        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
            val current = _queue.value.toMutableList()
            current.add(entry)
            _queue.value = current
            saveQueue()
        }
        log.i { "CORRMIGRATE-2026-08-07H recorded: $label tiles=$tilesRemoved" }
    }

    fun enqueueCorridorBatch(
        context: Context,
        geomHashes: List<String>,
        slotNames: List<String>,
        replaceExisting: Boolean
    ): CorridorBatchResult {
        if (geomHashes.isEmpty() || slotNames.isEmpty()) {
            log.w { ("CORRIDORBATCH-2026-08-05: nothing to queue " +
                "(tracks=${geomHashes.size} slots=${slotNames.size})") }
            return CorridorBatchResult()
        }
        // VECDL-2026-10-31: on the vector map the corridors are the FULL AREA -- all tracks' squares joined, shared ground queued once
        if (com.geeksville.mesh.grouptrack.GtMapEngine.isVector(context)) {
            init(context)
            // DLTRACKS-2026-11-25: the loop is the SHARED GtVectorQueue.queueCorridors (as the iPad); the reads stay Android's.
            val r = vecQueueFor(context).queueCorridors(geomHashes,
                { h -> SpatialDbManager.getCorridorGeometry(context, h) }, { h -> SpatialDbManager.nameForGeomHash(h) },
                replaceExisting, "corridors x${geomHashes.size}")
            return CorridorBatchResult(jobs = r.first, tiles = r.second, skipped = r.third)
        }
        var jobs = 0
        var tiles = 0
        val skippedHashes = mutableListOf<String>()
        for (hash in geomHashes) {
            // A track with no geometry fails identically for every slot, so record
            // the skip ONCE per track rather than once per slot.
            var queuedForThisTrack = 0
            for (slot in slotNames) {
                val t = enqueueCorridor(context, hash, slot, replaceExisting)
                if (t > 0) { jobs++; tiles += t; queuedForThisTrack++ }
            }
            if (queuedForThisTrack == 0) skippedHashes.add(hash)
        }
        if (skippedHashes.isNotEmpty()) {
            // Joined OUTSIDE the log template: Kotlin does not allow a nested string
            // literal inside a ${...} expression -- the quote terminates the outer string.
            val skippedShort = skippedHashes.joinToString(separator = ", ") { it.take(8) }
            log.w { ("CORRIDORBATCH-2026-08-05: skipped ${skippedHashes.size} track(s) with no usable " +
                "geometry: $skippedShort") }
        }
        log.i { ("CORRIDORBATCH-2026-08-05: ${geomHashes.size} track(s) x ${slotNames.size} slot(s) " +
            "-> $jobs job(s), $tiles tile(s), ${skippedHashes.size} skipped, " +
            "replace=$replaceExisting") }
        return CorridorBatchResult(jobs = jobs, tiles = tiles, skipped = skippedHashes.size)
    }

    fun enqueueCorridor(
        context: Context,
        geomHash: String,
        slotName: String,
        replaceExisting: Boolean = false
    ): Int {
        init(context)
        MapSourceManager.init(context)
        // ROUTECORR-2026-08-10B: tracks first, then routes. See getCorridorGeometry -
        // geom_hash is content-addressed, so the same hash is the same
        // geometry wherever it is stored and the corridor is identical.
        val segments = SpatialDbManager.getCorridorGeometry(context, geomHash)
        if (segments.isNullOrEmpty()) {
            log.w { "enqueueCorridor: no geometry for $geomHash" }
            return 0
        }
        // VECDL-2026-10-31: on the vector map a corridor is the FULL AREA of the track, vector + elevation
        if (com.geeksville.mesh.grouptrack.GtMapEngine.isVector(context)) {
            val sq = HashSet<Long>(); VectorTiles.squaresFor(segments, sq)
            val nm = SpatialDbManager.nameForGeomHash(geomHash) ?: geomHash.take(8)   // VECTRACKNAMES-2026-10-31
            return VectorTiles.queueSquaresNamed(context, sq, sq.associateWith { setOf(nm) }, replaceExisting, "corridor $nm").second
        }
        // ZOOMSLOT-2026-08-10D: pass the slot so the zoom rule applies. The delete
        // path deliberately does not - see corridorTiles.
        // FUNNEL-2026-08-12B: funnel ON for the estimate too, so the queued count
        // matches what the worker will actually fetch.
        val tiles = ConvoyTileCalculator.corridorTiles(
            segments, slotName = slotName, funnelH = 4)
        if (tiles.isEmpty()) {
            log.w { "enqueueCorridor: empty corridor for $geomHash" }
            return 0
        }
        val slotLayers = MapSourceManager.getDownloadSources()
            .filter { it.first == slotName }.sumOf { it.second.size }
        val totalTiles = tiles.size * Math.max(1, slotLayers)
        // Bbox for DISPLAY ONLY - the worker derives from geomHash, not this.
        var n = -90.0
        var s = 90.0
        var e = -180.0
        var w = 180.0
        for (seg in segments) {
            for ((lat, lon) in seg) {
                if (lat > n) n = lat
                if (lat < s) s = lat
                if (lon > e) e = lon
                if (lon < w) w = lon
            }
        }
        val entry = QueueEntry(
            id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
            north = n, south = s, east = e, west = w,
            totalTiles = totalTiles,
            // QTRUTH-2026-08-08L: was the bare type-plus-slot string for EVERY
            // corridor job --
            // 272 identical rows. The hash is already in hand, so the name is
            // too. Type and priority come from the row format now, so the
            // label carries slot + track only.
            // ROUTECORR-2026-08-10B: one indexed row per table instead of scanning every
            // track. Also picks up route names, so a route corridor reads as its
            // route rather than as a hash fragment.
            label = "$slotName " + (
                SpatialDbManager.nameForGeomHash(geomHash) ?: geomHash.take(8)
            ),
            refreshMode = replaceExisting,
            refreshSlot = slotName,
            downloadType = DownloadType.CORRIDOR,
            priority = DownloadPriority.CORRIDOR,
            geomHash = geomHash
        )
        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write
            val current = _queue.value.toMutableList()
            current.add(entry)
            _queue.value = current
            saveQueue()
        }
        log.i { ("CORRIDOR queued: slot=$slotName tiles=${tiles.size} x$slotLayers layers " +
            "= $totalTiles hash=$geomHash id=${entry.id}") }
        startNextIfAvailable()
        return totalTiles
    }

    /**
     * RECREATE-2026-08-11G: RECREATE A SOURCE -- re-download every tile the store already
     * holds, in place.
     *
     * WHY THIS EXISTS. enqueueRefresh above derives a bbox from the store's
     * EXTENT and chops that rectangle into grid cells. Coverage in two distant
     * places makes a rectangle spanning both, and every empty cell in between
     * still becomes a job: 3,287 of them on 08-11, with an ETA of 194 days.
     *
     * Here a quadrant is COUNTED before it is queued, and dropped when it holds
     * nothing. Disjoint coverage therefore stays disjoint by construction rather
     * than by inference, and totalTiles is the STORED count so the estimate is
     * honest before the first tile moves.
     *
     * The worker needs no change: it already filters refresh jobs to hasTile, so
     * a tile you do not hold is never fetched. What was wrong was queueing the
     * ground at all.
     *
     * Submitted as MAP_SOURCE_REFRESH -- the existing type. No enum change, so
     * nothing can break a queue file already persisted on a device.
     *
     * Corridor shape survives because nothing here infers shape: the tiles being
     * refreshed ARE the corridor. And with replace-in-place the old tile stays
     * until the new one lands, so coverage never drops while it runs.
     *
     * @return the number of jobs queued
     */
    /**
     * RECIPE-2026-08-12L: what a source's coverage IS, as boxes.
     *
     * Lifted unchanged out of enqueueRecreateSource, which is verified working
     * and therefore not rewritten. ⭐ The point of extracting it: the daily
     * RECIPE and an actual REBUILD now derive from the SAME code, so a recipe
     * can never describe something a rebuild would not queue.
     *
     * A quadtree that COUNTS stored tiles per quadrant and DROPS the empty
     * ones, splitting until each box holds at most maxTilesPerJob. Disjoint
     * coverage stays disjoint by construction rather than by inference - which
     * is the whole fix for the 3,287-job, 194-day incident.
     */
    class RecipeResult(
        val slot: String, val refZ: Int, val levels: List<Int>,
        val boxes: List<LongArray>, val dropped: Int, val totalTiles: Long
    )

    fun deriveRecipe(
        context: Context, slotName: String, maxTilesPerJob: Int = 50000,
        // RECIPETIGHT-2026-10-30 / RECIPESCAN-2026-10-30: true = boxes follow the downloaded areas (deriveScan; the daily recipe);
        // false = the quadtree below, unchanged
        // (Refresh maps by source, which fetches only held tiles). CODE RULE 1: required, both callers state it.
        tight: Boolean
    ): RecipeResult? {
        init(context)
        MapSourceManager.init(context)
        val levels = MBTilesStore.zoomLevelsPresent(slotName)
        if (levels.isEmpty()) {
            log.i { "RECIPE-2026-08-12L $slotName: nothing stored" }
            return null
        }
        if (tight) return deriveScan(slotName, levels)   // RECIPESCAN-2026-10-30
        val refZ = levels.max()
        val ext = MBTilesStore.tileExtentAtZoom(slotName, refZ) ?: return null

        fun storedIn(x0: Long, x1: Long, y0: Long, y1: Long): Int {
            var n = 0
            for (z in levels) {
                if (z <= refZ) {
                    val s = refZ - z
                    n += MBTilesStore.countInTileRange(
                        slotName, z, x0 shr s, x1 shr s, y0 shr s, y1 shr s)
                } else {
                    val s = z - refZ
                    n += MBTilesStore.countInTileRange(
                        slotName, z, x0 shl s, ((x1 + 1) shl s) - 1,
                        y0 shl s, ((y1 + 1) shl s) - 1)
                }
            }
            return n
        }

        val boxes = ArrayList<LongArray>()
        var dropped = 0
        var total = 0L
        fun split(x0: Long, x1: Long, y0: Long, y1: Long, depth: Int) {
            val n = storedIn(x0, x1, y0, y1)
            if (n == 0) { dropped++; return }
            val single = (x0 == x1 && y0 == y1)
            if (n <= maxTilesPerJob || single || depth > 24) {
                boxes.add(longArrayOf(x0, x1, y0, y1, n.toLong()))
                total += n
                return
            }
            val mx = (x0 + x1) / 2
            val my = (y0 + y1) / 2
            split(x0, mx, y0, my, depth + 1)
            split(mx + 1, x1, y0, my, depth + 1)
            split(x0, mx, my + 1, y1, depth + 1)
            split(mx + 1, x1, my + 1, y1, depth + 1)
        }
        split(ext[0], ext[1], ext[2], ext[3], 0)
        return RecipeResult(slotName, refZ, levels, boxes, dropped, total)
    }

    /**
     * RECIPESCAN-2026-10-30 (Fred 10:43: "we have map areas downloaded in boxed segments"): the daily recipe's boxes.
     * Each zoom level of the store is read ONCE, grouped by the ~10 km square (z12 tile) its tiles fall in. Occupied squares are joined
     * into rectangles: a run of neighbouring squares along a row; the same run on the next row extends the same rectangle.
     * Replaces the RECIPETIGHT quadtree (one COUNT per level per box: 17+ min of CPU on Droid 1, never finished).
     * Levels below z12 do not place boxes -- one z4 tile spans ~2,500 km and would rebuild the Utah-to-Iowa box.
     */
    private fun deriveScan(slotName: String, levels: List<Int>): RecipeResult? {
        val cellZ = minOf(12, levels.max())
        val cells = HashMap<Long, Long>()   // (x shl 32) or y  ->  stored tiles in that square
        for (z in levels) {
            if (z < cellZ) continue
            for (r in MBTilesStore.countByParent(slotName, z, z - cellZ)) {
                val k = (r[0] shl 32) or r[1]
                cells[k] = (cells[k] ?: 0L) + r[2]
            }
        }
        if (cells.isEmpty()) {
            log.i { "RECIPESCAN-2026-10-30 $slotName: nothing stored at z$cellZ or above" }
            return null
        }
        val byRow = cells.keys.groupBy({ it and 0xffffffffL }, { it ushr 32 }).toSortedMap()
        val boxes = ArrayList<LongArray>()            // x0, x1, y0, y1, stored tiles  (z = cellZ)
        var open = HashMap<Pair<Long, Long>, LongArray>()
        var prevY = Long.MIN_VALUE
        for ((y, xs) in byRow) {
            val runs = ArrayList<Pair<Long, Long>>()
            var s = -1L; var p = -2L
            for (x in xs.sorted()) {
                if (x != p + 1) { if (s >= 0) runs.add(Pair(s, p)); s = x }
                p = x
            }
            runs.add(Pair(s, p))
            val next = HashMap<Pair<Long, Long>, LongArray>()
            for (r in runs) {
                var n = 0L
                for (x in r.first..r.second) n += cells[(x shl 32) or y] ?: 0L
                val b = if (y == prevY + 1) open.remove(r) else null
                if (b != null) { b[3] = y; b[4] += n; next[r] = b }
                else next[r] = longArrayOf(r.first, r.second, y, y, n)
            }
            boxes.addAll(open.values)      // runs not repeated on this row are finished
            open = next
            prevY = y
        }
        boxes.addAll(open.values)
        val total = boxes.sumOf { it[4] }
        log.i { "RECIPESCAN-2026-10-30 $slotName: ${cells.size} occupied z$cellZ squares -> ${boxes.size} box(es), $total stored tile(s)" }
        return RecipeResult(slotName, cellZ, levels, boxes, 0, total)
    }

    fun enqueueRecreateSource(
        context: Context,
        slotName: String,
        maxTilesPerJob: Int = 50000
    ): Int {
        init(context)
        MapSourceManager.init(context)

        val r = deriveRecipe(context, slotName, maxTilesPerJob, tight = false) ?: return 0   // RECIPETIGHT-2026-10-30: unchanged
        val boxes = r.boxes
        val dropped = r.dropped
        if (boxes.isEmpty()) return 0
        val n = 1L shl r.refZ
        fun lonOf(x: Long) = x.toDouble() / n * 360.0 - 180.0
        fun latOf(y: Long) = Math.toDegrees(
            Math.atan(Math.sinh(Math.PI * (1.0 - 2.0 * y.toDouble() / n))))
        val slotLayers = MapSourceManager.getDownloadSources()
            .filter { it.first == slotName }.sumOf { it.second.size }
        var totalTiles = 0L
        core.locked {   // QUEUELOCK-2026-11-12: one locked read-change-write (inner lines keep their old indent)
        val current = _queue.value.toMutableList()
        boxes.forEachIndexed { i, b ->
            val tiles = b[4].toInt() * Math.max(1, slotLayers)
            totalTiles += tiles
            current.add(QueueEntry(
                id = java.util.UUID.randomUUID().toString(), createdAt = System.currentTimeMillis(),   // DLQSHARE-2026-12-05: QueueEntry's two 2.7e defaults
                north = latOf(b[2]), south = latOf(b[3] + 1),
                west = lonOf(b[0]), east = lonOf(b[1] + 1),
                totalTiles = tiles,
                label = "RECREATE $slotName ${i + 1}/${boxes.size}",
                refreshMode = true,
                refreshSlot = slotName,
                downloadType = DownloadType.MAP_SOURCE_REFRESH,
                priority = DownloadPriority.REFRESH
            ))
        }
        _queue.value = current
        saveQueue()
        }   // QUEUELOCK-2026-11-12
        log.i { ("RECREATE-2026-08-11G $slotName: ${boxes.size} job(s), $totalTiles tile(s), " +
            "$dropped empty quadrant(s) dropped") }
        startNextIfAvailable()
        return boxes.size
    }

    // DLQSHARE-2026-12-05: the engine's operations -- the shared GtDownloadQueue (moved verbatim from here, comments with them).
    fun promote(entryId: String) = core.promote(entryId)
    fun cancel(entryId: String) = core.cancel(entryId)
    fun holdQueue() = core.holdQueue()
    fun resumeQueue() = core.resumeQueue()
    fun isQueuePaused(): Boolean = core.isQueuePaused()
    fun cancelAll() = core.cancelAll()
    fun removeEntry(entryId: String) = core.removeEntry(entryId)
    fun clearCompleted() = core.clearCompleted()
    fun updateProgress(entryId: String, downloaded: Int, failed: Int) = core.updateProgress(entryId, downloaded, failed)
    fun markComplete(entryId: String, downloaded: Int, failed: Int) = core.markComplete(entryId, downloaded, failed)
    fun markFailed(entryId: String, message: String) = core.markFailed(entryId, message)
    private fun startNextIfAvailable() = core.startNextIfAvailable()
    private fun saveQueue() = core.saveQueue()
}
