// SEAM2PATHS-2026-11-16: Context.cacheDir/filesDir -> the shared storage socket
package com.geeksville.mesh.convoy

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtPathsAndroid

/**
 * RIDESEND-2026-09-23 — sends a ride. SENDING IS THE LOCK (Fred 09-23): after the first send only
 * the date can change. The file sent is the STORED ride file (ConvoyRideJsonWriter.rideFile) — the
 * same file apply reads, so the leader's tablet and every rider's hold identical bytes.
 *
 * Share mechanics copied from ConvoyTransferRideScreen: copy into cacheDir (what the FileProvider
 * paths allow), same MIME type and .convoy extension, so the existing "open with" handling catches it.
 * ⚠ The existing receiver (ConvoyFileReceiver) still expects format 2 — import is the next change.
 */
object ConvoyRideSend {

    private const val TAG = "ConvoyRideSend"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
    const val MIME = "application/x-convoy-ride"

    /** STEP14E-2026-11-08 (Fred 12:48): the invite's line for riders without GroupTrack (only when GPX files are attached). */
    // STEP14E-B-2026-11-08 (Fred 13:03): other navigation users download the attachments to their Download folder, then import the
    // GPX files with their own app's import function.
    private const val NO_GT_TEXT = "Using another navigation app? Download the two GPX attachments to your Download folder, then " +
        "import them with your app's import function: one is the route, the other is the trailhead and the ride's waypoints."

    /** Opens the share sheet and locks the ride. Returns null on success, or why it cannot be sent. */
    fun send(context: Context, rideId: String): String? {
        val missing = ConvoyRideJsonWriter.save(context, rideId)
            ?: return "The ride file could not be written."
        if (missing.isNotEmpty()) return "Not ready to send \u2014 missing: " + missing.joinToString(", ")
        val stored = ConvoyRideJsonWriter.rideFile(context, rideId)
        if (!stored.exists()) return "The ride file is missing."
        return try {
            val ride = org.json.JSONObject(stored.readText()).optJSONObject("ride")
            val name = ride?.optString("name", "Ride") ?: "Ride"
            val date = ride?.optString("date", "") ?: ""
            // INVITE2-2026-10-03 (Fred): the attachment is named after the ride -- "panguitch 1 - Wed 7 Oct.convoy".
            // File-safe like the 10-01 GPX fix; the .convoy ending is what opens it in GroupTrack.
            val label = com.grouptrack.shared.ride.GtRideInvite.label(name, date)   // T5INVITE-2026-12-18: the ONE label rule (shared)
            GtPathsAndroid.cache(context).listFiles { f -> f.name.endsWith(".convoy") }?.forEach { it.delete() }
            val out = File(GtPathsAndroid.cache(context), "$label.convoy")
            stored.copyTo(out, overwrite = true)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", out)
            // STEP14E-2026-11-08 (Fred 12:48): riders WITHOUT GroupTrack get the route and the trailhead + waypoints as two GPX files,
            // cut from the package's own gpx (shared GtRideJson.splitGpx) so they always match it. Own folder, emptied per send.
            val sendDir = File(GtPathsAndroid.cache(context), "ride_send").also { d -> d.listFiles()?.forEach { it.delete() }; d.mkdirs() }
            val rideData = org.json.JSONObject(stored.readText()).optJSONObject("rideData")
            val gpx = if (rideData == null || rideData.isNull("gpx")) "" else rideData.optString("gpx", "")
            val gpxUris = ArrayList<android.net.Uri>()
            if (gpx.isNotBlank()) {
                val parts = com.grouptrack.shared.ride.GtRideJson.splitGpx(gpx)
                val routeFile = File(sendDir, "$label - route.gpx").also { it.writeText(parts.route) }
                gpxUris += FileProvider.getUriForFile(context, "${context.packageName}.provider", routeFile)
                parts.waypoints?.let { w ->
                    val wptFile = File(sendDir, "$label - trailhead and waypoints.gpx").also { it.writeText(w) }
                    gpxUris += FileProvider.getUriForFile(context, "${context.packageName}.provider", wptFile)
                }
            }
            // T5INVITE-2026-12-18 (STEP 22; Fred 10:24-10:25): the ride's calendar entry is the 4th attachment, and every word of the
            // invite comes from the ONE shared builder -- two attachments explained for GroupTrack riders, three for everyone else.
            val hasRoute = gpxUris.isNotEmpty(); val hasWpts = gpxUris.size >= 2
            val ics = com.grouptrack.shared.ride.GtRideJson.ics(stored.readText(), com.geeksville.mesh.convoy.HomeStateImportController.env().clock.epochMs())
            if (ics != null) {
                val icsFile = File(sendDir, com.grouptrack.shared.ride.GtRideIcs.fileName(label)).also { it.writeText(ics) }
                gpxUris += FileProvider.getUriForFile(context, "${context.packageName}.provider", icsFile)
            }
            val isPublic = ride?.optBoolean("isPublic", false) == true
            val inviteText = com.grouptrack.shared.ride.GtRideInvite.text(name, date, isPublic, label, hasRoute, hasWpts, ics != null)
            val inviteHtml = com.grouptrack.shared.ride.GtRideInvite.html(name, date, isPublic, label, hasRoute, hasWpts, ics != null)
            // STEP14E-2026-11-08: with GPX files the share carries several attachments (SEND_MULTIPLE + ClipData so the chosen app may
            // read every one); a ride with no GPX goes exactly as before (SEND, the ride's own MIME type).
            val intent = if (gpxUris.isEmpty()) Intent(Intent.ACTION_SEND).apply {
                type = MIME
                putExtra(Intent.EXTRA_SUBJECT, com.grouptrack.shared.ride.GtRideInvite.subject(name, date))   // T5INVITE-2026-12-18
                putExtra(Intent.EXTRA_TEXT, inviteText)
                putExtra(Intent.EXTRA_HTML_TEXT, inviteHtml)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                val all = ArrayList<android.net.Uri>().apply { add(uri); addAll(gpxUris) }
                type = "*/*"
                putExtra(Intent.EXTRA_SUBJECT, com.grouptrack.shared.ride.GtRideInvite.subject(name, date))   // T5INVITE-2026-12-18
                putExtra(Intent.EXTRA_TEXT, inviteText)
                putExtra(Intent.EXTRA_HTML_TEXT, inviteHtml)
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, all)
                clipData = android.content.ClipData.newRawUri("", all[0]).also { c -> all.drop(1).forEach { c.addItem(android.content.ClipData.Item(it)) } }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "Send ride via...")
            if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            ConvoyRideStore.markDistributed(rideId)   // THE LOCK
            log.i { "RIDESEND-2026-09-23: $rideId shared and locked" }
            null
        } catch (e: Exception) {
            log.e { "send failed: ${e.message}" }
            "Send failed: ${e.message}"
        }
    }
}
