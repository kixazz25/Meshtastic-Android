package com.geeksville.mesh.grouptrack

import com.grouptrack.shared.platform.GtBuildInfo

/**
 * SETTINGSHARE-2026-12-02: ANDROID's GtBuildInfo -- the existing interface (BUILDSTAMP-2026-11-21), which the iPad
 * already implements (IosBuildInfo). appVersion() is the line Android's settings screen printed after
 * "GroupTrack OG Rel. " (RELLABEL-2026-09-3x), so the shared panel's build line reads exactly as before.
 * device() is TrailCheck's own "device" line.
 */
class GtBuildInfoAndroid : GtBuildInfo {
    override fun appVersion(): String = runCatching {
        com.geeksville.mesh.BuildConfig.GROUPTRACK_RELEASE + " " + com.geeksville.mesh.BuildConfig.GROUPTRACK_BUILT +
            " (" + com.geeksville.mesh.BuildConfig.FLAVOR + " " + com.geeksville.mesh.BuildConfig.VERSION_CODE + ")"
    }.getOrDefault("?")
    override fun device(): String =
        android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + " / Android " + android.os.Build.VERSION.RELEASE
}
