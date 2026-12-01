package com.geeksville.mesh.grouptrack

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import com.geeksville.mesh.convoy.GtFileFamily
import com.geeksville.mesh.convoy.GtFileHome
import com.geeksville.mesh.convoy.GtFileRow
import com.geeksville.mesh.convoy.GtFolders
import com.grouptrack.shared.artifact.GtArtifactSink
import com.grouptrack.shared.log.gtLogger

/*
 * SHAREDPICKER-2026-12-01: Android's half of the shared picker service -- the existing calls, lifted, not new behaviour.
 *   list   = GtFileHome.rowsIn (ROWSIN-2026-11-17, the ONE lookup primitive), now carrying each row's date and size
 *   delete = contentResolver.delete on the row (the body the picker had, ONEPICKER-2026-11-17)
 *   rename = the row's DISPLAY_NAME (allowed: these are rows GroupTrack itself wrote)
 * and the share SINK the iPad already has (GtArtifactSink, ARTIFACTSVC-2026-11-19), over Android's existing mail code:
 *   emailAll = the picker's EMAIL intent (EMAILOPT / EMAILHOUSE-2026-11-17, ACTION_SEND_MULTIPLE, "* / *", chooser)
 *   emailText = ConvoySettingsScreen's trail-check SEND (ACTION_SEND text/plain, chooser)
 *   saveToMapFeatures = GtFileHome.save(MAP_FEATURES), handle = that row's content uri
 */
class GtFoldersAndroid(private val ctx: Context) : GtFolders {
    private val log = gtLogger("GtFoldersAndroid")

    override fun list(family: GtFileFamily): List<GtFileRow> =
        GtFileHome.rowsIn(ctx, family).map { GtFileRow(it.uri.toString(), it.name, it.modifiedMs, it.sizeBytes) }

    override fun rename(row: GtFileRow, newName: String): Boolean = try {
        val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
        ctx.contentResolver.update(Uri.parse(row.handle), cv, null, null) > 0
    } catch (e: Exception) { log.w { "SHAREDPICKER rename failed " + row.name + ": " + e.message }; false }

    override fun delete(row: GtFileRow): Boolean = try {
        ctx.contentResolver.delete(Uri.parse(row.handle), null, null) > 0
    } catch (e: Exception) { log.w { "ONEPICKER delete failed " + row.name + ": " + e.message }; false }
}

class GtArtifactSinkAndroid(private val ctx: Context) : GtArtifactSink {
    private val log = gtLogger("GtArtifactSinkAndroid")

    override fun saveToMapFeatures(fileName: String, text: String): String? {
        val saved = GtFileHome.save(ctx, GtFileFamily.MAP_FEATURES, fileName, text) ?: return null
        return GtFileHome.rowsIn(ctx, GtFileFamily.MAP_FEATURES).firstOrNull { it.name.equals(saved, ignoreCase = true) }?.uri?.toString()
    }

    override fun email(handle: String, fileName: String, subject: String, body: String): Boolean =
        emailAll(listOf(handle), subject, body)

    override fun emailAll(handles: List<String>, subject: String, body: String): Boolean {
        if (handles.isEmpty()) { log.w { "EMAILALL: empty list -- nothing presented" }; return false }
        // EMAILOPT-2026-11-17 / EMAILHOUSE-2026-11-17: moved from the picker's EMAIL button, unchanged.
        val uris = ArrayList<Uri>(handles.map { Uri.parse(it) })
        val mail = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            ctx.startActivity(Intent.createChooser(mail, "Email " + handles.size + " file(s)").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    override fun emailText(subject: String, body: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        return runCatching { ctx.startActivity(Intent.createChooser(send, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
