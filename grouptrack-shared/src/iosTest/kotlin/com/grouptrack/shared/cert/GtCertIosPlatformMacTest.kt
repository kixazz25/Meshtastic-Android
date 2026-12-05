package com.grouptrack.shared.cert

import com.grouptrack.shared.platform.IosFlight
import com.grouptrack.shared.platform.IosImportPlatform
import com.grouptrack.shared.platform.IosOsmPlatform
import com.grouptrack.shared.platform.IosQueuePlatform
import com.grouptrack.shared.platform.IosMeshDefaults
import com.grouptrack.shared.platform.IosRecipeEnv
import com.grouptrack.shared.platform.IosRideImportLauncher
import com.grouptrack.shared.platform.IosRideImportPlatform
import com.grouptrack.shared.platform.IosRideNet
import com.grouptrack.shared.platform.IosRideNetworks
import com.grouptrack.shared.platform.IosTileEnv
import com.grouptrack.shared.net.GtMeshDefaults
import com.grouptrack.shared.net.GtNetworkConfig
import com.grouptrack.shared.net.GtOwnerType
import com.grouptrack.shared.queue.GtQueueJson
import com.grouptrack.shared.ride.RideNetOwner
import com.grouptrack.shared.platform.IosRideFiles
import com.grouptrack.shared.imports.GtClock
import com.grouptrack.shared.imports.GtIds
import com.grouptrack.shared.imports.GtImportPaths
import com.grouptrack.shared.text.GtLocalTime
import com.grouptrack.shared.queue.GtQueueEntry
import com.grouptrack.shared.queue.GtQueueStatus
import okio.Path
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * IOSPLAT17-2026-11-17 ⚠ TEST-ONLY (CODE RULE 3 -- remove with the certs before 2.8 is released).
 *
 * ⭐ WHY THIS EXISTS. Measured 11-17: grouptrack-shared has 40 iosTest cert legs and 25 declared
 * classes in iosMain/platform, and NINETEEN of those classes are referenced by no cert and no test.
 * The 40 legs certify SHARED code through test doubles -- Cert16c supplies its own GtQueuePlatform
 * that collects entries and answers 18 / null / a fixed folder -- so the shared arithmetic is well
 * covered and the real iOS platform implementations have never been EXECUTED by anything. The
 * standing precedent is that zero of 21 production iOS implementations was ever exercised by a Mac
 * test. Every class written on 11-16 and 11-17 was compile-verified only. This leg is the first that
 * runs them.
 *
 * WHAT IS COMPARED vs WHAT IS PRINTED -- the GtCertPathsMacTest rule, applied deliberately:
 *  - COMPARED: any answer that MUST equal Android's (downloadZoom 18, satLayers null, the RideFiles
 *    return conventions, Flight's case table). A difference here is a defect.
 *  - PRINTED as a FACT, never compared: anything platform-specific by nature (free space, a container
 *    absolute). "Comparing those would fail on a CORRECT implementation."
 *
 * ⛔ AND THE THROW-ASSERTIONS ARE THE POINT, not an afterthought. append and enqueueCorridor must
 * throw AND carry their dated markers. The realistic regression is not that they break -- it is that
 * someone later "fixes" a throw into a silent no-op, after which a rider saves an area, is told it
 * worked, and receives no tiles. Asserting the throw turns that into a failing build.
 */
class GtCertIosPlatformMacTest {

    private val outDir = "/Users/kixazz25/AndroidStudioProjects/GroupTrackSpike/_data/cert"
    private val fs = FileSystem.SYSTEM

    private var same = 0
    private var bad = 0
    private fun eq(key: String, expect: Any?, got: Any?) {
        if (expect == got) same++ else { bad++; println("IOSPLAT17 mac: DIFF $key\n  expect=$expect\n  got   =$got") }
    }
    private fun fact(key: String, v: Any?) = println("IOSPLAT17 mac: FACT $key = $v")

    // ---- IosFlight ------------------------------------------------------------------------------
    // The same 12 cases the pre-patch simulation ran (gt_flightsim_2026-11-17_v1.py), now against the
    // real object. 2.7e's answers: AtomicBoolean compareAndSet(false,true) / set(false).
    // !! IosFlight IS AN `object`, SO ITS STATE SURVIVES BETWEEN CASES -- that is the process-wide
    // guarantee the interface requires, and it means every case must RESET first. A per-instance
    // class would need no reset, which is exactly the bug this design avoids.
    private fun resetFlight() { IosFlight.endSync(); IosFlight.endBackfill() }

