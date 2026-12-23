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
        // IPADWIRE-2026-12-23: a .gtgx too -- and any file whose first four bytes are GTDR / GTGX (the shared isGtdr rule, as Android's
        // ConvoyFileReceiver reads the head), so a renamed attachment still opens the restore checklist.
        let ext = url.pathExtension.lowercased()
        var head = Data()
        if let fh = try? FileHandle(forReadingFrom: url) { head = (try? fh.read(upToCount: 4)) ?? Data(); try? fh.close() }
        let packed = ext == "gtdr" || ext == "gtgx" || head == Data("GTDR".utf8) || head == Data("GTGX".utf8)
        if packed {
            let local = FileManager.default.temporaryDirectory.appendingPathComponent("received." + (ext.isEmpty ? "gtdr" : ext))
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
