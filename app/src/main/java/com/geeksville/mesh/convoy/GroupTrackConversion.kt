package com.geeksville.mesh.convoy

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.grouptrack.shared.log.gtLogger

/**
 * CONVERSION-2026-09-12: copy GroupTrack out of shared storage, through a SAF
 * tree grant, into app-private storage.
 *
 * \u26d4 WHY IT EXISTS. MANAGE_EXTERNAL_STORAGE is leaving the manifest, so the app
 * loses its own view of `Documents`. The rider grants the folder once and the
 * app copies what it needs out of it. \u2b50 No permission, no declaration, no
 * review.
 *
 * \u2b50 THE STRUCTURE IS UNCHANGED. Only the base moves:
 *     Documents/GroupTrack/  ->  <files>/GroupTrack/
 *     Documents/my_tracks/   ->  <files>/my_tracks/
 * \u26a0 my_tracks is a SIBLING of GroupTrack, not a child, exactly as the two sit
 * in Documents today.
 *
 * \u26d4 THIS ENGINE HAS NO UI AND NO DELETES. The picker, the screen and the
 * cleanup are separate; this is the part that must be right first.
 */
object GroupTrackConversion {

    private const val TAG = "GTConversion"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's

    /** \u2b50 The record IS the flag. Present and complete means never again. */
    const val RECORD_NAME = "conversion_record.json"

    /** Schema of the record, so a future reader knows what it is looking at. */
    private const val RECORD_VERSION = 1

    /** \u26d4 The two folders. NOTHING ELSE IN THE GRANTED TREE IS READ. */
    private const val DIR_GROUPTRACK = "GroupTrack"
    private const val DIR_MYTRACKS = "my_tracks"

    /**
     * \u26d4 EXCLUDED FROM THE COPY.
     *  \u2022 `maps` -- ~17 GB. SAF has no MOVE, only COPY, so copying needs room
     *    for BOTH. SAT.mbtiles alone is 16 GB in ONE FILE and cannot be split.
     *  \u2022 `*-journal` -- SQLite's working files, zero bytes on a clean close.
     *    Copying one is meddling in the engine's business.
     * \u2b50 An EXCLUSION list, not an inclusion one: anything the app gains later
     * comes across on its own rather than being forgotten.
     */
    private fun isExcluded(name: String): Boolean =
        name == "maps" || name.endsWith("-journal")

    // ── the result ──────────────────────────────────────────────────────

    data class Item(
        val path: String,
        val srcBytes: Long,
        val dstBytes: Long,
        val ok: Boolean,
        val error: String? = null,
    )

    data class StepResult(
        val name: String,
        val found: Boolean,
        val items: List<Item>,
        val ok: Boolean,
        val error: String? = null,
        val startedAt: Long,
        val endedAt: Long,
    ) {
        val copied: Int get() = items.count { it.ok }
        val bytes: Long get() = items.filter { it.ok }.sumOf { it.dstBytes }
    }

    data class Outcome(
        val ok: Boolean,
        val treeUri: String,
        val steps: List<StepResult>,
        val error: String? = null,
    )

    // ── the record ──────────────────────────────────────────────────────

    private fun recordFile(ctx: Context): File? =
        GroupTrackStorage.internalBase()?.let { File(it, RECORD_NAME) }

    /**
     * \u2b50 THE TRIGGER. Present and complete means the conversion never runs again.
     *
     * \u26d4 A FLAG, NOT A DISK CHECK. `Documents` belongs to the rider and anything
     * can end up in it; a migration that decided by looking for a folder NAME
     * would re-fire on an unrelated file months later and offer to import over
     * live data.
     *
     * \u26a0 It lives in internal storage, so it dies with an uninstall -- which is
     * correct: an uninstall wipes internal storage anyway and a reinstall
     * genuinely should offer the conversion again.
     */
    fun isComplete(ctx: Context): Boolean {
        val f = recordFile(ctx) ?: return false
        if (!f.exists()) return false
        return try {
            JSONObject(f.readText()).optBoolean("complete", false)
        } catch (e: Exception) {
            log.w { "record unreadable: ${e.message}" }
            false
        }
    }

