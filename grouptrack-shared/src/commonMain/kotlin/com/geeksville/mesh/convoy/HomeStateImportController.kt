// CTRLMOVE-2026-11-30: moved from app/ to shared code byte for byte (3d-4a). Android installs its seams in GtImportAndroid.kt
// (installStateImportSeams, from MainActivity.onCreate); the iPad in GtIosPanels.kt (installIosStateImportSeams).
package com.geeksville.mesh.convoy

import androidx.sqlite.SQLiteConnection
import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.db.gtOpenDatabase
import com.grouptrack.shared.imports.GtAbort
import com.grouptrack.shared.imports.GtHttpFile
import com.grouptrack.shared.imports.GtImportEnv
import com.grouptrack.shared.imports.GtTrailImport
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.osm.GtOsmExtract
import com.grouptrack.shared.osm.GtOsmImport
import com.grouptrack.shared.osm.GtOsmLedger
import com.grouptrack.shared.osm.GtOsmPlatform
import com.grouptrack.shared.osm.GtOsmStage
import com.grouptrack.shared.osm.GtPbfTags
import com.grouptrack.shared.settings.GtSettingsStore
import com.grouptrack.shared.state.GtQueueRow
import com.grouptrack.shared.state.GtStateData
import com.grouptrack.shared.state.GtStateDataQueue
import com.grouptrack.shared.state.GtStateDataRun
import com.grouptrack.shared.text.GtFmt
import com.grouptrack.shared.text.GtTime
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async   // OVERLAP-2026-11-02
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * HomeStateImportController — orchestrates the full home state import.
 *
 * ONE ENTRY POINT:
 *   HomeStateImportController.execute(context, geofabrikState)
 *
 * Builds a JSON manifest listing every source, loops through each,
 * dispatches by type (Geofabrik → download + extract + import workers;
 * catalog → TrailImporter.importByArea), updates the manifest at every
 * state change for recovery, and reports progress via StateFlow.
 *
 * RECOVERY: on restart, scan importsDir() for any manifest with
 * process_state == "in_progress" and resume from the first non-completed source.
 */

private const val TAG = "HomeStateImport"
private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
// WORDING-2026-09-13: \u26d4 WAS 7, WHICH PREDICTED ABOUT AN HOUR across nine
// sources. Utah -- 145,000 trails, the heaviest state there is -- finished in
// FIFTEEN MINUTES on Droid 2 today. \u26a0 Three predicts ~27: honest cover for a
// slow device or connection, without an hour-long warning in front of the first
// thing the product asks a new rider to do.
private const val MINUTES_PER_SOURCE = 3

// ── Progress data exposed to the UI ──────────────────────────────

data class ImportSourceProgress(
    val id: String,
    val name: String,
    val processType: String,        // "geofabrik_full_state" | "trails_list_area"
    val status: String,             // "pending" | "in_progress" | "completed" | "failed"
    val imported: Int = 0,
    // MANIFESTUI-2026-08-21: the recap five. -1 means NOT REPORTED by this source,
    // which is not the same as zero -- the UI must be able to say so.
    val processed: Int = -1,
    val selected: Int = -1,
    val dupes: Int = -1,
    val adds: Int = -1,
    val errors: Int = -1,
    val currentStep: String? = null, // "Downloading" | "Extracting" | "Importing" | "Cleanup"
    val stepDetail: String? = null,  // "47,200 of 112,000"
)

data class ImportProgress(
    val stateName: String,
    val totalSources: Int,
    val currentSourceIndex: Int,    // 0-based
    val sources: List<ImportSourceProgress>,
    val phase: String,              // "running" | "completed" | "failed"
    val elapsedMs: Long = 0,
) {
    val estimatedMinutesRemaining: Int
        get() = sources.count { it.processType != "fetch_file" && it.status != "completed" } * MINUTES_PER_SOURCE   // FETCHFIRST-2026-11-02: file rows are not sources
}

object HomeStateImportController {

    // CTRLSEAMS-2026-11-30: WHAT EACH PLATFORM SUPPLIES -- installed once at startup (Android: GtImportAndroid.kt installStateImportSeams,
    // called from MainActivity.onCreate; the iPad: GtIosPanels, beside IosRouteSeams.install). Each THROWS until installed
    // (TrailFilterState.pathProvider's rule): a missing install is loud, never a silent default.
    // Context parameters below are typed Any: the host's context, UNUSED in this file (the seams carry the platform) -- kept so
    // every caller reads unchanged until the screens move (step 4).
    private fun unset(n: String): Nothing = throw IllegalStateException("HomeStateImportController." + n + " not set by the platform")
    var env: () -> GtImportEnv = { unset("env") }
    var osm: () -> GtOsmPlatform = { unset("osm") }
    var io: () -> CoroutineDispatcher = { unset("io") }
    var queuePrefs: () -> GtSettingsStore = { unset("queuePrefs") }   // the queue's max-at-once (Android: the "state_data_queue" prefs)
    var stateRun: () -> GtStateDataRun = { unset("stateRun") }       // the rider's refresh answers (Android: StateData.Run)
    var spatialConn: () -> SQLiteConnection? = { unset("spatialConn") }
    var extConn: () -> SQLiteConnection? = { unset("extConn") }
    var trailImport: () -> GtTrailImport? = { unset("trailImport") }   // null = no database open (TrailImporter's dbFail)
    var osmImport: (String, (String) -> Unit) -> GtOsmImport? = { _, _ -> unset("osmImport") }
    var httpFile: () -> GtHttpFile = { unset("httpFile") }
    var dbDir: () -> String = { unset("dbDir") }
    var sleepMs: (Long) -> Unit = { unset("sleepMs") }               // the download retry's wait (Android: Thread.sleep)
    var certSkip: (String) -> Boolean = { unset("certSkip") }         // TEST-ONLY (CODE RULE 3): Android GtCertGuard.skip
    // PICKERSEAMS-2026-12-01 (Fred 07:41-07:50, method B): the import SCREENS' PRIMITIVES. The rules that use them are shared
    // (GeofabrikCatalog.detectHomeState, the picker's date pattern). The toast is not one: shared GtRouteLaunch.toast.
    var landBusy: () -> Boolean = { unset("landBusy") }                  // the public / private land job is running
    var lastFix: () -> DoubleArray? = { unset("lastFix") }               // the last known position [lat, lon]; null = none
    var geocoder: () -> com.grouptrack.shared.platform.GtGeocoder = { unset("geocoder") }   // THE geocoder (search, ride zip, home state)
    var localAt: (Long) -> com.grouptrack.shared.text.GtLocalTime = { unset("localAt") }   // epoch ms -> the device's local time
    private fun stage() = GtOsmStage(env(), osm())
    fun stateData() = GtStateData(env(), stage(), stateRun())   // PICKERMOVE-2026-12-01: public -- the picker screen asks the same object the import uses
    private fun ledger() = GtOsmLedger(env(), stage())
    private fun envFs(): FileSystem = env().files.fs
    /** The ONE state-data queue (Android's StateDataQueue front door points here). Stop closes the row's transfer on the io
     *  dispatcher, not the pressing thread -- 2.7e's Thread { abortDownload(row) } (STEP17G2E2F-2026-11-12). */
    val queueCore: GtStateDataQueue by lazy {
        GtStateDataQueue(io()) { r -> kotlinx.coroutines.CoroutineScope(io()).launch { abortDownload((r as ObjRow).o) } }
    }

    /**
     * CLASSIFYSTAGE-2026-09-03: step 8's manifest id.
     * ⚠ A source id can never collide with this because catalogue ids come from
     * the catalogue JSON and none of them start with an underscore.
     */
    const val CLASSIFY_STAGE_ID = "_classify"

    /**
     * RIDERTRAILS-2026-09-07: the rider-trail extraction's manifest id.
     * ⚠ Leading underscore for the same reason as the classify id -- catalogue
     * ids come from the catalogue JSON and none of them start with one, so a
     * source can never collide with this.
     */
    const val RIDER_STAGE_ID = "_ridertrails"
    private const val MARK = "AREASKIP-2026-10-24"
    /** AREASKIP-2026-10-24: what the last area run skipped because it was already imported whole ("" entries never). Read by the import screen. */
    @Volatile var lastSkipped: List<String> = emptyList()

    private val _progress = MutableStateFlow<ImportProgress?>(null)
    val downloadDetailFlow = MutableStateFlow<String?>(null)
    val progress: StateFlow<ImportProgress?> = _progress

