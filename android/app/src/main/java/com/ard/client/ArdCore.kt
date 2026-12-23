package com.ard.client

interface StreamCallback {
    fun onConnected(welcomeJson: String)
    fun onStreamConfig(
        width: Int,
        height: Int,
        fps: Int,
        codec: String,
        bitrateKbps: Int,
        codedWidth: Int,
        codedHeight: Int,
        rotationDeg: Int,
    )
    fun onVideoFrame(data: ByteArray, ptsUs: Long, isKeyframe: Boolean, width: Int, height: Int)
    fun onAudioConfig(codec: String, sampleRate: Int, channels: Int, frameMs: Int)
    fun onAudioFrame(data: ByteArray, ptsUs: Long)
    fun onStats(fps: Int, bitrateKbps: Int, rttMs: Int)
    fun onHostStats(cpuTempC: Float, gpuTempC: Float, powerW: Float, gpuBusyPct: Int)
    fun onDisconnected(reason: String)
}

object ArdCore {
    init {
        System.loadLibrary("ard_core")
    }

    @JvmStatic
    external fun nativeInit(storageDir: String)

    @JvmStatic
    external fun nativeListProfiles(): String

    @JvmStatic
    external fun nativeSaveProfile(profileJson: String): String

    @JvmStatic
    external fun nativeDeleteProfile(profileId: String): String

    @JvmStatic
    external fun nativeDuplicateProfile(profileId: String): String

    @JvmStatic
    external fun nativeResolveDimensions(profileJson: String, screenW: Int, screenH: Int): IntArray

    @JvmStatic
    external fun nativeDiscoverHosts(timeoutMs: Int): String

    @JvmStatic
    external fun nativeRegisterDiscoveredHost(
        hostId: String,
        hostName: String,
        osName: String,
        ip: String,
        port: Int,
        outputName: String,
    )

    @JvmStatic
    external fun nativeListPairedHosts(): String

    @JvmStatic
    external fun nativeDeletePairedHost(hostId: String): String

    @JvmStatic
    external fun nativePairHost(ip: String, port: Int, pin: String, clientName: String): String

    @JvmStatic
    external fun nativeStartSession(
        profileJson: String,
        screenW: Int,
        screenH: Int,
        clientName: String,
        callback: StreamCallback,
    ): Boolean

    @JvmStatic
    external fun nativeStopSession()

    @JvmStatic
    external fun nativeReconfigure(
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        codec: String,
        scale: Float,
        audioMode: String,
        audioMuteHost: Boolean,
    ): Boolean

    @JvmStatic
    external fun nativeRequestKeyframe()

    @JvmStatic
    external fun nativePointerAbs(x: Float, y: Float)

    @JvmStatic
    external fun nativePointerRel(dx: Float, dy: Float)

    @JvmStatic
    external fun nativePointerBtn(button: Int, pressed: Boolean, dragStart: Boolean)

    @JvmStatic
    external fun nativePointerScroll(dx: Float, dy: Float)

    @JvmStatic
    external fun nativeKeyEvent(evdevKeycode: Int, pressed: Boolean)

    @JvmStatic
    external fun nativeCameraConfig(
        enabled: Boolean,
        width: Int,
        height: Int,
        fps: Int,
        rotationDeg: Int,
    ): Boolean

    @JvmStatic
    external fun nativeCameraFrame(
        seq: Int,
        ptsUs: Long,
        isKeyframe: Boolean,
        width: Int,
        height: Int,
        data: ByteArray,
    ): Boolean

    @JvmStatic
    external fun nativeMicConfig(
        enabled: Boolean,
        sampleRate: Int,
        channels: Int,
    ): Boolean

    @JvmStatic
    external fun nativeMicFrame(
        seq: Int,
        ptsUs: Long,
        data: ByteArray,
    ): Boolean

    fun listProfiles(): List<ConnectionProfile> = ConnectionProfile.listFromJson(nativeListProfiles())

    fun saveProfile(profile: ConnectionProfile): List<ConnectionProfile> =
        ConnectionProfile.listFromJson(nativeSaveProfile(profile.toJson()))

    fun deleteProfile(id: String): List<ConnectionProfile> =
        ConnectionProfile.listFromJson(nativeDeleteProfile(id))

    fun duplicateProfile(id: String): List<ConnectionProfile> =
        ConnectionProfile.listFromJson(nativeDuplicateProfile(id))

    fun resolveDimensions(profile: ConnectionProfile, screenW: Int, screenH: Int): Pair<Int, Int> {
        val dims = nativeResolveDimensions(profile.toJson(), screenW, screenH)
        return Pair(dims[0], dims[1])
    }

    fun discoverHosts(timeoutMs: Int = 1800): List<DiscoveredHost> =
        DiscoveredHost.listFromJson(nativeDiscoverHosts(timeoutMs))

    fun listPairedHosts(): List<PairedHost> =
        PairedHost.listFromJson(nativeListPairedHosts())

    fun deletePairedHost(hostId: String): List<PairedHost> =
        PairedHost.listFromJson(nativeDeletePairedHost(hostId))

    fun pairHost(ip: String, port: Int, pin: String, clientName: String): Pair<Boolean, String> {
        val raw = nativePairHost(ip, port, pin, clientName)
        val obj = org.json.JSONObject(raw)
        return if (obj.optBoolean("ok", false)) {
            Pair(true, "Paired with ${obj.optJSONObject("host")?.optString("host_name") ?: ip}")
        } else {
            Pair(false, obj.optString("message", "Pairing failed"))
        }
    }
}
