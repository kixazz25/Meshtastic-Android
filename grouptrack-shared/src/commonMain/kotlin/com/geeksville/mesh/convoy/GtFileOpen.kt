package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.GtArea
import okio.buffer   // UNPACKDISK-2026-12-23
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.ride.GtRideImport
import com.grouptrack.shared.ride.RideFiles
import com.grouptrack.shared.ride.RideImportPlatform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * FILEOPEN-2026-12-03 (Fred 06:50: "move the android to shared code and test before making the iOS version"):
 * THE one file-open dispatch, MOVED to commonMain from app/convoy/GtFileOpen.kt (ONEOPEN2-2026-11-17), together
 * with the two actions it called that were Android-only: GpxOpen.stageAndOffer and GtRecipes.receive (with its
 * recognition rule, kind/routeOf). The bodies are 2.7f's, verbatim in what they decide; the only changes are the
 * platform calls, which go through [GtFileOpenHost] (Android: GtFileOpenAndroid; iPad: the open-file handler, step B).
 *
 * ⭐ ROUTING IS BY CONTENT, NOT BY EXTENSION: Gmail hands every attachment over as application/octet-stream
 * (GPXOPEN-2026-10-09). The ORDER is load-bearing: XML/GPX-KML first, then a ride, then a recipe, then a
 * convoyDocType document, then a message naming what IS accepted -- never silent.
 */
interface GtFileOpenHost : RideImportPlatform {
    /** Where rides and the GPX staging folder live (Android GtRidesAndroid.Files). Also the file primitives. */
    fun rideFiles(): RideFiles
    /** recipes/received (Android GtRecipes.receivedDir). */
    fun recipesReceivedDir(): String
    /** A map recipe arrived: the recipes screen opens with it picked (Android GtRecipes.pick). */
    fun recipePicked(path: String)
    /** An AI route recipe arrived: the AI build opens at its summary (Android GtRecipes.routeRecipe). */
    fun routeRecipeReceived(json: String)
    /** The V3 import folder for a convoyDocType document (Android File(filesDir, name)). */
    fun convoyImportDir(name: String): String
}

object GtFileOpen {
    private const val TAG = "ConvoyFileReceiver"   // 2.7e's tag, so the log reads the same
    private val log = gtLogger(TAG)
    /** HEADREAD-2026-11-17: how much of a file [familyOf] needs (measured 11-17 over 477 real files). A CONTRACT. */
    const val HEAD_CHARS = 64 * 1024

    class Outcome(val message: String, val family: GtFileFamily?)
    enum class RecipeKind { MAP, ROUTE }

    // org.json was lenient; so is this reader.
    private val json = Json { isLenient = true; ignoreUnknownKeys = true }
    private fun obj(content: String): JsonObject? = try { json.parseToJsonElement(content) as? JsonObject } catch (e: Exception) { null }
    private fun now(): Long = HomeStateImportController.env().clock.epochMs()

    /** XML whose root is GPX or KML (checked on the first few KB -- the root element is near the top). Was GpxOpen. */
    fun looksLikeGpxOrKml(text: String): Boolean {
        val head = text.take(4000).lowercase()
        return head.contains("<gpx") || head.contains("<kml")
    }

    /** An AI route recipe: the recipe itself (anchorLat + milesHigh), bare or under "recipe". Was GtRecipes.routeOf. */
    fun routeOf(o: JsonObject): JsonObject? {
        val r = (o["recipe"] as? JsonObject) ?: o
        return if (r.containsKey("anchorLat") && r.containsKey("milesHigh")) r else null
    }

    /** FAMILYOF-2026-11-17: WHAT this JSON is, with no side effect -- the ONE recognition rule. Was GtRecipes.kind. */
    fun recipeKind(o: JsonObject): RecipeKind? = when {
        o["slots"] is JsonArray -> RecipeKind.MAP
        routeOf(o) != null -> RecipeKind.ROUTE
        else -> null
    }

    fun familyOf(content: String): GtFileFamily? {
        if (content.trimStart().startsWith("<") && looksLikeGpxOrKml(content)) return GtFileFamily.MAP_FEATURES
        if (content.contains("\"grouptrack.ride\"")) return GtFileFamily.RIDES
        if (content.trimStart().startsWith("{")) {
            val o = obj(content)
            if (o != null && recipeKind(o) != null) return GtFileFamily.MAPS
        }
        if (content.contains("convoyDocType")) return GtFileFamily.ROOT
        return null
    }