    private fun flightCase(label: String, calls: List<String>, expect: List<Boolean?>) {
        resetFlight()
        val got = calls.map { c ->
            when (c) {
                "beginSync" -> IosFlight.beginSync()
                "endSync" -> { IosFlight.endSync(); null }
                "beginBackfill" -> IosFlight.beginBackfill()
                "endBackfill" -> { IosFlight.endBackfill(); null }
                else -> throw IllegalArgumentException(c)
            }
        }
        eq("flight|$label", expect, got)
    }

    @Test
    fun iosplat17() {
        println("IOSPLAT17 mac: start")

        // ---------------- IosFlight: 12 cases, OLD/NEW Android answers ----------------
        flightCase("1 first sync wins", listOf("beginSync"), listOf(true))
        flightCase("2 second concurrent sync REFUSED", listOf("beginSync", "beginSync"), listOf(true, false))
        flightCase("3 third also refused", listOf("beginSync", "beginSync", "beginSync"), listOf(true, false, false))
        flightCase("4 released then re-acquired", listOf("beginSync", "endSync", "beginSync"), listOf(true, null, true))
        flightCase("5 backfill independent of sync", listOf("beginSync", "beginBackfill"), listOf(true, true))
        flightCase("6 second backfill refused", listOf("beginBackfill", "beginBackfill"), listOf(true, false))
        flightCase("7 both held, released, re-held",
            listOf("beginSync", "beginBackfill", "endSync", "endBackfill", "beginSync", "beginBackfill"),
            listOf(true, true, null, null, true, true))
        flightCase("8 end without begin clears anyway", listOf("endSync", "beginSync"), listOf(null, true))
        flightCase("9 double end harmless", listOf("beginSync", "endSync", "endSync", "beginSync"), listOf(true, null, null, true))
        flightCase("10 endSync does NOT release backfill", listOf("beginBackfill", "endSync", "beginBackfill"), listOf(true, null, false))
        flightCase("11 sync runs a backfill (real nesting)",
            listOf("beginSync", "beginBackfill", "endBackfill", "endSync", "beginSync"), listOf(true, true, null, null, true))
        flightCase("12 interleaved, worst order",
            listOf("beginSync", "beginBackfill", "beginSync", "beginBackfill", "endSync", "beginSync"),
            listOf(true, true, false, false, null, true))
        resetFlight()

        // ---------------- IosQueuePlatform ----------------
        val q = IosQueuePlatform()
        eq("queue|downloadZoom", 18, q.downloadZoom())            // ConvoyConfig.DOWNLOAD_ZOOM (never assigned; see the class note)
        eq("queue|satLayers", null, q.satLayers())                // interface: "null when there is no SAT source"
        eq("queue|recipesDir.name", "recipes", q.recipesDir().name)
        fact("queue|recipesDir", q.recipesDir())                  // the container absolute: platform-specific, NOT compared
        var threw = ""
        try { q.append(emptyList()); threw = "NO THROW" } catch (e: Exception) { threw = e.message ?: "" }
        eq("queue|append throws", true, threw != "NO THROW")
        eq("queue|append marker", true, threw.contains("IOSQUEUE-2026-11-17"))

        // ---------------- IosImportPlatform.enqueueCorridor ----------------
        val ip = IosImportPlatform()
        var cthrew = ""
        try { ip.enqueueCorridor("deadbeef", "VEC", false); cthrew = "NO THROW" } catch (e: Exception) { cthrew = e.message ?: "" }
        eq("import|enqueueCorridor throws", true, cthrew != "NO THROW")
        // IOSCORRIDOR-2026-11-17: enqueueCorridor is now IMPLEMENTED (vector path). Unwired -- no
        // spatial read and no vector queue injected, which is this instance -- it still REFUSES, and
        // still by name, so the regression this guards against is unchanged. The marker moved because
        // the reason did: it is no longer "the queue does not exist", it is "nothing is wired to it".
        // ⚠ THE CERT CAUGHT THIS ITSELF. The old assertion named CERTPATHS-2026-11-16 and failed the
        // moment the member was implemented, which is exactly the behaviour wanted from a pinned
        // marker -- a deliberate change has to be acknowledged here rather than slipping through.
        eq("import|enqueueCorridor marker", true, cthrew.contains("IOSCORRIDOR-2026-11-17"))
        eq("import|enqueueCorridor refuses rather than returning 0", true, cthrew.contains("not a 0"))

        // ---------------- IosRideFiles: java.io.File's RETURN CONVENTIONS ----------------
        val rf = IosRideFiles()
        val work = "$outDir/iosplat17_work"
        try { fs.deleteRecursively(work.toPath()) } catch (e: Exception) { }
        eq("ride|mkdirs creates -> true", true, rf.mkdirs(work))
        eq("ride|mkdirs when EXISTS -> FALSE", false, rf.mkdirs(work))   // File.mkdirs(): true only if it created
        eq("ride|exists dir", true, rf.exists(work))
        val f1 = rf.child(work, "a.json")
        eq("ride|child", "$work/a.json", f1)
        eq("ride|name", "a.json", rf.name(f1))
        eq("ride|sibling", "$work/b.json", rf.sibling(f1, "b.json"))
        eq("ride|isFile before write -> false", false, rf.isFile(f1))
        eq("ride|length missing -> 0", 0L, rf.length(f1))
        eq("ride|delete missing -> false", false, rf.delete(f1))
        rf.writeText(f1, "{\"k\":1}")
        eq("ride|readText round trip", "{\"k\":1}", rf.readText(f1))
        eq("ride|isFile after write", true, rf.isFile(f1))
        eq("ride|length after write", 7L, rf.length(f1))
        eq("ride|list(dir) names", listOf("a.json"), rf.list(work))
        eq("ride|list(FILE) -> NULL", null, rf.list(f1))                  // CODE RULE 1: not a folder
        eq("ride|list(missing) -> NULL", null, rf.list(rf.child(work, "nope")))
        val f2 = rf.child(work, "b.json")
        eq("ride|rename -> true", true, rf.rename(f1, f2))
        eq("ride|rename of MISSING -> FALSE not throw", false, rf.rename(f1, rf.child(work, "c.json")))
        eq("ride|delete existing -> true", true, rf.delete(f2))

        // ---------------- IosOsmPlatform: contracts, not equalities ----------------
        val osm = IosOsmPlatform()
        val space = osm.usableSpace(work.toPath())
        eq("osm|usableSpace >= 0 (fail-closed)", true, space >= 0L)
        fact("osm|usableSpace", space)                                    // a real number here; NOT compared
        var empties = "ok"
        try {
            osm.onOsmRoot(work.toPath()); osm.discardLegacy("utah"); osm.foreground("w", "t")
            osm.sweepDownloadedZips("utah")
        } catch (e: Exception) { empties = "THREW: ${e.message}" }
        eq("osm|empty-on-purpose members do not throw", "ok", empties)

        try { fs.deleteRecursively(work.toPath()) } catch (e: Exception) { }

        println("IOSPLAT17 mac: $same SAME, $bad DIFF -- done")
        assertEquals(0, bad, "an iOS platform class answered differently from Android's documented behaviour")
        assertTrue(same > 30, "too few assertions ran ($same) -- the leg did not execute fully")
    }

