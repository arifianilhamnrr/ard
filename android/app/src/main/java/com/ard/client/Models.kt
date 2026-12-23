package com.ard.client

import org.json.JSONArray
import org.json.JSONObject

data class PairedHost(
    val hostId: String,
    val hostName: String,
    val osName: String,
    val lastIp: String,
    val port: Int,
    val authToken: String,
) {
    companion object {
        fun fromJsonObject(o: JSONObject): PairedHost = PairedHost(
            hostId = o.optString("host_id", ""),
            hostName = o.optString("host_name", "Host"),
            osName = o.optString("os_name", ""),
            lastIp = o.optString("last_ip", ""),
            port = o.optInt("port", 48100),
            authToken = o.optString("auth_token", ""),
        )

        fun listFromJson(raw: String): List<PairedHost> {
            val arr = JSONArray(raw)
            val out = ArrayList<PairedHost>(arr.length())
            for (i in 0 until arr.length()) {
                out.add(fromJsonObject(arr.getJSONObject(i)))
            }
            return out
        }
    }
}

data class ConnectionProfile(
    val id: String = "",
    val name: String = "New Profile",
    val connectionType: String = "usb", // "usb" | "wifi"
    val hostId: String = "",
    val hostName: String = "",
    val host: String = "127.0.0.1",
    val port: Int = 48100,
    val resolutionMode: String = "match_tablet", // "match_tablet" | "custom"
    val width: Int = 2560,
    val height: Int = 1600,
    val fps: Int = 90,
    val bitrateKbps: Int = 45000,
    val codec: String = "hevc", // "hevc" | "h264"
    val orientationMode: String = "auto", // "auto" | "landscape" | "portrait"
    val displayScale: Float = 1.25f,
    val touchMode: String = "direct", // "direct" | "trackpad"
    val audioMode: String = "stereo", // "off" | "stereo" | "surround51" | "surround71"
    val audioMuteHost: Boolean = true,
    val protocol: String = PROTOCOL_ARD,
    val username: String = "",
    val appId: Int = 0,
    val appName: String = "",
    val commandKey: String = "alt",
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("id", id)
        obj.put("name", name)
        obj.put("connection_type", connectionType)
        obj.put("host_id", hostId)
        obj.put("host_name", hostName)
        obj.put("host", host)
        obj.put("port", port)
        obj.put("resolution_mode", resolutionMode)
        obj.put("width", width)
        obj.put("height", height)
        obj.put("fps", fps)
        obj.put("bitrate_kbps", bitrateKbps)
        obj.put("codec", codec)
        obj.put("orientation_mode", orientationMode)
        obj.put("display_scale", displayScale.toDouble())
        obj.put("touch_mode", touchMode)
        obj.put("audio_mode", audioMode)
        obj.put("audio_mute_host", audioMuteHost)
        obj.put("protocol", protocol)
        obj.put("username", username)
        obj.put("app_id", appId)
        obj.put("app_name", appName)
        obj.put("command_key", commandKey)
        return obj.toString()
    }

    companion object {
        const val PROTOCOL_ARD = "ard"
        const val PROTOCOL_SUNSHINE = "sunshine"
        const val PROTOCOL_VNC = "vnc"

        fun fromJsonObject(obj: JSONObject): ConnectionProfile {
            return ConnectionProfile(
                id = obj.optString("id", ""),
                name = obj.optString("name", "Profile"),
                connectionType = obj.optString("connection_type", "usb"),
                hostId = obj.optString("host_id", ""),
                hostName = obj.optString("host_name", ""),
                host = obj.optString("host", "127.0.0.1"),
                port = obj.optInt("port", 48100),
                resolutionMode = obj.optString("resolution_mode", "match_tablet"),
                width = obj.optInt("width", 2560),
                height = obj.optInt("height", 1600),
                fps = obj.optInt("fps", 90),
                bitrateKbps = obj.optInt("bitrate_kbps", 45000),
                codec = obj.optString("codec", "hevc"),
                orientationMode = obj.optString("orientation_mode", "auto"),
                displayScale = obj.optDouble("display_scale", 1.25).toFloat(),
                touchMode = obj.optString("touch_mode", "direct"),
                audioMode = obj.optString("audio_mode", "stereo"),
                audioMuteHost = obj.optBoolean("audio_mute_host", true),
                protocol = obj.optString("protocol", PROTOCOL_ARD),
                username = obj.optString("username", ""),
                appId = obj.optInt("app_id", 0),
                appName = obj.optString("app_name", ""),
                commandKey = obj.optString("command_key", "").ifEmpty { "alt" },
            )
        }

        fun fromJson(raw: String): ConnectionProfile = fromJsonObject(JSONObject(raw))

        fun listFromJson(raw: String): List<ConnectionProfile> {
            val arr = JSONArray(raw)
            val result = ArrayList<ConnectionProfile>(arr.length())
            for (i in 0 until arr.length()) {
                result.add(fromJsonObject(arr.getJSONObject(i)))
            }
            return result
        }
    }
}

data class DiscoveredHost(
    val hostId: String,
    val hostName: String,
    val osName: String,
    val ip: String,
    val port: Int,
    val outputName: String,
    val paired: Boolean,
) {
    companion object {
        fun listFromJson(raw: String): List<DiscoveredHost> {
            val arr = JSONArray(raw)
            val out = ArrayList<DiscoveredHost>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    DiscoveredHost(
                        hostId = o.optString("host_id", ""),
                        hostName = o.optString("host_name", "Host"),
                        osName = o.optString("os_name", ""),
                        ip = o.optString("ip", ""),
                        port = o.optInt("port", 48100),
                        outputName = o.optString("output_name", ""),
                        paired = o.optBoolean("paired", false),
                    )
                )
            }
            return out
        }
    }
}

data class StreamStats(
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val rttMs: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val codec: String = "hevc",
    val hostName: String = "",
    val encoderName: String = "",
    val cpuTempC: Float = 0f,
    val gpuTempC: Float = 0f,
    val powerW: Float = 0f,
    val gpuBusyPct: Int = 0,
)
