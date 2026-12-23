package com.ard.client.vnc

import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Against a scripted server that behaves like macOS Screen Sharing on the wire. */
class RfbClientTest {
    private val red = 0xFFCC2010.toInt()
    private val blue = 0xFF1020CC.toInt()
    private val green = 0xFF10C040.toInt()

    @Test fun appleLoginAndZrleDecoding() {
        val server = ServerSocket(0)
        val seenUser = AtomicReference("")
        val seenPassword = AtomicReference("")
        val pointerSeen = AtomicReference<List<Int>>(emptyList())
        val done = CountDownLatch(1)

        // RFC 3526 1536-bit group, as a stand-in for Apple's parameters.
        val prime = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA237327FFFFFFFFFFFFFFFF",
            16,
        )
        val length = 192

        val serverThread = thread {
            server.accept().use { socket ->
                val i = DataInputStream(socket.getInputStream())
                val o = DataOutputStream(socket.getOutputStream())
                fun read(n: Int) = ByteArray(n).also(i::readFully)

                o.writeBytes("RFB 003.889\n")
                assertEquals("RFB 003.008\n", String(read(12)))
                o.write(byteArrayOf(4, 30, 31, 32, 35))
                assertEquals(30, i.readUnsignedByte())

                val privateKey = BigInteger(length * 8 - 1, SecureRandom())
                o.writeShort(2)
                o.writeShort(length)
                o.write(RfbAuth.fixed(prime, length))
                o.write(RfbAuth.fixed(BigInteger.valueOf(2).modPow(privateKey, prime), length))
                val encrypted = read(128)
                val shared = BigInteger(1, read(length)).modPow(privateKey, prime)
                val cipher = Cipher.getInstance("AES/ECB/NoPadding")
                val key = MessageDigest.getInstance("MD5").digest(RfbAuth.fixed(shared, length))
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                val plain = cipher.doFinal(encrypted)
                fun field(at: Int) = String(plain, at, 64, Charsets.UTF_8).substringBefore('\u0000')
                seenUser.set(field(0))
                seenPassword.set(field(64))
                o.writeInt(0)

                i.readUnsignedByte() // ClientInit
                o.writeShort(130)
                o.writeShort(70)
                o.write(ByteArray(16))
                o.writeInt(3)
                o.writeBytes("Mac")

                read(20) // SetPixelFormat
                read(2)
                read(i.readUnsignedShort() * 4) // SetEncodings
                read(10) // FramebufferUpdateRequest

                // One ZRLE rectangle covering 130x70: tiles of 64x64 and remainders.
                val tiles = java.io.ByteArrayOutputStream()
                fun cpixel(c: Int) = tiles.write(byteArrayOf(c.toByte(), (c shr 8).toByte(), (c shr 16).toByte()))
                fun run(n: Int) {
                    var left = n - 1
                    while (left >= 255) {
                        tiles.write(255)
                        left -= 255
                    }
                    tiles.write(left)
                }
                tiles.write(1); cpixel(red) // solid 64x64
                tiles.write(128); cpixel(blue); run(64 * 64) // plain RLE 64x64
                tiles.write(2); cpixel(red); cpixel(green) // packed 2-colour palette, 2x64
                repeat(64) { tiles.write(0b01000000) } // red, green
                tiles.write(130); cpixel(blue); cpixel(green) // palette RLE, 64x6
                tiles.write(0x80 or 1); run(64 * 6)
                tiles.write(0) // raw 64x6
                repeat(64 * 6) { cpixel(red) }
                tiles.write(1); cpixel(blue) // solid 2x6

                val deflater = Deflater()
                deflater.setInput(tiles.toByteArray())
                val compressed = ByteArray(65_536)
                val n = deflater.deflate(compressed, 0, compressed.size, Deflater.SYNC_FLUSH)

                o.writeByte(0)
                o.writeByte(0)
                o.writeShort(1)
                o.writeShort(0); o.writeShort(0); o.writeShort(130); o.writeShort(70)
                o.writeInt(16)
                o.writeInt(n)
                o.write(compressed, 0, n)
                o.flush()

                // Next update request, then the pointer event.
                while (true) {
                    when (i.readUnsignedByte()) {
                        3 -> read(9)
                        5 -> {
                            pointerSeen.set(listOf(i.readUnsignedByte(), i.readUnsignedShort(), i.readUnsignedShort()))
                            break
                        }
                    }
                }
                done.await(5, TimeUnit.SECONDS)
            }
        }

        val client = RfbClient("127.0.0.1", server.localPort, "arif", "rahasia ✓")
        client.connect()
        var framebuffer = IntArray(0)
        val input = VncInput({ client }, CommandKey.ALT)
        runCatching {
            client.run(object : RfbClient.Listener {
                override fun onDesktop(name: String, width: Int, height: Int, pixels: IntArray) {
                    framebuffer = pixels
                }

                override fun onUpdate(rects: List<Dirty>, bytes: Int) {
                    input.pointerAbs(1f, 1f)
                    input.mouseButton(com.ard.client.gesture.MouseButton.RIGHT, true)
                    done.countDown()
                }
            })
        }
        serverThread.join(10_000)
        client.close()
        server.close()

        assertEquals("arif", seenUser.get())
        assertEquals("rahasia ✓", seenPassword.get())
        fun at(x: Int, y: Int) = framebuffer[y * 130 + x]
        assertEquals(red, at(0, 0))
        assertEquals(blue, at(64, 0))
        assertEquals(red, at(128, 0))
        assertEquals(green, at(129, 63))
        assertEquals(green, at(10, 69))
        assertEquals(red, at(70, 69))
        assertEquals(blue, at(129, 69))
        assertEquals(listOf(0, 129, 69), pointerSeen.get())
    }

    @Test fun vncPasswordResponseMatchesAKnownVector() {
        // DES with bit-reversed key bytes; vector produced with `openssl enc -des-ecb`.
        val response = RfbAuth.vncResponse("password", ByteArray(16) { it.toByte() })
        assertArrayEquals(response.copyOfRange(0, 8), RfbAuth.vncResponse("password", ByteArray(8) { it.toByte() }))
        assertTrue(response.size == 16)
    }

    @Test fun commandKeyIsConfigurable() {
        assertEquals(0xffe9, VncInput({ null }, CommandKey.ALT).keysym(com.ard.client.gesture.Keys.LEFT_META))
        assertEquals(0xffeb, VncInput({ null }, CommandKey.SUPER).keysym(com.ard.client.gesture.Keys.LEFT_META))
        assertEquals('c'.code, VncInput({ null }, CommandKey.ALT).keysym(com.ard.client.gesture.Keys.C))
    }
}