    // ---- IosDownloadQueue (IOSPLATQ-2026-11-17) --------------------------------------------------
    // Fred 11-17: "build and certify on both android (state trails) and apple for download queues.
    // apple tested in harness." This is the Apple leg. The same cases the pre-patch simulation ran
    // (gt_dlqsim_2026-11-17_v2.py), now against the real class, on the real okio FileSystem.
    //
    // ⭐ WHY A JOB-LEVEL LEG AND NOT MORE MEMBER ASSERTIONS. These platform members are pseudo-services
    // that walk right up to being independent system functions, so what has to match Android is the
    // JOB: execution, results, and what the screen would render from the state left behind. The
    // simulation proved the difference is not academic -- every member answered correctly while the
    // queue stalled at 4 of 14 jobs and left 10 QUEUED forever. A per-member harness passes that build.
    // Cases 8, 16 and 18 are the ones that catch it.

    private class QClock(var t: Long = 1000L) : GtClock {
        override fun nowInstant(): String = "2026-11-17T12:00:00Z"
        override fun localNow(): GtLocalTime = GtLocalTime(2026, 11, 17, 12, 0, 0)
        override fun epochMs(): Long = t
    }

    private class QIds : GtIds {
        private var n = 0
        override fun newId(): String { n++; return "00000000-0000-4000-8000-" + n.toString().padStart(12, '0') }
    }

