package com.ard.client.session

import android.view.SurfaceHolder
import com.ard.client.ConnectionProfile

/** What a session reports back. Implementations marshal these to the main thread themselves. */
interface SessionEvents {
    /** Progress text while connecting. */
    fun onStatus(message: String)
    fun onConnected(hostName: String)
    fun onStreamSize(width: Int, height: Int, codec: String)
    fun onStats(fps: Int, bitrateKbps: Int, rttMs: Int)
    fun onHostStats(cpuTempC: Float, gpuTempC: Float, powerW: Float, gpuBusyPct: Int)
    fun onDisconnected(reason: String)
}

/** One connection to a computer: ARD Host, Sunshine, or macOS Screen Sharing. */
interface RemoteSession {
    val input: RemoteInput

    /** The protocol can carry audio, so the audio control makes sense. */
    val supportsAudio: Boolean

    /** Tablet webcam and microphone can be sent to the computer. */
    val supportsTabletDevices: Boolean

    /** The remote display can change size to follow the tablet. */
    val followsScreenSize: Boolean

    /** The video surface appeared or changed; `null` when it is going away. */
    fun setSurface(holder: SurfaceHolder?)

    fun start(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int)

    /** Apply new profile settings or a new screen size. */
    fun update(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int)

    /** Disconnect. Safe to call more than once; no events are delivered afterwards. */
    fun stop()
}
