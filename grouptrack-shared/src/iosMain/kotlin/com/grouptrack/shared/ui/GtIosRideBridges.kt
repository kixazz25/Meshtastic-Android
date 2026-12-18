package com.grouptrack.shared.ui

import com.grouptrack.shared.platform.GtGeo   // PICKERSEAMS-2026-12-01
import com.grouptrack.shared.platform.IosGeocoder
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.RideCreateBridge
import com.geeksville.mesh.convoy.RidesBridge
import com.geeksville.mesh.grouptrack.Gt
import com.geeksville.mesh.grouptrack.LocalGtPanelChrome
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.IosArtifactSink
import com.grouptrack.shared.platform.IosClock
import com.grouptrack.shared.platform.IosRideFiles
import com.grouptrack.shared.platform.IosSettings
import com.grouptrack.shared.ride.GtRideJson
import com.grouptrack.shared.ride.GtRideStore
import com.grouptrack.shared.ride.RideFiles
import com.grouptrack.shared.ride.RideRow
import com.grouptrack.shared.settings.GtSession
import kotlinx.serialization.json.JsonObject

/**
 * MYRIDESCOLLAPSE-2026-11-26 -- the iPad's half of the SHARED ride screens, mirroring
 * app/src/main/java/com/geeksville/mesh/convoy/AndroidRideBridges.kt field for field.
 *
 * ⛔ NO SHARED CODE AND NO ANDROID CODE IS ADDED OR CHANGED BY THIS FILE. Every value below is a
 *    reference to something that already existed, or the bridge field's OWN documented default for
 *    a host that cannot do it. CODE RULE 1 is honoured by the bridge classes themselves: they take
 *    no defaults, so a host that cannot do one of these has to say so out loud -- which is what the
 *    three commented gaps below are doing.
 *
 * It replaces GtIosMyRides.kt (356 ln) and GtIosRideForm.kt (420 ln), which were private copies of
 * RidesScreen and ConvoyRideCreateScreen. The SEND code below is those files' own, lifted
 * mechanically rather than retyped -- see the patch note for the single keyword that changed.
 */
@Composable
fun iosRidesBridge(onMessage: (String, String) -> Unit): RidesBridge {
    val fs = remember { IosRideFiles() }
    val log = remember { gtLogger("GtIosRideBridges") }
    return RidesBridge(
        files = fs,
        // The field's own doc: "iOS has no hardware/gesture equivalent to intercept here, so its
        // host passes an empty composable".
        backHandler = { _, _ -> },
        help = { id -> iosHelp(id) },
        createBridge = iosRideCreateBridge(onMessage = onMessage),
        // sendRide is GtIosMyRides' own, lifted. RidesScreen:195 calls this synchronously in
        // onClick, exactly as Android calls ConvoyRideSend.send.
        send = { id ->
            GtRideStore.listRides().firstOrNull { it.rideId == id }
                ?.let { row -> sendRide(fs, row, log) }
                ?: "That ride is no longer on this iPad."
        },
    )
}

