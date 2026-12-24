package com.geeksville.mesh.grouptrack

import android.content.Context
import com.geeksville.mesh.convoy.ConvoyTrackOps
import com.geeksville.mesh.convoy.DownloadQueueManager
import com.geeksville.mesh.convoy.GroupTrackStorage
import com.geeksville.mesh.convoy.ImportConverter
import com.geeksville.mesh.convoy.RiderTrailWriter
import com.geeksville.mesh.convoy.TrailClassifier
import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.imports.GtFiles
import com.grouptrack.shared.imports.GtHttp
import com.grouptrack.shared.imports.GtHttpFile        // FILEHTTP-2026-11-30
import com.grouptrack.shared.imports.GtAbort           // FILEHTTP-2026-11-30
import com.grouptrack.shared.imports.GtFileResponse    // FILEHTTP-2026-11-30
import com.grouptrack.shared.imports.GtIds
import com.grouptrack.shared.imports.GtImportEnv
import com.grouptrack.shared.imports.GtImportPaths
import com.grouptrack.shared.imports.GtImportPlatform
import com.grouptrack.shared.imports.GtTrailClass
import com.grouptrack.shared.text.GtLocalTime
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import com.grouptrack.shared.log.gtLogger

/**
 * STEP15A-2026-11-08 (2.8 step 15): the Android implementation of the shared import code's env -- each part is exactly the 2.7e call
 * it replaces, so the shared importers behave on the Droid as the 2.7e bodies did. Nothing calls this yet (15b onwards).
 */
class GtImportAndroid(context: Context) : GtImportEnv {
    private val app: Context = context.applicationContext

