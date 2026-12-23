import AVFoundation
import CoreAudio
import IOKit
import SwiftUI

/// With Bluetooth headphones (AirPods, Beats), calls use the Mac's own microphones: they pick up far less noise than
/// earbud mics, and the headphones keep their full sound quality because their mic (Bluetooth's call mode) never opens.
@MainActor enum MacMic {
    static let onKey = "macMicWithHeadphones"
    static var on: Bool { UserDefaults.standard.object(forKey: onKey) as? Bool ?? true }
    private static let system = AudioObjectID(kAudioObjectSystemObject)
    private static var input = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultInputDevice,
                                                          mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)

    /// Watches the default microphone; headphones connecting make themselves the default, and this moves it back.
    static func start() {
        AudioObjectAddPropertyListenerBlock(system, &input, .main) { _, _ in MainActor.assumeIsolated { check() } }
        check()
    }

    static func check() {
        guard on, !lidClosed(), let current = Equalizer.prop(system, kAudioHardwarePropertyDefaultInputDevice, as: AudioObjectID.self),
              isBluetooth(transport(current)), var mic = builtInMic() else { return }
        AudioObjectSetPropertyData(system, &input, 0, nil, UInt32(MemoryLayout<AudioObjectID>.size), &mic)
    }

    /// Apple's Mic Mode picker (Standard, Voice Isolation, Wide Spectrum) for the app using the mic.
    static func showModes() { AVCaptureDevice.showSystemUserInterface(.microphoneModes) }

    nonisolated static func isBluetooth(_ t: UInt32?) -> Bool { t == kAudioDeviceTransportTypeBluetooth || t == kAudioDeviceTransportTypeBluetoothLE }

    private static func transport(_ d: AudioObjectID) -> UInt32? { Equalizer.prop(d, kAudioDevicePropertyTransportType, as: UInt32.self) }

    private static func builtInMic() -> AudioObjectID? {
        Equalizer.devices().first { d in
            transport(d) == kAudioDeviceTransportTypeBuiltIn && !Equalizer.list(d, kAudioDevicePropertyStreams, scope: kAudioObjectPropertyScopeInput).isEmpty
        }
    }

    /// A MacBook's mics are off with the lid shut (an external display); then the headphones' mic is the only one.
    private static func lidClosed() -> Bool {
        let root = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        defer { IOObjectRelease(root) }
        return (IORegistryEntryCreateCFProperty(root, "AppleClamshellState" as CFString, kCFAllocatorDefault, 0)?.takeRetainedValue() as? Bool) ?? false
    }
}

/// Settings → Sound.
struct MacMicSetting: View {
    @AppStorage(MacMic.onKey) private var on = true

    var body: some View {
        Tile {
            TileLabel(text: "Calls")
            Toggle(isOn: $on) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Use the Mac's microphone with Bluetooth headphones").font(F.body)
                    Text("Less background noise, and the headphones keep their full sound quality.").font(F.label).foregroundStyle(C.text2)
                }
            }
            .toggleStyle(.trailingSwitch)
            .onChange(of: on) { MacMic.check() }
            Row(divider: false) {
                Text("Mic mode").font(F.body)
                Spacer()
                Button("Voice Isolation…") { MacMic.showModes() }.buttonStyle(.pill)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}
