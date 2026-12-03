import SwiftUI
import GroupTrackShared

// STARTUPSTD-2026-12-03: the app opens on the SHARED startup process (GtStartup.kt, commonMain) -- the same
// install checks, housekeeping, location, radio question, Home State and rider profile as Android, drawn by the
// shared screens. The Swift side only hosts it and, when it says done, opens the app.
// The probe tabs (Probes, Compose) are gone from the app a rider sees.

struct StartupView: UIViewControllerRepresentable {
    let onDone: () -> Void
    func makeUIViewController(context: Context) -> UIViewController {
        // Kotlin file GtIosStartupUi.kt -> GtIosStartupUiKt (read the generated header if this name fails).
        GtIosStartupUiKt.gtStartupController(onDone: onDone)
    }
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct StartupRoadScreen: View {
    @State private var done = false
    var body: some View {
        if done {
            AppAfterStartup()
        } else {
            StartupView(onDone: { done = true }).ignoresSafeArea()
        }
    }
}

/// What the app is once startup has run: the GroupTrack map, as on Android.
/// IOSNOTABS-2026-12-03 (Fred 10:42): no tab bar. The "Map" tab was VecMapScreen, the 11-18 render probe (bare MapLibre);
/// it opened first and the rider had to pick the GroupTrack tab. VecMapProbe.swift is left in the project, unused.
struct AppAfterStartup: View {
    var body: some View {
        GroupTrackPanelsScreen()
    }
}