    // ── IMPORTOWNER-2026-09-03: the import has an owner ──────────────
    //
    // ⛔ It did not. `HomeStatePickerScreen` launched it in a
    // rememberCoroutineScope(), so the work belonged to a SCREEN: dismissing
    // the screen orphaned the job instead of stopping it, and nothing at all
    // prevented a second import starting beside the first.
    //
    // ⭐ THE SCOPE LIVES HERE, on the singleton, so it outlives every
    // composable. SupervisorJob so one failed stage cannot cancel the rest.
    private val importScope by lazy {   // CTRLSEAMS-2026-11-30: lazy -- io() is installed at startup
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + io())
    }

    private var importJob: kotlinx.coroutines.Job? = null

    /** True while an import is in flight. Read it before offering to start one. */
    val isImporting: Boolean
        get() = importJob?.isActive == true

    /**
     * ⭐ CLAIM THE SLOT. Returns false if an import is already running, and the
     * caller must not start. ⚠ @Synchronized because two taps a few hundred ms
     * apart is exactly how 09-03 got two imports.
     */
    /** KILLEDIMPORT-2026-10-02: the state whose import the startup sweep found unfinished and stamped "killed".
     *  Non-null -> the gate opens the state picker even though trails exist, and the picker shows a banner.
     *  In memory only: set by this launch's sweep, cleared when a new import starts. */
    @Volatile var killedImportArea: String? = null

    /** CTRLMOVEFIX-2026-11-30: the gate's lock -- @Synchronized has no meaning off the JVM; GtLock is shared code's reentrant lock. */
    private val gateLock = GtLock()

    fun beginImport(): Boolean = gateLock.withLock {
        if (certSkip("home-state import (beginImport)")) false   // STEP15A-2026-11-08 cert mode (TEST-ONLY)
        else if (isImporting) false
        else {
            killedImportArea = null   // KILLEDIMPORT-2026-10-02: a new import answers the banner
            true
        }
    }

    /** Run [block] as THE import. Replaces the screen's scope.launch. */
    fun launchImport(block: suspend () -> Unit) {
        gateLock.withLock {   // CTRLMOVEFIX-2026-11-30
            importJob?.cancel()
            importJob = importScope.launch { block() }
        }
    }

    /**
     * ⭐ CANCEL THAT ACTUALLY CANCELS. On 09-03 Fred cancelled a New Hampshire
     * import and it downloaded a 67 MB PBF for eight more minutes -- cancel
     * dismissed the PANEL and never touched the work.
     * ⚠ Cooperative: the job stops at the next suspension point, so a download
     * already in flight finishes its current read. Seconds, not minutes.
     */
    fun cancelImport() {
        // CANCELFIX-2026-11-02 (Fred 18:51): while files are downloading, cancel through the data queue -- the run ends cleanly
        //  (record stamped failed, saved data moved back, the panel ends). A job cancel left the run with no ending at all.
        if (queueCore.active.value) {
            log.i { "CANCELFIX: import cancelled by request while files download -- through the data queue" }
            queueCore.cancelAll()
            return
        }
        val j = importJob
        if (j?.isActive == true) {
            log.i { "import cancelled by request" }
            j.cancel()
            _progress.value?.let { _progress.value = it.copy(phase = "failed") }   // CANCELFIX-2026-11-02: the panel ends
        }
        importJob = null
    }

    // ── Manifest I/O ─────────────────────────────────────────────

    /**
     * CLASSIFYSTAGE-2026-09-03: the manifest entry for a stage id.
     * ⚠ Returns an empty JSONObject rather than null if it is missing -- a
     * manifest written by an older build has no classify stage, and progress
     * reporting must not crash an import over a missing status line.
     */
    private fun findStage(sources: JSONArray, id: String): JSONObject {
        for (i in 0 until sources.length()) {
            val o = sources.optJSONObject(i) ?: continue
            if (o.optString("id") == id) return o
        }
        return JSONObject()
    }

    // LASTPATHS-2026-09-12: \u2b50 ctx is passed through to the accessor, which
    // remembers the first Context it is given -- the switch to app-private
    // storage needs one and these are object singletons.
    private fun importsDir(ctx: Any): File {
        val d = env().paths.dir("imports")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun manifestFile(ctx: Any, stateName: String): File =
        fileOf(importsDir(ctx), "import_${GtTime.local(env().clock.localNow(), "yyyy-MM-dd")}_${stateName.lowercase().replace(" ", "-")}_state.json")

    private fun writeManifest(file: File, manifest: JSONObject) {
        // OVERLAP-2026-11-02: download threads change their rows while this writes -- a write that meets a change is done again
        for (t in 1..5) {
            val text = try { manifest.toString(2) } catch (e: ConcurrentModificationException) { null }
            if (text != null) { MANIFEST_LOCK.withLock { file.writeText(text) }; return }
        }
        log.w { "OVERLAP: record not saved this time (rows changing) -- saved at the next change" }
    }
    private val MANIFEST_LOCK = GtLock()
    private const val MARK_OVERLAP = "OVERLAP-2026-11-02"

    // AREABUILD-2026-08-21B: takes the RUN's bbox and the state LIST. A state import
    // passes one state and its own corners; an area import passes the drawn box
    // and every state it touches. Nothing downstream can tell the difference.
    private fun buildManifest(
        areaType: String,
        areaLabel: String,
        bboxSouth: Double, bboxWest: Double, bboxNorth: Double, bboxEast: Double,
        states: List<GeofabrikState>,
        geofabrikProcess: String,
        catalogSourceIds: List<String>,
        catalogSourceNames: Map<String, String>,
        sources: JSONArray   // CTRLSEAMS-2026-11-30: the live rows -- held by the caller, written into the record's "sources" line
    ): JSONObject {
        val area = JSONObject().apply {
            put("type", areaType)
            put("state", areaLabel)
            // bbox order is W,S,E,N -- matches the existing file and the design spec.
            put("bbox", jarr(listOf(bboxWest, bboxSouth, bboxEast, bboxNorth)))
            put("states", jarr(states.map { it.parentState ?: it.name }.distinct()))
        }

        // Catalog sources first (rich data), Geofabrik last (sparse)
        for (sid in catalogSourceIds) {
            sources.put(JSONObject().apply {
                put("id", sid)
                put("name", catalogSourceNames[sid] ?: sid)
                put("process", "trails_list_area")
                put("status", "pending")
                put("imported", 0)
                // MANIFESTCOUNTS-2026-08-21: recap counters. selected = dupes + adds + errors.
                put("processed", 0)
                put("selected", 0)
                put("dupes", 0)
                put("adds", 0)
                put("errors", 0)
            })
        }

        // Geofabrik entries last (sparse data -- catalog sources enrich first).
        // AREABUILD-2026-08-21B: ONE ROW PER STATE the bbox touches. The execution loop
        // is unchanged -- it just sees N pending rows. Border trails arrive WHOLE
        // in both states' extracts and geom_hash collapses them, so overlap is
        // absorbed rather than duplicated (measured 07-28: 313 UT/AZ border trails,
        // all 313 hash-matching).
        for (gs in states) {
            sources.put(JSONObject().apply {
                put("id", "geofabrik_${gs.slug.replace("/", "_")}")
                put("name", "${gs.name} Open Source Maps")
                put("process", geofabrikProcess)
                put("slug", gs.slug)
                put("gpkg_url", gs.gpkgUrl)
                put("pbf_url", gs.pbfUrl)   // PBFURL-2026-08-30
                put("status", "pending")
                put("imported", 0)
                // MANIFESTCOUNTS-2026-08-21: recap counters. selected = dupes + adds + errors.
                put("processed", 0)
                put("selected", 0)
                put("dupes", 0)
                put("adds", 0)
                put("errors", 0)
            })
        }

        return JSONObject().apply {
            // MANIFESTCOUNTS-2026-08-21: stable per-run identifier. Field, not filename --
            // manifests written before this change have no id and must still read
            // as valid. Slug (not name) because California ships as two entries.
            // AREABUILD-2026-08-21B: areaLabel is already slug-safe (see executeArea).
            put("manifest_id", "${areaLabel.lowercase().replace(' ', '-')}-${iso8601Now()}")
            put("process_state", "in_progress")
            put("started_at", iso8601Now())
            put("completed_at", GtOrgJson.jsonNull)
            put("area", area)
            put("sources", sources)
        }
    }

    // ── The main entry point ─────────────────────────────────────

    /**
     * Execute the full home state import. Call from a coroutine scope.
     * Updates [progress] StateFlow throughout.
     * Returns true if all sources completed successfully.
     */
    // AREABUILD-2026-08-21B: STATE entry point -- unchanged for every existing caller.
    // A state import is an area import whose bbox happens to be a state's corners.
    suspend fun execute(context: Any, state: GeofabrikState): Boolean =
        executeRun(
            context,
            areaType = "state",
            areaLabel = state.name,
            bboxSouth = state.bboxSouth, bboxWest = state.bboxWest,
            bboxNorth = state.bboxNorth, bboxEast = state.bboxEast,
            states = listOf(state),
            geofabrikProcess = "geofabrik_full_state",
            pickedCatalog = emptySet(),   // AREAPICK-2026-10-24: read only by an AREA run -- a state run takes every source
            leftOut = emptyList()
        )

    /**
     * AREABUILD-2026-08-21B: AREA entry point. The rider draws a box; the caller
     * resolves the states with GeofabrikCatalog.findByBbox() and hands them here.
     *
     * ⚠ The states' own Geofabrik bboxes are the REFERENCE used to select them,
     * never the area imported. Utah's bbox clips corners of NV/AZ/CO/WY -- filtering
     * by it would pull ground the rider never drew. Every source filters by the
     * drawn bbox.
     */
    suspend fun executeArea(
        context: Any,
        bboxSouth: Double, bboxWest: Double, bboxNorth: Double, bboxEast: Double,
        states: List<GeofabrikState>,
        // AREAPICK-2026-10-24: the rider's list decides. [catalogIds] = the agency sources TICKED; [leftOut] = everything unticked,
        // named with why, for the run's "skipped" line. Not nullable: the one caller always has the list.
        catalogIds: Set<String>,
        leftOut: List<String>
    ): Boolean {
        // Slug-safe: this label becomes the manifest filename AND the manifest_id.
        val label = if (states.size == 1) "area-${states[0].slug}"
                    else "area-${states.size}-states"
        return executeRun(
            context,
            areaType = "bbox",
            areaLabel = label,
            bboxSouth = bboxSouth, bboxWest = bboxWest,
            bboxNorth = bboxNorth, bboxEast = bboxEast,
            states = states,
            geofabrikProcess = "geofabrik_area",
            pickedCatalog = catalogIds,
            leftOut = leftOut
        )
    }

    private suspend fun executeRun(
        context: Any,
        areaType: String,
        areaLabel: String,
        bboxSouth: Double, bboxWest: Double, bboxNorth: Double, bboxEast: Double,
        states: List<GeofabrikState>,
        geofabrikProcess: String,
        pickedCatalog: Set<String>,
        leftOut: List<String>
    ): Boolean =
        withContext(io()) {
            if (certSkip("home-state import (executeRun)")) return@withContext false   // STEP15A-2026-11-08 cert mode (TEST-ONLY)
            val startMs = env().clock.epochMs()
            log.i { ("Starting import: $areaLabel type=$areaType " +
                "states=${states.size} bbox S=$bboxSouth W=$bboxWest N=$bboxNorth E=$bboxEast") }
            // 1. Catalog sources intersecting the RUN's bbox
            var catalogSources = findCatalogSourcesInBbox(
                context, bboxSouth, bboxWest, bboxNorth, bboxEast
            )
            // AREASKIP-2026-10-24 (Fred 12:44): an AREA run skips a state already imported WHOLE -- all its trails exist already --
            // and a catalog source a whole-state import already loaded whole. A state run is never skipped (it is the re-import).
            // \u26a0 `states` itself is unchanged: step 8's Utah land check below still sees every state the box touches.
            // AREAPICK-2026-10-24: THE RIDER'S LIST DECIDES (it opens with whole-imported states unticked -- the AREASKIP rule as a
            // default). The states passed in are the ticked ones; the agency sources run only if ticked.
            val skipped = leftOut.toMutableList()
            val runStates = states
            if (areaType == "bbox") catalogSources = catalogSources.filter { it.first in pickedCatalog }
            if (skipped.isNotEmpty()) log.i { "$MARK: skipped ${skipped.joinToString("; ")}" }
            lastSkipped = skipped.toList()
            val catalogIds = catalogSources.map { it.first }
            val catalogNames = catalogSources.associate { it.first to it.second }
            // 2. Build and write the manifest -- the whole plan, before any of it runs
            val sourcesList = JSONArray()   // CTRLSEAMS-2026-11-30: the record's live rows
            val manifest = buildManifest(
                areaType, areaLabel,
                bboxSouth, bboxWest, bboxNorth, bboxEast,
                runStates, geofabrikProcess, catalogIds, catalogNames, sourcesList
            )
            manifest.put("skipped", jarr(skipped))
            // FETCHFIRST-2026-11-02: every file the run needs, one row each, FIRST -- fetched before anything is processed
            run {
                val rows = fileRows(context, areaType, bboxSouth, bboxWest, bboxNorth, bboxEast, runStates, catalogIds)
                val old = JSONArray(sourcesList)
                for (i in 0 until old.length()) rows.put(old.getJSONObject(i))
                sourcesList.clear(); sourcesList.addAll(rows)   // CTRLSEAMS-2026-11-30: the record's "sources" line is a view of this list
            }
            val mFile = manifestFile(context, areaLabel)
            writeManifest(mFile, manifest)

            // ⛔ CLASSIFYSTAGE-2026-09-03: STEP 8 HAD NO ENTRY OF ITS OWN.
            // Both its stages wrote progress into
            // sources.optJSONObject(sources.length() - 1) -- THE LAST SOURCE'S
            // RECORD -- so a failed classification landed in some other
            // source's progress and the manifest read as a complete import.
            // ⚠ That is exactly why 09-03 looked successful: seven sources
            // green, 145,942 trails loaded, NOTHING classified, and no record
            // anywhere saying so.
            // ⭐ Same shape as a source, so every reader that walks the array
            // sees it without changing -- and 2.7's resume can restart at it,
            // which it could never do for a stage the manifest did not know
            // about.
            // RIDEROUT-2026-10-24 (Fred 15:08): no "Trails from tracks" row -- an import does not read tracks (Map > Create trails from tracks).
            sourcesList.put(JSONObject().apply {
                put("id", CLASSIFY_STAGE_ID)
                put("name", "Classify trails")
                put("process", "classify_land_and_use")
                put("status", "pending")
                put("imported", 0)
                put("processed", 0)
                put("selected", 0)
                put("dupes", 0)
            })
            writeManifest(mFile, manifest)

            val sources = sourcesList
            val totalSources = sources.length()

            log.i { "Manifest: $totalSources sources, file=${mFile.name}" }

            // 3. Publish initial progress
            publishProgress(areaLabel, totalSources, sources, "running", startMs)

            // DATAQUEUE-2026-11-02 (Fred 11-02, cut 3): every FILE row through the state-data queue first -- N at a time, Stop / Retry
            //  per row, Cancel -- and processing starts only when every file is here. The saved files go into place first (side by side
            //  downloads cannot each do it).
            for (gs in runStates) stateData().restore(gs.slug)
            val fileRowsNow = (0 until totalSources).map { sources.getJSONObject(it) }.filter { it.optString("process") == "fetch_file" }
            // OVERLAP-2026-11-02 (Fred 17:30): the queue downloads ALONGSIDE the processing below -- an agency source starts as soon as
            //  its file is here; the OSM rows and step 8 wait for every file (Fred 17:33 "pause step 7 until all downloads are completed").
            var queueGaveUp = false   // CANCELFIX-2026-11-02: the queue was cancelled -- processing stops at the next row
            val queue = if (fileRowsNow.isEmpty()) null else {
                queueCore.load(queuePrefs())
                async {
                    val haveAll = queueCore.run(fileRowsNow.map { ObjRow(it) }, { row -> runFetch(context, (row as ObjRow).o) }) {
                        // rows change on the download threads: a save or publish that meets a change is simply done again next second
                        try { writeManifest(mFile, manifest) } catch (_: Exception) { }
                        try { publishProgress(areaLabel, totalSources, sources, "running", startMs) } catch (_: Exception) { }
                    }
                    try { stateData().writeRecords(fileRowsNow.map { GtStateData.Row(it.optString("state_slug"), it.optString("fetch_kind"), it.optString("name"), it.optString("dest"), it.optString("status")) }) } catch (e: Exception) { log.w { "DATAQUEUE record: ${e.message}" } }
                    if (!haveAll) queueGaveUp = true   // CANCELFIX-2026-11-02
                    haveAll
                }
            }
            /** OVERLAP-2026-11-02: wait until the file rows [need] picks are all here. False = the queue ended without them (Cancel). */
            suspend fun filesHere(need: (JSONObject) -> Boolean): Boolean {
                while (true) {
                    if (fileRowsNow.filter(need).all { it.optString("status") == "completed" }) return true
                    if (queue == null || !queue.isActive) return false
                    delay(1000L)
                }
            }
            var cancelled = false

            // 4. Loop through sources
            var allOk = true
            var dataMissing = ""   // FETCHFIRST-2026-11-02: the file row that failed; "" = all data here
            for (i in 0 until totalSources) {
                val src = sources.getJSONObject(i)
                if (src.getString("status") == "completed") continue
                // CLASSIFYSTAGE-2026-09-03: the classify stage IS tracked -- it
                // keeps its manifest entry, step 8 writes its status and counts,
                // and it appears in the summary. It is simply not a SOURCE the
                // download loop can run, so the loop passes over it.
                // STAGESKIP-2026-09-07: SKIP EVERY STAGE ENTRY, BY ID.
                // ⛔ This tested `process == "classify_land_and_use"`, which
                // handled exactly one stage. Adding the rider stage broke it:
                // the loop could not dispatch derive_rider_trails, logged
                // "Unknown process type", marked the row FAILED and carried on
                // -- and the stage then ran further down and succeeded. Two
                // green stages, two red rows, and COMPLETED WITH ERRORS on a
                // clean import.
                // ⭐ The id prefix is the durable test. Stage ids start with an
                // underscore; catalogue ids come from the catalogue JSON and
                // none of them do. A stage added later is skipped by
                // construction rather than by someone remembering this line.
                if (src.optString("id").startsWith("_")) continue
                // OVERLAP-2026-11-02: the queue fetches the file rows; a source waits only for ITS files, the OSM rows for every file
                if (src.optString("process") == "fetch_file") continue
                if (queueGaveUp) { cancelled = true; break }   // CANCELFIX-2026-11-02: cancelled -- no further sources
                val srcId = src.getString("id")
                // OSMWAIT-2026-12-01: an OSM row waits for ITS state's GeoPackage and PBF only (was: every file -- OVERLAP-2026-11-02)
                val need: (JSONObject) -> Boolean = when (src.getString("process")) {
                    "trails_list_area" -> { r -> r.optString("fetch_kind") == "agency" && r.optString("source_id") == srcId }
                    "geofabrik_full_state", "geofabrik_area" -> { r -> r.optString("state_slug") == src.optString("slug") &&
                        r.optString("fetch_kind") in setOf("gpkg", "pbf") }
                    else -> { _ -> true }
                }
                if (!fileRowsNow.filter(need).all { it.optString("status") == "completed" }) {
                    updateSourceStep(src, "Waiting for its download", null)
                    publishProgress(areaLabel, totalSources, sources, "running", startMs)
                    if (!filesHere(need)) { cancelled = true; break }
                }
                val stillDownloading = fileRowsNow.count { it.optString("status") != "completed" }
                if (stillDownloading > 0) log.i { "$MARK_OVERLAP: $srcId starts while $stillDownloading file(s) still downloading" }

                // Mark in_progress
                src.put("status", "in_progress")
                src.put("started_at", iso8601Now())
                writeManifest(mFile, manifest)
                publishProgress(areaLabel, totalSources, sources, "running", startMs)

                // AREAREFACTOR-2026-08-21A: runners take the run's bbox, not a state object.
                // AREABUILD-2026-08-21B: geofabrik_area routes to the SAME runner --
                // download and extract are identical (Geofabrik only ships whole
                // states); only the import filter differs, and that is the bbox.
                val ok = when (src.getString("process")) {
                    "geofabrik_full_state", "geofabrik_area" -> runGeofabrikSource(
                        context, src,
                        bboxSouth, bboxWest, bboxNorth, bboxEast)
                    "trails_list_area" -> runCatalogSource(
                        context, src,
                        bboxSouth, bboxWest, bboxNorth, bboxEast,
                        savedAgencyFiles(sources, src.getString("id")))   // FETCHFIRST-2026-11-02
                    "fetch_file" -> runFetch(context, src)   // FETCHFIRST-2026-11-02
                    else -> {
                        log.e { "Unknown process type: ${src.getString("process")}" }
                        false
                    }
                }

                if (ok) {
                    src.put("status", "completed")
                    src.put("completed_at", iso8601Now())
                } else {
                    src.put("status", "failed")
                    allOk = false
                }
                writeManifest(mFile, manifest)
                publishProgress(areaLabel, totalSources, sources, "running", startMs)
                // FETCHFIRST-2026-11-02 (Fred 11:49 "jobs cannot proceed until all data is here"): a file that could not be had stops the run
                if (!ok && src.getString("process") == "fetch_file") { dataMissing = src.getString("name"); break }
            }
            // OVERLAP-2026-11-02: step 8 only when every file is here; Cancel (or a file that cannot be had) ends the run, as before
            if (!cancelled && queue != null && !queue.await()) cancelled = true
            if (cancelled) {
                log.e { "DATAQUEUE: import cancelled before processing finished -- not every file is here" }
                manifest.put("process_state", "failed")
                manifest.put("completed_at", iso8601Now())
                writeManifest(mFile, manifest)
                publishProgress(areaLabel, totalSources, sources, "failed", startMs)
                for (gs in runStates) stateData().save(gs.slug)
                stateData().endRun()
                downloadDetailFlow.value = null
                return@withContext false
            }
            if (dataMissing.isNotEmpty()) {
                log.e { "FETCHFIRST: stopped before processing -- could not get: $dataMissing" }
                // FETCHFIX-2026-11-02: the OSM files the PBF row restored go back to states/<slug>/ -- not stranded in the working folder
                for (gs in runStates) stateData().save(gs.slug)
                manifest.put("process_state", "failed")
                manifest.put("completed_at", iso8601Now())
                writeManifest(mFile, manifest)
                publishProgress(areaLabel, totalSources, sources, "failed", startMs)
                downloadDetailFlow.value = null
                return@withContext false
            }

            // ── STEP8-2026-08-31 ──────────────────────────────────
            // RIDEROUT-2026-10-24 (Fred 15:08): the "Trails from tracks" step is gone from the import -- trails from tracks are made per
            // track when the track is added, written complete (rider, MOTORIZED, PUBLIC); Map > Create trails from tracks is the
            // full pass for tracks loaded before that.

            // STEP 8: land-ownership reclass. Utah only, and LAST -- it is BY
            // VALUE, not by source, so it must see every source's rows.
            //
            // ⛔ A CATEGORY, NOT A DELETION. Rows found to sit entirely on
            // private land KEEP their category and answer PRIVATE on
            // land_status. Nothing is removed; the rider filters on land.
            // ⚠ CORRECTED 09-07: this said such rows 'become "R - Residential
            // Roads"'. They have not since 08-31 -- OwnershipReclass says so in
            // as many words, because folding ownership into the category is what
            // destroyed 201 rows' identity.
            //
            // ⚠ NEVER FAILS THE IMPORT. Six sources may have imported
            // perfectly; a missing ownership file is not a reason to call the
            // run bad. run() returns -1 and we carry on.
            try {
                // OWNFETCH-2026-09-02: ⭐ FETCH THE OWNERSHIP DATA IF IT IS NOT
                // THERE. Until tonight this file existed on ONE DEVICE, put
                // there by hand -- so step 8 logged "no ownership data" and
                // skipped on every other phone, and nothing said why.
                // ⛔ Which meant land_status was NULL for every rider but Fred,
                // and the private-land filter had nothing to act on.
                // ⭐ A DIRECT URL, no token and no queued export: Fred found it
                // on the ArcGIS Hub download button, 78 MB, seconds to pull.
                // spatialRefId=4326 gives lat/lon, which is what the polygon
                // test expects -- ⚠ the layer is named "WM" (web mercator) and
                // WOULD arrive projected without it.
                // ⚠ ONLY WHEN ABSENT. It is state data that changes weekly at
                // most, and re-pulling 78 MB on every import buys nothing.
                // CLASSIFYLIFECYCLE-2026-09-07: announce the stage before any
                // of its work, exactly as a source does. ⚠ currentSourceIndex
                // looks for "in_progress"; without it the panel cannot tell
                // this row is live and it reads as never started.
                findStage(sources, CLASSIFY_STAGE_ID)?.apply {
                    put("status", "in_progress")
                    put("started_at", iso8601Now())
                }
                writeManifest(mFile, manifest)
                publishProgress(areaLabel, totalSources, sources, "running", startMs)

                // PRUNEUGRC-2026-11-02: step 8 no longer downloads the Utah UGRC ownership file, nor puts an empty one down for other
                //  states -- PAD-US replaces it. With no file step 8 still writes category and use, and land PUBLIC (CATEGORYALWAYS).
                // STEP8-2026-08-31: properties, not functions.
                val sDb = spatialConn()
                val eDb = extConn()
                if (sDb != null && eDb != null) {
                    updateSourceStep(
                        findStage(sources, CLASSIFY_STAGE_ID),
                        "Classifying roads", "reading land ownership")
                    // PADUSLAND-2026-11-02: the run's states' public / restricted land areas from their saved PAD-US zips (built once per
                    //  zip). New land data -> step 8 classifies EVERY trail; otherwise only the trails this import added (STEP8EMPTY).
                    val landRebuilt = try {
                        LandAreas.ensure(env(), sDb, runStates, { f, code -> stateData().landPages(f, code) }) { msg -> downloadDetailFlow.value = msg }
                    } catch (e: Exception) {
                        log.e { "PADUSLAND: land areas not built -- ${e::class.simpleName} ${e.message}" }; false
                    }
                    if (landRebuilt) log.i { "PADUSLAND: new land data -- step 8 classifies the new trails only (STEP8NEW-2026-12-01)" }
                    // OOMGUARD-2026-09-15: BACKSTOP. The heap guard in
                    // OwnershipReclass.loadRings should prevent this, but an
                    // OOM here must never take down the FIRST RUN -- this is the
                    // path every new user takes, and it crashed six of six.
                    // -1 is the EXISTING skipped sentinel, logged below as
                    // "step 8 skipped (no ownership data)", so a failure lands
                    // in the degraded path this stage was already built for.
                    // ⛔ Catching OutOfMemoryError is normally wrong. It is
                    // justified here because the work is OPTIONAL and ISOLATED
                    // and the alternative is a crash on launch. It is a
                    // backstop, not the fix -- streaming the read is the fix.
                    val changed = try {
                        withContext(io()) {
                            OwnershipReclass.run(sDb, eDb, onlyUnassigned = true) { done, total ->   /* STEP8NEW-2026-12-01: only the trails this import added (was !landRebuilt -- the whole map) */   // STEP8EMPTY-2026-10-24 / PADUSLAND-2026-11-02: every trail when the land data is new
                                downloadDetailFlow.value =
                                    "Classifying roads - $done of $total"
                            }
                        }
                    } catch (e: Error) {   /* CTRLSEAMS-2026-11-30: OutOfMemoryError on Android */
                        // STEP8PAGED-2026-10-23: a FAILURE, said as one (it was logged as "skipped (no ownership data)").
                        OwnershipReclass.lastError = "out of memory"
                        log.e(e) { "STEP8PAGED: step 8 FAILED -- out of memory. Trails keep no category/use/land from this run." }
                        -1
                    }
                    downloadDetailFlow.value = null
                    // ⭐ COMPLETED EVEN WHEN changed < 0. Skipping for want of an
                    // ownership file is a DEGRADED run, not a failed one -- the
                    // trails still carry their categories and the null-tolerant
                    // predicate keeps the map working. Reporting it as failed
                    // would send a rider chasing a problem they do not have.
                    // The count tells the two apart: 0 rows means it skipped.
                    if (changed < 0) allOk = false   // STEP8PAGED-2026-10-23: the run is COMPLETED WITH ERRORS
                    findStage(sources, CLASSIFY_STAGE_ID)?.apply {
                        put("status", if (changed < 0) "failed" else "completed")   // STEP8PAGED-2026-10-23: a failure is a failure
                        if (changed < 0) put("step_detail", "FAILED: " + OwnershipReclass.lastError)
                        put("completed_at", iso8601Now())
                        // CLASSIFYCOUNT-2026-09-07: ⛔ imported MUST STAY 0.
                        // "imported" means rows this stage BROUGHT INTO the
                        // table, and the panel SUMS it across every row for the
                        // grand total. Classify brings in nothing -- it
                        // recategorises rows that already exist -- so writing
                        // the count here made the total exactly double:
                        // 147,836 trails reported as 295,672.
                        // "processed" is the right field: rows worked on, not
                        // summed, and still enough to tell a classify that ran
                        // from one that skipped for want of an ownership file.
                        put("imported", 0)
                        put("processed", if (changed > 0) changed else 0)
                    }
                    writeManifest(mFile, manifest)
                    publishProgress(areaLabel, totalSources, sources, "running", startMs)
                    when {
                        changed < 0 -> log.e { "step 8 FAILED: " + OwnershipReclass.lastError }   // STEP8PAGED-2026-10-23
                        changed == 0 -> log.i { "step 8: nothing reclassified" }
                        // ⚠ CORRECTED 09-07: this said "-> residential". Nothing
                        // has become residential since 08-31 -- land_status is
                        // its own field, and a private road KEEPS its category.
                        // A log line read while diagnosing must not describe
                        // behaviour that was deliberately removed.
                        else -> log.i { "step 8: $changed trail(s) classified" }
                    }
                } else {
                    // ⚠ THIS one is a real failure, unlike the missing-file case
                    // above: with no database nothing was classified and nothing
                    // can be. Recorded so the row does not sit at pending.
                    log.w { "step 8 skipped: databases unavailable" }
                    findStage(sources, CLASSIFY_STAGE_ID)?.put("status", "failed")
                    writeManifest(mFile, manifest)
                    publishProgress(areaLabel, totalSources, sources, "running", startMs)
                }
            } catch (e: Exception) {
                // Housekeeping must never block a completed import.
                log.e { "step 8 failed, import stands: ${e.message}" }
                try {
                    findStage(sources, CLASSIFY_STAGE_ID)?.put("status", "failed")
                    writeManifest(mFile, manifest)
                    publishProgress(areaLabel, totalSources, sources, "running", startMs)
                } catch (_: Exception) { }
                downloadDetailFlow.value = null
            }

            // 5. Mark manifest complete
            manifest.put("process_state", if (allOk) "completed" else "completed")
            manifest.put("completed_at", iso8601Now())
            writeManifest(mFile, manifest)
            publishProgress(areaLabel, totalSources, sources,
                if (allOk) "completed" else "failed", startMs)

            stateData().endRun()   // DATAQUEUE-2026-11-02: the refresh asked for this run is done
            log.i { ("Home state import ${if (allOk) "COMPLETED" else "COMPLETED WITH ERRORS"} " +
                "for ${areaLabel} in ${(env().clock.epochMs() - startMs) / 1000}s") }
            allOk
        }

    // ── Geofabrik source: download → extract → import → cleanup ──

    // AREAREFACTOR-2026-08-21A: `state` removed. A multi-state area run has no single
    // state -- each Geofabrik row IS its own state, and its slug/url/name already
    // live on the row. The bbox is a property of the RUN, so it is passed in.
    private suspend fun runGeofabrikSource(
        context: Any, src: JSONObject,
        bboxSouth: Double, bboxWest: Double, bboxNorth: Double, bboxEast: Double
    ): Boolean {
        val slug = src.getString("slug")
        val gpkgUrl = src.getString("gpkg_url")
        val pbfUrl = src.getString("pbf_url")   // PBFDL-2026-08-30

        // ── PBFDL-2026-08-30 ──────────────────────────────────────────────
        // Step 1a: the PBF, FIRST and on its own.
        //
        // WHY FIRST: it is the smaller file (~167 MB vs ~332 MB) and it carries
        // the NEW capability -- the access tags (ohv, motor_vehicle, access,
        // 4wd_only) that Geofabrik's shapefile-derived GeoPackage drops
        // entirely. A wrong catalogue row therefore fails at 167 MB rather
        // than after half a gigabyte.
        //
        // WHY NOT CONCURRENT: both report through downloadDetailFlow, so two
        // at once interleave into one string and the rider watches two
        // counters fight over the same line.
        // STATEDATA-2026-11-02: the state's saved downloads (states/<slug>/) move into the working folder first -- the exists()
        //  checks below then skip both downloads. A refresh the rider asked for deletes them instead and the run downloads.
        // FETCHFIRST-2026-11-02: StateData.restore now runs in the PBF file row, before this; the files are here already and the
        //  exists() checks below skip the downloads. They stay as a backstop only.
        updateSourceStep(src, "Downloading tags", pbfUrl)
        val pbfFile = stage().pbfFor(slug)
        if (!pbfFile.exists()) {
            val okPbf = downloadFile(pbfUrl, pbfFile, src)
            if (!okPbf) {
                log.e { "PBF download failed for $slug" }
                return false
            }
        }
        // ⚠ VERIFIED HERE, unlike the zip. stageOf() checks both on the next
        // derivation, but a truncated PBF would otherwise reach the tag pass,
        // which would classify from a partial tag set and report success --
        // the failure class that marked three FAILED runs as imported on
        // 07-27. Delete it so the retry starts clean.
        if (!stage().verifyPbf(pbfFile)) {
            log.e { "PBF failed verification for $slug, removing: ${pbfFile.name}" }
            pbfFile.delete()
            return false
        }
        downloadDetailFlow.value = null
        log.i { "PBF complete: ${pbfFile.name} (${pbfFile.length() / 1_048_576} MB)" }

        // Step 1b: Download the GeoPackage
        updateSourceStep(src, "Downloading", "$gpkgUrl")
        val zipFile = stage().zipFor(slug)
        if (!zipFile.exists()) {
            val ok = downloadFile(gpkgUrl, zipFile, src) || gpkgFallback(gpkgUrl, zipFile, src)   // GPKGFALLBACK-2026-12-08
            if (!ok) {
                log.e { "Download failed for $slug" }
                return false
            }
        }
        downloadDetailFlow.value = null
        log.i { "Download complete: ${zipFile.name} (${zipFile.length() / 1_048_576} MB)" }

        // ── TAGPASS-2026-08-30 ────────────────────────────────────────────
        // Step 1c: read the PBF into the interim tag table.
        //
        // ⭐ SYNCHRONOUS AND VISIBLE, not a worker (Fred 08-30): a background
        // job nobody can watch is one a rider doubts and force-quits, and a
        // force-quit mid-parse leaves a half-written artifact. The extract
        // uses a worker because it is short; a 167 MB parse is not.
        //
        // ⚠ THE DEAD STRETCH IS THE FILE LAYOUT. PBF stores every node before
        // any way, so ROWS stays at 0 for most of the run -- measured on Utah:
        // 3,400 blocks with 0 ways, then 2.1M ways in the last ~80. The line
        // therefore reports WAYS WALKED too, which moves immediately.
        val tagsFile = stage().tagsFor(slug)
        if (!stage().verifyTags(tagsFile)) {
            updateSourceStep(src, "Reading permissions", "starting")
            val builtRows = withContext(io()) {
                GtPbfTags.build(envFs(), pbfFile, tagsFile, { env().clock.epochMs() }) { waysWalked, rowsWritten ->
                    downloadDetailFlow.value =
                        "Reading trail permissions - " +
                            "${waysWalked / 1000}k ways read, $rowsWritten kept"
                }
            }
            downloadDetailFlow.value = null
            if (builtRows <= 0) {
                // ⛔ build() already removed its own output. Fail the source
                // rather than let the join run on a partial tag set.
                log.e { "Tag pass failed for $slug (rows=$builtRows)" }
                return false
            }
            log.i { "Tag pass complete for $slug: $builtRows rows" }
        } else {
            log.i { "Tag table already present for $slug, skipping tag pass" }
        }

        // Step 2: Create the ledger (required before setPendingImport)
        ledger().create(
            slug,
            GtOsmStage.displayName(slug),
            "Geofabrik ${src.optString("name", slug)} (auto download)",
            ledger().priorImports(slug)
        )
        log.i { "Ledger created for $slug" }

        // Step 3: Extract
        updateSourceStep(src, "Extracting", null)
        // INPROCESS-2026-10-02: run the extract directly -- no background job to strand.
        val extractOk = try {
            GtOsmExtract(env(), osm(), slug) { raw -> progressDetail(raw)?.let { downloadDetailFlow.value = it } }
                .doWork() is GtOsmExtract.Result.Success
        } finally {
            downloadDetailFlow.value = null
        }
        if (!extractOk) {
            log.e { "Extract failed for $slug" }
            return false
        }

        // Step 4: Set pending bbox AFTER extract (extract may init the ledger)
        // AREAREFACTOR-2026-08-21A: the RUN's bbox, not the state's. For a state import these
        // are the same four numbers. For an area import they are the drawn box --
        // which is the whole point: a state's Geofabrik bbox clips neighbouring
        // states' corners and would pull ground the rider never drew.
        val bbox = doubleArrayOf(bboxSouth, bboxWest, bboxNorth, bboxEast)
        // AREABUILD-2026-08-21B: the scope must match the row. Telling the OSM worker
        // "state" on an area row would invite it to treat the run as whole-state.
        val scope = if (src.optString("process") == "geofabrik_area") "area" else "state"
        ledger().setPendingImport(slug, scope, bbox)
        log.i { ("setPendingImport for $slug: bbox " +
            "S=$bboxSouth W=$bboxWest N=$bboxNorth E=$bboxEast") }

        // Step 5: Import
        updateSourceStep(src, "Importing", null)
        // INPROCESS-2026-10-02: run the import directly -- no background job to strand.
        val importOk = try {
            osmImport(slug) { raw -> progressDetail(raw)?.let { downloadDetailFlow.value = it } }
                ?.doWork() is GtOsmImport.Result.Success   // null = no database: fails, as 2.7e's front door
        } finally {
            downloadDetailFlow.value = null
        }
        if (!importOk) {
            log.e { "Import failed for $slug" }
            return false
        }

        // Read imported count from the ledger
        val ledger = ledger().read(slug)
        val imports = ledger?.optJSONArray("imports")
        if (imports != null && imports.length() > 0) {
            val last = imports.getJSONObject(imports.length() - 1)
            val count = last.optInt("inserted", 0) + last.optInt("updated", 0)
            src.put("imported", count)
            // MANIFESTCOUNTS-2026-08-21: the recap five from the OSM ledger.
            // -1 means NOT REPORTED by this ledger, which is not the same as
            // zero. The recap must be able to say "not reported" rather than
            // claim a clean run it cannot vouch for.
            val gAdds    = last.optInt("inserted", -1)
            val gDropped = last.optInt("dropped", -1)
            val gAliased = last.optInt("aliased", -1)
            val gErrors  = last.optInt("errors", -1)
            val gFound   = last.optInt("found", -1)
            val gDupes   = if (gDropped < 0 && gAliased < 0) -1
                           else maxOf(gDropped, 0) + maxOf(gAliased, 0)
            src.put("processed", gFound)
            // Whole-state import applies no out-of-area cut, so nothing is
            // rejected: selected == processed. The BY AREA path must override
            // this when it lands -- there, selected is the bbox result.
            src.put("selected", gFound)
            src.put("dupes", gDupes)
            src.put("adds", gAdds)
            src.put("errors", gErrors)
            src.put("points", last.optInt("points_inserted", -1))   // AREASKIP-2026-10-24: points added, for the counts by state
        }

        // Step 5: Cleanup
        updateSourceStep(src, "Cleanup", null)
        stateData().save(slug)   // STATEDATA-2026-11-02: keep the verified PBF + zip for the next pull, then clear as before
        stage().discardState(slug)

        return true
    }

    // ── Catalog source: importByArea (existing function) ─────────

    // AREAREFACTOR-2026-08-21A: `state` removed -- this path only ever wanted the bbox.
    private suspend fun runCatalogSource(
        context: Any, src: JSONObject,
        bboxSouth: Double, bboxWest: Double, bboxNorth: Double, bboxEast: Double,
        saved: List<File>   // FETCHFIRST-2026-11-02: the source's saved pages per state; empty = none fetched -> the web, as before
    ): Boolean {
        val sourceId = src.getString("id")
        updateSourceStep(src, "Importing", null)

        return try {
            val results = withContext(io()) {   // CTRLSEAMS-2026-11-30: TrailImporter's front door inline -- the shared importer, or its dbFail
                val ti = trailImport()
                if (ti == null) listOf(GtTrailImport.ImportResult(sourceId, 0, 0, 1, "DB not available"))
                else if (saved.isNotEmpty()) ti.importSavedByArea(sourceId, saved, bboxSouth, bboxWest, bboxNorth, bboxEast)   // FETCHFIRST-2026-11-02
                else ti.importByArea(listOf(sourceId), bboxSouth, bboxWest, bboxNorth, bboxEast)
            }
            val total = results.sumOf { it.inserted }
            src.put("imported", total)
            // MANIFESTCOUNTS-2026-08-21: the recap five, straight off ImportResult --
            // TrailImporter already computes every one of these and discards
            // all but `inserted`. processed = the whole tally; `rejected` is
            // out-of-area, so selected is processed minus rejected.
            val pDropped  = results.sumOf { it.dropped }
            val pAliased  = results.sumOf { it.aliased }
            val pSkipped  = results.sumOf { it.skipped }
            val pRejected = results.sumOf { it.rejected }
            val pErrors   = results.sumOf { it.errors }
            val pProcessed = total + pDropped + pAliased + pSkipped + pRejected + pErrors
            src.put("processed", pProcessed)
            src.put("selected", pProcessed - pRejected)
            src.put("dupes", pDropped + pAliased + pSkipped)
            src.put("adds", total)
            src.put("errors", pErrors)
            log.i { "Catalog source $sourceId: $total records" }
            true
        } catch (e: Exception) {
            log.e(e) { "Catalog source $sourceId failed" }
            false
        }
    }

    // ── Find catalog sources that intersect the state bbox ───────

    /** AREASKIP-2026-10-24: every import JSON on the tablet -- imports/ and imports/history/ -- that has a sources list. */
    fun importRecords(ctx: Any): List<JsonObject> {   // CTRLSEAMS-2026-11-30: records read-only, as kotlinx JsonObject
        val dir = importsDir(ctx)
        val files = (dir.listFiles { f -> f.isFile && f.extension == "json" } ?: emptyArray()).toList() +
            (fileOf(dir, "history").listFiles { f -> f.isFile && f.extension == "json" } ?: emptyArray()).toList()
        return files.mapNotNull { f ->
            try { (GtOrgJson.parse(f.readText()) as JsonObject).takeIf { it.optJSONArray("sources") != null } } catch (e: Exception) { null }
        }
    }

    /** AREASKIP-2026-10-24: the date an import finished (or started), yyyy-mm-dd. */
    fun manifestDate(m: JsonObject): String {
        val c = m.optString("completed_at", "")
        return (if (c.isEmpty() || c == "null") m.optString("started_at", "") else c).take(10)
    }

    /** AREASKIP-2026-10-24: slug -> the newest WHOLE-STATE import whose Open Source Maps row for that slug completed. */
    /** AREAPICK-2026-10-24: slug -> the date its whole-state import finished -- the list opens with these unticked. */
    fun wholeImportedDates(ctx: Any): Map<String, String> = wholeStateImports(ctx).mapValues { manifestDate(it.value) }

    private fun wholeStateImports(ctx: Any): Map<String, JsonObject> {
        val out = HashMap<String, JsonObject>()
        for (m in importRecords(ctx).sortedBy { it.optString("started_at", "") }) {
            if (m.optJSONObject("area")?.optString("type") != "state") continue
            val srcs = m.optJSONArray("sources") ?: continue
            for (i in 0 until srcs.length()) {
                val o = srcs.optJSONObject(i) ?: continue
                if (o.has("slug") && o.optString("status") == "completed") out[o.optString("slug")] = m
            }
        }
        return out
    }

    /** LANDSYNC-2026-11-02: every state slug this tablet imported, whole or by area (its OSM row completed), from the import records. */
    fun importedSlugs(ctx: Any): Set<String> {
        val out = HashSet<String>()
        for (m in importRecords(ctx)) {
            val srcs = m.optJSONArray("sources") ?: continue
            for (i in 0 until srcs.length()) {
                val o = srcs.optJSONObject(i) ?: continue
                if (o.optString("id").startsWith("geofabrik_") && o.has("slug") && o.optString("status") == "completed") out.add(o.optString("slug"))
            }
        }
        return out
    }

    /** AREAPICK-2026-10-24: the agency sources an area's list shows -- the same catalog and overlap test the run uses. */
    fun areaCatalogSources(ctx: Any, s: Double, w: Double, n: Double, e: Double): List<CatalogSource> = try {
        loadSourceCatalog { env().platform.readAsset("trail_sources.json") }.filter { src ->
            src.status != "display_only_not_queryable" &&
                src.boundaryN >= s && src.boundaryS <= n && src.boundaryE >= w && src.boundaryW <= e
        }
    } catch (ex: Exception) { log.e(ex) { "area catalog failed" }; emptyList() }

    private fun findCatalogSourcesInBbox(
        context: Any,
        south: Double, west: Double, north: Double, east: Double
    ): List<Pair<String, String>> {
        // Uses the same loadSourceCatalog + bbox overlap filter as
        // ConvoyTrailSourceScreen:369 — same catalog, same check.
        return try {
            val all = loadSourceCatalog { env().platform.readAsset("trail_sources.json") }
            all.filter { src ->
                src.status != "display_only_not_queryable" &&
                src.boundaryN >= south && src.boundaryS <= north &&
                src.boundaryE >= west && src.boundaryW <= east
            }.map { it.id to it.name }
        } catch (e: Exception) {
            log.e(e) { "Failed to query catalog sources" }
            emptyList()
        }
    }

    // ── HTTP download ────────────────────────────────────────────

    /**
     * OWNFETCH-2026-09-02: retry with backoff, and a redirect DEPTH LIMIT.
     *
     * ⛔ Geofabrik has failed THREE times in one evening -- twice on the network
     * and once when a crash killed the process mid-transfer -- and each failure
     * silently skipped everything downstream, including step 8. There was no
     * retry at all; one bad moment lost a twenty-minute import.
     * ⚠ And the redirect follow was UNBOUNDED recursion. A server that redirects
     * to itself would have blown the stack.
     */
    /**
     * OWNFETCH-2026-09-02: SITLA surface land ownership, from the UGRC hub.
     * ⚠ THE ITEM ID IS UTAH'S. A second state needs its own id, so this belongs
     * in the source catalogue eventually rather than as a constant here. It is
     * a constant tonight because one URL closes the loop and the catalogue
     * change is a bigger edit.
     */
    // ── FETCHFIRST-2026-11-02: the file rows ─────────────────────────────
    //
    // Fred 11-02 12:02-12:03: "move all [downloads] up front ... single threaded ... each pull should existence check its data and pull
    // if it is not there" / "each file not each step needs to be identified ... when we queue we will queue each item".
    // One row per FILE, state . source . file, process "fetch_file". Keys: fetch_kind (pbf | gpkg | land | ownership | agency),
    // state_slug (NOT "slug" -- a row with "slug" counts as a whole-state import), url, dest, and for agency source_id + bbox.

    private fun fileRow(id: String, name: String, kind: String, slug: String, url: String, dest: File): JSONObject = JSONObject().apply {
        put("id", "file:$id"); put("name", name); put("process", "fetch_file"); put("fetch_kind", kind)
        put("state_slug", slug); put("url", url); put("dest", dest.path); put("status", "pending")
    }

    private fun fileRows(
        context: Any, areaType: String,
        s: Double, w: Double, n: Double, e: Double,
        states: List<GeofabrikState>, catalogIds: List<String>
    ): JSONArray {
        val rows = JSONArray()
        val landDone = HashSet<String>()
        for (gs in states) {
            rows.put(fileRow("${gs.slug}:pbf", "${gs.name} · OSM trails & tags (PBF)", "pbf", gs.slug, gs.pbfUrl,
                stage().pbfFor(gs.slug)))
            rows.put(fileRow("${gs.slug}:gpkg", "${gs.name} · OSM map data (GeoPackage zip)", "gpkg", gs.slug, gs.gpkgUrl,
                stage().zipFor(gs.slug)))
            // PADUSSVC-2026-11-02: PAD-US from the USGS service -- one row per state, by its two-letter code (no per-state link)
            if (gs.landCode.isNotEmpty() && landDone.add(gs.landCode)) {
                val folder = gs.parentState?.lowercase()?.replace(' ', '-') ?: gs.slug   // California's halves share states/california
                rows.put(fileRow("${gs.landCode}:padus", "${gs.parentState ?: gs.name} · PAD-US public lands (USGS)", "land",
                    folder, LandAreas.SERVICE, stateData().landPages(folder, gs.landCode)).apply { put("land_code", gs.landCode) })
            }
        }
        // PRUNEUGRC-2026-11-02: the Utah UGRC land ownership row is gone -- PAD-US (the "land" row above) replaces it
        if (catalogIds.isNotEmpty()) {
            // A whole-state run fetches each agency source for that state; an area run for every state the area touches.
            // Each (source, state) is fetched ONCE for the whole state and saved; the import then keeps only what is inside the run's area.
            val agencyStates = if (areaType == "state") states else
                GeofabrikCatalog.load { env().platform.readAsset("geofabrik_states.json") }.filter { it.intersectsBbox(s, w, n, e) }
            val cat = try { loadSourceCatalog { env().platform.readAsset("trail_sources.json") }.associateBy { it.id } } catch (ex: Exception) { emptyMap() }
            for (sid in catalogIds) {
                val c = cat[sid] ?: continue
                for (gs in agencyStates) {
                    if (c.boundaryN < gs.bboxSouth || c.boundaryS > gs.bboxNorth || c.boundaryE < gs.bboxWest || c.boundaryW > gs.bboxEast) continue
                    // AGENCYHOME-2026-12-01: a STATE source is fetched only for its own state (rectangles of neighbours always touch)
                    if (c.scope == "state") { val base = gs.name.removeSuffix(" North").removeSuffix(" South")
                        if (!c.name.contains(base) && !c.agency.contains(base)) continue }
                    rows.put(fileRow("${gs.slug}:agency:$sid", "${gs.name} · ${c.name} (agency)", "agency", gs.slug, "",
                        stateData().agencyFile(gs.slug, sid)).apply {
                        put("source_id", sid)
                        put("bbox", jarr(listOf(gs.bboxWest, gs.bboxSouth, gs.bboxEast, gs.bboxNorth)))   // CTRLSEAMSFIX-2026-11-30
                    })
                }
            }
        }
        log.i { "FETCHFIRST: ${rows.length()} file row(s)" }
        return rows
    }

    /** FETCHFIRST-2026-11-02: an agency source's saved page files, from its file rows. */
    private fun savedAgencyFiles(sources: JSONArray, sourceId: String): List<File> =
        (0 until sources.length()).map { sources.getJSONObject(it) }
            .filter { it.optString("fetch_kind") == "agency" && it.optString("source_id") == sourceId && it.optString("status") == "completed" }
            .map { fileOf(it.getString("dest")) }
            .filter { it.exists() }

    private fun savedRow(row: JSONObject, f: File): Boolean {
        updateSourceStep(row, "Saved on tablet", "${f.length() / 1_048_576} MB")
        log.i { "FETCHFIRST ${row.optString("name")}: saved on tablet -- no download" }
        return true
    }

    /** STOPNOW-2026-11-02: each downloading row's open connection (rows are compared by identity -- JSONObject has no equals). */
    private val connLock = GtLock()   // CTRLSEAMS-2026-11-30: ConcurrentHashMap -> a HashMap under GtLock (rows compared by identity, as before)
    private val liveConns = HashMap<JSONObject, GtAbort>()   // FILEHTTPROUTE-2026-11-30: the transfer's abort

    /** STOPNOW-2026-11-02: close [row]'s connection -- a read waiting on a slow or dead network ends at once. */
    fun abortDownload(row: JSONObject) {
        val a = connLock.withLock { liveConns.remove(row) } ?: return   // FILEHTTPROUTE-2026-11-30
        try { a.abort() } catch (_: Exception) { }
    }

    /** DATAQUEUE-2026-11-02: the file passes the check its kind gets when it is downloaded. */
    private fun goodFile(kind: String, f: File): Boolean = when (kind) {
        "pbf" -> stage().verifyPbf(f)
        "gpkg" -> stage().verifyZip(f)
        "land" -> f.length() > 10_000L   // PADUSSVC-2026-11-02: the service pages
        else -> true
    }

    /** FETCHFIRST-2026-11-02: one file row -- saved on the tablet, or downloaded now. */
    private fun runFetch(context: Any, row: JSONObject): Boolean {
        val kind = row.getString("fetch_kind")
        val slug = row.optString("state_slug")
        val url = row.optString("url")
        val dest = fileOf(row.getString("dest"))
        // DATAQUEUE-2026-11-02: "Download fresh data" (or REFRESH on the 6-month question) -- download over the saved copy, which is
        //  replaced only when the new file is complete (the downloader writes .tmp / .part and renames)
        val force = stateData().isRefresh(slug)
        val ok = try {
            when (kind) {
                "pbf" -> {
                    // DATAQUEUE-2026-11-02: StateData.restore ran for every state before the queue started
                    if (!force && dest.exists() && stage().verifyPbf(dest)) savedRow(row, dest)
                    else { updateSourceStep(row, "Downloading", null); downloadFile(url, dest, row) && stage().verifyPbf(dest) }
                }
                "gpkg" -> if (!force && dest.exists() && stage().verifyZip(dest)) savedRow(row, dest)
                    else { updateSourceStep(row, "Downloading", null)
                        (downloadFile(url, dest, row) || gpkgFallback(url, dest, row)) && stage().verifyZip(dest) }   // GPKGFALLBACK-2026-12-08
                "land" -> if (!force && dest.exists() && dest.length() > 10_000L) savedRow(row, dest)   // PADUSSVC-2026-11-02
                    else {
                        updateSourceStep(row, "Downloading", null)
                        val okL = LandAreas.fetchState(env().http, envFs(), row.optString("land_code"), dest, { row.optBoolean("_stop") }) { pages, got, expected ->
                            row.put("step_detail", "page $pages \u00b7 " + GtFmt.d(got) + " of " + GtFmt.d(expected) + " areas")
                        }
                        // the old ScienceBase zip is no longer used -- removed once the service file is complete
                        if (okL) dest.parentFile?.listFiles { f -> f.name.startsWith("padus_state_") && f.name.endsWith(".zip") }
                            ?.forEach { log.i { "PADUSSVC: old zip removed ${it.name}: ${it.delete()}" } }
                        okL
                    }
                "agency" -> if (!force && dest.exists()) savedRow(row, dest)   // an empty file is a real answer: nothing in this state
                    else {
                        updateSourceStep(row, "Downloading", null)
                        val b = row.getJSONArray("bbox")
                        trailImport()?.fetchSourceToFile(row.getString("source_id"),
                            b.getDouble(1), b.getDouble(0), b.getDouble(3), b.getDouble(2), dest,
                            wait = { ms -> sleepMs(ms) }, onPage = { pages, feats, expected ->   // NETWAIT-2026-12-01: ride out a network blip
                            if (row.optBoolean("_stop")) throw okio.IOException("stopped by the rider")   // DATAQUEUE-2026-11-02
                            val d = if (pages < 0) "No internet answer \u2014 waiting to try again \u00b7 " + GtFmt.d(feats) + " trails so far" else "page $pages · " + (if (expected >= 0) GtFmt.d(feats) + " of " + GtFmt.d(expected) + " trails" else GtFmt.d(feats) + " trails")   // FETCHFIX-2026-11-02
                            row.put("step_detail", d); downloadDetailFlow.value = d
                        }) ?: false   // no database: 2.7e's front door answered false
                    }
                else -> { log.e { "FETCHFIRST: unknown file kind $kind" }; false }
            }
        } catch (e: Exception) {
            log.e { "FETCHFIRST ${row.optString("name")}: ${e::class.simpleName} ${e.message}" }; false
        }
        downloadDetailFlow.value = null
        if (ok && row.optString("current_step") != "Saved on tablet") updateSourceStep(row, "Downloaded", "${dest.length() / 1_048_576} MB")
        if (!ok) updateSourceStep(row, "FAILED", "could not download")
        // FETCHFIX-2026-11-02: a file that failed its check is not left behind to look like data (12:19: a 4 KB HTML page as the PAD-US zip)
        // DATAQUEUE-2026-11-02: only a file that FAILS its check is removed -- a failed or stopped REFRESH keeps the good old copy
        if (!ok && dest.exists() && !goodFile(kind, dest)) dest.delete()
        log.i { "FETCHFIRST ${row.optString("name")}: " + if (ok) "ready (${dest.length() / 1_048_576} MB)" else "FAILED" }
        return ok
    }

    // PRUNEUGRC-2026-11-02: fetchUtahOwnership + OWNERSHIP_URL removed -- the UGRC land ownership file is no longer downloaded.

    private fun downloadFile(
        urlStr: String, dest: File, activeSrc: JSONObject? = null,
        attempt: Int = 1, depth: Int = 0,
    ): Boolean {
        if (depth > 5) {
            log.e { "Download: too many redirects for $urlStr" }
            return false
        }
        val ok = downloadOnce(urlStr, dest, activeSrc, depth)
        if (ok) return true
        if (activeSrc != null && activeSrc.optBoolean("_stop")) return false   // DATAQUEUE-2026-11-02: stopped by the rider -- no retry
        if (activeSrc != null && activeSrc.optBoolean("_moved")) return false   // DLGUARD-2026-12-01: a moved file stays moved -- no retry
        // ⭐ 3 attempts, 2s then 8s. Long enough to outlast a dropped handover
        // or a moment of no signal; short enough that a genuinely dead URL does
        // not hold the import for a minute.
        if (attempt >= 3) {
            log.e { "Download: giving up on $urlStr after $attempt attempts" }
            return false
        }
        val wait = if (attempt == 1) 2000L else 8000L
        log.w { "Download: attempt $attempt failed, retrying in ${wait}ms" }
        try { sleepMs(wait) } catch (_: Exception) { return false }   // CTRLSEAMS-2026-11-30: the platform's wait
        return downloadFile(urlStr, dest, activeSrc, attempt + 1, depth)
    }

    /**
     * GPKGFALLBACK-2026-12-08 (Fred 21:12): Geofabrik's "<state>-latest-free.gpkg.zip" link can point at a dated file that is no
     * longer there (12-08: every US state -> <state>-261130-free.gpkg.zip, 404 -- published 30 Nov, downloaded 1 Dec, then
     * pruned). Only after the "latest" download has FAILED: read the state's folder (GtHttp.get, the existing primitive) and
     * collect the date stamps it names -- dated GeoPackages where the page lists them (Utah), the dated daily PBFs where it does
     * not (New Hampshire's index lists no GeoPackage at all; 12-09 02:05 its new-hampshire-261208-free.gpkg.zip answered 200,
     * published with new-hampshire-261208.osm.pbf). Try "<state>-<date>-free.gpkg.zip" newest first (at most 5) through the same
     * downloadFile. Nothing is hard-coded: folder, name and dates come from the failed url and the folder.
     */
    private fun gpkgFallback(url: String, dest: File, row: JSONObject?): Boolean {
        if (row != null && row.optBoolean("_stop")) return false
        val slash = url.lastIndexOf('/')
        val name = if (slash < 0) "" else url.substring(slash + 1)
        if (!name.endsWith("-latest-free.gpkg.zip")) return false
        val folder = url.substring(0, slash + 1)
        val base = name.removeSuffix("-latest-free.gpkg.zip")
        val page = try { env().http.get(folder, 30_000) } catch (e: Exception) { null }
        if (page == null) { log.e { "GPKGFALLBACK: could not read the folder $folder" }; return false }
        val dates = Regex(Regex.escape(base) + "-(\\d{6})(-free\\.gpkg\\.zip|\\.osm\\.pbf)").findAll(page)
            .map { it.groupValues[1] }.toList().distinct().sortedDescending().take(5)
        if (dates.isEmpty()) { log.e { "GPKGFALLBACK: no dated file named on $folder" }; return false }
        for (d in dates) {
            if (row != null && row.optBoolean("_stop")) return false
            val alt = folder + base + "-" + d + "-free.gpkg.zip"
            log.i { "GPKGFALLBACK: $url failed -- trying $alt" }
            row?.put("_moved", false)   // the latest link's failure does not stop a dated file
            if (row != null) updateSourceStep(row, "Downloading", base + "-" + d + " (newest GeoPackage found)")
            if (downloadFile(alt, dest, row)) { log.i { "GPKGFALLBACK: using $alt" }; return true }
        }
        log.e { "GPKGFALLBACK: none of " + dates.joinToString(", ") + " has a GeoPackage in $folder" }
        return false
    }

    // FILEHTTPROUTE-2026-11-30: the transfer is the shared GtHttpFile primitive -- Android's actual is
    // GtHttpFileAndroid, a mechanical lift of the body that stood here (.tmp then rename, 64 KB reads,
    // 301/302 reported not followed, the abort handed over at open). Policy stays HERE, as the primitive's
    // header requires: redirect depth, retry (downloadFile), the "n MB of m MB" wording, the stop flag.
    // User-Agent is the import stack's own value (GtHttp / IosHttp send the same).
    private fun downloadOnce(
        urlStr: String, dest: File, activeSrc: JSONObject?, depth: Int,
    ): Boolean {
        val r = httpFile().getToFile(
            url = urlStr,
            dest = dest,
            userAgent = "GroupTrack/2.5",
            connectTimeoutMs = 30_000,
            readTimeoutMs = 60_000,
            onOpen = { a -> if (activeSrc != null) connLock.withLock { liveConns[activeSrc] = a } },   // STOPNOW-2026-11-02: so STOP can end it
            isStopped = { activeSrc != null && activeSrc.optBoolean("_stop") },   // DATAQUEUE-2026-11-02
            onProgress = { got, expected ->
                if (activeSrc != null && expected > 0) {
                    val detail = "${got / 1_048_576} MB of ${expected / 1_048_576} MB"
                    activeSrc.put("step_detail", detail)
                    // LIVEDETAIL-2026-12-01: a FILE row's bytes stay on the file row -- the live line is the processing row's.
                    if (activeSrc.optString("process") != "fetch_file") downloadDetailFlow.value = detail
                }
            },
        )
        if (activeSrc != null) connLock.withLock { liveConns.remove(activeSrc) }   // STOPNOW-2026-11-02
        if (r.stopped) return false
        if (r.code in REDIRECT_CODES) {   // REDIRECT307-2026-12-03: was 301/302 only; Geofabrik answers -latest with a 307 to http://
            val loc = r.location?.let { redirectTarget(urlStr, it) }
            if (loc != null) log.i { "Download: HTTP ${r.code} $urlStr -> $loc" }
            // Depth carried through so a redirect LOOP terminates.
            return if (loc != null) downloadFile(loc, dest, activeSrc, 1, depth + 1) else false
        }
        if (r.code == 200 && r.failure == null && looksLikeHtml(dest)) {   // DLGUARD-2026-12-01
            log.e { "FILEMOVED: $urlStr answered with a web page, not the file -- the file has moved at the source" }
            try { dest.delete() } catch (_: Exception) {}
            activeSrc?.put("step_detail", "The file has moved at the source (a web page came back)")
            activeSrc?.put("_moved", true)
            return false
        }
        return r.code == 200 && r.failure == null
    }

    /** REDIRECT307-2026-12-03: the redirect statuses both platforms report (neither follows one itself). */
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    /** REDIRECT307-2026-12-03: where a redirect from [from] to [loc] really goes. A relative Location is resolved
     *  against [from]; an http:// Location on the SAME host that [from] reached over https:// stays on https://
     *  (Geofabrik 12-03: utah-latest.osm.pbf -> 307 -> http://download.geofabrik.de/.../utah-261201.osm.pbf, and the
     *  iPad refuses plain http). A different host is followed as given. */
    private fun redirectTarget(from: String, loc: String): String {
        val l = loc.trim()
        val schemeEnd = from.indexOf("://")
        val hostEnd = from.indexOf('/', schemeEnd + 3).let { if (it < 0) from.length else it }
        val origin = from.substring(0, hostEnd)                          // https://host
        val abs = when {
            l.startsWith("http://") || l.startsWith("https://") -> l
            l.startsWith("//") -> from.substring(0, schemeEnd + 1) + l
            l.startsWith("/") -> origin + l
            else -> from.substring(0, from.lastIndexOf('/') + 1) + l
        }
        val host = origin.substring(schemeEnd + 3)
        return if (from.startsWith("https://") && abs.startsWith("http://" + host + "/")) "https://" + abs.removePrefix("http://") else abs
    }

    /** DLGUARD-2026-12-01: the first bytes of [f] are an HTML page ("<!doctype", "<html", "<?xml" + "<html"). Zip, PBF and GeoJSON never start with '<'
     *  followed by these; a GPX/KML (XML) does start with '<', so only an html/doctype start counts. */
    private fun looksLikeHtml(f: File): Boolean = try {
        val head = fs().read(f) { val b = okio.Buffer(); read(b, 512L); b.readUtf8() }.trimStart().lowercase()   // DLGUARDFIX-2026-12-01
        head.startsWith("<!doctype html") || head.startsWith("<html") || (head.startsWith("<?xml") && "<html" in head)
    } catch (_: Exception) { false }

    // DEADWORK-2026-11-30: awaitWorker and workerDetail removed -- NEVER CALLED. The extract and
    // import are invoked directly (OsmExtractWorker(...).doWork() / OsmImportWorker(...).doWork()
    // above), so WorkManager was never on this path. Do not reintroduce a WorkManager wait here:
    // GtOsmExtract / GtOsmImport are shared (STEP15G-2026-11-10) and are called, not enqueued.
    // ⚠ Android's WorkManager DID give the import survival across backgrounding. Nothing here
    //   relied on it, and iOS has no equivalent -- a backgrounded import stops on the iPad.

    /** INPROCESS-2026-10-02: the running step's progress JSON (OsmExtractProgress) as one line, or null. Same reading
     *  as workerDetail, from the string the step now hands over directly. Defensive: never crashes an import. */
    private fun progressDetail(raw: String): String? = try {
        val arr = GtOrgJson.parse(raw) as JsonArray
        var line: String? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("complete", false)) continue
            val sb = StringBuilder(o.optString("label", o.optString("id", "Working")))
            val done = o.optInt("done", 0); val total = o.optInt("total", 0); val eta = o.optInt("eta_sec", -1)
            if (total > 0) sb.append(" - ").append(done).append(" of ").append(total)
            else if (done > 0) sb.append(" - ").append(done)
            if (eta > 0) sb.append(" (~").append(eta).append("s)")
            line = sb.toString(); break
        }
        line
    } catch (_: Exception) { null }

    // ── Progress publishing ──────────────────────────────────────

    private fun updateSourceStep(src: JSONObject, step: String, detail: String?) {
        src.put("current_step", step)
        if (detail != null) src.put("step_detail", detail)
        else src.remove("step_detail")
    }

    private fun publishProgress(stateName: String, total: Int, sources: JSONArray, phase: String, startMs: Long) {
        // OVERLAP-2026-11-02: as writeManifest -- a read that meets a row changing is done again
        for (t in 1..5) try { publishProgressNow(stateName, total, sources, phase, startMs); return } catch (e: ConcurrentModificationException) { }
    }
    private fun publishProgressNow(
        stateName: String, total: Int, sources: JSONArray,
        phase: String, startMs: Long
    ) {
        val list = (0 until sources.length()).map { i ->
            val s = sources.getJSONObject(i)
            ImportSourceProgress(
                id = s.getString("id"),
                name = s.getString("name"),
                processType = s.getString("process"),
                status = s.getString("status"),
                imported = s.optInt("imported", 0),
                // MANIFESTUI-2026-08-21: manifests written before 2026-08-21 carry no
                // counters. Absent must read as -1 (not reported), never 0.
                processed = s.optInt("processed", -1),
                selected = s.optInt("selected", -1),
                dupes = s.optInt("dupes", -1),
                adds = s.optInt("adds", -1),
                errors = s.optInt("errors", -1),
                currentStep = s.optString("current_step", null),
                stepDetail = s.optString("step_detail", null),
            )
        }
        _progress.value = ImportProgress(
            stateName = stateName,
            totalSources = total,
            currentSourceIndex = list.indexOfFirst { it.status == "in_progress" },
            sources = list,
            phase = phase,
            elapsedMs = env().clock.epochMs() - startMs,
        )
    }

    // ── Recovery: find in-progress manifests ─────────────────────


    /**
     * True if at least one completed import manifest exists.
     * No completed manifests = never imported = fresh install.
     */
    // ═══ GATEJOB-2026-08-21F — THE AUTHORITY STARTUP JOB ═══════════════
    //
    // Runs inside the authority task, AFTER the gate's checks pass and BEFORE
    // Convoy. That slot is what makes both of these safe: the all-files grant is
    // already proven by use, and nothing can have launched an import yet.

    // SWEEPSHARE-2026-11-30: sweepManifests, clearTrailsOnce and writeClearMarker removed -- the sweep is GtManifestSweep (GtHkAndroid.
    // sweepManifests), the one-time clear is superseded by GtStartupHousekeeping.jobSchemaConverge. Both run in the shared startup.

    /**
     * Does this rider need trail data? Two tests, both misses land on Home State.
     *
     *   1. spatial DB FILE does not exist  -> true  (fresh install)
     *   2. exists but holds zero trails    -> true
     *   3. otherwise                       -> false (straight to the Ride Map)
     *
     * ⛔ THE FILE CHECK MUST NOT OPEN THE DATABASE. SpatialDbManager.init() calls
     * openOrCreateDatabase, which writes an empty schema where a file is missing.
     * On a genuinely new install that is harmless; where a file is missing for any
     * OTHER reason it is the 08-01 data-loss mechanism. One File.exists() buys the
     * guarantee outright instead of depending on when it is safe.
     *
     * ⚠ A FAILED QUERY FALLS THROUGH TO THE MAP, not to Home State. Fred: "query
     * has to be successful to request home state add." Locked, mid-write or
     * unreadable is not evidence of emptiness, and the panel is always available.
     */
    fun needsTrailData(ctx: Any): Boolean {
        val dbFile = fileOf(dbDir(), "grouptrack_spatial.db")
        if (!dbFile.exists()) {
            log.i { "needsTrailData: no spatial DB file -> HOME STATE" }
            return true
        }
        return try {
            val db = gtOpenDatabase(dbFile.absolutePath, true)   // CTRLSEAMS-2026-11-30: read-only, never SpatialDbManager.init (see above)
            val count = try {
                val st = db.prepare("SELECT COUNT(*) FROM trails")
                try { if (st.step()) st.getLong(0).toInt() else -1 } finally { st.close() }
            } finally { db.close() }
            when {
                count < 0 -> {
                    log.w { "needsTrailData: count unreadable -> RIDE MAP (panel available)" }
                    false
                }
                count == 0 -> {
                    log.i { "needsTrailData: 0 trails -> HOME STATE" }
                    true
                }
                else -> {
                    log.i { "needsTrailData: $count trails -> RIDE MAP" }
                    false
                }
            }
        } catch (e: Exception) {
            log.w { "needsTrailData: query failed (${e.message}) -> RIDE MAP (panel available)" }
            false
        }
    }


    // ── Utilities ────────────────────────────────────────────────

    private fun iso8601Now(): String = GtTime.local(env().clock.localNow(), "yyyy-MM-dd'T'HH:mm:ss")   // CTRLSEAMS-2026-11-30
}