    override val clock = object : GtClock {
        override fun nowInstant(): String = java.time.Instant.now().toString()
        override fun localNow(): GtLocalTime {
            val t = java.time.LocalDateTime.now()
            return GtLocalTime(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
        }
        override fun epochMs(): Long = System.currentTimeMillis()
    }

    override val ids = object : GtIds {
        override fun newId(): String = java.util.UUID.randomUUID().toString()
    }

    override val files = object : GtFiles {
        override val fs: FileSystem = FileSystem.SYSTEM
        override fun setLastModified(path: Path, epochMs: Long): Boolean = File(path.toString()).setLastModified(epochMs)
        override fun lastModified(path: Path): Long = File(path.toString()).lastModified()
        /** java.io.File.listFiles() ORDER (unsorted) -- see GtFiles.list. */
        override fun list(dir: Path): List<Path> = File(dir.toString()).listFiles()?.map { it.toOkioPath() } ?: emptyList()
    }

    override val paths = object : GtImportPaths {
        private val st = GtStorageAndroid.of(app)   // SWITCH17G2A-2026-11-12: the one storage socket
        override fun groupTrackRoot(): Path = st.root()
        override fun tracksDir(): Path = ConvoyTrackOps.tracksDir().toOkioPath()   // creates it, as 2.7e
        override fun dir(name: String): Path = st.dir(name)
        override fun cacheDir(): Path = st.cacheDir()
        override fun filesDir(): Path = st.filesDir()
    }

    override val http: GtHttp = GtHttpAndroid

    override val trailClass = object : GtTrailClass {
        override fun useOf(category: String): String = TrailClassifier.useOf(category)
    }

    override val platform = object : GtImportPlatform {
        override fun readAsset(name: String): String = app.assets.open(name).bufferedReader().use { it.readText() }
        override fun enqueueCorridor(geomHash: String, slot: String, replaceExisting: Boolean): Int =
            DownloadQueueManager.enqueueCorridor(app, geomHash, slot, replaceExisting)
        override fun saveToDownloads(file: Path): String = ImportConverter.saveToDownloads(app, File(file.toString()))
        override fun onTrailsChanged() { RiderTrailWriter.trailsChanged.value = System.currentTimeMillis() }
    }
}

/**
 * STEP15A-2026-11-08: TrailImporter.httpGet (2.7e lines 476-518) VERBATIM, as the shared code's GtHttp. In 15f TrailImporter's own
 * httpGet is replaced by a call to this (one copy again); until then the two are identical by construction -- do not edit one alone.
 */
/**
 * FILEHTTP-2026-11-30: Android's FILE download. A MECHANICAL LIFT of
 * HomeStateImportController.downloadOnce (:1195-1248) -- behaviour for behaviour, per the mantra
 * "the code runs as it did before". Nothing here is new or improved:
 *   - parent dirs created; connect 30 s / read 60 s come from the caller; 64 KB buffer
 *   - writes "<dest>.tmp" then renameTo(dest), so dest appears only when COMPLETE -- the
 *     existence checks that skip a download (dest.exists() + verifyPbf / verifyZip / length)
 *     depend on that
 *   - 301/302 REPORTED with their Location, never followed: the caller carries the redirect depth
 *   - the stop flag polled inside the read loop, and the connection handed to onOpen so a read
 *     blocked on a dead network dies at once (STOPNOW-2026-11-02)
 */
object GtHttpFileAndroid : GtHttpFile {
    private val log = gtLogger("TrailImporter")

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
        val destFile = java.io.File(dest.toString())
        var conn: java.net.HttpURLConnection? = null
        return try {
            destFile.parentFile?.mkdirs()
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn = c
            onOpen(GtAbort { try { c.disconnect() } catch (_: Exception) { } })
            c.setRequestProperty("User-Agent", userAgent)
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.connect()
            val code = c.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {   // REDIRECT307-2026-12-03: all five, the shared rule decides
                val loc = c.getHeaderField("Location")
                c.disconnect()
                return GtFileResponse(code, 0L, loc, false, null)
            }
            if (code != 200) {
                log.e { "Download HTTP " + code + " for " + url }
                c.disconnect()
                return GtFileResponse(code, 0L, null, false, null)
            }
            val expected = c.contentLength.toLong()
            var got = 0L
            val tmp = java.io.File(destFile.parent, destFile.name + ".tmp")
            var wasStopped = false
            java.io.FileOutputStream(tmp).use { out ->
                c.inputStream.use { inp ->
                    val buf = ByteArray(1 shl 16)
                    var n: Int
                    while (inp.read(buf).also { n = it } > 0) {
                        if (isStopped()) { wasStopped = true; break }
                        out.write(buf, 0, n)
                        got += n
                        onProgress(got, if (expected > 0) expected else -1L)
                    }
                }
            }
            c.disconnect()
            if (wasStopped) {
                tmp.delete()
                log.i { "Download stopped by the rider: " + url }
                return GtFileResponse(code, 0L, null, true, null)
            }
            if (!tmp.renameTo(destFile))
                return GtFileResponse(code, got, null, false, "could not rename the completed file")
            log.i { "Download complete: " + destFile.name + " (" + (got / 1_048_576) + " MB)" }
            GtFileResponse(code, got, null, false, null)
        } catch (e: Exception) {
            try { conn?.disconnect() } catch (_: Exception) { }
            if (isStopped()) {
                log.i { "Download stopped by the rider: " + url }
                GtFileResponse(0, 0L, null, true, null)
            } else {
                log.e(e) { "Download failed: " + url }
                GtFileResponse(0, 0L, null, false, e.message ?: "unknown")
            }
        }
    }
}

object GtHttpAndroid : GtHttp {
    private const val TAG = "TrailImporter"   // the 2.7e tag, so logcat recordings read the same
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's

    override fun get(url: String, readTimeoutMs: Int): String? {
        val urlStr = url
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", "GroupTrack/2.5")
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = try {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "(no error body)"
                } catch (e2: Throwable) {
                    "(error body unreadable: " + e2.javaClass.simpleName + ")"
                }
                val trimmed = if (body.length > 2000) body.substring(0, 2000) + " ...[truncated]" else body
                log.e { "HTTP " + code + " " + conn.responseMessage + " -- server said: " + trimmed }
                log.e { "HTTP " + code + " for URL: " + urlStr }
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            log.i { "HTTP " + code + " OK, " + text.length + " chars" }
            text
        } catch (ex: Throwable) {
            log.e { "HTTP FAILED [" + ex.javaClass.simpleName + "] " + ex.message }
            log.e { "HTTP FAILED for URL: " + urlStr }
            null
        }
    }
}

