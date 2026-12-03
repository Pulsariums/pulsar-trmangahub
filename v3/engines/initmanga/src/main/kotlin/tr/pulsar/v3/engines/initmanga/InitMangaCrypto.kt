package tr.pulsar.v3.engines.initmanga

import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * InitManga kripto yardımcıları.
 *
 * Tasarım referansı: v3/docs/INITMANGA-DESIGN.md §8.2, §8.4, §8.5.
 * Kanıt: v3/docs/PARADOX-BEHAVIOR.md §6-7 (AES-256-CBC/PKCS7, iv hex, ciphertext base64,
 * canvas data-enc -> base64 -> ters bayt -> UTF-8).
 *
 * Bu dosya JVM/Android'den bağımsız saf `javax.crypto` kullanır; Android importu yoktur.
 */
internal object InitMangaCrypto {

    /** Kripto/decode hatalarını tek tipe toplar; çağıran `ParseFailure`'a çevirir. */
    class CryptoFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** `chapter-key` yanıtındaki 64 hex karakter -> 32 baytlık AES anahtarı. */
    fun keyFromHex(hex: String): ByteArray {
        val bytes = hexToBytes(hex)
        if (bytes.size != 32) {
            throw CryptoFailure("key length ${bytes.size}, expected 32")
        }
        return bytes
    }

    /**
     * AES-256-CBC/PKCS5Padding (JVM'de PKCS5, PKCS7 ile aynı dolguyu uygular).
     * Anahtar 32 bayt, IV 16 bayt olmalıdır.
     */
    fun decryptCbc(ciphertext: ByteArray, key: ByteArray, iv: ByteArray): String {
        if (key.size != 32) throw CryptoFailure("key length ${key.size}, expected 32")
        if (iv.size != 16) throw CryptoFailure("iv length ${iv.size}, expected 16")
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw CryptoFailure("decrypt failed: ${e::class.simpleName}", e)
        }
    }

    /**
     * PBKDF2WithHmacSHA512, 999 iterasyon, 256 bit.
     *
     * TODO(doğrulanmadı): `decryption_key`/`salt` dalı Paradox'ta canlı görülmedi
     * (INITMANGA-DESIGN §8.2 [?]). Salt hex, passphrase base64 çözülmüş metindir.
     */
    fun passphraseKey(decryptionKeyB64: String, saltHex: String): ByteArray {
        val passphrase = base64Decode(decryptionKeyB64).toString(Charsets.UTF_8)
        val salt = hexToBytes(saltHex)
        if (salt.isEmpty()) throw CryptoFailure("salt empty")
        return try {
            val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_BITS)
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
        } catch (e: GeneralSecurityException) {
            throw CryptoFailure("pbkdf2 failed: ${e::class.simpleName}", e)
        }
    }

    /**
     * `canvas[data-enc]` -> base64 çöz -> bayt dizisini ters çevir -> UTF-8 URL.
     * Kanıt: PARADOX-BEHAVIOR §5/§7; fixture data-enc -> c1.skycdn.online URL'si.
     */
    fun canvasDecode(dataEnc: String): String {
        val raw = base64Decode(dataEnc)
        return String(raw.reversedArray(), Charsets.UTF_8)
    }

    /** Standart base64; gövdedeki satır sonu/boşluklar temizlenir. */
    fun base64Decode(value: String): ByteArray {
        val clean = value.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) throw CryptoFailure("base64 empty")
        return try {
            Base64.getDecoder().decode(clean)
        } catch (e: IllegalArgumentException) {
            throw CryptoFailure("base64 invalid", e)
        }
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) {
            throw CryptoFailure("hex length ${clean.length}")
        }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) throw CryptoFailure("hex invalid at ${i * 2}")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private const val PBKDF2_ITERATIONS = 999
    private const val PBKDF2_BITS = 256
}
