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
        guard let text = try? String(contentsOf: url, encoding: .utf8) else {
            GtIosFileOpenKt.gtOpenFile(name: name, content: "")   // the dispatch answers with its "not a GroupTrack file" message
            return
        }
        GtIosFileOpenKt.gtOpenFile(name: name, content: text)
    }
}