    /** This case's own root and nothing else -- the same shape as GtCertMapState17MacTest.MacPaths. */
    private class QPaths(private val root: Path) : GtImportPaths {
        override fun groupTrackRoot(): Path = root
        override fun tracksDir(): Path = root / "my_tracks"
        override fun dir(name: String): Path = root / name
        override fun cacheDir(): Path = root / "cache"
        override fun filesDir(): Path = root / "files"
    }

    private fun qe(
        id: String, pri: Int = 0, st: GtQueueStatus = GtQueueStatus.QUEUED, created: Long = 1000L,
        started: Long = 0L, dl: Int = 0, failed: Int = 0, tps: Double = 0.0, retry: Int = 0,
        completed: Long = 0L,
    ) = GtQueueEntry(
        id = id, status = st, downloadedTiles = dl, failedTiles = failed, retryCount = retry,
        createdAt = created, priority = pri, completedAt = completed, startedAt = started, tilesPerSec = tps,
    )

    // DLQIOS-2026-12-05: the iosDownloadQueue() leg is REMOVED with the class it certified -- the iPad runs the shared
    // GtDownloadQueue (Android's engine, moved verbatim, DLQSHARE-2026-12-05). The helpers above stay for the legs below.

    // ---- IOSPLAT3-2026-11-17: IosRecipeEnv, IosRideNetworks, IosRideImportPlatform ---------------
    // The three classes written after the queue leg, which had no coverage at all. Fred 11-17:
    // "remember we need a test harness for all of todays work to verify."

