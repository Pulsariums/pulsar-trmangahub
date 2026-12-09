/*
 * DuckScans okuyucu şifre çözme çekirdeği (DRP1).
 *
 * Kanıt: https://duckscans.com/workers/duck-reader-crypto-v1.js?v=2
 * - ECDH P-256 ortak sır → HKDF-SHA256 (info `duck-reader-wrap-v1`) → AES-256-GCM
 *   sarma anahtarı → `x-duck-wrapped-key` çözülür.
 * - Gövde: 4 bayt "DRP1" + 12 bayt IV + AES-GCM şifreli sayfa.
 *
 * Saf JVM: `android.*` yok; yalnız `java.*`/`javax.crypto.*`. Görüntü birleştirme
 * (dilim sırası) bu dosyada tarif olarak verilir; piksel işleme çağıranın işidir.
 */
package tr.pulsar.v3.core

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object DuckReaderCodec {

    const val WRAP_INFO: String = "duck-reader-wrap-v1"

    /** Sunucunun şifreli gövdesi: 12 bayt IV'lık GCM nonce + ciphertext/tag. */
    private const val MAGIC_SIZE = 4
    private const val IV_SIZE = 12
    private val MAGIC = byteArrayOf('D'.code.toByte(), 'R'.code.toByte(), 'P'.code.toByte(), '1'.code.toByte())

    /** Okuyucu oturum anahtarı. `privateKeyPkcs8` ağa gönderilmez. */
    class Session(
        val publicKey: String,
        val cacheKey: String,
        privateKeyPkcs8: ByteArray,
    ) {
        private val stored: ByteArray = privateKeyPkcs8.copyOf()
        val privateKeyPkcs8: ByteArray get() = stored.copyOf()
    }

    /**
     * Yeni P-256 anahtar çifti üretir. `publicKey` base64url (dolgu yok, 65 bayt
     * sıkıştırılmamış), `cacheKey` = base64url(SHA-256(publicKey)).take(22);
     * tarayıcı işçisinin `X-Duck-Reader-Key` ve `rk` değerleriyle aynıdır.
     */
    fun newSession(): Session {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val ec = pair.public as ECPublicKey
        val raw = byteArrayOf(4) + fixed(ec.w.affineX, 32) + fixed(ec.w.affineY, 32)
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        return Session(
            publicKey = base64Url(raw),
            cacheKey = base64Url(digest).take(22),
            privateKeyPkcs8 = pair.private.encoded,
        )
    }

    /**
     * Sunucu yanıtını çözer. `header` adı küçük harfli başlık adıyla çağrılır.
     *
     * @throws IllegalArgumentException şifreli gövde/başlıklar geçersizse
     */
    fun decrypt(
        body: ByteArray,
        privateKeyPkcs8: ByteArray,
        header: (String) -> String?,
    ): ByteArray {
        require(body.size > MAGIC_SIZE + IV_SIZE && body.copyOfRange(0, MAGIC_SIZE).contentEquals(MAGIC)) {
            "geçersiz şifreli sayfa (DRP1 değil)"
        }
        fun b64(name: String): ByteArray {
            val value = header(name)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("başlık yok: $name")
            return decodeBase64Url(value)
        }

        val privateKey = privateKey(privateKeyPkcs8)
        val serverPublic = serverPublicKey(b64("x-duck-server-key"))
        val sharedSecret = ecdh(privateKey, serverPublic)
        val wrappingKey = hkdfSha256(
            ikm = sharedSecret,
            salt = b64("x-duck-key-salt"),
            info = WRAP_INFO.toByteArray(Charsets.US_ASCII),
            length = 32,
        )
        val pageKey = aesGcmDecrypt(
            ciphertext = b64("x-duck-wrapped-key"),
            key = wrappingKey,
            iv = b64("x-duck-key-iv"),
            aad = b64("x-duck-wrap-aad"),
        )
        return aesGcmDecrypt(
            ciphertext = body.copyOfRange(MAGIC_SIZE + IV_SIZE, body.size),
            key = pageKey,
            iv = body.copyOfRange(MAGIC_SIZE, MAGIC_SIZE + IV_SIZE),
            aad = b64("x-duck-content-aad"),
        )
    }

    /** `x-duck-scramble-version: 5` için dilim başına üst/alt boşluk (JS: 4). */
    fun gutterRows(scrambleVersion: String?): Int =
        if (scrambleVersion?.trim() == "5") 4 else 0

    /** JS `8 + Math.abs(hash)%11`; `hash` 32-bit sarmalanır. */
    fun pieceCount(seed: String): Int {
        val hash = seedHash(seed)
        return (8 + (Math.abs(hash.toLong()) % 11)).toInt()
    }

    /**
     * JS Fisher-Yates sırası: `order[i]` kaynak (karışık görseldeki) dilim
     * konumudur; `order[t]` hedef dilim t'ye karşılık gelir. `pieceCount(seed)`
     * kadar eleman döner.
     */
    fun stripOrder(seed: String): IntArray {
        val pieces = pieceCount(seed)
        val order = IntArray(pieces) { it }
        var state = Math.abs(seedHash(seed).toLong())
        for (i in pieces - 1 downTo 1) {
            state = (9301 * state + 49297) % 233280
            val j = (state % (i + 1)).toInt()
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
        }
        return order
    }

    // ------------------------------------------------------------------ yardımcılar

    private fun seedHash(seed: String): Int {
        var hash = 0
        for (character in seed) {
            hash = character.code + ((hash shl 5) - hash)
        }
        return hash
    }

    private fun privateKey(pkcs8: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    private fun serverPublicKey(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "sunucu anahtarı 65 bayt sıkıştırılmamış olmalı" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val parameters = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        return KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(ECPoint(x, y), parameters),
        ) as ECPublicKey
    }

    private fun ecdh(privateKey: PrivateKey, publicKey: ECPublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        return agreement.generateSecret()
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            previous.copyInto(out, offset, 0, take)
            offset += take
            counter++
        }
        return out
    }

    private fun aesGcmDecrypt(ciphertext: ByteArray, key: ByteArray, iv: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun fixed(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(length)
        val copy = if (raw.size > length) raw.copyOfRange(raw.size - length, raw.size) else raw
        copy.copyInto(out, length - copy.size)
        return out
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeBase64Url(value: String): ByteArray {
        val cleaned = value.filterNot { it.isWhitespace() }
        return try {
            Base64.getUrlDecoder().decode(cleaned)
        } catch (_: IllegalArgumentException) {
            Base64.getDecoder().decode(cleaned)
        }
    }
}
