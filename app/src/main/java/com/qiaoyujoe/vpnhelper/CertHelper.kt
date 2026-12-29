package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.security.KeyChain
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets

object CertHelper {

    fun downloadViaProxy(context: Context, certUrl: String, profile: ProxyProfile): ByteArray {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val proxy = if (profile.mode == ProxyMode.TCP) {
            Proxy.NO_PROXY
        } else {
            val type = if (profile.mode == ProxyMode.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
            Proxy(type, InetSocketAddress(profile.host, profile.port))
        }
        val url = URL(certUrl)
        val conn = (cm?.activeNetwork?.openConnection(url, proxy) ?: url.openConnection(proxy)) as HttpURLConnection
        conn.connectTimeout = 6000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        if (profile.mode == ProxyMode.HTTP && profile.hasAuth) {
            val token = Base64.encodeToString(
                "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            conn.setRequestProperty("Proxy-Authorization", "Basic $token")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            throw IllegalStateException("HTTP $code，请确认电脑端代理已开启且放行本机")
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

    fun buildInstallIntent(certBytes: ByteArray, alias: String): Intent {
        return KeyChain.createInstallIntent().apply {
            putExtra(KeyChain.EXTRA_CERTIFICATE, certBytes)
            putExtra(KeyChain.EXTRA_NAME, alias)
        }
    }
}
