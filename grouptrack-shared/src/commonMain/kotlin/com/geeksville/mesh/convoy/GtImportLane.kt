package com.geeksville.mesh.convoy

import com.grouptrack.shared.log.gtLogger

/**
 * IMPORTLANE-2026-12-23 (Fred 12-23 10:56: "do not allow a second import to be launched until last one is completed"; 10:57: map
 * downloads keep running). ONE import at a time, shared by Android and the iPad. An import holds the lane from its start until its last
 * database commit; anything that would start another (a tapped file, the restore checklist, IMPORT) is refused with this message.
 * Called on the main thread only (the import screen, the file-open dispatch, the restore checklist), so a plain state is enough.
 */
object GtImportLane {
    private val log = gtLogger("ImportLane")
    /** The import running now: its file name(s). "" = none. */
    val running = androidx.compose.runtime.mutableStateOf("")
    /** Where it is, e.g. "file 2 of 3". */
    val where = androidx.compose.runtime.mutableStateOf("")
    val busy: Boolean get() = running.value.isNotEmpty()
    /** DRSESSION-2026-12-23 (Fred 16:39): THE RESTORE FLAG -- the .gtdr/.gtgx being restored, set BEFORE its unpack (GtDrPack.arrived) and
     *  cleared when its checklist closes. "" = none. While set, files opened from outside are refused; its own RESTOREs run. */
    val restore = androidx.compose.runtime.mutableStateOf("")
    /** An import running OR a restore open -- what a file opened from outside must wait for. */
    val blocked: Boolean get() = busy || restore.value.isNotEmpty()

    /** Takes the lane for [what]; false = another import holds it (nothing started). */
    fun tryStart(what: String): Boolean {
        if (busy) { log.w { "$MARK: refused \"$what\" -- \"${running.value}\" is running" }; return false }
        running.value = what; where.value = ""
        log.i { "$MARK: start -- $what" }
        return true
    }
    fun progress(text: String) { where.value = text }
    /** After the import's last commit. */
    fun end() {
        log.i { "$MARK: done -- ${running.value}" }
        running.value = ""; where.value = ""
    }
    fun busyMessage(): String = if (!busy && restore.value.isNotEmpty())   // DRSESSION-2026-12-23
        "A restore is open (" + restore.value + "). Finish it and tap DONE, then open this file again." else
        "An import is running (" + running.value + (if (where.value.isNotEmpty()) ", " + where.value else "") +
        "). Open this file again when it finishes."
    private const val MARK = "IMPORTLANE-2026-12-23"
}
