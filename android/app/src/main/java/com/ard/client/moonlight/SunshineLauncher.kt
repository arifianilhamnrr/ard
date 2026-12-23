package com.ard.client.moonlight

import java.security.SecureRandom
import java.util.Random

data class StreamRequest(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val preferHevc: Boolean,
    /** 0 picks the app by [appName], falling back to "Desktop". */
    val appId: Int = 0,
    val appName: String = "",
    val playAudioOnHost: Boolean = false,
)

/** Everything moonlight-common-c needs to connect, after the host has started the app. */
class PreparedStream(
    val info: NvServerInfo,
    val app: NvApp,
    val sessionUrl: String,
    val riKey: ByteArray,
    val riKeyId: Int,
    val videoFormats: Int,
)

object SunshineLauncher {
    private const val STEREO_SURROUND_INFO = (0x3 shl 16) or 2

    /** Launch or resume the requested app over the HTTP API. Blocking. */
    fun prepare(http: NvHttp, request: StreamRequest, launchQuery: String): PreparedStream {
        val info = http.serverInfo()
        if (!info.paired) throw NvHttpException(401, "This tablet is not paired with ${info.hostName}")

        val apps = http.appList()
        val app = apps.firstOrNull { it.id == request.appId }
            ?: apps.firstOrNull { it.title.equals(request.appName, ignoreCase = true) }
            ?: apps.firstOrNull { it.title.equals("Desktop", ignoreCase = true) }
            ?: apps.firstOrNull()
            ?: throw NvHttpException(404, "The host has no applications to stream")

        val hevc = request.preferHevc && info.codecModeSupport and MoonlightBridge.SCM_HEVC != 0
        val formats = if (hevc) {
            MoonlightBridge.VIDEO_FORMAT_H264 or MoonlightBridge.VIDEO_FORMAT_H265
        } else {
            MoonlightBridge.VIDEO_FORMAT_H264
        }

        val riKey = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val riKeyId = Random(SecureRandom().nextLong()).nextInt()
        val parameters = buildString {
            append("appid=").append(app.id)
            append("&mode=").append(request.width).append('x').append(request.height).append('x').append(request.fps)
            append("&additionalStates=1&sops=0")
            append("&rikey=").append(NvPairing.hex(riKey))
            append("&rikeyid=").append(riKeyId)
            append("&localAudioPlayMode=").append(if (request.playAudioOnHost) 1 else 0)
            append("&surroundAudioInfo=").append(STEREO_SURROUND_INFO)
            append("&remoteControllersBitmap=0&gcmap=0")
            append(launchQuery)
        }

        var verb = "launch"
        if (info.currentGame == app.id) {
            verb = "resume"
        } else if (info.currentGame != 0) {
            http.quitApp()
        }
        val url = http.launch(verb, parameters)
        return PreparedStream(info, app, url, riKey, riKeyId, formats)
    }
}