/**
 * CTRLSEAMS-2026-11-30: Android's half of HomeStateImportController's seams -- what the import used to reach through the app's front
 * doors (StateData, StateDataQueue, OsmImportStage, OsmImportLedger, the OSM workers, TrailImporter, SpatialDbManager, GtCertGuard),
 * each the SAME object or call they used. Installed once, from MainActivity.onCreate.
 */
fun installStateImportSeams(ctx: Context) {
    val app = ctx.applicationContext
    val c = com.geeksville.mesh.convoy.HomeStateImportController
    c.env = { GtImportAndroid(app) }
    c.osm = { GtOsmAndroid(app) }
    c.io = { kotlinx.coroutines.Dispatchers.IO }
    c.queuePrefs = { GtSettingsAndroid(app).store("state_data_queue") }
    c.stateRun = { com.geeksville.mesh.convoy.StateData.Run }
    c.spatialConn = { com.geeksville.mesh.convoy.SpatialDbManager.getSpatialDb()?.let { GtAppDb.wrap(it) } }
    c.extConn = { com.geeksville.mesh.convoy.SpatialDbManager.getExtensionDb()?.let { GtAppDb.wrap(it) } }
    c.trailImport = {   // TrailImporter.shared(context): open, then the shared importer with the rider's update mode
        com.geeksville.mesh.convoy.SpatialDbManager.init(app)
        com.geeksville.mesh.convoy.SpatialDbManager.sharedTrailImport { }?.also {
            it.updateMode = if (com.geeksville.mesh.convoy.TrailImporter.updateMode == com.geeksville.mesh.convoy.TrailImporter.UpdateMode.ALL)
                com.grouptrack.shared.imports.GtTrailImport.UpdateMode.ALL else com.grouptrack.shared.imports.GtTrailImport.UpdateMode.CARTO_ONLY
        }
    }
    c.osmImport = { slug, onProgress -> com.geeksville.mesh.convoy.SpatialDbManager.sharedOsmImport(app, slug, onProgress) }
    c.httpFile = { GtHttpFileAndroid }
    c.dbDir = { com.geeksville.mesh.convoy.SpatialDbManager.dbDir().path }
    c.sleepMs = { ms -> Thread.sleep(ms) }
    c.certSkip = { what -> GtCertGuard.skip(what) }   // TEST-ONLY (CODE RULE 3)
    // SHAREDPICKER-2026-12-01: the shared picker service's device half, and the share sink the iPad already had.
    com.geeksville.mesh.convoy.GtFolderService.folders = { GtFoldersAndroid(app) }
    com.geeksville.mesh.convoy.GtFolderService.sink = { GtArtifactSinkAndroid(app) }
    com.grouptrack.shared.ride.GtRideCalendar.host = { GtCalendarAddAndroid(app) }   // T5CAL-2026-12-18: the calendar add screen
    installTrackImportHost(app)   // IMPMOVE-2026-12-01
    installMapHost(app)   // MAPLAUNCH-2026-12-01
    // PICKERSEAMS-2026-12-01: primitives only -- the rules are shared. lastFix lifted from GeofabrikCatalog.detectHomeState.
    c.landBusy = { GtUtahPrivate.busy.value }
    c.lastFix = @Suppress("MissingPermission") {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        val loc = lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
            ?: lm?.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
        loc?.let { doubleArrayOf(it.latitude, it.longitude) }
    }
    c.geocoder = { GtGeocoderAndroid(app) }
    c.localAt = { ms ->
        val t = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
        com.grouptrack.shared.text.GtLocalTime(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
    }
}

/**
 * IMPMOVE-2026-12-01: Android's host values for the SHARED Import files screen -- each is the call the screen made itself before
 * the move (ConvoyTrackImportScreen.kt, 2.7e/2.8 lines): staging (IMPORTPICKER-2026-09-13 / GPXDUPNAME-2026-11-01, minus the
 * delete PICKERNODEL removed), the engines through SpatialDbManager, the map source as every download (IMPSOURCE), and the
 * FILEPICKNOTICE + OpenMultipleDocuments started in Downloads (IMPDL).
 */
private fun installTrackImportHost(app: Context) {
    com.geeksville.mesh.convoy.PickerNoticeHost.system = { com.geeksville.mesh.convoy.PickerSystem.ANDROID }   // PICKNOTICE2-2026-12-01
    // RIDEIMPORT4-2026-12-01: Rides > Import a ride -- the picker opens in Download/GroupTrack Rides, after the picker notice
    com.geeksville.mesh.convoy.GtRideImportHost.pickOne = { onPicked ->
        val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
            object : androidx.activity.result.contract.ActivityResultContracts.OpenDocument() {
                override fun createIntent(context: Context, input: Array<String>): android.content.Intent =
                    super.createIntent(context, input).putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                            "primary:Download/" + com.geeksville.mesh.convoy.GtFileFamily.RIDES.dirName))
            }
        ) { uri -> if (uri != null) onPicked(uri.toString()) }
        val open: () -> Unit = { launcher.launch(arrayOf("*/*")) }   // PICKNOTICE2-2026-12-01: the notice is the shared launch's
        open
    }
    com.geeksville.mesh.convoy.GtRideImportHost.nameOf = { h ->   // RIDECONVOY-2026-12-01: the document's display name
        app.contentResolver.query(android.net.Uri.parse(h), arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" } ?: ""
    }
    com.geeksville.mesh.convoy.GtRideImportHost.readText = { h ->
        app.contentResolver.openInputStream(android.net.Uri.parse(h))?.use { it.readBytes().decodeToString() }
            ?: throw IllegalStateException("could not read the file")
    }
    com.geeksville.mesh.convoy.GtRideImportHost.importRide = { t -> com.geeksville.mesh.convoy.RideImport.importRide(app, t, bringForward = false) }
    val h = com.geeksville.mesh.convoy.GtTrackImportHost
    val db = com.geeksville.mesh.convoy.SpatialDbManager
    h.io = { kotlinx.coroutines.Dispatchers.IO }
    h.gpxImport = { db.init(app); db.sharedGpxImport() }
    h.tracks = { db.init(app); db.sharedTracks() }
    h.rider = { db.init(app); db.sharedRider() }
    h.mapSlots = { com.geeksville.mesh.convoy.MapSourceManager.init(app); com.geeksville.mesh.convoy.MapSourceManager.getSlotSources().map { it.first } }
    h.replaceDefault = { GtDownloadDefaults.initialReplace(app) }
    h.stage = { handles, onName ->
        val dir = File(GtPathsAndroid.files(app), "gpx_staging")
        // ⚠ CLEARED AT THE START TOO -- importing yesterday's selection silently would be worse than losing it.
        if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
        dir.mkdirs()
        val out = ArrayList<Path>()
        for (handle in handles) {
            val uri = android.net.Uri.parse(handle)
            val doc = androidx.documentfile.provider.DocumentFile.fromSingleUri(app, uri)
            // GPXDUPNAME-2026-11-01: "x.gpx (1)" as Android names a repeat download -> staged as "x.gpx"
            val name = (doc?.name ?: "import_${System.currentTimeMillis()}.gpx").replace(Regex("""\s*\(\d+\)$"""), "")
            onName(name)
            val target = File(dir, name)
            try {
                app.contentResolver.openInputStream(uri).use { input ->
                    if (input == null) throw IllegalStateException("no input stream")
                    target.outputStream().use { o -> input.copyTo(o) }
                }
                val srcLen = doc?.length() ?: -1L
                if (srcLen > 0 && target.length() != srcLen) {
                    gtLogger("ImportPicker").e { "$name SIZE MISMATCH $srcLen != ${target.length()}" }
                    target.delete()
                    continue
                }
                out.add(target.toOkioPath())
            } catch (e: Exception) {
                gtLogger("ImportPicker").e { "$name FAILED: ${e.message}" }
            }
        }
        out
    }
    h.systemPicker = { onPicked ->
        val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
            object : androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments() {
                override fun createIntent(context: Context, input: Array<String>): android.content.Intent =
                    super.createIntent(context, input).putExtra(
                        android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
                    )
            }
        ) { uris: List<android.net.Uri> -> onPicked(uris.map { it.toString() }) }
        // PICKNOTICE2-2026-12-01: the notice is the shared screen's now (ConvoyTrackImportScreen)
        // ⚠ GPX and KML are frequently reported as octet-stream -- the wildcard has to be there or the rider sees an empty picker.
        val open: () -> Unit = { launcher.launch(arrayOf("application/gpx+xml", "application/vnd.google-earth.kml+xml",
            "application/octet-stream", "text/xml", "*/*")) }
        open
    }
}

