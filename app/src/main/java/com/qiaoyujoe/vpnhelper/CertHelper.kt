package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.security.KeyChain
import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate

object CertHelper {

    data class InstalledCa(val name: String, val sha256: String)

    /**
     * Reads installed user CA certificates from AndroidCAStore (same approach as reference repo).
     */
    fun listInstalledUserCas(): List<InstalledCa> {
        val result = mutableListOf<InstalledCa>()
        try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val aliases = ks.aliases()
            val md = MessageDigest.getInstance("SHA-256")
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (!alias.startsWith("user:")) continue
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                val dn = cert.subjectX500Principal.name
                val cn = dn.split(",").firstOrNull { it.trim().startsWith("CN=", true) }
                    ?.substringAfter("=")?.trim() ?: dn
                val hex = md.digest(cert.encoded).joinToString("") { "%02X".format(it) }
                result.add(InstalledCa(cn, hex))
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun findPhysicalNetwork(cm: ConnectivityManager?): Network? {
        if (cm == null) return null
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    /**
     * Downloads a CA certificate through the configured HTTP/SOCKS5 proxy over the physical network.
     * For HTTP proxy, uses direct Socket HTTP GET (identical to curl -x) to avoid Android URLConnection quirks.
     */
    fun downloadViaProxy(context: Context, certUrl: String, profile: ProxyProfile): ByteArray {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val physicalNet = findPhysicalNetwork(cm)

        if (profile.mode == ProxyMode.HTTP) {
            return downloadViaHttpProxySocket(physicalNet, certUrl, profile, 0)
        }

        val proxy = if (profile.mode == ProxyMode.TCP) {
            Proxy.NO_PROXY
        } else {
            Proxy(Proxy.Type.SOCKS, InetSocketAddress(profile.host, profile.port))
        }
        val url = URL(certUrl)
        val conn = (physicalNet?.openConnection(url, proxy) ?: url.openConnection(proxy)) as HttpURLConnection
        conn.connectTimeout = 6000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        val code = conn.responseCode
        if (code !in 200..299) {
            throw IllegalStateException("HTTP $code，请确认代理已开启且放行本机")
        }
        val out = ByteArrayOutputStream()
        conn.inputStream.use { inp ->
            val buf = ByteArray(4096)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > 256 * 1024) throw IllegalStateException("证书文件过大")
            }
        }
        val bytes = out.toByteArray()
        if (bytes.isEmpty()) throw IllegalStateException("下载的证书内容为空")
        return bytes
    }

    private fun downloadViaHttpProxySocket(
        physicalNet: Network?,
        certUrl: String,
        profile: ProxyProfile,
        depth: Int
    ): ByteArray {
        if (depth > 3) throw IllegalStateException("重定向次数过多")
        val parsed = URL(certUrl)
        val hostHeader = if (parsed.port > 0) "${parsed.host}:${parsed.port}" else parsed.host
        val socket = physicalNet?.socketFactory?.createSocket() ?: Socket()
        try {
            socket.soTimeout = 8000
            socket.connect(InetSocketAddress(profile.host, profile.port), 6000)
            val req = buildString {
                append("GET ").append(certUrl).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: VpnHelper/1.0\r\n")
                append("Accept: */*\r\n")
                if (profile.hasAuth) {
                    val token = Base64.encodeToString(
                        "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val inp = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream(512)
            var state = 0
            while (headerBytes.size() < 16384) {
                val b = inp.read()
                if (b < 0) throw EOFException("代理未返回完整响应头")
                headerBytes.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
                if (state == 4) break
            }

            val headerText = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty()
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            if (code in 301..308) {
                val loc = headers["location"] ?: throw IllegalStateException("重定向缺少 Location")
                val nextUrl = URL(parsed, loc).toString()
                return downloadViaHttpProxySocket(physicalNet, nextUrl, profile, depth + 1)
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code ($statusLine)")
            }

            val rawBody = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                rawBody.write(buf, 0, n)
                if (rawBody.size() > 256 * 1024) throw IllegalStateException("证书文件过大")
            }

            val body = if (headers["transfer-encoding"]?.contains("chunked", true) == true) {
                decodeChunked(rawBody.toByteArray())
            } else {
                rawBody.toByteArray()
            }
            if (body.isEmpty()) throw IllegalStateException("下载的证书内容为空")
            return body
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < data.size) {
            var lineEnd = pos
            while (lineEnd + 1 < data.size && !(data[lineEnd] == '\r'.code.toByte() && data[lineEnd + 1] == '\n'.code.toByte())) {
                lineEnd++
            }
            if (lineEnd >= data.size) break
            val sizeStr = String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII).substringBefore(';').trim()
            val chunkSize = sizeStr.toIntOrNull(16) ?: break
            pos = lineEnd + 2
            if (chunkSize == 0) break
            val copyLen = minOf(chunkSize, data.size - pos)
            out.write(data, pos, copyLen)
            pos += copyLen + 2
        }
        return out.toByteArray()
    }

    fun buildInstallIntent(certBytes: ByteArray, alias: String): Intent {
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, certBytes)
            putExtra(KeyChain.EXTRA_NAME, alias)
        }
    }
}