    /**
     * FRESHINSTALL-2026-09-13: has this package ever been updated?
     *
     * \u2b50 Android records firstInstallTime and lastUpdateTime per package. On a
     * FRESH install they are IDENTICAL -- the install IS the last update. After
     * any update they differ.
     *
     * \u26d4 THIS IS A FACT THE SYSTEM RECORDS, not an inference. Detecting a fresh
     * install from a granted permission, or from the size of a database, is a
     * guess that can be wrong about the rider who least deserves it.
     *
     * \u26a0 It reads a deliberate uninstall-and-reinstall as FRESH. That is
     * correct: the uninstall took the app-private data with it, so there is
     * nothing of theirs to migrate either way.
     *
     * \u26a0 On failure it returns FALSE -- "treat it as an update". The cost of
     * being wrong that way is one screen a rider did not need; the cost of the
     * other way is data left behind in a folder the app can no longer read.
     */
    fun isFreshInstall(ctx: Context): Boolean = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val fresh = pi.firstInstallTime == pi.lastUpdateTime
        log.i { ("isFreshInstall=$fresh (first=${pi.firstInstallTime} " +
            "last=${pi.lastUpdateTime})") }
        fresh
    } catch (e: Exception) {
        log.w { "isFreshInstall failed, assuming update: ${e.message}" }
        false
    }

    /**
     * FRESHINSTALL-2026-09-13: close the record with nothing having been moved.
     *
     * \u2b50 "Nothing to migrate" is a RESOLVED conversion, not a pending one --
     * otherwise a new rider is asked on every launch forever.
     */
    fun recordFreshInstall(ctx: Context) {
        log.i { "fresh install -- no migration, closing the record" }
        writeRecord(ctx, Outcome(true, "none (fresh install)", emptyList()))
    }

    /** The raw record, for the diagnostics screen and the problem report. */
    fun readRecord(ctx: Context): String? =
        recordFile(ctx)?.takeIf { it.exists() }?.let {
            try { it.readText() } catch (e: Exception) {
                log.w { "readRecord: ${e.message}" }; null
            }
        }

    /**
     * \u26a0 DETAILED ENOUGH TO TROUBLESHOOT, because once storage is internal
     * `adb shell cat` and `ls` no longer reach the app's files and `run-as` is
     * refused on release builds. \u26d4 THIS RECORD IS THE ONLY WINDOW LEFT: per
     * item, both sizes and whether they matched; the exception text, not just
     * "failed"; the granted URI, so it is clear what the rider actually picked;
     * and a timestamp per step, which distinguishes a hang from an error.
     */
    private fun writeRecord(ctx: Context, outcome: Outcome) {
        val f = recordFile(ctx) ?: run {
            log.e { "no internal base -- cannot write the record" }
            return
        }
        try {
            val steps = JSONArray()
            for (s in outcome.steps) {
                val items = JSONArray()
                for (i in s.items) {
                    items.put(JSONObject().apply {
                        put("path", i.path)
                        put("srcBytes", i.srcBytes)
                        put("dstBytes", i.dstBytes)
                        put("ok", i.ok)
                        i.error?.let { put("error", it) }
                    })
                }
                steps.put(JSONObject().apply {
                    put("step", s.name)
                    put("found", s.found)
                    put("ok", s.ok)
                    put("copied", s.copied)
                    put("bytes", s.bytes)
                    put("startedAt", s.startedAt)
                    put("endedAt", s.endedAt)
                    put("ms", s.endedAt - s.startedAt)
                    s.error?.let { put("error", it) }
                    put("items", items)
                })
            }
            f.parentFile?.mkdirs()
            f.writeText(JSONObject().apply {
                put("recordVersion", RECORD_VERSION)
                put("complete", outcome.ok)
                put("treeUri", outcome.treeUri)
                put("writtenAt", System.currentTimeMillis())
                outcome.error?.let { put("error", it) }
                put("steps", steps)
            }.toString(2))
            log.i { "record written: ${f.absolutePath}" }
        } catch (e: Exception) {
            log.e { "writeRecord FAILED: ${e.message}" }
        }
    }

    // CONVOUT-2026-12-03 (Fred 05:38): the copy engine (run, inspectMaps, moveOutMaps, copyMaps, renameSources and
    // their helpers) is REMOVED. What stays is the record: isComplete + isFreshInstall decide 'too old to update'.
}
