package com.geeksville.mesh.grouptrack

import androidx.compose.runtime.mutableStateOf
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.queue.GtQueueEntry
import com.grouptrack.shared.queue.GtQueueStatus
import com.grouptrack.shared.text.gtJavaDoubleText
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sinh

/** OFFGRIDSHARE-2026-12-05: the primitives GtOffGrid needs -- each platform's, nothing else. */
interface GtOffGridHost {
    /** Android: GtMapEngine.isVectorCached() (VECONE-2026-11-01: true -- the only map). */
    fun isVector(): Boolean
    /** The held tiles' (x, y) at one zoom -- the shared GtMBTiles.xyAtZoom over the platform's store. */
    fun xyAtZoom(slot: String, z: Int): List<Pair<Long, Long>>
    /** Every entry in the download queue, as the shared record. */
    fun pending(): List<GtQueueEntry>
    /** Run [work] off the main thread (Android: Thread { }.start()). */
    fun background(work: () -> Unit)
    /** Post [work] to the main thread (Android: Handler(Looper.getMainLooper()).post). */
    fun onMain(work: () -> Unit)
}

/**
 * GTOFFGRID-2026-10-23 (Fred 11:11): FILTER > OFF-GRID MAPS. The planner's two Show-downloads overlays, copied as is.
 * [js] is the ONE MAP page, set by GtAreaHost (Android) / the iPad host.
 * OFFGRIDSHARE-2026-12-05 (Fred 12-05 07:45): MOVED VERBATIM from Android's MapScreens.kt to shared code -- same name,
 * same package, same members, so both platforms run ONE copy. Only [host]'s primitives differ.
 */
object GtOffGrid {
    var js: (String) -> Unit = {}
    var host: GtOffGridHost? = null   // CODE RULE 1: null = no platform has installed its primitives yet -> both views do nothing
    val available = mutableStateOf(false)
    val downloading = mutableStateOf(false)

    private fun deg(rad: Double): Double = rad * (180.0 / PI)   // Math.toDegrees

    /** Available: SAT tiles at z16, merged into runs per row (OVERLAYZ16-2026-08-12E) -- where you hold DETAIL.
     *  GTFIX2-2026-10-23 (Fred 11:36): RESTORED -- this view was working; GTFIX1 changed it by mistake. */
    fun setAvailable(on: Boolean) {
        available.value = on
        if (!on) { js("clearDownloadedAreas()"); return }
        val h = host ?: return
        h.background {
            val bounds = mutableListOf<String>()
            // VECPORTS-2026-10-31: on vector the held maps are the VEC store (max z14); SAT z16 had nothing to show
            val vec = h.isVector()
            val type = if (vec) "VEC" else "SAT"
            val z = if (vec) 14 else 16; val n = 1 shl z
            val byRow = HashMap<Long, MutableList<Long>>()
            for ((x, y) in h.xyAtZoom(type, z)) byRow.getOrPut(y) { ArrayList() }.add(x)
            for ((ry, xs) in byRow) {
                xs.sort()
                var i = 0
                while (i < xs.size) {
                    var j = i
                    while (j + 1 < xs.size && xs[j + 1] == xs[j] + 1) j++
                    val tN = deg(atan(sinh(PI * (1.0 - 2.0 * ry / n))))
                    val tS = deg(atan(sinh(PI * (1.0 - 2.0 * (ry + 1) / n))))
                    val tW = xs[i].toDouble() / n * 360.0 - 180.0
                    val tE = (xs[j] + 1).toDouble() / n * 360.0 - 180.0
                    bounds.add("{\"n\":" + gtJavaDoubleText(tN) + ",\"s\":" + gtJavaDoubleText(tS) +
                        ",\"e\":" + gtJavaDoubleText(tE) + ",\"w\":" + gtJavaDoubleText(tW) + "}")
                    i = j + 1
                }
            }
            gtLogger("Overlay").i { "GTOFFGRID available: ${bounds.size} rect(s) from $type z$z" }
            val json = "[" + bounds.joinToString(",") + "]"
            h.onMain { if (available.value) js("showDownloadedAreas($json)") }
        }
    }

    /** Downloading: every DOWNLOADING / QUEUED job's box; a corridor's box is an estimate, drawn hollow. */
    fun setDownloading(on: Boolean) {
        downloading.value = on
        if (!on) { js("clearQueuedAreas()"); return }
        val h = host ?: return
        val pending = h.pending().filter {
            it.status == GtQueueStatus.DOWNLOADING || it.status == GtQueueStatus.QUEUED }
        val bounds = pending.map { e ->
            "{" + "\"n\":" + gtJavaDoubleText(e.north) + ",\"s\":" + gtJavaDoubleText(e.south) + ",\"e\":" + gtJavaDoubleText(e.east) +
                ",\"w\":" + gtJavaDoubleText(e.west) +
                ",\"corridor\":" + (e.geomHash.isNotEmpty()) + ",\"label\":\"" + e.label.replace("\"", "") + "\"}"
        }
        js("showQueuedAreas([" + bounds.joinToString(",") + "])")
    }
}
