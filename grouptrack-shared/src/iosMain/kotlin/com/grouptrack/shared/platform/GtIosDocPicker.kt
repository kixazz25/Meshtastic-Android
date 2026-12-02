package com.grouptrack.shared.platform

import com.grouptrack.shared.log.gtLogger
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIModalPresentationFormSheet
import platform.UIKit.UIViewController
import platform.darwin.NSObject

/**
 * IOSPICKER-2026-12-01: the iOS Files picker in IMPORT mode -- iOS copies each chosen file into the app's own space and hands
 * back those copies' paths. Nothing outside the app stays open. [open] presents it from the TOPMOST screen (the shared import
 * screen is itself presented over the map, and a controller that is already presenting cannot present again).
 */
object IosDocPicker {
    private val log = gtLogger("IosDocPicker")
    // ⚠ the picker holds its delegate WEAKLY -- kept here until the rider picks or cancels, or it is collected mid-pick.
    private var live: Del? = null

    fun open(onPicked: (List<String>) -> Unit) = present("", true, "", onPicked)

    /** RIDEIMPORT4-2026-12-01: ONE file, the picker opened at [dir] (the folder must exist). RIDECONVOY-2026-12-01: only files ending
     *  in [ext] (no dot) can be chosen -- the type is made from the file extension. */
    fun openIn(dir: String, ext: String, onPicked: (List<String>) -> Unit) = present(dir, false, ext, onPicked)

    /** [dir] "" = the picker's own starting place; [ext] "" = any file (CODE RULE 1: empty, not null). */
    private fun present(dir: String, many: Boolean, ext: String, onPicked: (List<String>) -> Unit) {
        try {
            val only = if (ext.isEmpty()) null else platform.UniformTypeIdentifiers.UTType.typeWithFilenameExtension(ext)
            val vc = if (only != null) UIDocumentPickerViewController(forOpeningContentTypes = listOf(only), asCopy = true)
                else UIDocumentPickerViewController(documentTypes = listOf("public.item"), inMode = UIDocumentPickerMode.UIDocumentPickerModeImport)
            vc.allowsMultipleSelection = many
            if (dir.isNotEmpty()) vc.directoryURL = NSURL.fileURLWithPath(dir)
            val d = Del { paths -> live = null; onPicked(paths) }
            live = d
            vc.delegate = d
            vc.setModalPresentationStyle(UIModalPresentationFormSheet)   // no popover anchor needed (EMAILALL-2026-11-20)
            val top = topmost()
            if (top == null) { log.e { "IOSPICKER: no screen to present from" }; live = null; return }
            top.presentViewController(vc, animated = true, completion = null)
            log.i { "IOSPICKER: Files picker presented" }
        } catch (e: Throwable) {
            log.e { "IOSPICKER: could not open the Files picker: " + e.message }
            live = null
        }
    }

    private fun topmost(): UIViewController? {
        var v = UIApplication.sharedApplication.keyWindow?.rootViewController ?: return null
        while (true) { v = v.presentedViewController ?: return v }
    }

    private class Del(private val done: (List<String>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            done(didPickDocumentsAtURLs.mapNotNull { (it as? NSURL)?.path })
        }
        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) { done(emptyList()) }
    }
}
