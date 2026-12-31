package com.vpnhelper.app.transfer

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.vpnhelper.app.Notifications

class LanTransferService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): LanTransferService = this@LanTransferService
    }

    private val binder = LocalBinder()
    private var httpServer: LanHttpServer? = null
    private var discovery: PeerDiscoveryManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if ("STOP" == intent?.action) {
            stopTransferServer()
            return START_NOT_STICKY
        }
        if ("BROADCAST_FILES" == intent?.action) {
            httpServer?.broadcastFilesUpdated()
            LanTransferClient.notifyPeersEvent("FILES_UPDATED")
            return START_STICKY
        }
        if ("BROADCAST_TEXT" == intent?.action) {
            val id = intent.getStringExtra("id") ?: return START_STICKY
            val msg = TransferState.messages.firstOrNull { it.id == id }
            if (msg != null) httpServer?.broadcastMessage(msg)
            return START_STICKY
        }
        if ("SCAN_NOW" == intent?.action) {
            discovery?.triggerManualScan(TransferState.serverPort)
            return START_STICKY
        }

        if (running) {
            refreshNetworkIps()
            return START_STICKY
        }

        startTransferServer()
        return START_STICKY
    }

    private fun startTransferServer() {
        running = true
        activeInstance = this
        acquireLocks()

        val server = LanHttpServer(this)
        val port = server.start(18080)
        httpServer = server
        TransferState.onTransferProgressHook = { prog ->
            httpServer?.broadcastTransferProgress(prog)
        }
        Log.i("LanPerf", "LanTransferService started on port=$port")

        val disc = PeerDiscoveryManager(this)
        disc.start(port)
        discovery = disc

        val ips = NetworkUtils.getLanIpv4Addresses().map { it.ip }
        TransferState.localIps = ips
        TransferState.selectedIp = ips.firstOrNull()
        val (wifiLabel, needsLoc) = NetworkUtils.resolveCurrentWifiLabel(this)
        TransferState.currentWifiLabel = wifiLabel
        TransferState.wifiNeedsLocationPerm = needsLoc
        registerNetworkCallback()
        TransferState.serverPort = port
        TransferState.serverRunning = true
        TransferState.statusText = if (ips.isNotEmpty()) {
            "服务运行中 · ${ips.first()}:$port"
        } else {
            "等待局域网 / 热点连接 (:$port)"
        }

        startForeground(
            22,
            Notifications.ongoing(
                this,
                LanTransferService::class.java,
                "局域网快传运行中",
                TransferState.activeUrl() ?: "监听端口 $port",
                22
            )
        )
        TransferState.notifyChanged()
    }

    private fun stopTransferServer() {
        Log.i("LanPerf", "LanTransferService stopping")
        running = false
        val peersToNotify = TransferState.peers.values.filter { it.connected }.toList()
        LanTransferClient.cancelAllTransfers()
        try { httpServer?.broadcastPeerOffline() } catch (_: Exception) {}
        LanTransferClient.notifyPeersEvent("PEER_OFFLINE")
        LanTransferClient.closeAllPeerWs()
        if (peersToNotify.isNotEmpty()) {
            // Also fire fast HTTP unregister fallback
            Thread {
                peersToNotify.forEach { peer ->
                    try {
                        val url = java.net.URL("http://${peer.ip}:${peer.port}/api/unregister-peer")
                        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 1500
                            readTimeout = 1500
                            setRequestProperty("Content-Type", "application/json")
                        }
                        val body = org.json.JSONObject().apply {
                            put("deviceId", TransferState.deviceId)
                            put("name", TransferState.deviceName)
                        }.toString().toByteArray(Charsets.UTF_8)
                        conn.outputStream.use { it.write(body) }
                        conn.responseCode
                        conn.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }.start()
        }
        try { discovery?.stop() } catch (_: Exception) {}
        discovery = null

        try { httpServer?.release() } catch (_: Exception) {}
        httpServer = null
        TransferState.onTransferProgressHook = null
        if (activeInstance === this) activeInstance = null

        unregisterNetworkCallback()
        releaseLocks()

        TransferState.serverRunning = false
        TransferState.connectedClientsCount = 0
        TransferState.peers.clear()
        TransferState.remoteFilesByPeer.clear()
        TransferState.wifiDirectPeers = emptyList()
        TransferState.wifiDirectGroupOwnerIp = null
        TransferState.wifiDirectIsGroupOwner = false
        TransferState.wifiDirectStatus = "未开启"
        TransferState.activeTransfers.clear()
        try {
            val p2p = applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? android.net.wifi.p2p.WifiP2pManager
            val ch = p2p?.initialize(applicationContext, mainLooper, null)
            if (p2p != null && ch != null) {
                p2p.removeGroup(ch, null)
                p2p.stopPeerDiscovery(ch, null)
            }
        } catch (_: Exception) {
        }
        TransferState.statusText = "未启动"
        TransferState.notifyChanged()

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun refreshNetworkIps(capabilities: NetworkCapabilities? = null) {
        val ips = NetworkUtils.getLanIpv4Addresses().map { it.ip }
        val nextSelected = ips.firstOrNull()
        val (wifiLabel, needsLoc) = NetworkUtils.resolveCurrentWifiLabel(this, capabilities)
        val ipChanged = ips != TransferState.localIps || nextSelected != TransferState.selectedIp
        val wifiChanged = wifiLabel != TransferState.currentWifiLabel || needsLoc != TransferState.wifiNeedsLocationPerm
        if (!ipChanged && !wifiChanged) return

        TransferState.localIps = ips
        TransferState.selectedIp = nextSelected
        TransferState.currentWifiLabel = wifiLabel
        TransferState.wifiNeedsLocationPerm = needsLoc
        if (running) {
            if (ipChanged) {
                discovery?.refreshBleAddress(TransferState.serverPort)
            }
            TransferState.statusText = if (ips.isNotEmpty()) {
                "服务运行中 · ${TransferState.selectedIp ?: ips.first()}:${TransferState.serverPort}"
            } else {
                "未检测到局域网 IP（可开启个人热点）"
            }
        }
        TransferState.notifyChanged()
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                    override fun onAvailable(network: Network) { if (running) refreshNetworkIps() }
                    override fun onLost(network: Network) { if (running) refreshNetworkIps() }
                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        if (running) refreshNetworkIps(networkCapabilities)
                    }
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        if (running) refreshNetworkIps()
                    }
                }
            } else {
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { if (running) refreshNetworkIps() }
                    override fun onLost(network: Network) { if (running) refreshNetworkIps() }
                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        if (running) refreshNetworkIps(networkCapabilities)
                    }
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        if (running) refreshNetworkIps()
                    }
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vpnhelper:LanTransferWake")?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "vpnhelper:LanTransferWifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wifiLock = null
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        if (running) {
            running = false
            try { discovery?.stop() } catch (_: Exception) {}
            try { httpServer?.release() } catch (_: Exception) {}
            unregisterNetworkCallback()
        releaseLocks()
            TransferState.serverRunning = false
            TransferState.notifyChanged()
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var activeInstance: LanTransferService? = null

        fun cancelTransferLocalAndNotify(prog: TransferProgress) {
            val tid = prog.id
            val fname = prog.fileName
            val peerId = prog.targetPeerId
            if (peerId.isNotEmpty()) {
                // Single-endpoint cancel for a specific App peer — never cancels PC or other phones
                LanTransferClient.cancelTransfer(tid, "")
                activeInstance?.httpServer?.cancelTransfer(tid, "", broadcastToWeb = false)
                TransferState.activeTransfers.remove(tid)
                TransferState.notifyChanged()
                LanTransferClient.notifyPeersEvent("TRANSFER_CANCEL", tid, fname, targetPeerId = peerId)
            } else if (tid.startsWith("dl_")) {
                // Single-endpoint cancel for a Web/PC download — never cancels App peers
                activeInstance?.httpServer?.cancelTransfer(tid, "", broadcastToWeb = true)
                TransferState.activeTransfers.remove(tid)
                TransferState.notifyChanged()
            } else {
                // Incoming upload or generic transfer
                LanTransferClient.cancelTransfer(tid, "")
                activeInstance?.httpServer?.cancelTransfer(tid, "", broadcastToWeb = true)
                TransferState.activeTransfers.remove(tid)
                // Ensure connected peers' shared file lists are refreshed so the cancelled file stays available in 接收
                TransferState.peers.values.filter { it.connected }.forEach {
                    TransferState.stalePeerFiles.add(it.id)
                }
                TransferState.notifyChanged()
                LanTransferClient.notifyPeersEvent("TRANSFER_CANCEL", tid, fname)
            }
        }

        fun handleRemoteTransferCancel(transferId: String, fileName: String) {
            // Remote cancel: NEVER re-broadcast to prevent WS ping-pong infinite loops!
            LanTransferClient.cancelTransfer(transferId, "")
            activeInstance?.httpServer?.cancelTransfer(transferId, "", broadcastToWeb = false)
            if (transferId.isNotEmpty()) {
                TransferState.activeTransfers.remove(transferId)
            }
            TransferState.peers.values.filter { it.connected }.forEach {
                TransferState.stalePeerFiles.add(it.id)
            }
            TransferState.notifyChanged()
        }

        fun handleRemoteFilesUpdated(peerId: String) {
            if (peerId.isNotEmpty()) {
                TransferState.stalePeerFiles.add(peerId)
                TransferState.notifyChanged()
            }
        }

        fun onPeerDisconnected(peerId: String, peerName: String = "") {
            LanTransferClient.cancelPeerTransfers(peerId)
            activeInstance?.httpServer?.closeIncomingPeerWs(peerId)
            activeInstance?.httpServer?.onPeerDisconnected(peerName)
        }

        fun start(context: Context) {
            context.applicationContext.startForegroundService(
                Intent(context.applicationContext, LanTransferService::class.java).setAction("START")
            )
        }

        fun stop(context: Context) {
            context.applicationContext.startService(
                Intent(context.applicationContext, LanTransferService::class.java).setAction("STOP")
            )
        }

        fun broadcastFiles(context: Context) {
            if (!TransferState.serverRunning) return
            context.applicationContext.startService(
                Intent(context.applicationContext, LanTransferService::class.java).setAction("BROADCAST_FILES")
            )
        }

        fun broadcastText(context: Context, messageId: String) {
            if (!TransferState.serverRunning) return
            context.applicationContext.startService(
                Intent(context.applicationContext, LanTransferService::class.java)
                    .setAction("BROADCAST_TEXT")
                    .putExtra("id", messageId)
            )
        }

        fun triggerScan(context: Context) {
            if (!TransferState.serverRunning) return
            context.applicationContext.startService(
                Intent(context.applicationContext, LanTransferService::class.java).setAction("SCAN_NOW")
            )
        }
    }
}