/**
 * MAPLAUNCH-2026-12-01: Android's values for the shared map launcher -- each is the call MapScreens.kt's host made
 * (GtDownloadAreaScreen, GtRemoveAreaScreen, GtDownloadTracksScreen, GtRecipesScreen). Those hosts are now unused.
 */
private fun installMapHost(app: Context) {
    val h = GtMapHost
    val q = com.geeksville.mesh.convoy.DownloadQueueManager
    h.settings = { GtSettingsAndroid(app) }
    h.io = { kotlinx.coroutines.Dispatchers.IO }
    h.queueArea = { b, rep ->
        q.submitDownload(app, b.north, b.south, b.east, b.west,
            com.geeksville.mesh.convoy.MapSourceManager.getSlotSources().map { it.first }, rep)   // ONESOURCEUI-2026-10-30: the one map
    }
    h.removeArea = { b -> q.submitDelete(app, b.north, b.south, b.east, b.west) }
    h.trackRows = { com.geeksville.mesh.convoy.trackPickRowsFrom(com.geeksville.mesh.convoy.SpatialDbManager.queryAllTracksForCorridor()) }
    h.queueCorridors = { hashes, rep ->
        val r = q.enqueueCorridorBatch(app, hashes, com.geeksville.mesh.convoy.MapSourceManager.getSlotSources().map { it.first }, rep)
        Triple(r.jobs, r.tiles, r.skipped)
    }
    h.recipeRows = { GtRecipes.rows(app).let { (a, b) ->
        Pair(a.map { GtRecipeRow(it.file.absolutePath, it.label, it.detail) }, b.map { GtRecipeRow(it.file.absolutePath, it.label, it.detail) }) } }
    h.recipeTakePick = { val p = GtRecipes.pick.value; GtRecipes.pick.value = ""; p }
    h.recipeEstimate = { p -> GtRecipes.estimateText(app, File(p)) }
    h.recipeReplaceLine = { GtRecipes.replaceLine(app) }
    h.recipeRestore = { p, label -> GtRecipes.restore(app, File(p), label) }
    h.recipeSend = { p, label -> GtRecipes.send(app, File(p), label) }
    h.canRestart = { true }   // DRAUTO-2026-12-24: the unassisted .gtdr restore restarts GroupTrack (as MapEngine.switchTo)
    h.restart = {
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.let { launch ->
            app.startActivity(android.content.Intent.makeRestartActivityTask(launch.component))
            Runtime.getRuntime().exit(0)
        }
    }
    h.openQueue = { GtRecipes.openQueue.value = true }
    // BACKUPDR-2026-12-01: the DR row's platform values
    h.backupRows = { type -> com.geeksville.mesh.convoy.SpatialDbManager.init(app); com.geeksville.mesh.convoy.SpatialDbManager.readWith(emptyList()) { r -> r.backupRows(type) } }
    h.newestRecipe = { com.geeksville.mesh.convoy.DownloadQueueManager.vecQueue().newestRecipe() }
    h.saveDr = { day, name, text -> com.geeksville.mesh.convoy.GtFileHome.saveIn(app, com.geeksville.mesh.convoy.GtFileFamily.ROOT, day, name, text) != null }
    h.saveDrFile = { day, name, p -> com.geeksville.mesh.convoy.GtFileHome.saveInFile(app, com.geeksville.mesh.convoy.GtFileFamily.ROOT, day, name, java.io.File(p.toString())) != null }   // UNPACKDISK-2026-12-23
    h.drPlace = { day -> "Download/" + com.geeksville.mesh.convoy.GtFileFamily.ROOT.dirName + "/" + day }
    // DRZIP-2026-12-04: the GTDR into the GroupTrack folder (a cache copy through GtFileHome's file save); its content uri for EMAIL
    h.saveGtdr = { name, bytes ->
        try {
            val f = java.io.File(java.io.File(app.cacheDir, "gtdr_out").also { it.mkdirs() }, name)
            f.writeBytes(bytes)
            val saved = com.geeksville.mesh.convoy.GtFileHome.save(app, com.geeksville.mesh.convoy.GtFileFamily.ROOT, f)
            f.delete()
            if (saved == null) null
            else com.geeksville.mesh.convoy.GtFileHome.rowsIn(app, com.geeksville.mesh.convoy.GtFileFamily.ROOT)
                .firstOrNull { it.name.equals(saved, ignoreCase = true) }?.uri?.toString()
        } catch (e: Exception) { com.grouptrack.shared.log.gtLogger("Backup").e { "DRZIP-2026-12-04: $name FAILED: ${e.message}" }; null }
    }
    h.fileOpenHost = { com.geeksville.mesh.convoy.GtFileOpenAndroid(app) }
    h.online = { try { val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true } catch (e: Exception) { false } }
    h.dbAudit = { GtDbAudit.run(app) }
    h.cleanupDb = { com.geeksville.mesh.convoy.SpatialDbManager.init(app)   // TRAILCLEAN2-2026-12-01
        com.geeksville.mesh.convoy.SpatialDbManager.cleanupDb { com.geeksville.mesh.convoy.RiderTrailWriter.trailsChanged.value = System.currentTimeMillis() } }
    h.stateTotals = { com.geeksville.mesh.convoy.SpatialDbManager.init(app); com.geeksville.mesh.convoy.SpatialDbManager.readWith(listOf(-1, -1, -1, -1)) { r -> r.stateTotals() } }   // STATECOUNTS-2026-12-01
    // EXPORTSHARE-2026-12-01: Export map features on the SHARED exporter -- GtArtifactFiles over the app's reader; tracks read as buildTrackGpxById does
    // SHAREDTRK-2026-12-23: Android's own track reader (a lambda here) is gone -- the one shared reader, gtTrackFileReader.
    // STREAMPACK-2026-12-23: the streamed export -- the shared GtArtifactFiles.combinedGpxTo on Android's database
    h.exportTo = { type, out, progress ->
        com.geeksville.mesh.convoy.SpatialDbManager.init(app)
        com.geeksville.mesh.convoy.SpatialDbManager.readWith(0) { r ->
            com.grouptrack.shared.artifact.GtArtifactFiles(r,
                com.grouptrack.shared.artifact.gtTrackFileReader(com.geeksville.mesh.convoy.HomeStateImportController.env()),
                GtArtifactSinkAndroid(app)).combinedGpxTo(type, out, progress) }
    }
    h.exportCombined = { type ->
        com.geeksville.mesh.convoy.SpatialDbManager.init(app)
        com.geeksville.mesh.convoy.SpatialDbManager.readWith(null) { r ->
            com.grouptrack.shared.artifact.GtArtifactFiles(r,
                com.grouptrack.shared.artifact.gtTrackFileReader(com.geeksville.mesh.convoy.HomeStateImportController.env()),
                GtArtifactSinkAndroid(app)).combinedGpx(type) }
    }
}
