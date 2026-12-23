package com.ard.client.moonlight

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class NvHttpException(val code: Int, message: String) : IOException(message)

data class NvServerInfo(
    val hostName: String,
    val uniqueId: String,
    val appVersion: String,
    val gfeVersion: String,
    val codecModeSupport: Int,
    val httpsPort: Int,
    val paired: Boolean,
    val currentGame: Int,
)

data class NvApp(val id: Int, val title: String)

/**
 * The GameStream HTTP API served by Sunshine. Plain HTTP for discovery and pairing, HTTPS with the
 * client certificate (and the pinned server certificate) once paired.
 */
class NvHttp(
    private val address: String,
    private val httpPort: Int,
    private val identity: NvIdentity,
    var serverCert: X509Certificate? = null,
    var httpsPort: Int = DEFAULT_HTTPS_PORT,
) {
    fun serverInfo(): NvServerInfo {
        // Only the authenticated endpoint reports whether this certificate is still paired.
        val root = if (serverCert != null) {
            try {
                https("serverinfo")
            } catch (e: NvHttpException) {
                if (e.code != 401) throw e
                http("serverinfo")
            } catch (_: javax.net.ssl.SSLException) {
                http("serverinfo") // the host was reinstalled or has forgotten us
            }
        } else {
            http("serverinfo")
        }
        httpsPort = root.text("HttpsPort").toIntOrNull() ?: httpsPort
        return NvServerInfo(
            hostName = root.text("hostname").ifEmpty { address },
            uniqueId = root.text("uniqueid"),
            appVersion = root.text("appversion"),
            gfeVersion = root.text("GfeVersion"),
            codecModeSupport = root.text("ServerCodecModeSupport").toIntOrNull() ?: 1,
            httpsPort = httpsPort,
            paired = root.text("PairStatus") == "1",
            currentGame = if (root.text("state").endsWith("_SERVER_BUSY")) root.text("currentgame").toIntOrNull() ?: 0 else 0,
        )
    }

    fun appList(): List<NvApp> {
        val root = https("applist")
        val nodes = root.getElementsByTagName("App")
        return (0 until nodes.length).mapNotNull { i ->
            val app = nodes.item(i) as Element
            val id = app.text("ID").toIntOrNull() ?: return@mapNotNull null
            NvApp(id, app.text("AppTitle"))
        }
    }

    /** Start or resume an app; returns the RTSP session URL (may be empty on old hosts). */
    fun launch(verb: String, parameters: String): String {
        val root = https(verb, parameters, readTimeoutMs = 120_000)
        val flag = root.text(if (verb == "resume") "resume" else "gamesession")
        if (flag == "0") throw NvHttpException(200, "The host refused to $verb the session")
        return root.text("sessionUrl0")
    }

    fun quitApp() {
        https("cancel", readTimeoutMs = 30_000)
    }

    fun unpair() {
        http("unpair")
    }

    fun http(path: String, query: String = "", readTimeoutMs: Int = 7_000): Element =
        request(secure = false, path, query, readTimeoutMs)

    fun https(path: String, query: String = "", readTimeoutMs: Int = 7_000): Element =
        request(secure = true, path, query, readTimeoutMs)

    @Volatile private var inFlight: Socket? = null

    /** Give up on a request that is still waiting, such as pairing before the PIN was entered. */
    fun abort() {
        runCatching { inFlight?.close() }
    }

    /*
     * One request, one connection, closed right away. The platform HTTP clients pool connections and
     * resume TLS sessions; Sunshine's HTTPS server stalls on every other request while an authenticated
     * connection is left open, and rejects resumption outright, so this speaks HTTP over a socket.
     */
    private fun request(secure: Boolean, path: String, query: String, readTimeoutMs: Int): Element {
        val port = if (secure) httpsPort else httpPort
        val id = "uniqueid=$UNIQUE_ID&uuid=${UUID.randomUUID()}"
        val full = if (query.isEmpty()) id else "$id&$query"
        val host = if (':' in address) "[$address]" else address

        val plain = Socket()
        inFlight = plain
        var socket: Socket = plain
        try {
            plain.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            plain.soTimeout = readTimeoutMs
            if (secure) {
                // A fresh context each time: nothing to resume.
                val tls = sslContext().socketFactory.createSocket(plain, address, port, true) as SSLSocket
                socket = tls
                tls.startHandshake()
            }
            socket.getOutputStream().apply {
                write("GET /$path?$full HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val body = readResponse(socket.getInputStream())
            val factory = DocumentBuilderFactory.newInstance()
            val root = factory.newDocumentBuilder().parse(body.inputStream()).documentElement
            val code = root.getAttribute("status_code").toIntOrNull() ?: 200
            if (code != 200) {
                throw NvHttpException(code, root.getAttribute("status_message").ifEmpty { "Host error $code" })
            }
            return root
        } finally {
            runCatching { socket.close() }
            inFlight = null
        }
    }

    private fun readResponse(input: InputStream): ByteArray {
        fun line(): String {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw IOException("The host closed the connection")
                if (c == '\n'.code) return out.toString().trimEnd('\r')
                out.append(c.toChar())
                if (out.length > 8_192) throw IOException("Malformed reply from host")
            }
        }
        val status = line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Malformed reply from host")
        var length = -1
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toIntOrNull() ?: -1
            }
        }
        if (status != 200) throw NvHttpException(status, "Host answered HTTP $status")
        if (length > MAX_REPLY_BYTES) throw IOException("Reply from host is too large")

        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8_192)
        while (length < 0 || out.size() < length) {
            val wanted = if (length < 0) chunk.size else minOf(chunk.size, length - out.size())
            val n = input.read(chunk, 0, wanted)
            if (n < 0) break
            out.write(chunk, 0, n)
            if (out.size() > MAX_REPLY_BYTES) throw IOException("Reply from host is too large")
        }
        return out.toByteArray()
    }

    private fun sslContext(): SSLContext {
        val keyManager = object : X509ExtendedKeyManager() {
            private val alias = "ard"
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(a: String?): Array<X509Certificate> = arrayOf(identity.certificate)
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(alias)
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun getPrivateKey(a: String?): PrivateKey = identity.privateKey
        }
        val pinned = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Unexpected client check")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val expected = serverCert ?: throw CertificateException("Host is not paired")
                if (chain.isNullOrEmpty() || !chain[0].encoded.contentEquals(expected.encoded)) {
                    throw CertificateException("Host certificate changed; pair again")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), arrayOf(pinned), null) }
    }

    companion object {
        const val DEFAULT_HTTP_PORT = 47989
        const val DEFAULT_HTTPS_PORT = 47984

        /** Shared by all Moonlight-style clients so that a session can be resumed from any of them. */
        private const val UNIQUE_ID = "0123456789ABCDEF"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val MAX_REPLY_BYTES = 4 * 1024 * 1024

        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun Element.text(tag: String): String =
            getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()
    }
}
