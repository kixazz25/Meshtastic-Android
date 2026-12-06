package com.geeksville.mesh.convoy

import com.grouptrack.shared.imports.GtFiles
import com.grouptrack.shared.imports.GtImportPaths
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File

// MAPSTATESHARE-2026-12-05 (step 4b-2a): Android's two device pieces of the shared MapStateStore -- the file calls and the
// state folder root, the SAME objects MapStateStore built in its lazy before the move. Called once from
// MeshUtilApplication.onCreate, right after GroupTrackStorage.remember, so they are in place before any screen, worker or
// service reads a map's state.
fun installMapStateStore() {
    // No Context, as 2.7e: only the folder rules are used. The StateData idiom.
    MapStateStore.files = object : GtFiles {
        override val fs: FileSystem = FileSystem.SYSTEM
        override fun setLastModified(path: Path, epochMs: Long): Boolean = File(path.toString()).setLastModified(epochMs)
        override fun lastModified(path: Path): Long = File(path.toString()).lastModified()
        override fun list(dir: Path): List<Path> = File(dir.toString()).listFiles()?.map { it.toOkioPath() } ?: emptyList()
    }
    MapStateStore.paths = object : GtImportPaths {
        override fun groupTrackRoot(): Path = GroupTrackStorage.root().toOkioPath()
        override fun dir(name: String): Path = GroupTrackStorage.dir(name).toOkioPath()
        override fun tracksDir(): Path = throw UnsupportedOperationException("MapStateStore: state folder only")
        override fun cacheDir(): Path = throw UnsupportedOperationException("MapStateStore: state folder only")
        override fun filesDir(): Path = throw UnsupportedOperationException("MapStateStore: state folder only")
    }
}
