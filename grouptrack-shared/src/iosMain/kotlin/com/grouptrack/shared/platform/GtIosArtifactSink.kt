/*
 * ARTIFACTSVC-2026-11-19 (2.8b): the iPad's half of the share/export service.
 *
 * GtArtifactFiles (commonMain) owns the work -- build the GPX, name the file, write it, then hand
 * it over. Only two things are platform-bound and both are here:
 *     saveToMapFeatures   where the file goes
 *     email               how it leaves
 *
 * WHY UIActivityViewController AND NOT A mailto: URL. Fred 11-17: "share should become email",
 * and ConvoyArtifactOps.kt:291 recorded the reason as "the iPad has no Android share sheet, so
 * email is the one mechanism both platforms have." iOS DOES have a share sheet, and it is the
 * closer match: Android's share is Intent.createChooser, whose whole behaviour is "pick your mail
 * app" (EMAILHOUSE-2026-11-17). UIActivityViewController with the file URL is that same choice,
 * with Mail in it. A mailto: URL cannot carry an attachment at all, so it would deliver less.
 */
package com.grouptrack.shared.platform

import com.grouptrack.shared.artifact.GtArtifactSink
import com.grouptrack.shared.artifact.GtTrackFileReader
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.storage.GtStorage
import kotlinx.cinterop.ExperimentalForeignApi
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIModalPresentationFormSheet
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.dataWithContentsOfFile
import platform.MessageUI.MFMailComposeResult
import platform.MessageUI.MFMailComposeViewController
import platform.MessageUI.MFMailComposeViewControllerDelegateProtocol
import platform.darwin.NSObject

private val log = gtLogger("GtIosArtifact")

/**
 * MAILCOMPOSE-2026-12-10: the Mail composer's delegate -- it only closes the composer and logs how it ended (sent, saved,
 * cancelled, failed). MAILDELEGATE-2026-12-10: a CLASS, not an object -- Kotlin/Native cannot make a singleton of an
 * Objective-C subclass (13:39 build). The composer holds its delegate weakly, so the open one is kept in liveMail
 * until the mail screen closes (GtIosDocPicker.kt's Del / live pattern).
 */
private class IosMailDone : NSObject(), MFMailComposeViewControllerDelegateProtocol {
    override fun mailComposeController(controller: MFMailComposeViewController, didFinishWithResult: MFMailComposeResult, error: NSError?) {
        log.i { "MAILCOMPOSE-2026-12-10: mail finished, result=" + didFinishWithResult + (if (error != null) " error=" + error.localizedDescription else "") }
        controller.dismissViewControllerAnimated(true, completion = null)
        liveMail = null   // MAILDELEGATE-2026-12-10
    }
}

/** MAILDELEGATE-2026-12-10: the open mail screen's delegate, held while it is up (the composer holds it weakly). */
private var liveMail: IosMailDone? = null

/**
 * ⚠ THE FOLDER NAME IS A SECOND COPY. Android's is GtFileOpen.Family.MAP_FEATURES("GroupTrack Map
 * Features") -- an app-side enum, so it cannot be imported here. The two must agree or a file
 * exported on one platform lands somewhere the other does not look. Moving that enum to commonMain
 * is the fix and belongs with the app-side switchover, NOT today.
 */
private val MAP_FEATURES_DIR = com.geeksville.mesh.convoy.GtFileFamily.MAP_FEATURES.dirName   // SHAREDPICKER-2026-12-01: one copy of the name

class IosArtifactSink(private val storage: GtStorage = iosStorage()) : GtArtifactSink {

    override fun saveToMapFeatures(fileName: String, text: String): String? = try {
        val fs = okio.FileSystem.SYSTEM
        val dir = storage.root().toString().toPath() / MAP_FEATURES_DIR
        fs.createDirectories(dir)
        val target = dir / fileName
        fs.write(target) { writeUtf8(text) }
        log.i { "ARTIFACTSVC-2026-11-19: wrote " + target }
        target.toString()
    } catch (e: Throwable) {
        log.e { "ARTIFACTSVC-2026-11-19: saveToMapFeatures(" + fileName + ") failed: " + e.message }
        null
    }

    /**
     * ⚠ @OptIn kept on this ONE function, not the file -- GtVecMap.ios.kt's pattern, so the
     * cinterop surface stays visible where it is actually used.
     */
    override fun email(handle: String, fileName: String, subject: String, body: String): Boolean {
        // EMAILALL-2026-11-20: one attachment is the one-item case. Kept as its own member because
        // the interface declares it and its log line carries the file name.
        val ok = emailAll(listOf(handle), subject, body)
        if (ok) log.i { "ARTIFACTSVC-2026-11-19: mail presented for " + fileName }   // MAILCOMPOSE-2026-12-10
        else log.e { "ARTIFACTSVC-2026-11-19: email(" + fileName + ") did not present" }
        return ok
    }