// CTRLSEAMS-2026-11-30: the file's own words over the shared primitives (the 11-30 work method 2a: provide the names once).
//   JSONObject = GtOsmLedger.Obj (org.json's mutable object over GtOrgJson); JSONArray = the live rows, a plain list in code
//   (Fred 17:34); File = okio Path. Records the file only READS come back as kotlinx JsonObject, read through the public
//   org.json-named helpers in OrgJsonNames.kt.
private typealias JSONObject = GtOsmLedger.Obj
private typealias JSONArray = ArrayList<GtOsmLedger.Obj>
private typealias File = Path
private fun fs(): FileSystem = HomeStateImportController.env().files.fs

// -- JSONObject (Obj): put / opt / get, org.json's semantics through GtOrgJson
private fun JSONObject.put(k: String, v: Boolean): JSONObject = put(k, GtOrgJson.bool(v))
private fun JSONObject.put(k: String, v: JSONObject): JSONObject = put(k, v.json())          // a live view of v's own map
private fun JSONObject.put(k: String, v: JSONArray): JSONObject = put(k, liveArray(v))       // a live view of the list
private fun JSONObject.optString(k: String, d: String = ""): String = GtOrgJson.optString(json(), k, d)
@kotlin.jvm.JvmName("optStringOrNull")   // CTRLSEAMSFIX2-2026-11-30: String vs String? is one JVM signature
private fun JSONObject.optString(k: String, d: String?): String? = GtOrgJson.valueText(m[k]) ?: d
private fun JSONObject.optInt(k: String, d: Int = 0): Int = GtOrgJson.optInt(json(), k, d)
private fun JSONObject.optBoolean(k: String, d: Boolean = false): Boolean = GtOrgJson.optBoolean(json(), k, d)
private fun JSONObject.getString(k: String): String = GtOrgJson.valueText(m[k]) ?: throw IllegalStateException("JSONObject[\"" + k + "\"] not found.")
private fun JSONObject.getJSONArray(k: String): JsonArray = m[k] as? JsonArray ?: throw IllegalStateException("JSONObject[\"" + k + "\"] is not a JSONArray.")
private fun JSONObject.optJSONArray(k: String): JsonArray? = m[k] as? JsonArray
private fun JSONObject.toString(indent: Int): String = GtOrgJson.pretty(json(), indent)

