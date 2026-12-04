import SwiftUI
import GroupTrackShared

// FILEOPEN-2026-12-03 step B: a file opened with GroupTrack from Mail, the Files app or another app arrives here
// (.onOpenURL on the window, MyApp.swift). Swift only reads it -- name and text -- and hands it to the SHARED
// dispatch (GtFileOpen, commonMain, proven on Droid 1). Every rule is shared; nothing is decided here.
enum FileOpenInbox {
    static func receive(_ url: URL) {
        let scoped = url.startAccessingSecurityScopedResource()   // a file opened in place (another app's folder)
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let name = url.lastPathComponent
        // DRIOS-2026-12-04: a GTDR (GroupTrack disaster recovery) is binary -- not read as text. Copied to a local path and
        // handed to the SHARED unpack + restore checklist (GtDrPack.arrived), as Android's ConvoyFileReceiver does.
        if url.pathExtension.lowercased() == "gtdr" {
            let local = FileManager.default.temporaryDirectory.appendingPathComponent("received.gtdr")
            try? FileManager.default.removeItem(at: local)
            if (try? FileManager.default.copyItem(at: url, to: local)) != nil {
                GtIosFileOpenKt.gtOpenGtdr(name: name, path: local.path)
            } else {
                GtIosFileOpenKt.gtOpenFile(name: name, content: "")   // the dispatch answers with its "not a GroupTrack file" message
            }
            return
        }
        guard let text = try? String(contentsOf: url, encoding: .utf8) else {
            GtIosFileOpenKt.gtOpenFile(name: name, content: "")   // the dispatch answers with its "not a GroupTrack file" message
            return
        }
        GtIosFileOpenKt.gtOpenFile(name: name, content: text)
    }
}
