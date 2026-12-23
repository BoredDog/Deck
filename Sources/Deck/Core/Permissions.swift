import AppKit

/// A short note from Deck, shown once right before macOS asks for a permission, saying why.
enum Permission: String, CaseIterable {
    case calendar, notifications, accessibility, location, automation, audioCapture, fullDiskAccess, loginItems, keychain, adminPassword, phoneLink, remoteControl, phoneNearby, calls, camera

    var title: String {
        switch self {
        case .calendar: "Deck would like to see your calendar and reminders"
        case .notifications: "Deck would like to send you notifications"
        case .accessibility: "Deck needs Accessibility for the right Command double-tap"
        case .location: "Deck needs your location for the weather"
        case .automation: "Deck would like to control another app"
        case .audioCapture: "Deck needs to hear your Mac's sound for the equalizer"
        case .fullDiskAccess: "Deck can search and tidy your whole disk"
        case .loginItems: "One-time approval for Deck's helper"
        case .keychain: "Deck keeps one private key in your Keychain"
        case .adminPassword: "Deck needs your password to block websites"
        case .phoneLink: "Deck would like to sync with your phone"
        case .remoteControl: "Deck needs Accessibility to use your phone as a remote"
        case .phoneNearby: "Deck would like to use Bluetooth"
        case .calls: "Deck would like to use Bluetooth for your phone's calls"
        case .camera: "Deck would like to use the camera when your phone asks"
        }
    }

    var why: String {
        switch self {
        case .calendar:
            "So Plan can show your events and tasks, and add the ones you type. Everything stays on this Mac. If you say no, Plan stays empty and the rest of Deck works."
        case .notifications:
            "So Deck can tell you when downloads finish, events start or it's time for a break. If you say no, everything still shows in Inbox."
        case .accessibility:
            "macOS only lets apps notice the Command key this way with Accessibility. Deck looks at the Command key only, never what you type. If you say no, use the keyboard shortcut or the top-right corner instead."
        case .location:
            "Your location is rounded to about 1 km and used only to get a forecast. If you say no, the weather tile stays off."
        case .automation:
            "So Deck can play and pause Spotify or Music, or export Pages, Numbers and Keynote files you ask it to convert. macOS asks once per app. If you say no, those buttons won't work."
        case .audioCapture:
            "The equalizer adjusts sound as it plays, so Deck has to hear it. Nothing is recorded or saved. If you say no, the equalizer stays off."
        case .fullDiskAccess:
            "Find and Storage can only see your home folder unless you give Deck Full Disk Access in System Settings. Results never leave this Mac."
        case .loginItems:
            "A small helper lets Deck block websites and control fans without asking for your password every time. macOS will ask you to turn Deck on under Login Items."
        case .keychain:
            "It encrypts your clipboard history, journal and private notes. If macOS asks, choose Always Allow. If you deny, those stay in memory only and nothing is lost."
        case .adminPassword:
            "Blocking websites means changing a system file, which needs your Mac password. To stop being asked, set up the helper in Focus → Block distractions."
        case .phoneLink:
            "So Deck on your phone can send and fetch your tasks, notes, focus and deadlines through the mailbox on your home server. Everything is encrypted on this Mac and your phone; the server only passes along scrambled bytes. Deck keeps the link key in your Keychain."
        case .remoteControl:
            "So your phone can move the pointer, click, scroll, type and change slides on this Mac. Only your linked phone can do this, on the same Wi-Fi. If you say no, music controls from the phone still work."
        case .phoneNearby:
            "So this Mac can tell when your phone is close and lock when you walk away. Your phone sends a short code that changes every 10 minutes; only this Mac can match it. If you say no, the Mac never locks on its own."
        case .calls:
            "So this Mac can connect to your paired phone like a car kit: see who is calling, answer, and talk through the Mac's microphone and speakers. Nothing is recorded. If you say no, calls stay on your phone."
        case .camera:
            "So your linked phone can take one photo with this Mac's camera, to see who is at it. The photo goes only to your phone, encrypted, and isn't kept here. The camera light shows while it's on. If you say no, the phone can still lock the Mac."
        }
    }

    private static func key(_ p: Permission) -> String { "explained.\(p.rawValue)" }

    static func wasExplained(_ p: Permission, in defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: key(p))
    }

    /// Shows the note the first time; returns false if the user picks "Not now" (asked again next time).
    @MainActor static func explain(_ p: Permission, in defaults: UserDefaults = .standard) async -> Bool {
        guard !wasExplained(p, in: defaults) else { return true }
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = p.title
        alert.informativeText = p.why
        alert.addButton(withTitle: "Continue")
        alert.addButton(withTitle: "Not now")
        guard alert.runModal() == .alertFirstButtonReturn else { return false }
        defaults.set(true, forKey: key(p))
        return true
    }
}
