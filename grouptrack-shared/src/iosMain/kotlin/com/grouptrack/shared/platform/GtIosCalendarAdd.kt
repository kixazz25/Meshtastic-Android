@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.grouptrack.shared.platform

import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.ride.GtCalendarAdd
import com.grouptrack.shared.ride.GtCalendarEvent
import com.grouptrack.shared.storage.GtStorage
import okio.FileSystem
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentInteractionController
import platform.UIKit.UIDocumentInteractionControllerDelegateProtocol
import platform.UIKit.UIViewController
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time

/**
 * T5CAL-2026-12-18 / T5CALIOS-2026-12-18: the iPad's half of [GtCalendarAdd] -- the ride's .ics (the SAME file the invite carries)
 * opened in the system preview, whose calendar view has Add to Calendar. NO PERMISSION. Apple matches the ride's UID, so a changed
 * ride updates its entry.
 *
 * T5CALIOS (iPad test 12:28-12:36): v1 gave QLPreviewController the file NSURL cast to QLPreviewItem -- Kotlin/Native does not see
 * NSURL's conformance (it is declared in a category), so the cast was null on every tap ("nothing to present (item=false)").
 * UIDocumentInteractionController takes the NSURL itself and shows the same Quick Look preview.
 * The preview opens ~0.4 s LATER, on the main queue, so the "Add to your calendar?" popup has closed first and the preview is
 * presented from whatever is on top then (not from the closing popup).
 * The controller and its delegate are held here: UIKit does not keep them (as MAILDELEGATE-2026-12-10 holds the mail delegate).
 */
class IosCalendarAdd(private val storage: GtStorage = iosStorage()) : GtCalendarAdd {
    private val log = gtLogger("RideCalendar")
    override fun add(e: GtCalendarEvent): Boolean = try {
        val path = storage.cacheDir() / e.fileName
        FileSystem.SYSTEM.write(path) { writeUtf8(e.ics) }
        val url = NSURL.fileURLWithPath(path.toString())
        val dic = UIDocumentInteractionController.interactionControllerWithURL(url)
        val d = IcsPreviewHost(); dic.delegate = d
        liveDic = dic; liveHost = d
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 400_000_000L), dispatch_get_main_queue()) {
            val shown = try { dic.presentPreviewAnimated(true) } catch (t: Throwable) { log.e { "T5CALIOS: preview failed: ${t.message}" }; false }
            log.i { "T5CALIOS: preview of ${e.fileName} shown=$shown" }
        }
        log.i { "T5CALIOS: ${e.fileName} written, preview in 0.4 s" }
        true
    } catch (t: Throwable) {
        log.e { "T5CAL: add failed: ${t.message}" }; false
    }
}

/** Tells the preview which screen to present from: the top-most one at the moment it opens. */
private class IcsPreviewHost : NSObject(), UIDocumentInteractionControllerDelegateProtocol {
    override fun documentInteractionControllerViewControllerForPreview(controller: UIDocumentInteractionController): UIViewController {
        var top: UIViewController? = UIApplication.sharedApplication.keyWindow?.rootViewController
        while (true) { val next = top?.presentedViewController ?: break; top = next }
        return top ?: UIViewController()
    }
    override fun documentInteractionControllerDidEndPreview(controller: UIDocumentInteractionController) {
        liveDic = null; liveHost = null
    }
}

private var liveDic: UIDocumentInteractionController? = null
private var liveHost: IcsPreviewHost? = null
