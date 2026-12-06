package com.geeksville.mesh.convoy

/** CONFIGSHARE-2026-12-05: ConvoyConfig moved to shared code; these three stay Android's -- each reads Android's own store -- under the
 *  same names (ConvoyConfig.TILE_SOURCES / ACTIVE_TILE_SOURCE / TILE_DIR), so every caller is unchanged. Bodies as they were. */
val ConvoyConfig.TILE_SOURCES: Map<String, String>
    get() = MapSourceManager.getSlotSources()
        .associate { (key, _, url) -> key to url }
        .plus("SAT_LOCAL" to LOCAL_TILE_BASE + "SAT/{z}/{x}/{y}.png")

var ConvoyConfig.ACTIVE_TILE_SOURCE: String
    get() = MapSourceManager.activeSourceKey
    set(value) { MapSourceManager.setActive(value) }

val ConvoyConfig.TILE_DIR: java.io.File
    get() {
        val dir = java.io.File(GroupTrackStorage.tileRoot(), "maps/tiles")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
