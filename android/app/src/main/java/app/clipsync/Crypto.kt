package app.clipsync

import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM clip encryption. See protocol/PROTOCOL.md.
 * The core functions take a key object so JVM unit tests can run them with raw keys;
 * on the phone the keys live in Android Keystore and never leave it.
 */
object Crypto {
    private const val ENC_ALIAS = "clipsync_enc"
    private const val FP_ALIAS = "clipsync_fp"
    private const val VERSION: Byte = 1
    private val rng = SecureRandom()

    // ---- pure functions (testable on the JVM) ------------------------------
    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** HKDF-SHA256 (RFC 5869). */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val prk = hmac(salt, ikm)
        var t = ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info + byteArrayOf(i.toByte()))
            out.write(t); i++
        }
        return out.toByteArray().copyOf(len)
    }

    fun deriveKeys(master: ByteArray): Pair<ByteArray, ByteArray> {
        val salt = "clipsync-v1".toByteArray(UTF_8)
        return hkdf(master, salt, "enc".toByteArray(UTF_8)) to hkdf(master, salt, "fp".toByteArray(UTF_8))
    }

    fun aad(id: String, from: String, ts: Long): ByteArray = "clipsync1|$id|$from|$ts".toByteArray(UTF_8)

    fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64u(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** [nonce] is null on the phone (Keystore generates it); tests pass a fixed one. */
    fun seal(key: SecretKey, text: String, id: String, from: String, ts: Long, nonce: ByteArray? = null): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        if (nonce == null) c.init(Cipher.ENCRYPT_MODE, key) else c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        c.updateAAD(aad(id, from, ts))
        val ct = c.doFinal(text.toByteArray(UTF_8))
        check(c.iv.size == 12)
        return b64u(byteArrayOf(VERSION) + c.iv + ct)
    }

    fun open(key: SecretKey, blob: String, id: String, from: String, ts: Long): String {
        val raw = unb64u(blob)
        require(raw.size >= 1 + 12 + 16 && raw[0] == VERSION) { "bad blob" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw.copyOfRange(1, 13)))
        c.updateAAD(aad(id, from, ts))
        return String(c.doFinal(raw, 13, raw.size - 13), UTF_8)
    }

    fun fingerprint(fpKey: ByteArray, text: String): String = hex(hmac(fpKey, text.toByteArray(UTF_8)).copyOf(16))

    fun randomHex(bytes: Int): String = hex(ByteArray(bytes).also { rng.nextBytes(it) })
    fun randomB64u(bytes: Int): String = b64u(ByteArray(bytes).also { rng.nextBytes(it) })

    // ---- Android Keystore --------------------------------------------------
    private fun ks(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun hasKeys(): Boolean = try { ks().containsAlias(ENC_ALIAS) && ks().containsAlias(FP_ALIAS) } catch (_: Exception) { false }

    /** Derives both keys from the QR's master key and imports them into the Keystore. The master key is not kept. */
    fun installKeys(master: ByteArray) {
        val (enc, fp) = deriveKeys(master)
        val store = ks()
        store.setEntry(
            ENC_ALIAS, KeyStore.SecretKeyEntry(SecretKeySpec(enc, "AES")),
            KeyProtection.Builder(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        store.setEntry(
            FP_ALIAS, KeyStore.SecretKeyEntry(SecretKeySpec(fp, "HmacSHA256")),
            KeyProtection.Builder(KeyProperties.PURPOSE_SIGN).build(),
        )
        enc.fill(0); fp.fill(0); master.fill(0)
    }

    fun clearKeys() {
        val store = ks()
        if (store.containsAlias(ENC_ALIAS)) store.deleteEntry(ENC_ALIAS)
        if (store.containsAlias(FP_ALIAS)) store.deleteEntry(FP_ALIAS)
    }

    private fun encKey(): SecretKey = ks().getKey(ENC_ALIAS, null) as SecretKey

    fun encrypt(text: String, id: String, from: String, ts: Long): String = seal(encKey(), text, id, from, ts)
    fun decrypt(blob: String, id: String, from: String, ts: Long): String = open(encKey(), blob, id, from, ts)

    fun fingerprint(text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(ks().getKey(FP_ALIAS, null) as SecretKey)
        return hex(mac.doFinal(text.toByteArray(UTF_8)).copyOf(16))
    }
}
