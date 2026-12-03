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

/// What the app is once startup has run.
struct AppAfterStartup: View {
    var body: some View {
        TabView {
            VecMapScreen()
                .tabItem { Label("Map", systemImage: "map") }
            GroupTrackPanelsScreen()
                .tabItem { Label("GroupTrack", systemImage: "square.3.layers.3d") }
        }
    }
}
