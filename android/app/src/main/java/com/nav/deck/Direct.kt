package com.nav.deck

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.hypot
import kotlin.math.min

/**
 * The direct same-Wi-Fi link to the Mac (docs/sync.md "Direct link"): Bonjour `_deckdrop._tcp`, TCP, every frame sealed.
 * No Android here, so JVM tests check it against the same vectors as the Mac's DirectTests.swift.
 */
object Direct {
    const val SERVICE = "_deckdrop._tcp"
    const val MAX_FRAME = 1 shl 20
    private val random = SecureRandom()

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** `dk` = HMAC-SHA256(K, "deck/direct/v1"). */
    fun key(linkKey: ByteArray) = hmac(linkKey, "deck/direct/v1".toByteArray())

    /** The Mac's Bonjour name: "Deck " + 8 hex characters of HMAC(dk, "deck/direct/name"). */
    fun serviceName(linkKey: ByteArray) = "Deck " + hmac(key(linkKey), "deck/direct/name".toByteArray()).copyOf(4).joinToString("") { "%02x".format(it) }

    /** This connection's key: HMAC(dk, "deck/direct/session" || challenge). */
    fun session(linkKey: ByteArray, challenge: ByteArray) = hmac(key(linkKey), "deck/direct/session".toByteArray() + challenge)

    private fun gcm(mode: Int, key: ByteArray, dir: String, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD("deck/direct/v1/$dir".toByteArray())
    }

    /** nonce (12) || AES-256-GCM(seq as 8 bytes big-endian || body) || tag. `dir` is "p2m" or "m2p". The nonce is only passed in by tests. */
    fun seal(body: ByteArray, seq: Long, key: ByteArray, dir: String, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): ByteArray =
        nonce + gcm(Cipher.ENCRYPT_MODE, key, dir, nonce).doFinal(ByteBuffer.allocate(8).putLong(seq).array() + body)

    /** The body, or null when it doesn't open or its sequence number isn't `seq`. */
    fun open(blob: ByteArray, seq: Long, key: ByteArray, dir: String): ByteArray? = runCatching {
        val plain = gcm(Cipher.DECRYPT_MODE, key, dir, blob.copyOf(12)).doFinal(blob, 12, blob.size - 12)
        if (plain.size < 8 || ByteBuffer.wrap(plain, 0, 8).long != seq) null else plain.copyOfRange(8, plain.size)
    }.getOrNull()

    /** 4-byte big-endian length, then the payload. */
    fun frame(payload: ByteArray): ByteArray = ByteBuffer.allocate(4).putInt(payload.size).array() + payload
}

/** One connection's crypto, the phone's side. Sequence numbers start at 0 each way and rise by one per frame. */
class DirectSession(linkKey: ByteArray, challenge: ByteArray) {
    private val key = Direct.session(linkKey, challenge)
    private var outSeq = 0L
    private var inSeq = 0L

    /** Sealed and framed, ready to write. Call in the order the frames are written. */
    @Synchronized fun send(o: JSONObject): ByteArray = Direct.frame(Direct.seal(o.toString().toByteArray(), outSeq++, key, "p2m"))

    /** A payload from the Mac, or null: drop the connection. */
    fun receive(payload: ByteArray): JSONObject? {
        val body = Direct.open(payload, inSeq, key, "m2p") ?: return null
        inSeq++
        return runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
    }
}

/**
 * The trackpad: one finger moves the pointer, a quick tap clicks, a two-finger tap right-clicks, two fingers dragging
 * scroll. Distances come in pixels; `density` turns them into dp, which the Mac takes as points.
 */
class Pad(private val slop: Float, private val density: Float, private val send: (JSONObject) -> Unit) {
    private var start = 0L
    private var fingers = 0
    private var travel = 0f
    private var sx = 0f
    private var sy = 0f
    /** The Speed slider: multiplies pointer and scroll distance. */
    var speed = 1f

    fun down(at: Long) { start = at; fingers = 1; travel = 0f; sx = 0f; sy = 0f }

    /** `count` fingers are down and their centre moved by (dx, dy). */
    fun move(count: Int, dx: Float, dy: Float) {
        fingers = maxOf(fingers, count)
        travel += hypot(dx, dy)
        val x = dx / density * speed
        val y = dy / density * speed
        if (fingers >= 2) {
            if (count < 2) return
            // Whole pixels only: the rest waits for the next move, so slow scrolls still add up.
            sx += x * 1.5f; sy += y * 1.5f
            val ix = sx.toInt(); val iy = sy.toInt()
            if (ix != 0 || iy != 0) { sx -= ix; sy -= iy; send(JSONObject().put("type", "scroll").put("dx", ix).put("dy", iy)) }
        } else if (x != 0f || y != 0f) {
            // Faster moves go further, like a trackpad.
            val gain = 1.3f + min(hypot(x, y) * 0.06f, 2f)
            send(JSONObject().put("type", "move").put("dx", (x * gain).toDouble()).put("dy", (y * gain).toDouble()))
        }
    }

    /** All fingers lifted: a short touch that barely moved is a click; right-click when two fingers were down. */
    fun up(at: Long) {
        if (travel < slop && at - start < 300) send(JSONObject().put("type", "click").put("button", if (fingers >= 2) "right" else "left"))
    }
}

/** Typing on the Mac: from what it was to what it is, this many Backspaces, then this text. Whole characters only. */
fun typeDiff(old: String, new: String): Pair<Int, String> {
    var p = 0
    while (p < old.length && p < new.length && old[p] == new[p]) p++
    if (p > 0 && Character.isHighSurrogate(old[p - 1])) p--   // never split an emoji
    return old.codePointCount(p, old.length) to new.substring(p)
}
