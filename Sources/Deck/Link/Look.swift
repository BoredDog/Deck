import AVFoundation
import AppKit
import ImageIO
import SwiftUI

/// The phone's "Take a photo" (docs/sync.md `mac.look`): one still from this Mac's camera, sent back only to the linked
/// phone through the mailbox, so it works from anywhere. Nothing is kept on the Mac. Off until switched on here.
@MainActor enum Look {
    static let onKey = "phoneLook"
    static var on: Bool { UserDefaults.standard.bool(forKey: onKey) }

    static func snap() async {
        let locked = screenLocked()
        var reply: [String: Any] = ["locked": locked]
        if !on {
            reply["ok"] = false; reply["reason"] = "Camera photos are off in Deck's settings on the Mac."
        } else if AVCaptureDevice.authorizationStatus(for: .video) != .authorized {
            // Never ask here: whoever is at the Mac would get the prompt.
            reply["ok"] = false; reply["reason"] = "Deck isn't allowed to use the Mac's camera."
        } else if let jpeg = await Task.detached(operation: { try? await CameraShot.take() }).value {
            reply["ok"] = true; reply["jpeg"] = jpeg.base64EncodedString()
        } else {
            reply["ok"] = false; reply["reason"] = "The Mac's camera didn't take a photo."
        }
        _ = await MailboxClient.shared.send("look", reply)
    }

    /// True while the lock screen is up.
    static func screenLocked() -> Bool {
        ((CGSessionCopyCurrentDictionary() as? [String: Any])?["CGSSessionScreenIsLocked"] as? Bool) ?? false
    }
}

/// One still from the default camera. macOS shows its green camera light while the camera runs, as it always does.
final class CameraShot: NSObject, AVCapturePhotoCaptureDelegate, @unchecked Sendable {
    private var done: CheckedContinuation<Data, Error>?

    struct Failed: Error {}

    static func take() async throws -> Data {
        guard let device = AVCaptureDevice.default(for: .video) else { throw Failed() }
        let session = AVCaptureSession()
        session.sessionPreset = .photo
        let input = try AVCaptureDeviceInput(device: device)
        let output = AVCapturePhotoOutput()
        guard session.canAddInput(input), session.canAddOutput(output) else { throw Failed() }
        session.addInput(input)
        session.addOutput(output)
        session.startRunning()
        defer { session.stopRunning() }
        try await Task.sleep(for: .seconds(1.5))   // the first frames are dark until exposure settles
        let shot = CameraShot()
        let raw: Data = try await withCheckedThrowingContinuation { c in
            shot.done = c
            output.capturePhoto(with: AVCapturePhotoSettings(), delegate: shot)
        }
        return try small(raw)
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        if let d = photo.fileDataRepresentation() { done?.resume(returning: d) } else { done?.resume(throwing: error ?? Failed()) }
        done = nil
    }

    /// At most 1280 px on the long side, JPEG, no metadata: about 150 KB, quick over mobile data.
    static func small(_ data: Data) throws -> Data {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil),
              let img = CGImageSourceCreateThumbnailAtIndex(src, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                                                     kCGImageSourceThumbnailMaxPixelSize: 1280,
                                                                     kCGImageSourceCreateThumbnailWithTransform: true] as CFDictionary)
        else { throw Failed() }
        let out = NSMutableData()
        guard let dst = CGImageDestinationCreateWithData(out, "public.jpeg" as CFString, 1, nil) else { throw Failed() }
        CGImageDestinationAddImage(dst, img, [kCGImageDestinationLossyCompressionQuality: 0.7] as CFDictionary)
        guard CGImageDestinationFinalize(dst) else { throw Failed() }
        return out as Data
    }
}

/// Settings → Phone: let the phone take a camera photo. Turning it on asks for the camera here, at the Mac.
struct LookSetting: View {
    @AppStorage(Look.onKey) private var on = false
    @State private var denied = false

    var body: some View {
        Toggle(isOn: $on) { Text("Phone can take a camera photo").font(F.body) }
            .toggleStyle(.trailingSwitch)
            .onChange(of: on) { _, now in
                guard now else { return }
                Task {
                    guard await Permission.explain(.camera) else { on = false; return }
                    let ok = await AVCaptureDevice.requestAccess(for: .video)
                    denied = !ok
                    if !ok { on = false }
                }
            }
        if denied {
            HStack {
                Text("Camera not allowed").font(F.label).foregroundStyle(C.warn)
                Spacer()
                Button("Open Settings") {
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Camera")!)
                }.buttonStyle(.pill)
            }
        }
    }
}
