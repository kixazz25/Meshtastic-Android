//  GroupTrackPanels.swift
//  PANELSWIFT-2026-11-19 -- A-I and M on the iPad's glass.
//
//  Same seam as VecMapProbe.swift: a UIViewControllerRepresentable around the
//  UIViewController Kotlin hands back. The difference is what is inside it --
//  GtVecMap with GroupTrackLaunchLayer OVER it, which is the 11-18 note
//  ("so the 17 Compose panels can later sit OVER the map") actually done.
//
//  READABILITY-2026-11-19 (Fred 16:26: "it looks li[k]e miniture print"): the sizes were 9pt and
//  10pt in a 430-wide box. On a 13-inch iPad simulator scaled onto a 22-inch monitor that is
//  unreadable, and an instrument nobody can read certifies nothing. Now 19pt for the live line,
//  15pt for the history, in an 860-wide box 420 tall.
//
//  The status strip is the CERTIFICATION INSTRUMENT here, not decoration. Every
//  launch point whose function is a map-side job it does not have yet reports
//  through onMessage -- zoom, setDisplay, trailsChanged, centre. So the strip
//  shows that a control FIRED even when the map cannot yet answer it, which is
//  the difference between "not wired" and "broken".

import SwiftUI
import UIKit
import Combine   // MemberImportVisibility is on, so @Published must be named.
import GroupTrackShared

final class GroupTrackPanelLog: ObservableObject {
    @Published var lines: [String] = []
    @Published var last: String = "starting..."

    func add(_ name: String, _ body: String) {
        DispatchQueue.main.async {
            // The panels' own reports are what we are watching, so they win the strip.
            if name != "spatial" { self.last = "\(name): \(body)" }
            self.lines.append("\(name): \(body)")
            if self.lines.count > 200 { self.lines.removeFirst(self.lines.count - 200) }
        }
    }
}

struct GroupTrackPanelsView: UIViewControllerRepresentable {
    let log: GroupTrackPanelLog

    func makeUIViewController(context: Context) -> UIViewController {
        // NAME READ FROM THE HEADER'S swift_name ATTRIBUTE, not its @interface name:
        // the header declares @interface GTSGtIosPanelsKt with swift_name("GtIosPanelsKt"),
        // and Swift sees the swift_name because the importer strips the GTS prefix.
        // Precedents: GtIosRootKt and GtVecMap_iosKt are written the same way.
        // Kotlin default parameters do not cross into Swift, so onMessage is passed.
        GtIosPanelsKt.gtGroupTrackController(onMessage: { name, body in
            log.add(name, body)
        })
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct GroupTrackPanelsScreen: View {
    @StateObject private var log = GroupTrackPanelLog()
    @State private var showLog = false

    // IOSHUD-2026-12-03 (Fred 17:31: "hide and log buttons position over x ... on every iPad screen"):
    // TABS/HIDE removed (no tab bar since IOSNOTABS); LOG is a development instrument only (#if DEBUG -- TestFlight and
    // the App Store are Release builds) and sits BOTTOM-RIGHT, clear of every panel's header and close X.
    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            GroupTrackPanelsView(log: log)
                .ignoresSafeArea()
#if DEBUG
            VStack(alignment: .trailing, spacing: 6) {
                if showLog {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(log.last)
                            .font(.system(size: 19, weight: .bold, design: .monospaced))
                            .foregroundStyle(.green)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        ScrollView {
                            VStack(alignment: .leading, spacing: 1) {
                                ForEach(Array(log.lines.suffix(60).enumerated()), id: \.offset) { _, l in
                                    Text(l)
                                        .font(.system(size: 15, design: .monospaced))
                                        .foregroundStyle(.white)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                }
                            }
                        }
                        .frame(height: 420)
                    }
                    .padding(6)
                    .frame(width: 860)
                    .background(.black.opacity(0.80))
                }
                Button(action: { showLog.toggle() }) {
                    Text(showLog ? "LOG -" : "LOG +")
                        .font(.system(size: 15, weight: .bold, design: .monospaced))
                        .padding(.horizontal, 7).padding(.vertical, 4)
                        .background(.black.opacity(0.72))
                        .foregroundStyle(.green)
                        .clipShape(Capsule())
                }
            }
            .padding(.bottom, 24)
            .padding(.trailing, 10)
#endif
        }
    }
}