    /** GPXOPEN-2026-10-09: stage the file and open the import panel with it. Returns the message to show. Was GpxOpen. */
    fun stageAndOffer(host: GtFileOpenHost, displayName: String?, content: String, bringForward: Boolean): String {
        val ext = if (content.take(4000).lowercase().contains("<kml")) ".kml" else ".gpx"
        val base = (displayName ?: "import_${now()}").substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9 _-]"), "_").trim().ifBlank { "import" }
        val fs = host.rideFiles()
        return try {
            val stage = fs.stagingDir()
            if (fs.exists(stage)) fs.list(stage)?.forEach { fs.delete(fs.child(stage, it)) }
            fs.mkdirs(stage)
            val f = fs.child(stage, base + ext)
            fs.writeText(f, content)
            host.initMapSources()   // real map sources, even from cold (as RideImport)
            host.offer(f)           // RIDEIMPORT4-2026-12-01
            if (bringForward) host.bringForward()
            log.i { "GPXOPEN-2026-10-09: staged ${fs.name(f)} (${content.length} chars) -> import panel" }
            "Opening ${fs.name(f)} — choose maps and tap IMPORT."
        } catch (e: Exception) {
            log.e { "GPXOPEN-2026-10-09: staging failed: ${e.message}" }
            "Could not open the file: ${e.message}"
        }
    }

    /** MAPRECIPES-2026-11-03: a map recipe is kept in recipes/received and opens the recipes screen; an AI route recipe
     *  opens the AI build at its summary. "" = not a recipe (the dispatch goes on). Was GtRecipes.receive. */
    fun receiveRecipe(host: GtFileOpenHost, displayName: String?, content: String, o: JsonObject): String {
        val fs = host.rideFiles()
        if (recipeKind(o) == RecipeKind.MAP) {
            val dir = host.recipesReceivedDir(); fs.mkdirs(dir)
            val base = (displayName ?: "grouptrack_maps_received_${now()}").removeSuffix(".json").removeSuffix(".gtmaps")   // RECIPEJSON-2026-11-03
                .replace(Regex("[^A-Za-z0-9 ._-]"), "_").trim().ifBlank { "received" }
            var f = fs.child(dir, "$base.gtmaps"); var k = 2
            while (fs.exists(f) && fs.readText(f) != content) { f = fs.child(dir, "$base ($k).gtmaps"); k++ }
            fs.writeText(f, content)
            log.i { "MAPRECIPES received ${fs.name(f)} (${content.length} chars) -> Saved map recipes" }
            host.recipePicked(f)
            GtArea.ready.value = "recipes"
            host.bringForward()
            return "Map recipe received — tap RESTORE to download its maps."
        }
        val r = routeOf(o) ?: return ""
        log.i { "MAPRECIPES received a route recipe (${displayName ?: "no name"}) -> the AI build" }
        host.routeRecipeReceived(r.toString())
        host.bringForward()
        return "Route recipe received — the AI build opens at its summary."
    }

    /**
     * UNPACKDISK-2026-12-23 (S4): a file ON DISK (a restore row's member). The head decides the family: a GPX/KML is staged by FILE COPY
     * (never read into memory); anything else is small (a ride, a recipe) and goes through [receive] as text.
     */
    fun receiveFile(host: GtFileOpenHost, name: String, path: okio.Path, bringForward: Boolean): Outcome {
        val fs = okio.FileSystem.SYSTEM
        val head = try {
            val b = fs.source(path).buffer()
            try { b.request(HEAD_CHARS.toLong()); b.buffer.readUtf8(minOf(b.buffer.size, HEAD_CHARS.toLong())) } finally { b.close() }
        } catch (e: Exception) { return Outcome("Could not open $name: ${e.message}", null) }
        if (familyOf(head) != GtFileFamily.MAP_FEATURES) return receive(host, name, fs.read(path) { readUtf8() }, bringForward)
        // DRSESSION-2026-12-23: a restore's own RESTORE comes in with bringForward = false (GtDrPack.restore is the only caller that passes false);
        //  anything opened from outside (true) also waits for an open restore
        if (GtImportLane.busy || (bringForward && GtImportLane.blocked)) { log.w { "IMPORTLANE-2026-12-23: $name refused -- an import or a restore is open" }; return Outcome(GtImportLane.busyMessage(), GtFileFamily.MAP_FEATURES) }
        val ext = if (head.take(4000).lowercase().contains("<kml")) ".kml" else ".gpx"
        val base = name.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9 _-]"), "_").trim().ifBlank { "import" }
        val rf = host.rideFiles()
        return try {
            val stage = rf.stagingDir()
            if (rf.exists(stage)) rf.list(stage)?.forEach { rf.delete(rf.child(stage, it)) }
            rf.mkdirs(stage)
            val f = rf.child(stage, base + ext)
            with(okio.Path.Companion) { fs.copy(path, f.toPath()) }
            host.initMapSources()
            host.offer(f)
            if (bringForward) host.bringForward()
            log.i { "UNPACKDISK-2026-12-23: staged ${rf.name(f)} by file copy (${rf.length(f)} bytes) -> import panel" }
            Outcome("Opening ${rf.name(f)} \u2014 choose maps and tap IMPORT.", GtFileFamily.MAP_FEATURES)
        } catch (e: Exception) {
            log.e { "UNPACKDISK-2026-12-23: staging failed: ${e.message}" }
            Outcome("Could not open the file: ${e.message}", GtFileFamily.MAP_FEATURES)
        }
    }

    // NULLNAME-2026-11-17: [name] is String? -- "null = the sender gave none" (CODE RULE 1).
    fun receive(host: GtFileOpenHost, name: String?, content: String, bringForward: Boolean): Outcome {
        // IMPORTLANE-2026-12-23 (Fred 10:56): refused while another import runs -- nothing staged; the platform still archives the arrival
        if (GtImportLane.busy || (bringForward && GtImportLane.blocked)) { log.w { "IMPORTLANE-2026-12-23: ${name ?: "a file"} refused -- an import or a restore is open" }; return Outcome(GtImportLane.busyMessage(), familyOf(content)) }   // DRSESSION-2026-12-23
        when (familyOf(content)) {
            GtFileFamily.MAP_FEATURES ->
                return Outcome(stageAndOffer(host, name, content, bringForward = bringForward), GtFileFamily.MAP_FEATURES)
            GtFileFamily.RIDES ->
                return Outcome(GtRideImport.importRide(host.rideFiles(), content, bringForward, host), GtFileFamily.RIDES)
            GtFileFamily.MAPS -> {
                val o = obj(content)
                if (o != null) {
                    val m = receiveRecipe(host, name, content, o)
                    if (m.isNotEmpty()) return Outcome(m, GtFileFamily.MAPS)
                }
            }
            GtFileFamily.ROOT -> { }   // falls through to the convoyDocType handling below, as before
            null -> { }
        }
        if (!content.contains("convoyDocType")) {
            log.w { "Not a convoy file — ignoring" }
            return Outcome("This file isn't a GroupTrack OG ride, map recipe, route recipe or a GPX / KML track.", null)
        }
        val o = obj(content) ?: run {
            log.e { "Not valid JSON — ignoring file" }
            return Outcome("", null)   // ⚠ 2.7e said NOTHING here (log only). Kept.
        }
        val docType = (o["convoyDocType"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
        log.i { "convoy file received — docType=$docType" }
        val importDirName = when (docType) {
            "convoy_ride"        -> "convoy_import"
            "convoy_map_region"  -> "convoy_map_import"
            "convoy_route"       -> "convoy_route_import"
            "convoy_master"      -> "convoy_master_import"
            else -> {
                log.w { "Unknown convoyDocType: $docType — discarding" }
                return Outcome("", null)   // ⚠ 2.7e said nothing here either. Kept.
            }
        }
        val fs = host.rideFiles()
        val importDir = host.convoyImportDir(importDirName); fs.mkdirs(importDir)
        val fileName = "convoy_${now()}.convoy"
        fs.writeText(fs.child(importDir, fileName), content)
        log.i { "Saved $docType to $importDirName/$fileName" }
        return Outcome("", GtFileFamily.ROOT)   // 2.7e showed nothing: the rider sees it next time the convoy menu opens.
    }

    /** ONEOPEN2-2026-11-17: a DIRECTORY tapped in our own screen -- [receive] once per file, by name. */
    fun receiveDirectory(host: GtFileOpenHost, dir: String, bringForward: Boolean): List<Pair<String, String>> {
        val fs = host.rideFiles()
        val names = (fs.list(dir) ?: emptyList()).filter { fs.isFile(fs.child(dir, it)) }.sorted()
        log.i { "ONEOPEN2-2026-11-17: ${fs.name(dir)} -- ${names.size} file(s)" }
        return names.map { n ->
            val outcome = try { receive(host, n, fs.readText(fs.child(dir, n)), bringForward).message.ifEmpty { "done" } }
            catch (e: Exception) { log.e { "ONEOPEN2-2026-11-17: $n failed: ${e.message}" }; "could not be read: ${e.message}" }
            n to outcome
        }
    }
}
