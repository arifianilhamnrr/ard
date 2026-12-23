package com.ard.client.moonlight

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** This tablet's GameStream identity: an RSA-2048 key and a self-signed certificate. */
class NvIdentity(val certificate: X509Certificate, val privateKey: PrivateKey) {
    val certificatePem: ByteArray = pem("CERTIFICATE", certificate.encoded).toByteArray(Charsets.US_ASCII)

    companion object {
        private const val CERT_FILE = "sunshine_client.crt"
        private const val KEY_FILE = "sunshine_client.key"

        /** Load the stored identity, creating it on first use (takes a moment). */
        @Synchronized
        fun loadOrCreate(dir: File): NvIdentity {
            val certFile = File(dir, CERT_FILE)
            val keyFile = File(dir, KEY_FILE)
            if (certFile.isFile && keyFile.isFile) {
                runCatching {
                    val cert = parseCertificate(certFile.readBytes())
                    val key = KeyFactory.getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    return NvIdentity(cert, key)
                }
            }
            val identity = generate()
            dir.mkdirs()
            keyFile.writeBytes(identity.privateKey.encoded)
            certFile.writeBytes(identity.certificatePem)
            return identity
        }

        fun generate(): NvIdentity {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

            val now = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            now.add(Calendar.DAY_OF_YEAR, -2) // tolerate a host clock that runs behind
            val notBefore = now.time
            now.add(Calendar.YEAR, 20)
            val notAfter = now.time

            val sha256WithRsa = seq(oid(0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x0b), byteArrayOf(5, 0))
            val name = seq(
                tlv(0x31, seq(oid(0x55, 0x04, 0x03), tlv(0x0c, "NVIDIA GameStream Client".toByteArray()))),
            )
            val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
            val tbs = seq(
                tlv(0xa0, tlv(0x02, byteArrayOf(2))), // version 3
                tlv(0x02, serial.toByteArray()),
                sha256WithRsa,
                name,
                seq(utcTime(notBefore), utcTime(notAfter)),
                name,
                pair.public.encoded, // already a DER SubjectPublicKeyInfo
            )
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(pair.private)
                update(tbs)
                sign()
            }
            val der = seq(tbs, sha256WithRsa, tlv(0x03, byteArrayOf(0) + signature))
            return NvIdentity(parseCertificate(der), pair.private)
        }

        fun parseCertificate(bytes: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate

        private fun pem(label: String, der: ByteArray): String {
            val body = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der)
            return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
        }

        private fun tlv(tag: Int, value: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val n = value.size
            when {
                n < 0x80 -> out.write(n)
                n < 0x100 -> {
                    out.write(0x81)
                    out.write(n)
                }
                else -> {
                    out.write(0x82)
                    out.write(n shr 8)
                    out.write(n and 0xff)
                }
            }
            out.write(value)
            return out.toByteArray()
        }

        private fun seq(vararg parts: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            parts.forEach { out.write(it) }
            return tlv(0x30, out.toByteArray())
        }

        private fun oid(vararg bytes: Int) = tlv(0x06, ByteArray(bytes.size) { bytes[it].toByte() })

        private fun utcTime(date: Date): ByteArray {
            val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return tlv(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
        }
    }
}
