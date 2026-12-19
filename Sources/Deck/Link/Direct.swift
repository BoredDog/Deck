import CryptoKit
import Foundation

/// The direct same-Wi-Fi link to the phone (docs/sync.md "Direct link"): Bonjour `_deckdrop._tcp`, TCP, every frame sealed.
/// Pure: keys, framing and sealing only, so both sides can be checked against the same test vector.
enum Direct {
    static let serviceType = "_deckdrop._tcp"
    /// Largest frame after the handshake (room for file chunks later); before it, at most `maxHello`.
    static let maxFrame = 1 << 20
    static let maxHello = 4096

    private static func hmac(_ key: Data, _ text: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: text, using: SymmetricKey(data: key)))
    }

    /// `dk` = HMAC-SHA256(K, "deck/direct/v1"): the direct link's own key, never the mailbox's.
    static func key(_ linkKey: Data) -> Data { hmac(linkKey, Data("deck/direct/v1".utf8)) }

    /// The Bonjour name: "Deck " + 8 hex characters of HMAC(dk, "deck/direct/name"), so the phone finds its own Mac
    /// among others without connecting to each.
    static func serviceName(_ linkKey: Data) -> String {
        "Deck " + hmac(key(linkKey), Data("deck/direct/name".utf8)).prefix(4).map { String(format: "%02x", $0) }.joined()
    }

    /// The per-connection key: HMAC(dk, "deck/direct/session" || challenge). A frame from another connection never opens.
    static func session(_ linkKey: Data, challenge: Data) -> SymmetricKey {
        SymmetricKey(data: hmac(key(linkKey), Data("deck/direct/session".utf8) + challenge))
    }

    /// `dir` is "p2m" (phone to Mac) or "m2p", so a frame can't be reflected back to its sender.
    private static func aad(_ dir: String) -> Data { Data("deck/direct/v1/\(dir)".utf8) }

    /// nonce (12) || AES-256-GCM(seq as 8 bytes big-endian || body) || tag (16).
    static func seal(_ body: Data, seq: UInt64, key: SymmetricKey, dir: String, nonce: AES.GCM.Nonce = AES.GCM.Nonce()) -> Data {
        var plain = withUnsafeBytes(of: seq.bigEndian) { Data($0) }
        plain.append(body)
        // `combined` is only nil for a non-12-byte nonce, which AES.GCM.Nonce never is.
        return (try? AES.GCM.seal(plain, using: key, nonce: nonce, authenticating: aad(dir)).combined) ?? Data()
    }

    /// The body, or nil when it doesn't open (wrong key, tampered, wrong direction) or its sequence number isn't `seq`.
    static func open(_ blob: Data, seq: UInt64, key: SymmetricKey, dir: String) -> Data? {
        guard let box = try? AES.GCM.SealedBox(combined: blob),
              let plain = try? AES.GCM.open(box, using: key, authenticating: aad(dir)), plain.count >= 8 else { return nil }
        let got = plain.prefix(8).reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        return got == seq ? Data(plain.dropFirst(8)) : nil
    }

    /// 4-byte big-endian length, then the payload.
    static func frame(_ payload: Data) -> Data {
        var d = withUnsafeBytes(of: UInt32(payload.count).bigEndian) { Data($0) }
        d.append(payload)
        return d
    }

    static func length(_ header: Data) -> Int { header.prefix(4).reduce(0) { $0 << 8 | Int($1) } }
}

/// One connection's crypto, the Mac's side. Every `nil` means: drop the connection.
struct DirectSession {
    let challenge: Data
    private let key: SymmetricKey
    private var inSeq: UInt64 = 0
    private var outSeq: UInt64 = 0
    private(set) var authed = false

    init(linkKey: Data, challenge: Data = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }) {
        self.challenge = challenge
        key = Direct.session(linkKey, challenge: challenge)
    }

    /// Largest payload accepted now: small until the phone has proved the key.
    var limit: Int { authed ? Direct.maxFrame : Direct.maxHello }

    /// A sealed payload from the phone → its JSON object. The first must be `{"type":"hello"}` with seq 0: opening it
    /// proves the phone holds the key and saw this connection's challenge. After that, seq must rise by exactly one.
    mutating func receive(_ payload: Data) -> [String: Any]? {
        guard payload.count <= limit, let body = Direct.open(payload, seq: inSeq, key: key, dir: "p2m"),
              let obj = (try? JSONSerialization.jsonObject(with: body)) as? [String: Any], let type = obj["type"] as? String else { return nil }
        if !authed {
            guard type == "hello" else { return nil }
            authed = true
        }
        inSeq += 1
        return obj
    }

    /// A message for the phone, sealed and framed.
    mutating func send(_ obj: [String: Any]) -> Data {
        let body = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{}".utf8)
        defer { outSeq += 1 }
        return Direct.frame(Direct.seal(body, seq: outSeq, key: key, dir: "m2p"))
    }
}
