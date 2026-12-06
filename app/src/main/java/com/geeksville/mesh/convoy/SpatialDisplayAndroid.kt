package com.geeksville.mesh.convoy

import android.content.Context
import android.os.Handler
import android.os.Looper

// SPATIALSHARE-2026-12-05 (step 4b-2b): Android's device pieces of the shared SpatialDisplayManager -- the same calls it made before
// the move: SpatialDbManager.init / getSpatialDb / getExtensionDb, LandAreas.createTables on the open database, the main-thread
// Handler, and a worker Thread. Called once from MeshUtilApplication.onCreate (SpatialDbManager.init keeps the application context
// either way). No rules here.
fun installSpatialDisplay(context: Context) {
    val app = context.applicationContext
    SpatialDisplayManager.host = object : SpatialDisplayHost {
        override fun ensureOpen() { SpatialDbManager.init(app) }
        override fun spatialDb(): SpatialDbRef? = SpatialDbManager.getSpatialDb()?.let { SpatialDbRef(it, it.path) }
        override fun extensionDbPath(): String? = SpatialDbManager.getExtensionDb()?.path
        override fun createLandTables() { SpatialDbManager.getSpatialDb()?.let { LandAreas.createTables(it) } }
        override fun post(block: () -> Unit) { Handler(Looper.getMainLooper()).post { block() } }
        override fun background(block: () -> Unit) { Thread { block() }.start() }
    }
}
