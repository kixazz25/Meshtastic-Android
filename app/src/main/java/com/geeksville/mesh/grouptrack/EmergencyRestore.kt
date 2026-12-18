package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.ConvoyConfig
import com.geeksville.mesh.convoy.TILE_DIR   // CONFIGSHARE-2026-12-05: Android's member, same name
import com.geeksville.mesh.convoy.ConvoyMapRecipe
import com.geeksville.mesh.convoy.DownloadQueueManager
import com.geeksville.mesh.convoy.ElevationTiles
import com.geeksville.mesh.convoy.GroupTrackStorage
import com.geeksville.mesh.convoy.MBTilesStore
import com.geeksville.mesh.convoy.QueueStatus
import com.geeksville.mesh.convoy.VectorTiles
import java.io.File
import kotlinx.coroutines.launch
import com.grouptrack.shared.log.gtLogger

/**
 * VECEMERGENCY-2026-10-31 (Fred 20:02): Maps > MAP RECOVERY > "Emergency download -- maps as of the conversion date": a SCREEN (it was a
 * one-tap toast). Downloads the maps of the conversion record (recipes/grouptrack_conversion.gtmaps), vector + elevation, replace off.
 * OPTION: "Delete my vector maps and elevation first" -- the stores VEC and DEM are removed, then everything is downloaded again
 * (a clean rebuild; also how a true download time is measured). Refused while vector / elevation jobs are still in the queue
 * (deleting a store under a running download). Same warning and estimate as the conversion screen. Trails, tracks, routes, waypoints
 * are never touched.
 */
object GtEmergency {
    private const val TAG = "MapConversion"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
    private const val TILES_PER_MIN = 3200.0   // VECRATE-2026-10-31: as GtMapConversion -- Droid 1 clean rebuild, Wi-Fi, 53,768 tiles in 16 min 40 s
    fun record() = File(GroupTrackStorage.dir("recipes"), ConvoyMapRecipe.CONVERSION)

    fun squares(): Set<Long> {
        val sq = HashSet<Long>()
        val f = record(); if (!f.exists()) return sq
        for (b in VectorTiles.boxesOf(f)) VectorTiles.squaresInBox(b[0], b[1], b[2], b[3], sq)
        return sq
    }

    /** Exact tiles for the squares, vector z0-14 + elevation z0-12 (as GtMapConversion). */
    // MAPRECIPESHARE-2026-11-25: the arithmetic moved to the SHARED GtRecipeMath (GtRecipesScreen.kt), so the iPad's recipes say the same.
    fun tiles(sq: Set<Long>): Long = GtRecipeMath.tiles(sq)

    fun timeText(tiles: Long): String = GtRecipeMath.timeText(tiles)

    fun storeMb(): Long = listOf(VectorTiles.SLOT, ElevationTiles.SLOT).sumOf { t ->
        listOf("", "-wal", "-shm").sumOf { File(ConvoyConfig.TILE_DIR, "$t.mbtiles$it").let { f -> if (f.exists()) f.length() else 0L } }
    } / 1_048_576L

    /** Run it. [clean] = delete VEC + DEM first. One line for the screen. */
    fun run(context: android.content.Context, clean: Boolean): String {
        val sq = squares()
        if (sq.isEmpty()) return "No conversion record on this phone — nothing to download."
        if (clean) {
            DownloadQueueManager.init(context)
            val busy = DownloadQueueManager.queue.value.count { (it.status == QueueStatus.QUEUED || it.status == QueueStatus.DOWNLOADING ||
                it.status == QueueStatus.PAUSED) && (it.refreshSlot == VectorTiles.SLOT || it.refreshSlot == ElevationTiles.SLOT) }
            if (busy > 0) return "$busy vector / elevation download(s) are still in the queue. Let them finish, or cancel them in MAP DOWNLOADS, " +
                "before deleting the maps."
            MBTilesStore.deleteSource(VectorTiles.SLOT); MBTilesStore.deleteSource(ElevationTiles.SLOT)
            log.i { "VECEMERGENCY deleted the vector maps and elevation (VEC, DEM) -- clean rebuild" }
        }
        val r = VectorTiles.queueSquares(context.applicationContext, sq, false, "emergency download")
        log.i { "VECEMERGENCY ${if (clean) "clean" else "fill gaps"}: ${r.first} job(s), ~${r.second} tiles queued at ${System.currentTimeMillis()}" }
        return if (r.first == 0) "Nothing could be queued." else
            "Queued ${r.first} download jobs" + (if (clean) " — everything downloads again." else " — only what is missing downloads.") +
            " Watch them in Map \u203a MAP DOWNLOADS."
    }
}

// RETIRE4-2026-12-18: GtEmergencyScreen retired (Emergency download left both menus 11-25, HIDECONV). The GtEmergency object above
// stays -- MapRecipes.kt and MapConversion.kt use it.
