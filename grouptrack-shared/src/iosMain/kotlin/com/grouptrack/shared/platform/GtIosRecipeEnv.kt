package com.grouptrack.shared.platform

import com.grouptrack.shared.imports.GtImportPaths
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.maprecipe.GtRecipeEnv
import com.grouptrack.shared.maprecipe.GtRecipeResult
import com.grouptrack.shared.mapsource.GtMapSpec
import com.grouptrack.shared.queue.GtQueueStatus

/**
 * IOSRECIPE-2026-11-17: GtRecipeEnv on the iPad. FOUR of six members answered, TWO refused by name.
 *
 * ⭐ NOTHING HERE IS NEWLY WRITTEN THAT THE TREE ALREADY HAD, and that took a reference check to see
 * (Fred 11-17: "remember to check function ref for existing methods"). [storeExists] was about to be
 * written a second time: IosTileEnv -- a GtTileStoreEnv, so grepping the interface name GtMBTilesEnv
 * found nothing -- already answers it, already certified. METHOD RULE 1 again: verify by DECLARED
 * NAME, never by the name you expected.
 *
 * ⚠ WHY TWO ARE REFUSED RATHER THAN FAKED, and why these two specifically:
 *
 *  slotSources -- Android reads MapSourceManager's registry (defaultSlots joined to sources from
 *  map_sources.json). PORTABLE: IosMapSpecEnv.readAsset already reads bundle assets, so the asset
 *  mechanism exists -- but the registry itself is ~400 lines of Android object and porting it is its
 *  own change with its own certification, not a line in this file.
 *  ⛔ AND THE INTERFACE COMMENT IS WRONG. It says "(slot, short label, source id)"; Android returns
 *  Triple(slot.legacyKey, source.shortLabel, source.baseUrl) and GtMapRecipe writes that third value
 *  as "source" in the recipe JSON. Anyone porting this must copy the BEHAVIOUR (a baseUrl), not the
 *  comment, or the recipes will differ by one field and still look right.
 *
 *  deriveRecipe -- the quadtree, ConvoyDownloadQueue.kt:885. ConvoyMapRecipe's own header says why it
 *  was never ported: "deriveRecipe runs the quadtree -- hundreds of COUNT queries per slot against
 *  MBTilesStore -- so porting it HERE would have made the recipe's certification depend on the tile
 *  store's. It is certified with pass 3 instead." That reasoning did not expire when the iPad arrived.
 *  Porting it is a DECISION about coupling two certifications, not a mechanical port, so it waits for
 *  one rather than being smuggled in here.
 */
class IosRecipeEnv(
    private val paths: GtImportPaths = IosImportPaths(),
    private val tiles: IosTileEnv = IosTileEnv(paths),
    /**
     * IOSRECIPE-2026-11-17: the queue runtime, injected and nullable, for exactly the reason given on
     * IosQueuePlatform (CODE RULE 1): a runtime exists and is certified, nothing in the app constructs
     * one yet because that needs a real URLSession fetch. See [vectorBusyCount] for why a missing
     * runtime must throw here rather than answer.
     */
    private val queue: com.grouptrack.shared.queue.GtDownloadQueue? = null,
) : GtRecipeEnv {

    private val log = gtLogger("GtMapRecipe")   // 2.7e's tag

    /** 2.7e MBTilesStore.storeExists(slot) -- already answered by IosTileEnv, and already certified. */
    override fun storeExists(slot: String): Boolean = tiles.storeExists(slot)

    override val vecSlot: String = GtMapSpec.VEC_SLOT
    override val demSlot: String = GtMapSpec.DEM_SLOT

    /**
     * 2.7e: init(context), THEN count QUEUED/DOWNLOADING/PAUSED jobs whose refreshSlot is VEC or DEM.
     * The load is part of the check, not setup -- so it happens here, not in a constructor, exactly as
     * Android calls DownloadQueueManager.init(context) inside the member. (BUSYREAD-2026-11-17 retired by
     * DLQIOS-2026-12-05: the iPad runs the shared engine, loaded at init, whose jobs are async as on Android.)
     *
     * ⛔ A MISSING RUNTIME THROWS AND MUST NOT ANSWER 0. GtMapRecipe does
     * `if (env.vectorBusyCount() > 0) return null` -- so 0 does not mean "unknown", it means GO AHEAD.
     * Answering 0 because there is no queue to ask would green-light a recipe build while a vector or
     * elevation refresh might be running: the recipe would be derived against a store being written
     * underneath it, report success, and be wrong in a way nothing logs. Silent degradation again, and
     * the inverted sense of the return value is what makes it easy to get wrong.
     */
    override fun vectorBusyCount(): Int {
        val q = queue ?: run {
            log.e { "IOSRECIPE-2026-11-17: vectorBusyCount refused -- no download-queue runtime wired" }
            throw IllegalStateException(
                "IOSRECIPE-2026-11-17: GtRecipeEnv.vectorBusyCount was called with no download-queue " +
                "runtime wired, and it cannot answer 0: GtMapRecipe reads 0 as 'no refresh is running, " +
                "go ahead', so a guess would build a recipe against a store that may be being written. " +
                "The app passes the shared engine (IosDownloads.core, DLQIOS-2026-12-05); this caller passed none."
            )
        }
        return q.queue.value.count {   // DLQIOS-2026-12-05: the shared engine (loaded at init, as Android's init(context))
            (it.status == GtQueueStatus.QUEUED || it.status == GtQueueStatus.DOWNLOADING ||
                it.status == GtQueueStatus.PAUSED) &&
                (it.refreshSlot == vecSlot || it.refreshSlot == demSlot)
        }
    }

    /** RECIPEPORT-2026-12-23: the catalogue's default slots (GtMapSpec.slotSources) -- was a refusal (IOSRECIPE-2026-11-17). */
    override fun slotSources(): List<Triple<String, String, String>> = GtMapSpec.slotSources(IosMapSpecEnv)

    /** RECIPEPORT-2026-12-23: the shared scan (GtRecipeScan) over this store -- was a refusal (IOSRECIPE-2026-11-17). */
    override fun deriveRecipe(slot: String): GtRecipeResult? {
        val store = com.grouptrack.shared.mbtiles.GtMBTiles(tiles)
        val levels = store.zoomLevelsPresent(slot)
        if (levels.isEmpty()) { log.i { "RECIPE-2026-08-12L $slot: nothing stored" }; return null }
        return com.grouptrack.shared.maprecipe.GtRecipeScan.derive(slot, levels) { ty, z, sh -> store.countByParent(ty, z, sh) }
    }
}
