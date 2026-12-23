package com.ard.client.moonlight

import java.io.File
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** A Sunshine host this tablet has paired with, including its pinned certificate. */
data class SunshineHost(
    val uniqueId: String,
    val name: String,
    val address: String,
    val httpPort: Int,
    val httpsPort: Int,
    val certificate: ByteArray,
) {
    override fun equals(other: Any?) = other is SunshineHost && other.uniqueId == uniqueId &&
        other.address == address && other.httpPort == httpPort && other.certificate.contentEquals(certificate)

    override fun hashCode() = uniqueId.hashCode()
}

class SunshineStore(private val dir: File) {
    private val file = File(dir, "sunshine_hosts.json")

    @Synchronized
    fun list(): List<SunshineHost> {
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                SunshineHost(
                    uniqueId = o.getString("id"),
                    name = o.getString("name"),
                    address = o.getString("address"),
                    httpPort = o.getInt("http_port"),
                    httpsPort = o.getInt("https_port"),
                    certificate = Base64.getDecoder().decode(o.getString("cert")),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** The pairing for an address, or for a host id that has since moved to another address. */
    fun find(address: String, httpPort: Int, uniqueId: String = ""): SunshineHost? {
        val hosts = list()
        return hosts.firstOrNull { uniqueId.isNotEmpty() && it.uniqueId == uniqueId }
            ?: hosts.firstOrNull { it.address == address && it.httpPort == httpPort }
    }

    @Synchronized
    fun save(host: SunshineHost) = write(list().filterNot { it.uniqueId == host.uniqueId } + host)

    @Synchronized
    fun remove(uniqueId: String) = write(list().filterNot { it.uniqueId == uniqueId })

    private fun write(hosts: List<SunshineHost>) {
        val array = JSONArray()
        hosts.forEach {
            array.put(
                JSONObject()
                    .put("id", it.uniqueId)
                    .put("name", it.name)
                    .put("address", it.address)
                    .put("http_port", it.httpPort)
                    .put("https_port", it.httpsPort)
                    .put("cert", Base64.getEncoder().encodeToString(it.certificate)),
            )
        }
        dir.mkdirs()
        val tmp = File(dir, "sunshine_hosts.json.tmp")
        tmp.writeText(array.toString())
        tmp.renameTo(file)
    }
}