@Composable
fun iosRideCreateBridge(onMessage: (String, String) -> Unit): RideCreateBridge {
    val fs = remember { IosRideFiles() }
    return RideCreateBridge(
        files = fs,
        help = { id -> iosHelp(id) },
        toast = { msg -> onMessage("rides.ride", msg); GtIosToast.show(msg) },   // IOSTOASTSHOW-2026-12-02
        // GtSettings.getZipCode() is commonMain (:64) and returns "" when unset, so this is the
        // same empty field the iPad shows today unless the rider has actually stored a zip.
        // ZIPSESSION-2026-11-26: the accessors are on GtSession, not on the GtSettings interface
        // IosSettings implements. Android is ConvoySessionManager.kt:17 --
        //   GtSession(GtSettingsAndroid(ctx), GtSession.STORE, System::currentTimeMillis)
        // so this is the same three arguments with the iPad's own pieces, all pre-existing:
        // IosSettings() (GtIosSettings.kt:51), the SAME store name Android reads, and IosClock
        // (GtIosEnv.kt:93) -- the clock the calendar work already uses, as at GtIosPanels:318.
        storedZipCode = { GtSession(IosSettings(), GtSession.STORE) { IosClock.epochMs() }.getZipCode() },
        // ⚠ DECLARED GAP, and the iPad's behaviour TODAY: GtIosRideForm.kt:85 -- the zip is "EMPTY on
        //   the iPad" -- CLOSED by PICKERSEAMS-2026-12-01: the shared rule over the shared geocoder, as Android.
        zipFor = { lat, lon -> GtGeo.zip(IosGeocoder, lat, lon) },
        // ⚠ DECLARED GAP, and the iPad's behaviour TODAY: GtIosRideForm.kt:66 -- "Not here,
        //   deliberately: the trailhead search and the stored route preview". IosScreenCapture
        //   exists (GtIosScreenCapture.kt:44) but no call site was ever written, so there is nothing
        //   to bring over as-is. The field's own doc covers this case: [fallback] is "the shared
        //   vignette, drawn when the host has no picture".
        routePreview = { _, fallback -> fallback() },
        adoptPreview = { _, _ -> },
        // The field's own doc: "iOS's RideNetworks already re-reads them inside create()".
        refreshMeshDefaults = { },
    )
}

/**
 * The iPad's HELP control -- BOTH HALVES, as Android's is.
 *
 * CHROMEFIX-2026-11-26: this drew the HELP button alone, which is why ISSUE was absent on the
 * iPad's My Rides while the Droid showed it from the same shared screen. Android's bridge passes
 * `help = { id -> GtHelpButton(id) }`, and GtHelpViewer.kt:36-43 is a Row of the HELP TextButton
 * AND GtIssueButton, under ISSUE-2026-10-24: "ISSUE beside HELP -- wherever HELP is, ISSUE is."
 * The 15.sp / Bold is Android's too; without it the label rendered at Material's default size.
 */
@Composable
// CHECKINHELP2-2026-11-26: internal, not private -- GtIosPanels calls it for CHECK IN
// rather than hand-rolling a sixth copy of the same two-button control. The tidy end
// state is COMPAREFIX-2026-11-24's "single shared helper taking the id".
internal fun iosHelp(id: String) {
    val chrome = LocalGtPanelChrome.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { chrome.openHelp(id) }) {
            Text("HELP", color = Gt.accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
        chrome.IssueButton(id, Gt.accent)
    }
}

// ── SEND (MYRIDESSEND-2026-11-22) ───────────────────────────────────────────────────────

private const val PLAY_URL =
    "https://play.google.com/store/apps/details?id=com.grouptrack.android&hl=en_US"

/** STEP14E-B-2026-11-08, verbatim from ConvoyRideSend.kt:28-29. */
private const val NO_GT_TEXT =
    "Using another navigation app? Download the two GPX attachments to your Download folder, then " +
        "import them with your app's import function: one is the route, the other is the trailhead " +
        "and the ride's waypoints."

/**
 * File-safe, as ConvoyRideSend.kt:48-50 builds it. ⚠ The date is used AS STORED: Android renders
 * "Wed 7 Oct" and falls back to the raw date when its parse fails, and the long form is not worth
 * 45 lines of date arithmetic in a panel (Fred 14:51).
 */
private fun sendLabel(name: String, date: String): String =
    (name.trim() + (if (date.isBlank()) "" else " - " + date))
        .replace(Regex("[^A-Za-z0-9 ._-]"), "_")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(60)
        .ifBlank { "GroupTrack OG ride" }

/**
 * RIDESEND-2026-09-23 on the iPad, transcribed from ConvoyRideSend.send -- which is why the copy,
 * the attachment order and THE LOCK are kept exactly.
 */