// -- JSONArray (the live rows)
private fun JSONArray.put(o: JSONObject): JSONArray { add(o); return this }
private fun JSONArray.length(): Int = size
private fun JSONArray.getJSONObject(i: Int): JSONObject = this[i]
private fun JSONArray.optJSONObject(i: Int): JSONObject? = getOrNull(i)
/** The rows as the record's "sources" line: a LIVE view -- each save writes the rows as they are now. */
private fun liveArray(rows: JSONArray): JsonArray = JsonArray(object : AbstractList<JsonElement>() {
    override val size: Int get() = rows.size
    override fun get(index: Int): JsonElement = rows[index].json()
})
/** org.json's JSONArray(collection) of plain values (numbers as put(double) writes them, text as text). */
private fun jarr(vals: List<Any>): JsonArray = JsonArray(vals.map { v ->
    when (v) { is Double -> GtOrgJson.num(v); is Int -> GtOrgJson.num(v); is Long -> GtOrgJson.num(v); else -> GtOrgJson.str(v.toString()) }
})

// -- File (okio Path): java.io.File's names; list order is the platform's (GtFiles.list: Android = listFiles order)
private fun fileOf(p: String): Path = p.toPath()
private fun fileOf(parent: Path, child: String): Path = parent / child
private fun fileOf(parent: String, child: String): Path = parent.toPath() / child
private fun Path.exists(): Boolean = try { fs().exists(this) } catch (e: Exception) { false }
private fun Path.length(): Long = try { fs().metadataOrNull(this)?.size ?: 0L } catch (e: Exception) { 0L }
private fun Path.delete(): Boolean = try { if (fs().exists(this)) { fs().delete(this); true } else false } catch (e: Exception) { false }
private fun Path.mkdirs(): Boolean = try { fs().createDirectories(this); true } catch (e: Exception) { false }
private fun Path.readText(): String = fs().read(this) { readUtf8() }
private fun Path.writeText(t: String) { fs().write(this) { writeUtf8(t) } }
private fun Path.listFiles(filter: (Path) -> Boolean = { true }): Array<Path>? =
    try { HomeStateImportController.env().files.list(this).filter(filter).toTypedArray() } catch (e: Exception) { null }
private val Path.isFile: Boolean get() = try { fs().metadataOrNull(this)?.isRegularFile == true } catch (e: Exception) { false }
private val Path.extension: String get() = name.substringAfterLast('.', "")
private val Path.path: String get() = toString()
private val Path.absolutePath: String get() = toString()
private val Path.parentFile: Path? get() = parent

/** The queue's view of one row -- Android's StateDataQueue.JsonRow, over the controller's Obj. */
private class ObjRow(val o: GtOsmLedger.Obj) : GtQueueRow {
    override fun optString(key: String): String = GtOrgJson.optString(o.json(), key, "")
    override fun optBoolean(key: String): Boolean = GtOrgJson.optBoolean(o.json(), key, false)
    override fun put(key: String, value: String) { o.put(key, value) }
    override fun put(key: String, value: Boolean) { o.put(key, GtOrgJson.bool(value)) }
    override fun remove(key: String) { o.remove(key) }
}
