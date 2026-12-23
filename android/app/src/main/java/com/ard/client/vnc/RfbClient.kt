package com.ard.client.vnc

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.zip.Inflater

class RfbException(message: String) : IOException(message)

/** A changed rectangle of the framebuffer. */
data class Dirty(val x: Int, val y: Int, val width: Int, val height: Int)

/**
 * A small RFB (VNC) client, enough for macOS Screen Sharing and ordinary VNC servers: Apple and VNC
 * password authentication; ZRLE, Zlib, Hextile, CopyRect and Raw encodings.
 *
 * [run] blocks on the caller's thread and reports every screen update there; input methods may be
 * called from any thread.
 */
class RfbClient(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val password: String,
    /** In order of preference; tests narrow this to exercise one decoder at a time. */
    private val encodings: IntArray = intArrayOf(ENC_ZRLE, ENC_ZLIB, ENC_HEXTILE, ENC_COPYRECT, ENC_RAW),
) {
    interface Listener {
        /** The desktop size is known or changed; [pixels] is a new ARGB framebuffer. */
        fun onDesktop(name: String, width: Int, height: Int, pixels: IntArray)

        /** [rects] of the framebuffer changed. The next update is requested once this returns. */
        fun onUpdate(rects: List<Dirty>, bytes: Int)
    }

    private val socket = Socket()
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "ard-rfb-write").apply { isDaemon = true } }

    @Volatile var closed = false
        private set

    /** Input is only legal once the handshake is over; earlier events would corrupt it. */
    @Volatile private var ready = false

    var width = 0
        private set
    var height = 0
        private set
    private var pixels = IntArray(0)
    private var name = ""

    private val zlib = ZlibStream()
    private val zrle = ZlibStream()
    private var received = 0

    // ---------------------------------------------------------------- session

    /** Connect and authenticate. */
    fun connect() {
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), 5_000)
        socket.soTimeout = 15_000
        input = DataInputStream(BufferedInputStream(socket.getInputStream(), 65_536))
        output = socket.getOutputStream()

        val minor = negotiateVersion()
        authenticate(minor)

        send(byteArrayOf(1)) // ClientInit: share the desktop with other viewers
        val w = input.readUnsignedShort()
        val h = input.readUnsignedShort()
        input.skipFully(16) // the server's pixel format; we ask for our own
        name = readText()
        resize(w, h)

        send(pixelFormatMessage())
        send(encodingsMessage())
        socket.soTimeout = 0 // an idle desktop sends nothing
        ready = true
    }

    /** Request and decode updates until the connection ends. */
    fun run(listener: Listener) {
        listener.onDesktop(name, width, height, pixels)
        requestUpdate(incremental = false)
        while (!closed) {
            when (val type = input.readUnsignedByte()) {
                0 -> readUpdate(listener)
                1 -> { // SetColourMapEntries: unused with true colour
                    input.skipFully(3)
                    input.skipFully(input.readUnsignedShort() * 6)
                }
                2 -> Unit // Bell
                3 -> { // ServerCutText
                    input.skipFully(3)
                    input.skipFully(input.readInt())
                }
                else -> throw RfbException("Unsupported server message $type")
            }
        }
    }

    fun close() {
        closed = true
        runCatching { socket.close() }
        writer.shutdown()
    }

    // ---------------------------------------------------------------- input

    fun pointer(x: Int, y: Int, buttons: Int) {
        post(
            byteArrayOf(
                5, buttons.toByte(),
                (x shr 8).toByte(), x.toByte(),
                (y shr 8).toByte(), y.toByte(),
            ),
        )
    }

    fun key(keysym: Int, down: Boolean) {
        post(
            byteArrayOf(
                4, if (down) 1 else 0, 0, 0,
                (keysym ushr 24).toByte(), (keysym ushr 16).toByte(), (keysym ushr 8).toByte(), keysym.toByte(),
            ),
        )
    }

    private fun post(message: ByteArray) {
        if (closed || !ready) return
        runCatching { writer.execute { runCatching { send(message) } } }
    }

    @Synchronized
    private fun send(message: ByteArray) {
        output.write(message)
        output.flush()
    }

    // ---------------------------------------------------------------- handshake

    private fun negotiateVersion(): Int {
        val greeting = ByteArray(12).also(input::readFully).toString(Charsets.US_ASCII)
        if (!greeting.startsWith("RFB ")) throw RfbException("Not a VNC server")
        val major = greeting.substring(4, 7).toIntOrNull() ?: 0
        val serverMinor = greeting.substring(8, 11).toIntOrNull() ?: 0
        // macOS announces 003.889 and expects a standard 003.008 reply.
        val minor = when {
            major > 3 || serverMinor >= 8 -> 8
            serverMinor == 7 -> 7
            else -> 3
        }
        send("RFB 003.00$minor\n".toByteArray(Charsets.US_ASCII))
        return minor
    }

    private fun authenticate(minor: Int) {
        val type = if (minor >= 7) {
            val count = input.readUnsignedByte()
            if (count == 0) throw RfbException(readText())
            val offered = ByteArray(count).also(input::readFully).map { it.toInt() and 0xff }
            val chosen = chooseSecurity(offered)
            send(byteArrayOf(chosen.toByte()))
            chosen
        } else {
            val assigned = input.readInt()
            if (assigned == 0) throw RfbException(readText())
            assigned
        }

        when (type) {
            RfbAuth.NONE -> if (minor < 8) return
            RfbAuth.VNC_PASSWORD -> {
                val challenge = ByteArray(16).also(input::readFully)
                send(RfbAuth.vncResponse(password, challenge))
            }
            RfbAuth.APPLE_DH -> {
                val generator = input.readUnsignedShort()
                val length = input.readUnsignedShort()
                if (length !in 16..1024) throw RfbException("Unexpected key length $length")
                val prime = ByteArray(length).also(input::readFully)
                val serverPublic = ByteArray(length).also(input::readFully)
                val reply = RfbAuth.appleResponse(generator, prime, serverPublic, username, password)
                send(reply.encryptedCredentials + reply.publicKey)
            }
            else -> throw RfbException("The server requires an unsupported login type ($type)")
        }

        if (input.readInt() != 0) {
            val reason = if (minor >= 8) runCatching { readText() }.getOrDefault("") else ""
            throw RfbException(reason.ifBlank { "Wrong user name or password" })
        }
    }

    private fun chooseSecurity(offered: List<Int>): Int = when {
        username.isNotBlank() && RfbAuth.APPLE_DH in offered -> RfbAuth.APPLE_DH
        password.isNotEmpty() && RfbAuth.VNC_PASSWORD in offered -> RfbAuth.VNC_PASSWORD
        RfbAuth.NONE in offered -> RfbAuth.NONE
        RfbAuth.APPLE_DH in offered -> throw RfbException("Enter your Mac user name and password in this connection")
        RfbAuth.VNC_PASSWORD in offered -> throw RfbException("This server needs a VNC password")
        else -> throw RfbException("No supported login method (server offers ${offered.joinToString()})")
    }

    private fun pixelFormatMessage(): ByteArray = byteArrayOf(
        0, 0, 0, 0,
        32, 24, 0, 1, // bits per pixel, depth, little endian, true colour
        0, 255.toByte(), 0, 255.toByte(), 0, 255.toByte(), // channel maxima
        16, 8, 0, // red, green, blue shifts
        0, 0, 0,
    )

    private fun encodingsMessage(): ByteArray {
        val all = encodings + intArrayOf(ENC_DESKTOP_SIZE, ENC_LAST_RECT)
        val out = ByteArray(4 + all.size * 4)
        out[0] = 2
        out[3] = all.size.toByte()
        all.forEachIndexed { i, e ->
            for (b in 0..3) out[4 + i * 4 + b] = (e ushr (24 - b * 8)).toByte()
        }
        return out
    }

    private fun requestUpdate(incremental: Boolean) {
        send(
            byteArrayOf(
                3, if (incremental) 1 else 0, 0, 0, 0, 0,
                (width shr 8).toByte(), width.toByte(), (height shr 8).toByte(), height.toByte(),
            ),
        )
    }

    // ---------------------------------------------------------------- decoding

    private fun resize(w: Int, h: Int) {
        if (w !in 1..MAX_SIDE || h !in 1..MAX_SIDE) throw RfbException("Unsupported desktop size ${w}x$h")
        width = w
        height = h
        pixels = IntArray(w * h) { OPAQUE }
    }

    private fun readUpdate(listener: Listener) {
        input.skipFully(1)
        var count = input.readUnsignedShort()
        val dirty = ArrayList<Dirty>()
        received = 0
        var resized = false
        while (count != 0) {
            if (count != 0xFFFF) count--
            val x = input.readUnsignedShort()
            val y = input.readUnsignedShort()
            val w = input.readUnsignedShort()
            val h = input.readUnsignedShort()
            val encoding = input.readInt()
            if (encoding == ENC_LAST_RECT) break
            if (encoding == ENC_DESKTOP_SIZE) {
                resize(w, h)
                dirty.clear()
                listener.onDesktop(name, width, height, pixels)
                resized = true
                continue
            }
            if (x + w > width || y + h > height) throw RfbException("Update outside the desktop")
            when (encoding) {
                ENC_RAW -> raw(x, y, w, h)
                ENC_COPYRECT -> copyRect(x, y, w, h)
                ENC_HEXTILE -> hextile(x, y, w, h)
                ENC_ZLIB -> zlibRect(x, y, w, h)
                ENC_ZRLE -> zrleRect(x, y, w, h)
                else -> throw RfbException("Unsupported encoding $encoding")
            }
            dirty += Dirty(x, y, w, h)
        }
        listener.onUpdate(dirty, received)
        requestUpdate(incremental = !resized)
    }

    private fun readBytes(n: Int): ByteArray {
        if (n < 0 || n > MAX_CHUNK) throw RfbException("Oversized message")
        received += n
        return ByteArray(n).also(input::readFully)
    }

    /** 4-byte little-endian BGRX pixels into the framebuffer. */
    private fun blit(data: ByteArray, x: Int, y: Int, w: Int, h: Int) {
        var i = 0
        for (row in y until y + h) {
            var at = row * width + x
            repeat(w) {
                pixels[at++] = bgr(data, i)
                i += 4
            }
        }
    }

    private fun bgr(d: ByteArray, i: Int): Int =
        OPAQUE or ((d[i + 2].toInt() and 0xff) shl 16) or ((d[i + 1].toInt() and 0xff) shl 8) or (d[i].toInt() and 0xff)

    private fun pixel(): Int = bgr(readBytes(4), 0)

    private fun fill(x: Int, y: Int, w: Int, h: Int, color: Int) {
        for (row in y until y + h) pixels.fill(color, row * width + x, row * width + x + w)
    }

    private fun raw(x: Int, y: Int, w: Int, h: Int) {
        // Row by row, so a full-screen rectangle does not need a second framebuffer.
        for (row in y until y + h) blit(readBytes(w * 4), x, row, w, 1)
    }

    private fun copyRect(x: Int, y: Int, w: Int, h: Int) {
        val srcX = input.readUnsignedShort()
        val srcY = input.readUnsignedShort()
        if (srcX + w > width || srcY + h > height) throw RfbException("Copy outside the desktop")
        val rows = if (srcY < y) (h - 1 downTo 0) else (0 until h)
        for (row in rows) {
            val from = (srcY + row) * width + srcX
            // copyInto handles overlapping ranges within a row.
            pixels.copyInto(pixels, (y + row) * width + x, from, from + w)
        }
    }

    private fun hextile(x: Int, y: Int, w: Int, h: Int) {
        var background = OPAQUE
        var foreground = OPAQUE
        for (ty in y until y + h step 16) {
            val th = minOf(16, y + h - ty)
            for (tx in x until x + w step 16) {
                val tw = minOf(16, x + w - tx)
                val flags = readBytes(1)[0].toInt()
                if (flags and 1 != 0) {
                    blit(readBytes(tw * th * 4), tx, ty, tw, th)
                    continue
                }
                if (flags and 2 != 0) background = pixel()
                fill(tx, ty, tw, th, background)
                if (flags and 4 != 0) foreground = pixel()
                if (flags and 8 != 0) {
                    repeat(readBytes(1)[0].toInt() and 0xff) {
                        val color = if (flags and 16 != 0) pixel() else foreground
                        val (xy, wh) = readBytes(2).map { it.toInt() and 0xff }
                        val sx = xy shr 4
                        val sy = xy and 15
                        val sw = (wh shr 4) + 1
                        val sh = (wh and 15) + 1
                        if (sx + sw > tw || sy + sh > th) throw RfbException("Bad hextile subrectangle")
                        fill(tx + sx, ty + sy, sw, sh, color)
                    }
                }
            }
        }
    }

    private fun zlibRect(x: Int, y: Int, w: Int, h: Int) {
        zlib.feed(readBytes(input.readInt()))
        val row = ByteArray(w * 4)
        for (line in y until y + h) {
            zlib.readFully(row, row.size)
            blit(row, x, line, w, 1)
        }
    }

    private val tile = IntArray(64 * 64)
    private val palette = IntArray(127)
    private val scratch = ByteArray(64 * 64 * 3)

    /** A ZRLE "CPIXEL": the three significant bytes of our pixel format. */
    private fun cpixel(): Int {
        val b = zrle.read()
        val g = zrle.read()
        val r = zrle.read()
        return OPAQUE or (r shl 16) or (g shl 8) or b
    }

    private fun runLength(): Int {
        var length = 1
        while (true) {
            val b = zrle.read()
            length += b
            if (b != 255) return length
        }
    }

    private fun zrleRect(x: Int, y: Int, w: Int, h: Int) {
        zrle.feed(readBytes(input.readInt()))
        for (ty in y until y + h step 64) {
            val th = minOf(64, y + h - ty)
            for (tx in x until x + w step 64) {
                val tw = minOf(64, x + w - tx)
                decodeTile(tw * th, tw)
                for (row in 0 until th) {
                    tile.copyInto(pixels, (ty + row) * width + tx, row * tw, row * tw + tw)
                }
            }
        }
    }

    private fun decodeTile(size: Int, tileWidth: Int) {
        val mode = zrle.read()
        when {
            mode == 0 -> { // raw
                zrle.readFully(scratch, size * 3)
                for (i in 0 until size) {
                    val j = i * 3
                    tile[i] = OPAQUE or ((scratch[j + 2].toInt() and 0xff) shl 16) or
                        ((scratch[j + 1].toInt() and 0xff) shl 8) or (scratch[j].toInt() and 0xff)
                }
            }
            mode == 1 -> tile.fill(cpixel(), 0, size) // solid
            mode in 2..16 -> { // packed palette
                for (i in 0 until mode) palette[i] = cpixel()
                val bits = if (mode == 2) 1 else if (mode <= 4) 2 else 4
                var i = 0
                while (i < size) {
                    var byte = 0
                    var left = 0
                    for (column in 0 until tileWidth) { // each row starts on a byte boundary
                        if (left == 0) {
                            byte = zrle.read()
                            left = 8
                        }
                        left -= bits
                        val index = (byte shr left) and ((1 shl bits) - 1)
                        tile[i++] = palette[minOf(index, mode - 1)]
                    }
                }
            }
            mode == 128 -> { // plain run length
                var i = 0
                while (i < size) {
                    val color = cpixel()
                    val end = i + runLength()
                    if (end > size) throw RfbException("Bad ZRLE run")
                    tile.fill(color, i, end)
                    i = end
                }
            }
            mode >= 130 -> { // palette run length
                val count = mode - 128
                for (i in 0 until count) palette[i] = cpixel()
                var i = 0
                while (i < size) {
                    val code = zrle.read()
                    val index = code and 127
                    if (index >= count) throw RfbException("Bad ZRLE palette index")
                    val end = i + if (code and 128 != 0) runLength() else 1
                    if (end > size) throw RfbException("Bad ZRLE run")
                    tile.fill(palette[index], i, end)
                    i = end
                }
            }
            else -> throw RfbException("Bad ZRLE tile type $mode")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun readText(): String {
        val n = input.readInt()
        if (n < 0 || n > 65_536) throw RfbException("Oversized message")
        return ByteArray(n).also(input::readFully).toString(Charsets.UTF_8)
    }

    private fun DataInputStream.skipFully(n: Int) {
        var left = n
        val sink = ByteArray(4_096)
        while (left > 0) {
            val got = read(sink, 0, minOf(left, sink.size))
            if (got < 0) throw RfbException("Connection closed")
            left -= got
        }
    }

    /** One of the protocol's long-lived zlib streams, fed one message at a time. */
    private class ZlibStream {
        private val inflater = Inflater()
        private val buffer = ByteArray(16_384)
        private var at = 0
        private var end = 0

        fun feed(data: ByteArray) {
            inflater.setInput(data)
        }

        private fun refill() {
            at = 0
            end = inflater.inflate(buffer)
            if (end == 0) throw RfbException("Truncated compressed data")
        }

        fun read(): Int {
            if (at == end) refill()
            return buffer[at++].toInt() and 0xff
        }

        fun readFully(out: ByteArray, length: Int) {
            var done = 0
            while (done < length) {
                if (at == end) refill()
                val n = minOf(length - done, end - at)
                buffer.copyInto(out, done, at, at + n)
                at += n
                done += n
            }
        }
    }

    companion object {
        const val ENC_RAW = 0
        const val ENC_COPYRECT = 1
        const val ENC_HEXTILE = 5
        const val ENC_ZLIB = 6
        const val ENC_ZRLE = 16
        private const val OPAQUE = -0x1000000
        private const val ENC_DESKTOP_SIZE = -223
        private const val ENC_LAST_RECT = -224
        private const val MAX_SIDE = 8_192
        private const val MAX_CHUNK = 64 * 1024 * 1024
    }
}