    @Test
    fun recipeNetworksAndImport() {
        val fs = FileSystem.SYSTEM
        val base = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "gtplat3_${Random.nextInt(100000, 999999)}"
        fs.createDirectories(base / "files")
        val paths = QPaths(base)

        // --- IosRecipeEnv: the four answered members --------------------------------------------
        val env = IosRecipeEnv(paths)
        eq("recipe|vecSlot", "VEC", env.vecSlot)
        eq("recipe|demSlot", "DEM", env.demSlot)
        // the DELEGATION is the contract, not a path guess: it must answer whatever IosTileEnv answers
        val tiles = IosTileEnv(paths)
        eq("recipe|storeExists delegates to IosTileEnv (VEC)", tiles.storeExists("VEC"), env.storeExists("VEC"))
        eq("recipe|storeExists delegates to IosTileEnv (nonsense)", tiles.storeExists("NOPE"), env.storeExists("NOPE"))

        // --- vectorBusyCount with NO runtime must THROW, not answer 0 ---------------------------
        // GtMapRecipe does `if (vectorBusyCount() > 0) return null`, so 0 means GO AHEAD.
        var threw = "did not throw"
        try { env.vectorBusyCount() } catch (e: Exception) { threw = e.message ?: "" }
        eq("recipe|vectorBusyCount refuses without a runtime", true, threw.contains("IOSRECIPE-2026-11-17"))
        eq("recipe|...and says why 0 is not an answer", true, threw.contains("go ahead"))

        // DLQIOS-2026-12-05: the BUSYREAD case is REMOVED -- it pinned the synchronous IosDownloadQueue's defect; the iPad
        // now runs the shared engine, whose jobs are async as on Android.

        // --- the two refusals, by name ----------------------------------------------------------
        var slotMsg = "did not throw"
        try { env.slotSources() } catch (e: Exception) { slotMsg = e.message ?: "" }
        eq("recipe|slotSources refuses", true, slotMsg.contains("IOSRECIPE-2026-11-17"))
        eq("recipe|...and warns an empty list would read as success", true, slotMsg.contains("no slots"))
        var derMsg = "did not throw"
        try { env.deriveRecipe("VEC") } catch (e: Exception) { derMsg = e.message ?: "" }
        eq("recipe|deriveRecipe refuses", true, derMsg.contains("IOSRECIPE-2026-11-17"))
        eq("recipe|...and is a throw, not the null GtMapRecipe would skip", true, derMsg.contains("not a null"))

        // --- IosRideNet: every j* field is org.json TEXT -----------------------------------------
        // The display name carries a FORWARD SLASH and a QUOTE: org.json escapes both, and the slash
        // escape is the one no other writer produces.
        run {
            val cfg = GtNetworkConfig(
                configId = "Group-ABC123", ownerType = GtOwnerType.RIDE, ownerId = "rider-1",
                displayName = "Bar 10 / the \"main\" loop", baseVersion = 1,
                region = "US", modemPreset = "MEDIUM_FAST", hopLimit = 3, txPower = 0,
                frequencySlot = 0, psk = "AAAA", role = "TAK_TRACKER", networkSsid = "GT-ABC123",
                networkPassword = null,
            )
            val n = IosRideNet(cfg)
            eq("ridenet|configId is plain", "Group-ABC123", n.configId)
            eq("ridenet|displayName is plain", "Bar 10 / the \"main\" loop", n.displayName)
            eq("ridenet|jRegion is QUOTED", "\"US\"", n.jRegion)
            eq("ridenet|jHopLimit is UNQUOTED", "3", n.jHopLimit)
            eq("ridenet|jBaseVersion is UNQUOTED", "1", n.jBaseVersion)
            eq("ridenet|jTxPower 0", "0", n.jTxPower)
            eq("ridenet|jOwnerType uses ownerType.db", "\"ride\"", n.jOwnerType)
            eq("ridenet|jDisplayName escapes / and \"",
                "\"Bar 10 \\/ the \\\"main\\\" loop\"", n.jDisplayName)
            eq("ridenet|jNetworkPassword null stays null", null, n.jNetworkPassword)
            eq("ridenet|jRole", "\"TAK_TRACKER\"", n.jRole)
        }

        // --- IosMeshDefaults: NOCONFIG-2026-11-22 ----------------------------------------------
        // ⛔ THE FALLBACK ASSERTION IS GONE because the fallback is gone. It used to certify that
        // GtMeshDefaults()'s defaults equalled 2.7e's literals -- i.e. it certified the very
        // behaviour that let a total read failure pass as success. There is nothing to fall back to
        // now, so now() either returns the file's values or throws naming the field.
        fact("mesh|now() in this bundle", IosMeshDefaults.now())

        // --- IosRideNetworks with no database: refuse, never pretend -----------------------------
        run {
            val nets = IosRideNetworks({ null })
            eq("ridenets|load with no db -> null", null, nets.load("Group-ABC123"))
            eq("ridenets|create with no db -> null", null, nets.create(RideNetOwner.RIDE, "r1", "Bar 10"))
            var ok = "ok"
            try { nets.deleteUnused("Group-ABC123") } catch (e: Exception) { ok = "THREW: ${e.message}" }
            eq("ridenets|deleteUnused with no db is a silent return", "ok", ok)
        }

        // --- IosRideImportPlatform: the work is KEPT, the absences are logged --------------------
        run {
            IosRideImportLauncher.clear()
            eq("rideimp|pending starts null", null, IosRideImportLauncher.pending)
            val plat = IosRideImportPlatform()
            var ok = "ok"
            try { plat.initMapSources(); plat.bringForward() } catch (e: Exception) { ok = "THREW: ${e.message}" }
            eq("rideimp|initMapSources and bringForward do not throw", "ok", ok)
            plat.offer("/tmp/ride-abc.gpx")
            eq("rideimp|offer KEEPS the path", "/tmp/ride-abc.gpx", IosRideImportLauncher.pending)
            IosRideImportLauncher.clear()
            eq("rideimp|clear resets it", null, IosRideImportLauncher.pending)
        }

        try { fs.deleteRecursively(base) } catch (e: Exception) { }

        println("IOSPLAT3 mac: $same SAME, $bad DIFF -- done")
        assertEquals(0, bad, "a class written after the queue leg answered differently from Android's documented behaviour")
        assertTrue(same > 28, "too few assertions ran ($same)")
    }
}