    /**
     * EMAILALL-2026-11-20: the multi-attachment send. MAILCOMPOSE-2026-12-10 (Fred 13:30 "this should not be a share"): the
     * Mail composer, not the share sheet -- it carries the subject, and emailTo carries the address, as Android's
     * ACTION_SEND does (EXTRA_SUBJECT, EXTRA_EMAIL). An empty list is a CALLER error (CODE RULE 1), said, not swallowed.
     */
    override fun emailAll(handles: List<String>, subject: String, body: String): Boolean {
        if (handles.isEmpty()) {
            log.e { "EMAILALL-2026-11-20: no attachments given -- nothing presented" }
            return false
        }
        return compose(emptyList(), handles, subject, body, "EMAILALL")
    }

    /** MAILCOMPOSE-2026-12-10: the ADDRESSED send -- issue reports and ride statistics to support (Android: EXTRA_EMAIL). */
    fun emailTo(to: String, handles: List<String>, subject: String, body: String): Boolean =
        compose(listOf(to), handles, subject, body, "EMAILTO")

    /**
     * MAILCOMPOSE-2026-12-10: the ONE presentation for every iPad email. [to] empty = the rider fills it in (ride invites,
     * exports), as on Android. No mail account (canSendMail false) = nothing presented, false -- the caller tells the
     * rider, as Android's "No email app on this tablet." A file that cannot be read is logged and left out, not hidden.
     * The attachment type comes from the file's extension (UTType), not a table.
     */
    @OptIn(ExperimentalForeignApi::class)
    private fun compose(to: List<String>, handles: List<String>, subject: String, body: String, tag: String): Boolean = try {
        if (!MFMailComposeViewController.canSendMail()) {
            log.e { "MAILCOMPOSE-2026-12-10 $tag: no mail account on this iPad -- nothing presented" }
            false
        } else {
            var top: UIViewController? = UIApplication.sharedApplication.keyWindow?.rootViewController
            while (true) { val next = top?.presentedViewController ?: break; top = next }
            if (top == null) {
                log.e { "MAILCOMPOSE-2026-12-10 $tag: no screen to present the mail from" }
                false
            } else {
                val mc = MFMailComposeViewController()
                val d = IosMailDone(); liveMail = d   // MAILDELEGATE-2026-12-10
                mc.mailComposeDelegate = d
                if (to.isNotEmpty()) mc.setToRecipients(to)
                mc.setSubject(subject)
                mc.setMessageBody(body, isHTML = false)
                var attached = 0
                for (p in handles) {
                    val data = NSData.dataWithContentsOfFile(p)
                    if (data == null) { log.e { "MAILCOMPOSE-2026-12-10 $tag: could not read " + p + " -- not attached" }; continue }
                    val name = p.substringAfterLast('/')
                    val mime = platform.UniformTypeIdentifiers.UTType.typeWithFilenameExtension(name.substringAfterLast('.', ""))
                        ?.preferredMIMEType ?: "application/octet-stream"
                    mc.addAttachmentData(data, mimeType = mime, fileName = name)
                    attached++
                }
                top.presentViewController(mc, animated = true, completion = null)
                log.i { "MAILCOMPOSE-2026-12-10 $tag: mail presented, to=" + to.size + " attached=" + attached + "/" + handles.size }
                true
            }
        }
    } catch (e: Throwable) {
        log.e { "MAILCOMPOSE-2026-12-10 $tag: failed: " + e.message }
        false
    }

    /**
     * EMAILTEXT-2026-11-21: the body alone, no attachment -- the trail check (Android: ACTION_SEND text/plain with
     * EXTRA_SUBJECT and EXTRA_TEXT, ConvoySettingsScreen.kt). MAILCOMPOSE-2026-12-10: through the Mail composer, so the subject
     * is carried. Kept as its own service (Fred 11-21: the three are evaluated after certification, C28-26367).
     */
    override fun emailText(subject: String, body: String): Boolean = compose(emptyList(), emptyList(), subject, body, "EMAILTEXT")
}

/**
 * A track's recorded .gpx, by geom_hash. MYTRACKSDB-2026-09-12: the file written at record time IS
 * the export -- it is never rebuilt, because rebuilding re-rounds every coordinate.
 * Android reads <ConvoyTrackOps.tracksDir()>/<geom_hash>.gpx; the iPad's tracks live under the
 * GroupTrack root in my_tracks, which is what the pulled baseline carries.
 */
class IosTrackFiles(private val storage: GtStorage = iosStorage()) : GtTrackFileReader {
    override fun readTrackGpx(geomHash: String): String? = try {
        val fs = okio.FileSystem.SYSTEM
        val p: Path = storage.root().toString().toPath() / "my_tracks" / (geomHash + ".gpx")
        if (!fs.exists(p)) {
            log.e { "ARTIFACTSVC-2026-11-19: no track file at " + p }
            null
        } else fs.read(p) { readUtf8() }
    } catch (e: Throwable) {
        log.e { "ARTIFACTSVC-2026-11-19: readTrackGpx(" + geomHash + ") failed: " + e.message }
        null
    }
}
