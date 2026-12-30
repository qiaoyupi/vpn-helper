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
     * Reads installed user CA certificates from AndroidCAStore.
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
     * Downloads a CA certificate through the configured proxy over the physical network.
     * - For HTTP proxy + http:// URL: uses direct Socket HTTP GET (like curl -x) with automatic
     *   fallback to HttpURLConnection for https:// redirects or alternate Charles URL.
     * - Validates the downloaded payload is a real certificate (not an HTML error/landing page).
     */
    fun downloadViaProxy(context: Context, certUrl: String, profile: ProxyProfile): ByteArray {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val physicalNet = findPhysicalNetwork(cm)

        val candidates = if (certUrl.equals("http://chls.pro/ssl", ignoreCase = true)) {
            listOf(certUrl, "http://charlesproxy.com/getssl")
        } else {
            listOf(certUrl)
        }

        var lastError: Exception? = null
        for (targetUrl in candidates) {
            try {
                val bytes = if (profile.mode == ProxyMode.HTTP && targetUrl.startsWith("http://", true)) {
                    downloadViaHttpProxySocket(physicalNet, targetUrl, profile, 0)
                } else {
                    downloadViaUrlConnection(physicalNet, targetUrl, profile)
                }
                validateCertBytes(bytes)
                return bytes
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("证书下载失败")
    }

    private fun downloadViaUrlConnection(
        physicalNet: Network?,
        certUrl: String,
        profile: ProxyProfile
    ): ByteArray {
        val proxy = when (profile.mode) {
            ProxyMode.HTTP -> Proxy(Proxy.Type.HTTP, InetSocketAddress(profile.host, profile.port))
            ProxyMode.SOCKS5 -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(profile.host, profile.port))
            ProxyMode.TCP -> Proxy.NO_PROXY
        }
        val url = URL(certUrl)
        val conn = (physicalNet?.openConnection(url, proxy) ?: url.openConnection(proxy)) as HttpURLConnection
        conn.connectTimeout = 6000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
        if (profile.mode == ProxyMode.HTTP && profile.hasAuth) {
            val token = Base64.encodeToString(
                "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            conn.setRequestProperty("Proxy-Authorization", "Basic $token")
        }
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
        if (depth > 4) throw IllegalStateException("重定向次数过多")
        if (certUrl.startsWith("https://", true)) {
            return downloadViaUrlConnection(physicalNet, certUrl, profile)
        }
        val parsed = URL(certUrl)
        val hostHeader = if (parsed.port > 0) "${parsed.host}:${parsed.port}" else parsed.host
        val socket = physicalNet?.socketFactory?.createSocket() ?: Socket()
        try {
            socket.soTimeout = 8000
            socket.connect(InetSocketAddress(profile.host, profile.port), 6000)
            val req = buildString {
                append("GET ").append(certUrl).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36\r\n")
                append("Accept: */*\r\n")
                if (profile.hasAuth) {
                    val token = Base64.encodeToString(
                        "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("Proxy-Connection: close\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val inp = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream(512)
            var prev = -1
            var crlfState = 0
            var foundEnd = false
            while (headerBytes.size() < 16384) {
                val b = inp.read()
                if (b < 0) break
                headerBytes.write(b)
                // Match either \r\n\r\n or \n\n
                crlfState = when {
                    b == '\r'.code && (crlfState == 0 || crlfState == 2) -> crlfState + 1
                    b == '\n'.code && (crlfState == 1 || crlfState == 3) -> crlfState + 1
                    else -> 0
                }
                if (crlfState == 4 || (prev == '\n'.code && b == '\n'.code)) {
                    foundEnd = true
                    break
                }
                prev = b
            }

            if (!foundEnd) {
                if (headerBytes.size() == 0) {
                    throw EOFException(
                        "代理直接断开了连接（未返回数据）。请确认：\n" +
                            "1. 电脑端是否弹出“允许连接”确认框\n" +
                            "2. 代理端口协议为 HTTP（而非 SOCKS5）\n" +
                            "3. 防火墙与 Access Control 已放行本机"
                    )
                }
                val preview = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
                    .lineSequence().firstOrNull().orEmpty().take(80)
                throw EOFException("代理响应头不完整 ($preview)")
            }

            val headerText = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
            val lines = headerText.replace("\r\n", "\n").split("\n")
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

            val contentLength = headers["content-length"]?.toIntOrNull()
            val isChunked = headers["transfer-encoding"]?.contains("chunked", true) == true
            val rawBody = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val remaining = if (contentLength != null && !isChunked) contentLength - rawBody.size() else buf.size
                if (remaining <= 0) break
                val n = inp.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                rawBody.write(buf, 0, n)
                if (rawBody.size() > 256 * 1024) throw IllegalStateException("证书文件过大")
            }

            val body = if (isChunked) {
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

    private fun validateCertBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) throw IllegalStateException("下载的证书内容为空")
        val head = String(bytes, 0, minOf(bytes.size, 128), StandardCharsets.ISO_8859_1).trimStart()
        if (head.startsWith("<!DOCTYPE", true) || head.startsWith("<html", true)) {
            throw IllegalStateException("下载到的是网页而非证书，请确认代理模式为 HTTP 且电脑端抓包工具已开启")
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

    enum class CertVerifyState {
        MATCHED,      // Proxy is MITM-ing HTTPS and its CA is trusted & installed in user CA store
        MISMATCH,     // Proxy is MITM-ing HTTPS, but installed user CA does NOT match (or not installed)
        PASSTHROUGH,  // Proxy passed through real HTTPS cert (SSL Proxying not active on probe host)
        UNAVAILABLE   // Could not perform TLS check (non-HTTP proxy or network error)
    }

    data class CertVerifyResult(
        val state: CertVerifyState,
        val matchedCaName: String? = null,
        val detectedIssuerCn: String? = null,
        val suggestedPresetId: String? = null,
        val detail: String = ""
    )

    private fun extractCn(dn: String): String {
        return dn.split(",").firstOrNull { it.trim().startsWith("CN=", true) }
            ?.substringAfter("=")?.trim()?.ifBlank { dn } ?: dn
    }

    private fun inferPresetId(issuer: String?): String? {
        if (issuer.isNullOrBlank()) return null
        val lower = issuer.lowercase()
        return when {
            "charles" in lower -> "charles"
            "fiddler" in lower -> "fiddler"
            "mitmproxy" in lower -> "mitmproxy"
            "whistle" in lower -> "whistle"
            "proxyman" in lower -> "proxyman"
            "reqable" in lower -> "reqable"
            else -> null
        }
    }

    /**
     * Performs a real TLS handshake through the active HTTP proxy (CONNECT example.com:443)
     * against AndroidCAStore (system + user CAs) to verify whether the exact right CA cert
     * for this proxy is installed on the phone.
     */
    fun verifyProxyHttpsCert(
        context: Context,
        profile: ProxyProfile,
        installedUserCas: List<InstalledCa> = listInstalledUserCas()
    ): CertVerifyResult {
        if (profile.mode != ProxyMode.HTTP) {
            return CertVerifyResult(CertVerifyState.UNAVAILABLE)
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val physicalNet = findPhysicalNetwork(cm)
        val rawSocket = physicalNet?.socketFactory?.createSocket() ?: Socket()
        return try {
            rawSocket.soTimeout = 4000
            rawSocket.connect(InetSocketAddress(profile.host, profile.port), 3500)

            val connectReq = buildString {
                append("CONNECT example.com:443 HTTP/1.1\r\n")
                append("Host: example.com:443\r\n")
                if (profile.hasAuth) {
                    val token = Base64.encodeToString(
                        "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("\r\n")
            }
            val out = rawSocket.getOutputStream()
            out.write(connectReq.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            // Consume CONNECT response headers
            val inp = rawSocket.getInputStream()
            val headerBuf = ByteArrayOutputStream(256)
            var state = 0
            while (headerBuf.size() < 4096) {
                val b = inp.read()
                if (b < 0) return CertVerifyResult(CertVerifyState.UNAVAILABLE)
                headerBuf.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
                if (state == 4) break
            }
            val statusLine = String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1)
                .lineSequence().firstOrNull().orEmpty()
            if (!statusLine.contains(" 200")) {
                return CertVerifyResult(CertVerifyState.UNAVAILABLE, detail = statusLine)
            }

            // Build TrustManager backed by AndroidCAStore (includes both system:* and user:* CAs)
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
            val userCerts = mutableListOf<Pair<String, X509Certificate>>()
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (!alias.startsWith("user:")) continue
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                val dn = cert.subjectX500Principal.name
                val cn = dn.split(",").firstOrNull { it.trim().startsWith("CN=", true) }
                    ?.substringAfter("=")?.trim() ?: dn
                userCerts.add(cn to cert)
            }

            val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
            )
            tmf.init(ks)
            val defaultTm = tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().firstOrNull()
                ?: return CertVerifyResult(CertVerifyState.UNAVAILABLE)

            // Capture server cert chain issuer even if trust verification fails
            var capturedIssuerCn: String? = null
            val inspectingTm = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    defaultTm.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val rootOrLeaf = chain.lastOrNull() ?: chain.firstOrNull()
                    if (rootOrLeaf != null) {
                        capturedIssuerCn = extractCn(rootOrLeaf.issuerX500Principal.name)
                    }
                    defaultTm.checkServerTrusted(chain, authType)
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTm.acceptedIssuers
            }

            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf<javax.net.ssl.TrustManager>(inspectingTm), null)

            val sslSocket = sslCtx.socketFactory.createSocket(
                rawSocket,
                "example.com",
                443,
                true
            ) as javax.net.ssl.SSLSocket
            sslSocket.soTimeout = 4000
            try {
                sslSocket.startHandshake()
            } catch (e: javax.net.ssl.SSLHandshakeException) {
                return CertVerifyResult(
                    state = CertVerifyState.MISMATCH,
                    detectedIssuerCn = capturedIssuerCn,
                    suggestedPresetId = inferPresetId(capturedIssuerCn),
                    detail = e.cause?.message ?: e.message ?: "证书不受信任"
                )
            } catch (e: java.security.cert.CertificateException) {
                return CertVerifyResult(
                    state = CertVerifyState.MISMATCH,
                    detectedIssuerCn = capturedIssuerCn,
                    suggestedPresetId = inferPresetId(capturedIssuerCn),
                    detail = e.message ?: "证书校验失败"
                )
            }

            val peerChain = sslSocket.session.peerCertificates.filterIsInstance<X509Certificate>()
            // Check if any cert in the peer chain is issued by / signed by a user-installed CA
            var matchedName: String? = null
            outer@ for (peer in peerChain) {
                for ((cn, userCa) in userCerts) {
                    if (peer.issuerX500Principal == userCa.subjectX500Principal ||
                        peer.subjectX500Principal == userCa.subjectX500Principal
                    ) {
                        try {
                            peer.verify(userCa.publicKey)
                            matchedName = cn
                            break@outer
                        } catch (_: Exception) {
                            if (peer.encoded.contentEquals(userCa.encoded)) {
                                matchedName = cn
                                break@outer
                            }
                        }
                    }
                }
            }

            try { sslSocket.close() } catch (_: Exception) {}

            if (matchedName != null) {
                CertVerifyResult(
                    state = CertVerifyState.MATCHED,
                    matchedCaName = matchedName,
                    detectedIssuerCn = capturedIssuerCn,
                    suggestedPresetId = inferPresetId(matchedName)
                )
            } else {
                CertVerifyResult(
                    state = CertVerifyState.PASSTHROUGH,
                    matchedCaName = installedUserCas.firstOrNull()?.name,
                    detectedIssuerCn = capturedIssuerCn
                )
            }
        } catch (_: Exception) {
            CertVerifyResult(CertVerifyState.UNAVAILABLE)
        } finally {
            try { rawSocket.close() } catch (_: Exception) {}
        }
    }

    data class LocalCertFile(
        val name: String,
        val sourceHint: String
    )

    private val certExtensions = setOf("pem", "cer", "crt")
    private const val EXPORTED_PREFS = "vpn_helper_exported_certs"

    fun recordExportedCertUri(context: Context, fileName: String, uri: android.net.Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        try {
            val prefs = context.getSharedPreferences(EXPORTED_PREFS, Context.MODE_PRIVATE)
            prefs.edit().putString(fileName.lowercase(), "$fileName|${uri}").apply()
        } catch (_: Exception) {
        }
    }

    /**
     * Detects certificate files (.pem/.cer/.crt) that ACTUALLY exist on the device right now:
     * 1) Previously exported SAF URIs — verified live via ContentResolver (auto-pruned if deleted)
     * 2) MediaStore.Downloads (Android 10+)
     * 3) Public Downloads directory (when accessible)
     */
    fun findLocalCertFiles(context: Context): List<LocalCertFile> {
        val seen = LinkedHashMap<String, LocalCertFile>()

        // Clean up any legacy private cache directory from older builds
        try {
            val legacyDir = java.io.File(context.filesDir, "certs")
            if (legacyDir.exists()) legacyDir.deleteRecursively()
        } catch (_: Exception) {
        }

        // 1. Live-verify previously exported SAF URIs; prune any that the user has deleted
        try {
            val prefs = context.getSharedPreferences(EXPORTED_PREFS, Context.MODE_PRIVATE)
            val staleKeys = mutableListOf<String>()
            for ((key, rawVal) in prefs.all) {
                val str = rawVal as? String ?: continue
                val sep = str.indexOf('|')
                if (sep <= 0) {
                    staleKeys.add(key)
                    continue
                }
                val name = str.substring(0, sep)
                val uriStr = str.substring(sep + 1)
                val exists = try {
                    val uri = android.net.Uri.parse(uriStr)
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length != 0L
                    } ?: false
                } catch (_: Exception) {
                    false
                }
                if (exists) {
                    seen.putIfAbsent(name.lowercase(), LocalCertFile(name, "已导出文件"))
                } else {
                    staleKeys.add(key)
                }
            }
            if (staleKeys.isNotEmpty()) {
                val ed = prefs.edit()
                staleKeys.forEach { ed.remove(it) }
                ed.apply()
            }
        } catch (_: Exception) {
        }

        // 2. MediaStore.Downloads (API 29+)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                val uri = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val projection = arrayOf(
                    android.provider.MediaStore.Downloads.DISPLAY_NAME,
                    android.provider.MediaStore.Downloads.SIZE
                )
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    val nameIdx = c.getColumnIndex(android.provider.MediaStore.Downloads.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(android.provider.MediaStore.Downloads.SIZE)
                    while (c.moveToNext()) {
                        val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                        val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                        if (!name.isNullOrBlank() && size in 64..262144) {
                            val ext = name.substringAfterLast('.', "").lowercase()
                            if (ext in certExtensions) {
                                seen.putIfAbsent(name.lowercase(), LocalCertFile(name, "下载目录"))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 3. Public Downloads folder fallback
        try {
            @Suppress("DEPRECATION")
            val dlDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            dlDir?.listFiles()?.forEach { f ->
                val ext = f.extension.lowercase()
                if (f.isFile && f.length() in 64..262144 && ext in certExtensions) {
                    seen.putIfAbsent(f.name.lowercase(), LocalCertFile(f.name, "下载目录"))
                }
            }
        } catch (_: Exception) {
        }

        return seen.values.toList()
    }

    fun findLocalCertByName(context: Context, fileName: String): LocalCertFile? {
        val target = fileName.lowercase()
        val base = target.substringBeforeLast('.')
        val ext = target.substringAfterLast('.', "")
        return findLocalCertFiles(context).firstOrNull { f ->
            val n = f.name.lowercase()
            n == target || (n.startsWith(base) && ext.isNotEmpty() && n.endsWith(".$ext"))
        }
    }

    fun buildInstallIntent(certBytes: ByteArray, alias: String): Intent {
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, certBytes)
            putExtra(KeyChain.EXTRA_NAME, alias)
        }
    }
}
