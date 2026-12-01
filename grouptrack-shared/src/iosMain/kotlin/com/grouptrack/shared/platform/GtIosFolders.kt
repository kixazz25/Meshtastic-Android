package com.grouptrack.shared.platform

import com.geeksville.mesh.convoy.GtFileFamily
import com.geeksville.mesh.convoy.GtFileRow
import com.geeksville.mesh.convoy.GtFolders
import com.grouptrack.shared.log.gtLogger
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * SHAREDPICKER-2026-12-01: the iPad's half of the shared picker service -- its four folders under the storage root
 * (ROOT = the root itself; the others = root / dirName, where IosArtifactSink already writes Map Features). Files only;
 * okio's own calls for list / metadata / move / delete.
 */
class IosFolders : GtFolders {
    private val log = gtLogger("IosFolders")
    private val fs = FileSystem.SYSTEM

    private fun dir(family: GtFileFamily): Path {
        val root = iosStorage().root().toString().toPath()
        return if (family == GtFileFamily.ROOT) root else root / family.dirName
    }

    override fun list(family: GtFileFamily): List<GtFileRow> = try {
        val d = dir(family)
        if (!fs.exists(d)) emptyList()
        else fs.list(d).mapNotNull { p ->
            val m = fs.metadataOrNull(p) ?: return@mapNotNull null
            if (!m.isRegularFile) null else GtFileRow(p.toString(), p.name, m.lastModifiedAtMillis ?: 0L, m.size ?: 0L)
        }
    } catch (e: Throwable) { log.e { "SHAREDPICKER: list " + family.dirName + " failed: " + e.message }; emptyList() }

    override fun rename(row: GtFileRow, newName: String): Boolean = try {
        val from = row.handle.toPath()
        val to = (from.parent ?: return false) / newName
        if (fs.exists(to)) false else { fs.atomicMove(from, to); true }
    } catch (e: Throwable) { log.w { "SHAREDPICKER rename failed " + row.name + ": " + e.message }; false }

    override fun delete(row: GtFileRow): Boolean = try {
        fs.delete(row.handle.toPath(), mustExist = true); true
    } catch (e: Throwable) { log.w { "ONEPICKER delete failed " + row.name + ": " + e.message }; false }
}
