package com.qiaoyujoe.vpnhelper

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import hev.htproxy.TProxyService
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors

class ProxyVpnService : VpnService() {

    private val engine = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var monitor: UnderlyingNetworkMonitor? = null
    private var proxy: LocalSocksProxy? = null
    private var tunnel: ParcelFileDescriptor? = null
    private var configuredNetwork: UnderlyingNetworkMonitor.Profile? = null
    private var localPassword: String? = null
    @Volatile private var active = false
    @Volatile private var stopping = false
    @Volatile private var generation = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || "STOP" == intent.action) {
            stopVpn()
            return START_NOT_STICKY
        }
        if ("RESTART" == intent.action && active) {
            engine.execute {
                val prof = monitor?.current()
                if (prof != null) {
                    closeForwarding(keepTunnel = true)
                    try { configure(prof) } catch (e: Exception) {
                        AppState.recordDiag("VPN 重连", e.message ?: "重建失败", "ERR", DiagState.FAIL)
                    }
                }
            }
            return START_STICKY
        }
        if (active) return START_STICKY

        active = true
        stopping = false
        val profile = AppState.settings.activeProfile()
        startForeground(
            11,
            Notifications.ongoing(
                this,
                ProxyVpnService::class.java,
                "VPN 转发中 → ${profile.name}",
                "${profile.mode.shortLabel} · ${profile.host}:${profile.port}",
                11
            )
        )
        AppState.vpnRunning = true
        AppState.vpnStartMs = System.currentTimeMillis()
        AppState.statusText = "正在接管 → ${profile.host}:${profile.port}"
        AppState.notifyChanged()
        VpnQuickTileService.requestSync(this)

        engine.execute { startInternal() }
        return START_STICKY
    }

    private fun startInternal() {
        try {
            val rnd = ByteArray(18)
            SecureRandom().nextBytes(rnd)
            localPassword = Base64.getUrlEncoder().withoutPadding().encodeToString(rnd)

            monitor = UnderlyingNetworkMonitor(this) { next ->
                engine.execute { onNetworkChanged(next) }
            }
            val initial = monitor?.current()
                ?: throw IllegalStateException("当前无可用网络连接")
            configure(initial)
        } catch (e: Exception) {
            AppState.recordDiag("VPN 启动", e.message ?: "启动失败", "ERR", DiagState.FAIL)
            stopVpn()
        }
    }

    private fun onNetworkChanged(next: UnderlyingNetworkMonitor.Profile?) {
        if (!active || localPassword == null || next == configuredNetwork) return
        if (next == null) {
            configuredNetwork = null
            AppState.statusText = "等待底层网络恢复"
            AppState.notifyChanged()
            return
        }
        closeForwarding(keepTunnel = true)
        try {
            configure(next)
        } catch (e: Exception) {
            AppState.recordDiag("网络切换", e.message ?: "重建转发失败", "ERR", DiagState.FAIL)
        }
    }

    private fun configure(profile: UnderlyingNetworkMonitor.Profile) {
        if (!active) return
        configuredNetwork = profile
        val curGen = ++generation
        val pass = localPassword ?: return

        proxy = LocalSocksProxy(this, { monitor?.currentNetwork() }, pass)

        val settings = AppState.settings
        val target = settings.activeProfile()
        val builder = Builder()
            .setSession("VPN 助手 · ${target.host}:${target.port}")
            .setMtu(profile.mtu)
            .setMetered(profile.metered)
            .addAddress("10.231.0.1", 32)
            .allowFamily(OsConstants.AF_INET)
            .addRoute("0.0.0.0", 0)
            .setConfigureIntent(
                PendingIntent.getActivity(
                    this, 1, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )

        if (profile.ipv6) {
            builder.addAddress("fd71:fa42::1", 128).addRoute("::", 0)
        }
        profile.dns.forEach { builder.addDnsServer(it) }
        builder.setUnderlyingNetworks(arrayOf(profile.network))

        val selected = settings.selectedPackages
        if (settings.scope == ProxyScope.SELECTED && selected.isNotEmpty()) {
            selected.filter { it != packageName }.forEach { pkg ->
                try { builder.addAllowedApplication(pkg) } catch (_: Exception) {}
            }
        } else {
            try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
        }

        val yml = buildString {
            append("tunnel:\n")
            append("  mtu: ").append(profile.mtu).append('\n')
            append("  ipv4: 10.231.0.1\n")
            append("  ipv6: 'fd71:fa42::1'\n")
            append("socks5:\n")
            append("  address: 127.0.0.1\n")
            append("  port: ").append(proxy!!.port).append('\n')
            append("  username: vpnhelper\n")
            append("  password: '").append(pass).append("'\n")
            append("  udp: udp\n")
            append("misc:\n")
            append("  log-level: error\n")
            append("  log-file: null\n")
            append("  max-session-count: 0\n")
            append("  connect-timeout: 10000\n")
            append("  tcp-read-write-timeout: 0\n")
            append("  udp-read-write-timeout: 0\n")
        }
        val ymlFile = File(filesDir, "tunnel.yml")
        ymlFile.writeText(yml, StandardCharsets.UTF_8)

        val newTun = builder.establish() ?: throw IllegalStateException("VPN 授权已撤销")
        val oldTun = tunnel
        tunnel = newTun
        try { oldTun?.close() } catch (_: Exception) {}

        if (!TProxyService.TProxyStartService(ymlFile.absolutePath, newTun.fd)) {
            throw IllegalStateException("tun2socks 核心启动失败")
        }
        if (!target.healthy) {
            settings.upsertProfile(target.copy(healthy = true, latencyText = "已连接"))
        }
        AppState.statusText = "TUN 转发中 → ${target.host}:${target.port}"
        AppState.notifyChanged()
        main.postDelayed({ engine.execute { pollTraffic(curGen) } }, 1500)
    }

    private fun pollTraffic(expectedGen: Int) {
        if (!active || expectedGen != generation) return
        try {
            val stats = TProxyService.TProxyGetStats()
            if (stats != null && stats.size == 4) {
                AppState.txBytes = stats[1]
                AppState.rxBytes = stats[3]
                AppState.notifyChanged()
            }
        } catch (_: Exception) {}
        main.postDelayed({ engine.execute { pollTraffic(expectedGen) } }, 2000)
    }

    private fun closeForwarding(keepTunnel: Boolean) {
        ++generation
        try { TProxyService.TProxyStopService() } catch (_: Exception) {}
        try { proxy?.close() } catch (_: Exception) {}
        proxy = null
        if (!keepTunnel) {
            try { tunnel?.close() } catch (_: Exception) {}
            tunnel = null
        }
    }

    override fun onRevoke() {
        AppState.recordDiag("VPN 会话", "已被系统或其他 VPN 接管撤销", "ERR", DiagState.FAIL)
        stopVpn()
    }

    private fun stopVpn() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stopVpn() }
            return
        }
        if (stopping) return
        stopping = true
        active = false
        main.removeCallbacksAndMessages(null)
        engine.execute {
            try { monitor?.close() } catch (_: Exception) {}
            monitor = null
            closeForwarding(keepTunnel = false)
            configuredNetwork = null
            localPassword = null
            try { File(filesDir, "tunnel.yml").delete() } catch (_: Exception) {}
            main.post {
                AppState.vpnRunning = false
                AppState.vpnStartMs = 0L
                AppState.statusText = "待机"
                AppState.notifyChanged()
                VpnQuickTileService.requestSync(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        active = false
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            context.applicationContext.startForegroundService(
                Intent(context.applicationContext, ProxyVpnService::class.java).setAction("START")
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context.applicationContext, ProxyVpnService::class.java).setAction("STOP")
            )
        }

        fun restartIfRunning(context: Context) {
            if (!AppState.vpnRunning) return
            context.applicationContext.startService(
                Intent(context.applicationContext, ProxyVpnService::class.java).setAction("RESTART")
            )
        }
    }
}
