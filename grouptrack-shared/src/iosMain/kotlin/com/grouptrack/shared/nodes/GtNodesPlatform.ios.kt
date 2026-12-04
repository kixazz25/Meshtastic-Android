// NODESHARE-2026-12-04: the iPad actuals for the copied NODES panels.
package com.grouptrack.shared.nodes

import androidx.compose.ui.platform.Clipboard
import platform.Foundation.NSCalendar
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterShortStyle
import platform.Foundation.NSRelativeDateTimeFormatter
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyleAbbreviated
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIPasteboard

private fun nsDate(ms: Long): NSDate = NSDate.dateWithTimeIntervalSince1970(ms / 1000.0)
actual fun gtRelativeTime(timestampMillis: Long): String = NSRelativeDateTimeFormatter().apply {
    unitsStyle = NSRelativeDateTimeFormatterUnitsStyleAbbreviated
}.localizedStringForDate(nsDate(timestampMillis), relativeToDate = NSDate())
actual fun gtDateTime(timestampMillis: Long): String = NSDateFormatter().apply {
    dateStyle = NSDateFormatterMediumStyle; timeStyle = NSDateFormatterShortStyle
}.stringFromDate(nsDate(timestampMillis))
actual fun gtTodayStartMs(): Long = (NSCalendar.currentCalendar.startOfDayForDate(NSDate()).timeIntervalSince1970 * 1000.0).toLong()
actual suspend fun gtCopyText(clipboard: Clipboard, text: String) { UIPasteboard.generalPasteboard.string = text }
