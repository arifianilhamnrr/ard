package com.ard.client.moonlight

import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class PairingException(message: String) : Exception(message)

/**
 * The GameStream PIN pairing handshake: the tablet shows a PIN, the user types it into Sunshine's
 * web page, and both sides then prove they know it and exchange certificates.
 */
class NvPairing(private val http: NvHttp, private val identity: NvIdentity) {
    private val random = SecureRandom()

    /** Blocks until the user has entered [pin] on the host. Returns the host's certificate. */
    fun pair(pin: String, serverInfo: NvServerInfo, deviceName: String): X509Certificate {
        val major = serverInfo.appVersion.substringBefore('.').toIntOrNull() ?: 0
        if (major < 7) throw PairingException("This host is too old to pair with (needs Sunshine / GFE 7+)")

        val salt = bytes(16)
        val aesKey = SecretKeySpec(sha256(salt, pin.toByteArray(Charsets.US_ASCII)).copyOf(16), "AES")

        // 1. Send our certificate; the host holds the reply until the PIN is entered.
        val first = step(
            "phrase=getservercert&salt=${hex(salt)}&clientcert=${hex(identity.certificatePem)}",
            deviceName,
            readTimeoutMs = PIN_WAIT_MS,
        )
        val serverCertPem = first.tag("plaincert")
        if (serverCertPem.isEmpty()) {
            http.unpair()
            throw PairingException("The host is busy with another pairing request; try again")
        }
        val serverCert = NvIdentity.parseCertificate(unhex(serverCertPem))
        http.serverCert = serverCert

        try {
            // 2. Challenge the host.
            val challenge = bytes(16)
            val reply = step("clientchallenge=${hex(encrypt(aesKey, challenge))}", deviceName)
            val answer = decrypt(aesKey, unhex(reply.tag("challengeresponse")))
            if (answer.size < 48) throw PairingException("Malformed reply from host")
            val serverHash = answer.copyOfRange(0, 32)
            val serverChallenge = answer.copyOfRange(32, 48)

            // 3. Answer the host's challenge.
            val clientSecret = bytes(16)
            val clientHash = sha256(serverChallenge, identity.certificate.signature, clientSecret)
            val secretReply = step("serverchallengeresp=${hex(encrypt(aesKey, clientHash))}", deviceName)
            val secret = unhex(secretReply.tag("pairingsecret"))
            if (secret.size <= 16) throw PairingException("Malformed pairing secret from host")
            val serverSecret = secret.copyOfRange(0, 16)
            val serverSignature = secret.copyOfRange(16, secret.size)

            val signed = Signature.getInstance("SHA256withRSA").run {
                initVerify(serverCert)
                update(serverSecret)
                verify(serverSignature)
            }
            if (!signed) throw PairingException("Host signature check failed (possible interception)")
            if (!MessageDigest.isEqual(sha256(challenge, serverCert.signature, serverSecret), serverHash)) {
                throw PairingException("Wrong PIN")
            }

            // 4. Prove we own the private key.
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(identity.privateKey)
                update(clientSecret)
                sign()
            }
            step("clientpairingsecret=${hex(clientSecret + signature)}", deviceName)

            // 5. Confirm over the authenticated channel.
            val confirmed = http.https("pair", "devicename=roth&updateState=1&phrase=pairchallenge")
            if (confirmed.tag("paired") != "1") throw PairingException("The host did not confirm the pairing")
            return serverCert
        } catch (e: Exception) {
            runCatching { http.unpair() }
            http.serverCert = null
            throw e
        }
    }

    private fun step(query: String, deviceName: String, readTimeoutMs: Int = 7_000): org.w3c.dom.Element {
        // "devicename" is what Sunshine's client list shows.
        val name = NvHttp.encode(deviceName.ifBlank { "ARD Tablet" })
        val root = http.http("pair", "devicename=$name&updateState=1&$query", readTimeoutMs)
        if (root.tag("paired") != "1") throw PairingException("Pairing was rejected by the host")
        return root
    }

    private fun org.w3c.dom.Element.tag(name: String): String =
        getElementsByTagName(name).item(0)?.textContent?.trim().orEmpty()

    private fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)

    private fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            parts.forEach { update(it) }
            digest()
        }

    private fun encrypt(key: SecretKeySpec, data: ByteArray) = aes(Cipher.ENCRYPT_MODE, key, data)
    private fun decrypt(key: SecretKeySpec, data: ByteArray) = aes(Cipher.DECRYPT_MODE, key, data)

    private fun aes(mode: Int, key: SecretKeySpec, data: ByteArray): ByteArray {
        // The protocol uses bare ECB over random, block-aligned values.
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(mode, key)
        return cipher.doFinal(data.copyOf((data.size + 15) / 16 * 16))
    }

    companion object {
        private const val PIN_WAIT_MS = 5 * 60 * 1000

        fun newPin(): String = "%04d".format(java.util.Locale.US, SecureRandom().nextInt(10_000))

        fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

        fun unhex(text: String): ByteArray {
            require(text.length % 2 == 0) { "odd hex length" }
            return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
