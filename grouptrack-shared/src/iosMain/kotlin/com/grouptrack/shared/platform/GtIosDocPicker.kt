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

    fun open(onPicked: (List<String>) -> Unit) {
        try {
            val vc = UIDocumentPickerViewController(documentTypes = listOf("public.item"), inMode = UIDocumentPickerMode.UIDocumentPickerModeImport)
            vc.allowsMultipleSelection = true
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
