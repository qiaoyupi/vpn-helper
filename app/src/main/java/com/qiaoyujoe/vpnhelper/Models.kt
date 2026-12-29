package com.qiaoyujoe.vpnhelper

enum class ProxyMode(val label: String, val shortLabel: String) {
    HTTP("HTTP 代理", "HTTP"),
    SOCKS5("SOCKS5", "SOCKS5"),
    TCP("TCP 透传", "TCP");

    companion object {
        fun fromName(name: String?): ProxyMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: HTTP
    }
}

enum class ProxyScope {
    GLOBAL,
    SELECTED
}

enum class DiagState {
    OK,
    BYPASS,
    FAIL
}

data class ProxyProfile(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val mode: ProxyMode = ProxyMode.HTTP,
    val username: String = "",
    val password: String = "",
    val latencyText: String = "未检测",
    val healthy: Boolean = true
) {
    val hasAuth: Boolean get() = username.isNotBlank() || password.isNotBlank()
}

data class DiagEntry(
    val id: Long,
    val time: String,
    val host: String,
    val detail: String,
    val tag: String,
    val state: DiagState
)

data class CertPreset(
    val id: String,
    val name: String,
    val url: String,
    val fileName: String,
    val note: String
)

object CertPresets {
    val ALL = listOf(
        CertPreset("charles", "Charles", "http://chls.pro/ssl", "charles-ca.pem", "通用 SSL 抓包"),
        CertPreset("fiddler", "Fiddler", "http://ipv4.fiddler:8888/FiddlerRoot.cer", "FiddlerRoot.cer", "Classic / Everywhere"),
        CertPreset("mitmproxy", "mitmproxy", "http://mitm.it/cert/cer", "mitmproxy-ca.cer", "命令行 / Web 抓包"),
        CertPreset("whistle", "Whistle", "http://rootca.pro/", "whistle-ca.crt", "Node 前端抓包"),
        CertPreset("proxyman", "Proxyman", "http://proxy.man/ssl", "proxyman-ca.pem", "macOS 抓包工具"),
        CertPreset("reqable", "Reqable", "http://reqable.com/ssl", "reqable-ca.crt", "跨平台抓包调试")
    )
}
