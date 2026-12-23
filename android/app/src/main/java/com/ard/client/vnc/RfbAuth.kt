package com.ard.client.vnc

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** The two authentication schemes macOS Screen Sharing offers to third-party viewers. */
object RfbAuth {
    const val NONE = 1
    const val VNC_PASSWORD = 2

    /** "Apple Remote Desktop": log in with a macOS account name and password. */
    const val APPLE_DH = 30

    /** Classic VNC authentication: DES over the 16-byte challenge, with bit-reversed key bytes. */
    fun vncResponse(password: String, challenge: ByteArray): ByteArray {
        val key = ByteArray(8)
        password.toByteArray(Charsets.ISO_8859_1).copyOf(8).forEachIndexed { i, b ->
            key[i] = (Integer.reverse(b.toInt() and 0xff) ushr 24).toByte()
        }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return cipher.doFinal(challenge)
    }

    class AppleResponse(val encryptedCredentials: ByteArray, val publicKey: ByteArray)

    /**
     * Diffie-Hellman with the server's parameters; the MD5 of the shared secret is an AES-128 key that
     * encrypts {username[64], password[64]}.
     */
    fun appleResponse(
        generator: Int,
        prime: ByteArray,
        serverPublic: ByteArray,
        username: String,
        password: String,
        random: SecureRandom = SecureRandom(),
    ): AppleResponse {
        val length = prime.size
        val p = BigInteger(1, prime)
        val privateKey = BigInteger(length * 8 - 1, random)
        val publicKey = BigInteger.valueOf(generator.toLong()).modPow(privateKey, p)
        val shared = BigInteger(1, serverPublic).modPow(privateKey, p)
        val aesKey = MessageDigest.getInstance("MD5").digest(fixed(shared, length))

        val credentials = ByteArray(128).also(random::nextBytes)
        fun place(text: String, offset: Int) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val n = bytes.size.coerceAtMost(63)
            bytes.copyInto(credentials, offset, 0, n)
            credentials[offset + n] = 0
        }
        place(username, 0)
        place(password, 64)

        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        return AppleResponse(cipher.doFinal(credentials), fixed(publicKey, length))
    }

    /** Big-endian, exactly [length] bytes. */
    fun fixed(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(length)
        val n = raw.size.coerceAtMost(length)
        raw.copyInto(out, length - n, raw.size - n, raw.size)
        return out
    }
}
