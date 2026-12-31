package com.vpnhelper.app.transfer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class WifiDirectManager(private val context: Context) {

    private val manager: WifiP2pManager? =
        context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var autoScanJob: Job? = null

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        TransferState.wifiDirectStatus = "Wi-Fi 未开启"
                        TransferState.notifyChanged()
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    manager?.requestPeers(ch) { peerList ->
                        val list = peerList.deviceList.toList()
                        Log.i("LanPerf", "WifiDirect peers changed: count=${list.size} names=${list.map { it.deviceName }}")
                        TransferState.wifiDirectPeers = list
                        TransferState.notifyChanged()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    manager?.requestConnectionInfo(ch) { info ->
                        if (info != null && info.groupFormed) {
                            val goIp = info.groupOwnerAddress?.hostAddress
                            TransferState.wifiDirectGroupOwnerIp = goIp
                            TransferState.wifiDirectIsGroupOwner = info.isGroupOwner
                            TransferState.wifiDirectStatus = if (info.isGroupOwner) {
                                "已连接"
                            } else {
                                "已连接 $goIp"
                            }
                            if (!TransferState.serverRunning) {
                                LanTransferService.start(context)
                            }
                            if (!info.isGroupOwner && !goIp.isNullOrBlank()) {
                                val id = "p2p_$goIp"
                                TransferState.peers[id] = PeerDevice(
                                    id = id,
                                    name = "附近设备",
                                    ip = goIp,
                                    port = 18080,
                                    os = "Android",
                                    lastSeenMs = System.currentTimeMillis(),
                                    source = PeerSource.WIFI_DIRECT
                                )
                                scope.launch {
                                    delay(800)
                                    val probed = LanTransferClient.probePeer(goIp, 18080)
                                    if (probed != null) {
                                        TransferState.peers.remove(id)
                                        TransferState.peers[probed.id] = probed.copy(source = PeerSource.WIFI_DIRECT)
                                        TransferState.notifyChanged()
                                    }
                                    val p2pIp = NetworkUtils.getLanIpv4Addresses()
                                        .firstOrNull { it.iface.startsWith("p2p") }?.ip
                                        ?: TransferState.selectedIp
                                        ?: ""
                                    LanTransferClient.registerSelfToPeer(goIp, 18080, p2pIp)
                                }
                            }
                            TransferState.localIps = NetworkUtils.getLanIpv4Addresses().map { it.ip }
                        } else {
                            TransferState.wifiDirectGroupOwnerIp = null
                            TransferState.wifiDirectIsGroupOwner = false
                            TransferState.wifiDirectStatus = "未连接"
                        }
                        TransferState.notifyChanged()
                    }
                }
            }
        }
    }

    fun register() {
        if (registered || manager == null) return
        channel = manager.initialize(context.applicationContext, context.mainLooper, null)
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.applicationContext.registerReceiver(receiver, filter)
        }
        registered = true
    }

    fun unregister() {
        if (!registered) return
        try {
            context.applicationContext.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        registered = false
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers(onResult: (Boolean, String) -> Unit) {
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            onResult(false, "设备不支持附近直连")
            return
        }
        Log.i("LanPerf", "WifiDirect discoverPeers() called")
        TransferState.wifiDirectStatus = "扫描中"
        TransferState.notifyChanged()
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i("LanPerf", "WifiDirect discoverPeers() onSuccess")
                onResult(true, "已发起扫描")
            }

            override fun onFailure(reason: Int) {
                Log.e("LanPerf", "WifiDirect discoverPeers() onFailure reason=$reason")
                TransferState.wifiDirectStatus = "扫描失败 (code=$reason)"
                TransferState.notifyChanged()
                onResult(false, "扫描失败 (code=$reason)")
            }
        })
    }

    fun startAutoDiscoverLoop() {
        autoScanJob?.cancel()
        autoScanJob = scope.launch {
            var waits = 0
            while (isActive && !TransferState.serverRunning && waits++ < 30) {
                delay(100L)
            }
            if (isActive && TransferState.serverRunning &&
                TransferState.wifiDirectGroupOwnerIp == null && !TransferState.wifiDirectIsGroupOwner
            ) {
                discoverPeers { _, _ -> }
            }
        }
    }

    fun stopAutoDiscoverLoop() {
        autoScanJob?.cancel()
        autoScanJob = null
    }

    @SuppressLint("MissingPermission")
    fun connect(device: WifiP2pDevice, onResult: (Boolean, String) -> Unit) {
        val mgr = manager ?: return
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
        }
        TransferState.wifiDirectStatus = "正在直连 ${device.deviceName}..."
        TransferState.notifyChanged()
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onResult(true, "已发起直连请求")
            }

            override fun onFailure(reason: Int) {
                TransferState.wifiDirectStatus = "直连失败 (code=$reason)"
                TransferState.notifyChanged()
                onResult(false, "直连失败 (code=$reason)")
            }
        })
    }

    fun disconnect() {
        stopAutoDiscoverLoop()
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.removeGroup(ch, null)
        TransferState.wifiDirectGroupOwnerIp = null
        TransferState.wifiDirectIsGroupOwner = false
        TransferState.wifiDirectStatus = "已断开"
        TransferState.notifyChanged()
    }
}
