package com.nav.deck

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Deck Drop's pure parts (docs/sync.md "Deck Drop"): how relayed files are sealed and sized. No Android here, so JVM tests
 * check it against the same vector as the Mac's DropTests.swift.
 */
object DropCrypto {
    /** Relay files are sealed in pieces this big; the last may be shorter, and an empty file is one empty piece. */
    const val PIECE = 4 shl 20
    const val OVERHEAD = 28
    /** One chunk on the direct link: as base64 in a JSON frame it stays well under Direct.MAX_FRAME. */
    const val CHUNK = 256 shl 10
    /** Relay sends bigger than this are asked about first. */
    const val ASK_ABOVE = 50L shl 20
    const val MAX_SIZE = 1L shl 40
    /** The home server takes transfers up to 16 GiB sealed; bigger files go only over the same Wi-Fi. */
    const val RELAY_MAX = 16L shl 30
    fun relayable(size: Long) = sealedSize(size) <= RELAY_MAX
    private val random = SecureRandom()
    private val transferId = Regex("[0-9a-f]{32}")
    private val offerId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** HMAC-SHA256(K, "deck/drop/v1"): used only to seal relayed files. */
    fun key(linkKey: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(linkKey, "HmacSHA256")) }.doFinal("deck/drop/v1".toByteArray())

    fun pieces(size: Long) = maxOf(1L, (size + PIECE - 1) / PIECE)
    fun sealedSize(size: Long) = size + OVERHEAD * pieces(size)
    /** Where sealed piece `i` starts on the server: every piece before it is a full one. */
    fun sealedOffset(i: Long) = i * (PIECE + OVERHEAD)
    fun plainLength(i: Long, size: Long) = minOf(PIECE.toLong(), size - i * PIECE).toInt()

    // The transfer id and piece number are the AAD, so pieces can't be reordered or swapped between files.
    private fun gcm(mode: Int, key: ByteArray, transfer: String, i: Long, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD("deck/drop/v1/$transfer/$i".toByteArray())
    }

    /** nonce (12) || AES-256-GCM(the first `len` bytes of `plain`) || tag (16). The nonce is only passed in by tests. */
    fun seal(plain: ByteArray, i: Long, transfer: String, key: ByteArray, len: Int = plain.size, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): ByteArray =
        nonce + gcm(Cipher.ENCRYPT_MODE, key, transfer, i, nonce).doFinal(plain, 0, len)

    fun open(blob: ByteArray, i: Long, transfer: String, key: ByteArray): ByteArray? = runCatching {
        gcm(Cipher.DECRYPT_MODE, key, transfer, i, blob.copyOf(12)).doFinal(blob, 12, blob.size - 12)
    }.getOrNull()

    /** The server's ids: 32 lowercase hex characters. Nothing else ever goes into a transfer URL. */
    fun validTransfer(s: String) = transferId.matches(s)
    /** The Mac's offer ids are lowercase UUIDs; they name the job that fetches the file. */
    fun validOffer(s: String) = offerId.matches(s)
}