private fun sendRide(
    fs: RideFiles,
    r: RideRow,
    log: co.touchlab.kermit.Logger,
): String = try {
    val missing = GtRideJson.save(fs, r.rideId)
    when {
        missing == null -> "The ride file could not be written."
        missing.isNotEmpty() -> "Not ready to send — missing: " + missing.joinToString(", ")
        else -> {
            val stored = GtRideJson.rideFile(fs, r.rideId)
            if (!fs.exists(stored)) "The ride file is missing." else {
                val text = fs.readText(stored)
                val name = r.rideName.ifBlank { "Ride" }
                val label = com.grouptrack.shared.ride.GtRideInvite.label(name, r.rideDate)   // T5INVITE-2026-12-18: the ONE label rule (Android's -- "Wed 7 Oct")

                // ride_send holds only THIS send, as Android empties its cache folder per send.
                val dir = fs.child(fs.ridesDir(), "ride_send")
                fs.mkdirs(dir)
                fs.list(dir)?.forEach { old -> fs.delete(fs.child(dir, old)) }

                val handles = ArrayList<String>()
                // INVITE2-2026-10-03: named after the ride; .convoy is what opens it in GroupTrack.
                val convoy = fs.child(dir, label + ".convoy")
                fs.writeText(convoy, text)
                handles.add(convoy)

                // STEP14E-2026-11-08: riders WITHOUT GroupTrack get the route and the trailhead +
                // waypoints as two GPX files, cut from the package's OWN gpx (shared splitGpx) so
                // they can never disagree with it.
                val root = GtOrgJson.parse(text) as? JsonObject
                val ride = root?.get("ride") as? JsonObject
                val rideData = root?.get("rideData") as? JsonObject
                val rawGpx = GtOrgJson.optString(rideData, "gpx", "")
                var hasGpx = false
                if (rawGpx.isNotBlank() && rawGpx != "null") {
                    val parts = GtRideJson.splitGpx(rawGpx)
                    val route = fs.child(dir, label + " - route.gpx")
                    fs.writeText(route, parts.route)
                    handles.add(route)
                    hasGpx = true
                    parts.waypoints?.let { w ->
                        val wpt = fs.child(dir, label + " - trailhead and waypoints.gpx")
                        fs.writeText(wpt, w)
                        handles.add(wpt)
                    }
                }

                // T5INVITE-2026-12-18 (STEP 22; Fred 10:24-10:25): the ride's calendar entry is the 4th attachment, and every word of
                // the invite comes from the ONE shared builder (GtRideInvite) -- as Android.
                val hasWpts = handles.size >= 3   // .convoy, route, trailhead and waypoints
                val ics = GtRideJson.ics(text, com.geeksville.mesh.convoy.HomeStateImportController.env().clock.epochMs())
                if (ics != null) {
                    val icsFile = fs.child(dir, com.grouptrack.shared.ride.GtRideIcs.fileName(label))
                    fs.writeText(icsFile, ics)
                    handles.add(icsFile)
                }
                val invite = com.grouptrack.shared.ride.GtRideInvite.text(name, r.rideDate, GtOrgJson.optBoolean(ride, "isPublic", false), label, hasGpx, hasWpts, ics != null)

                // MAILCOMPOSE-2026-12-10: the Mail composer carries the subject, so it no longer leads the body.
                // Android also sends an HTML invite; its own note says apps that ignore HTML
                // show the plain text, so taking the plain text always is the designed fallback.
                val subject = com.grouptrack.shared.ride.GtRideInvite.subject(name, r.rideDate)   // T5INVITE-2026-12-18
                val ok = IosArtifactSink().emailAll(handles, subject, invite)

                // THE LOCK (ConvoyRideSend.kt:126) -- shared, so the iPad locks as the droid does.
                val locked = GtRideStore.markDistributed(r.rideId)
                log.i {
                    "MYRIDESSEND-2026-11-22: sent " + r.rideId + " with " + handles.size +
                        " file(s), presented=" + ok + " locked=" + locked
                }
                if (ok) "Ride ready to send — " + handles.size + " file(s). The ride is now locked."
                else "Nothing took the email. The files are in the rides folder; the ride is locked."
            }
        }
    }
} catch (e: Exception) {
    log.e { "MYRIDESSEND-2026-11-22: send failed: " + e.message }
    "Send failed: " + e.message
}
