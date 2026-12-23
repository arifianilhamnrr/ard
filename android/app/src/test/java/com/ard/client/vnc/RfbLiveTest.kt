package com.ard.client.vnc

import com.ard.client.gesture.MouseButton
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Against a real VNC server. Skipped unless these are set:
 *   VNC_PORT, VNC_PASSWORD   a server on localhost using VNC authentication
 *   VNC_DISPLAY              its X display, so the result can be checked with xdotool / xsetroot
 */
class RfbLiveTest {
    private val display = System.getenv("VNC_DISPLAY").orEmpty()

    private fun x(vararg command: String): String {
        val process = ProcessBuilder(*command).apply { environment()["DISPLAY"] = display }.start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return out
    }

    /** The X server's own screenshot (XWD, 24-bit TrueColor) as ARGB pixels. */
    private fun screenshot(): IntArray {
        val file = java.io.File.createTempFile("screen", ".xwd")
        x("xwd", "-root", "-silent", "-out", file.path)
        val data = java.nio.ByteBuffer.wrap(file.readBytes())
        fun word(i: Int) = data.getInt(i * 4)
        val width = word(4)
        val height = word(5)
        val littleEndian = word(7) == 0
        val stride = word(12)
        val start = word(0) + word(19) * 12
        return IntArray(width * height) { i ->
            val at = start + (i / width) * stride + (i % width) * 4
            val raw = data.getInt(at)
            val value = if (littleEndian) Integer.reverseBytes(raw) else raw
            value or -0x1000000
        }
    }

    @Test fun decodedPictureMatchesTheScreenForEveryEncoding() {
        val port = System.getenv("VNC_PORT")?.toIntOrNull()
        assumeTrue("set VNC_PORT, VNC_PASSWORD and VNC_DISPLAY to run", port != null && display.isNotEmpty())
        x("xsetroot", "-mod", "7", "3", "-fg", "#c04020", "-bg", "#2040a0")
        val apps = listOf(
            listOf("xlogo", "-geometry", "300x200+40+40"),
            listOf("xeyes", "-geometry", "300x200+500+300"),
            listOf("xev", "-geometry", "200x200+700+40"),
        ).map { command ->
            ProcessBuilder(command).apply { environment()["DISPLAY"] = display }
                .redirectOutput(java.io.File("/dev/null")).start()
        }
        try {
            Thread.sleep(800)
            val expected = screenshot()
            for (encoding in intArrayOf(RfbClient.ENC_ZRLE, RfbClient.ENC_HEXTILE, RfbClient.ENC_RAW)) {
                val client = RfbClient("127.0.0.1", port!!, "", System.getenv("VNC_PASSWORD").orEmpty(), intArrayOf(encoding))
                client.connect()
                var framebuffer = IntArray(0)
                var received = 0
                val first = CountDownLatch(1)
                val reader = thread {
                    runCatching {
                        client.run(object : RfbClient.Listener {
                            override fun onDesktop(name: String, width: Int, height: Int, pixels: IntArray) {
                                framebuffer = pixels
                            }

                            override fun onUpdate(rects: List<Dirty>, bytes: Int) {
                                received += bytes
                                first.countDown()
                            }
                        })
                    }
                }
                assertTrue("no frame for encoding $encoding", first.await(5, TimeUnit.SECONDS))
                client.close()
                reader.join(3_000)
                val wrong = expected.indices.count { expected[it] != framebuffer[it] }
                println("VNC_PICTURE encoding=$encoding bytes=$received differingPixels=$wrong colours=${expected.toSet().size}")
                // The pointer may be drawn into the server's frame but not into the screenshot.
                assertTrue("encoding $encoding differs in $wrong pixels", wrong < 600)
            }
        } finally {
            apps.forEach { it.destroy() }
        }
    }

    @Test fun showsTheDesktopAndControlsIt() {
        val port = System.getenv("VNC_PORT")?.toIntOrNull()
        assumeTrue("set VNC_PORT, VNC_PASSWORD and VNC_DISPLAY to run", port != null && display.isNotEmpty())
        x("xsetroot", "-solid", "#336699")

        val client = RfbClient("127.0.0.1", port!!, "", System.getenv("VNC_PASSWORD").orEmpty())
        client.connect()
        var framebuffer = IntArray(0)
        var size = 0 to 0
        var bytes = 0
        val first = CountDownLatch(1)
        val changed = CountDownLatch(1)
        val reader = thread {
            runCatching {
                client.run(object : RfbClient.Listener {
                    override fun onDesktop(name: String, width: Int, height: Int, pixels: IntArray) {
                        framebuffer = pixels
                        size = width to height
                    }

                    override fun onUpdate(rects: List<Dirty>, bytes0: Int) {
                        bytes += bytes0
                        first.countDown()
                        if (framebuffer[10 * size.first + 10] == 0xFF993311.toInt()) changed.countDown()
                    }
                })
            }.exceptionOrNull()?.let { if (!client.closed) it.printStackTrace() }
        }

        assertTrue("no first frame", first.await(5, TimeUnit.SECONDS))
        assertEquals(1024 to 768, size)
        assertEquals(0xFF336699.toInt(), framebuffer[10 * 1024 + 10])

        // Incremental updates: repaint the desktop and wait for it to arrive.
        x("xsetroot", "-solid", "#993311")
        assertTrue("repaint never arrived", changed.await(5, TimeUnit.SECONDS))

        val log = java.io.File.createTempFile("xev", ".log")
        val watcher = ProcessBuilder("xev", "-root", "-event", "keyboard", "-event", "button")
            .apply { environment()["DISPLAY"] = display }
            .redirectOutput(log)
            .start()
        Thread.sleep(500)

        val input = VncInput({ client }, CommandKey.SUPER)
        input.pointerAbs(0.5f, 0.25f)
        input.mouseButton(MouseButton.RIGHT, true)
        input.mouseButton(MouseButton.RIGHT, false)
        input.scroll(0f, 20f)
        input.key(125, true)
        input.key(46, true)
        input.key(46, false)
        input.key(125, false)
        input.typeText("Hi!")
        Thread.sleep(800)

        val location = x("xdotool", "getmouselocation")
        watcher.destroy()
        val events = log.readText()
        val keys = Regex("KeyPress event[\\s\\S]*?keysym 0x[0-9a-f]+, ([A-Za-z0-9_]+)\\)").findAll(events).map { it.groupValues[1] }.toList()
        val buttons = Regex("ButtonPress event[\\s\\S]*?button (\\d+)").findAll(events).map { it.groupValues[1] }.toList()
        println("VNC_OK size=$size bytes=$bytes pointer=${location.trim()} keys=$keys buttons=$buttons")

        client.close()
        reader.join(3_000)

        assertTrue(location, location.startsWith("x:512 y:192"))
        assertEquals(listOf("3", "5", "5"), buttons)
        assertEquals(listOf("Super_L", "c", "Shift_L", "H", "i", "Shift_L", "exclam"), keys)
    }
}
