package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

object ProxyProbe {
    data class ProbeResult(
        val ok: Boolean,
        val latencyText: String,
        val summary: String,
        val detail: String
    )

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

    fun test(context: Context, profile: ProxyProfile): ProbeResult {
        val start = System.currentTimeMillis()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val physicalNetwork = findPhysicalNetwork(cm)
        val socket = physicalNetwork?.socketFactory?.createSocket() ?: Socket()
        return try {
            socket.soTimeout = 3500
            socket.connect(InetSocketAddress(profile.host, profile.port), 3500)
            val tcpMs = (System.currentTimeMillis() - start).coerceAtLeast(1)

            when (profile.mode) {
                ProxyMode.TCP -> ProbeResult(
                    ok = true,
                    latencyText = "已连通 ${tcpMs}ms",
                    summary = "TCP 端口可达 (${tcpMs}ms)",
                    detail = "已与 ${profile.host}:${profile.port} 完成 TCP 握手，可进行直连透传。"
                )

                ProxyMode.HTTP -> {
                    val out = socket.getOutputStream()
                    val sb = StringBuilder()
                    sb.append("CONNECT example.com:443 HTTP/1.1\r\n")
                    sb.append("Host: example.com:443\r\n")
                    if (profile.hasAuth) {
                        val token = Base64.encodeToString(
                            "${profile.username}:${profile.password}".toByteArray(StandardCharsets.UTF_8),
                            Base64.NO_WRAP
                        )
                        sb.append("Proxy-Authorization: Basic $token\r\n")
                    }
                    sb.append("\r\n")
                    out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                    out.flush()

                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
                    val statusLine = reader.readLine() ?: ""
                    val totalMs = (System.currentTimeMillis() - start).coerceAtLeast(1)
                    when {
                        statusLine.contains(" 200") -> ProbeResult(
                            ok = true,
                            latencyText = "已连通 ${totalMs}ms",
                            summary = "连接正常 · HTTP 代理可用 (${totalMs}ms)",
                            detail = "代理响应：$statusLine"
                        )
                        statusLine.contains(" 407") -> ProbeResult(
                            ok = false,
                            latencyText = "需鉴权",
                            summary = "代理要求账号密码 (407)",
                            detail = "请在配置中填写正确的代理用户名与密码。"
                        )
                        statusLine.contains(" 403") -> ProbeResult(
                            ok = false,
                            latencyText = "被拒绝",
                            summary = "代理拒绝请求 (403)",
                            detail = "请检查 Charles -> Proxy -> Access Control Settings 是否放行本机 IP。"
                        )
                        else -> ProbeResult(
                            ok = false,
                            latencyText = "异常",
                            summary = "代理返回非预期响应",
                            detail = statusLine.ifBlank { "未收到 HTTP 状态行，请确认目标端口为 HTTP 代理" }
                        )
                    }
                }

                ProxyMode.SOCKS5 -> {
                    val out = socket.getOutputStream()
                    val inp = socket.getInputStream()
                    if (profile.hasAuth) {
                        out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
                    } else {
                        out.write(byteArrayOf(0x05, 0x01, 0x00))
                    }
                    out.flush()
                    val ver = inp.read()
                    val method = inp.read()
                    val totalMs = (System.currentTimeMillis() - start).coerceAtLeast(1)
                    if (ver == 0x05 && (method == 0x00 || method == 0x02)) {
                        ProbeResult(
                            ok = true,
                            latencyText = "已连通 ${totalMs}ms",
                            summary = "SOCKS5 代理可用 (${totalMs}ms)",
                            detail = "SOCKS5 握手成功，认证方式=0x${method.toString(16)}"
                        )
                    } else {
                        ProbeResult(
                            ok = false,
                            latencyText = "握手失败",
                            summary = "目标端口不是标准 SOCKS5 服务",
                            detail = "收到握手响应: ver=$ver, method=$method"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            val hint = when {
                msg.contains("ECONNREFUSED", true) -> "端口被拒绝，请确认 Charles 已启动且监听 ${profile.port} 端口。"
                msg.contains("timeout", true) || msg.contains("timed out", true) ->
                    "连接超时，请检查手机与电脑是否同一局域网、电脑防火墙是否放行 ${profile.port}。"
                else -> msg
            }
            ProbeResult(false, "超时", "端口不通 (${profile.host}:${profile.port})", hint)
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }
}
