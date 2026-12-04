// NODESHARE-2026-12-04: the Android actuals for the copied NODES panels (Meshtastic's own Android calls).
package com.grouptrack.shared.nodes

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard

actual fun gtRelativeTime(timestampMillis: Long): String = android.text.format.DateUtils.getRelativeTimeSpanString(
    timestampMillis, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
    android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE).toString()
actual fun gtDateTime(timestampMillis: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(timestampMillis))
actual fun gtTodayStartMs(): Long =
    java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
actual suspend fun gtCopyText(clipboard: Clipboard, text: String) {
    clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("", text)))
}
