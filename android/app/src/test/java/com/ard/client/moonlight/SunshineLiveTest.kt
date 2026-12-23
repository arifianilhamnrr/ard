package com.ard.client.moonlight

import com.ard.client.gesture.Keys
import com.ard.client.gesture.MouseButton
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * End to end against a real Sunshine server: pair, launch, stream and send input.
 * Skipped unless these environment variables are set:
 *   SUNSHINE_HOST          address of the server
 *   SUNSHINE_WEB_AUTH      "user:password" of its web UI (used to type the PIN)
 * and libard_core for this machine is on java.library.path (`cargo build -p ard-android-core --release`).
 */
class SunshineLiveTest {
    @Test fun pairsAndStreams() {
        val host = System.getenv("SUNSHINE_HOST").orEmpty()
        val auth = System.getenv("SUNSHINE_WEB_AUTH").orEmpty()
        assumeTrue("set SUNSHINE_HOST and SUNSHINE_WEB_AUTH to run", host.isNotEmpty() && auth.isNotEmpty())

        val identity = NvIdentity.generate()
        val http = NvHttp(host, NvHttp.DEFAULT_HTTP_PORT, identity)
        val info = http.serverInfo()
        assertTrue("new identity must not be paired", !info.paired)

        // A wrong PIN must fail cleanly and leave no half-made pairing behind.
        val wrong = runCatching { pairTyping(http, identity, info, shown = "1111", typed = "2222", auth) }
        assertTrue("wrong PIN accepted", wrong.exceptionOrNull() is PairingException)

        val certificate = pairTyping(http, identity, info, shown = "4821", typed = "4821", auth)
        val paired = NvHttp(host, NvHttp.DEFAULT_HTTP_PORT, identity, certificate, info.httpsPort)
        assertTrue("HTTPS must report paired", paired.serverInfo().paired)
        assertTrue(paired.appList().any { it.title == "Desktop" })

        val prepared = SunshineLauncher.prepare(
            paired,
            StreamRequest(1280, 720, 30, 4000, preferHevc = true),
            MoonlightBridge.nativeLaunchQuery(),
        )
        assertEquals("Desktop", prepared.app.title)

        val connected = CountDownLatch(1)
        val frames = AtomicInteger()
        val keyframes = AtomicInteger()
        val audio = AtomicInteger()
        val log = StringBuilder()
        var picture = ""
        val listener = object : MoonlightBridge.Listener {
            override fun onStage(name: String, failed: Boolean, error: Int) {
                log.append(if (failed) "FAILED $name ($error); " else "$name; ")
            }
            override fun onConnected() = connected.countDown()
            override fun onTerminated(error: Int) {
                log.append("terminated $error; ")
            }
            override fun onQuality(poor: Boolean) = Unit
            override fun onVideoSetup(format: Int, width: Int, height: Int, fps: Int) {
                picture = "${width}x$height@$fps format=$format"
            }
            override fun onVideoFrame(data: ByteArray, isIdr: Boolean, ptsUs: Long): Boolean {
                // Annex B stream: every frame starts with a start code.
                if (data.size > 4 && data[0] == 0.toByte() && data[1] == 0.toByte()) frames.incrementAndGet()
                if (isIdr) keyframes.incrementAndGet()
                return true
            }
            override fun onAudioSetup(sampleRate: Int, channels: Int, streams: Int, coupled: Int, samplesPerFrame: Int, mapping: ByteArray) {
                log.append("audio ${sampleRate}Hz ${channels}ch; ")
            }
            override fun onAudioPacket(data: ByteArray) {
                audio.incrementAndGet()
            }
        }

        val status = MoonlightBridge.nativeStart(
            host, prepared.info.appVersion, prepared.info.gfeVersion, prepared.sessionUrl,
            prepared.info.codecModeSupport, 1280, 720, 30, 4000, prepared.videoFormats, 2,
            prepared.riKey, prepared.riKeyId, listener,
        )
        try {
            assertEquals("LiStartConnection failed: $log", 0, status)
            assertTrue("never connected: $log", connected.await(10, TimeUnit.SECONDS))

            val input = MoonlightInput { 1280 to 720 }
            repeat(30) {
                input.pointerAbs(0.25f, 0.75f)
                input.pointerRel(3f, 3f)
                input.scroll(0f, 12f)
                input.typeText("a")
                input.mouseButton(MouseButton.LEFT, down = true)
                input.mouseButton(MouseButton.LEFT, down = false)
                input.key(Keys.LEFT_META, true)
                input.key(Keys.C, true)
                input.key(Keys.C, false)
                input.key(Keys.LEFT_META, false)
                Thread.sleep(100)
            }
            assertTrue("no video: $log", frames.get() > 0)
            assertTrue("no keyframe: $log", keyframes.get() > 0)
            println("SUNSHINE_OK picture=$picture frames=${frames.get()} idr=${keyframes.get()} audio=${audio.get()} rtt=${MoonlightBridge.nativeRttMs()}ms\n  $log")
        } finally {
            MoonlightBridge.nativeStop()
            paired.quitApp()
            runCatching { paired.unpair() } // Sunshine manages pairings from its web UI
        }
    }

    /** Pair while "typing" [typed] into Sunshine's web UI, as the user would. */
    private fun pairTyping(
        http: NvHttp,
        identity: NvIdentity,
        info: NvServerInfo,
        shown: String,
        typed: String,
        auth: String,
    ) = run {
        val typist = thread {
            fun web(vararg extra: String): String = ProcessBuilder(
                listOf(
                    "curl", "-sk", "-u", auth, "-H", "Content-Type: application/json",
                    "-H", "Origin: https://localhost:47990",
                ) + extra + "https://localhost:47990/api/pin",
            ).redirectErrorStream(true).start().inputStream.bufferedReader().readText()

            // Wait for our request to show up in the web UI, then enter the PIN for it.
            var id: String? = null
            repeat(40) {
                if (id == null) {
                    Thread.sleep(250)
                    id = Regex("\"id\":\"([0-9a-f]{32})\"").find(web())?.groupValues?.get(1)
                }
            }
            val body = """{"pairing_id":"$id","pin":"$typed","name":"ard-test"}"""
            println("pin submit -> ${web("-d", body).take(200)}")
        }
        try {
            NvPairing(http, identity).pair(shown, info, "ard-test")
        } finally {
            typist.join()
        }
    }
}
