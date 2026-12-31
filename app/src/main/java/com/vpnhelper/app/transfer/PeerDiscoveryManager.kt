package com.vpnhelper.app.transfer

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PeerDiscoveryManager(private val context: Context) {

    companion object {
        private const val UDP_PORT = 18081
    }

    private var scheduler: ScheduledExecutorService? = null
    private var udpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val bleDiscovery = BleAddressDiscovery(context)
    private val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.e("LanPerf", "scanScope error", e) })
    private var subnetScanJob: Job? = null
    private val heartbeatFailCount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var running = false

    fun start(httpPort: Int) {
        if (running) return
        running = true

        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("vpnhelper_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        val exec = Executors.newScheduledThreadPool(3)
        scheduler = exec

        // 1. UDP Broadcast Listener
        exec.execute { listenUdpLoop() }

        // 2. UDP Periodic Beacon + Active Peer Liveness Check
        exec.scheduleAtFixedRate({
            if (!running) return@scheduleAtFixedRate
            sendUdpBeacon(httpPort)
            checkPeersLiveness()
        }, 0, 2500, TimeUnit.MILLISECONDS)

        // 3. Active Concurrent Subnet IP Scanner: run ONLY ONE cycle on start; subsequent scans require tapping 刷新
        startInitialSubnetScan(httpPort)

        // 4. BLE Address-Only Discovery (exchanges IP:Port over BLE; all data still runs over high-speed LAN)
        bleDiscovery.start(httpPort)
    }

    fun stop() {
        running = false
        bleDiscovery.stop()
        subnetScanJob?.cancel()
        subnetScanJob = null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null

        try { multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null

        scheduler?.shutdownNow()
        scheduler = null
    }

    fun refreshBleAddress(httpPort: Int) {
        if (!running) return
        bleDiscovery.refreshAddress(httpPort)
    }

    fun triggerManualScan(httpPort: Int) {
        if (!running) return
        bleDiscovery.triggerScan(httpPort)
        if (TransferState.scanningPeers) return
        scanScope.launch {
            scanSubnetIps(httpPort)
        }
    }

    private fun startInitialSubnetScan(httpPort: Int) {
        subnetScanJob?.cancel()
        subnetScanJob = scanScope.launch {
            scanSubnetIps(httpPort)
        }
    }

    private suspend fun scanSubnetIps(port: Int) {
        if (TransferState.scanningPeers) return
        val nics = NetworkUtils.getLanIpv4Addresses()
        val primaryNic = nics.firstOrNull() ?: return
        val selfIp = primaryNic.ip
        val parts = selfIp.split(".")
        if (parts.size != 4) return
        val a = parts[0].toIntOrNull() ?: return
        val b = parts[1].toIntOrNull() ?: return
        val c = parts[2].toIntOrNull() ?: return
        val prefix = primaryNic.prefixLength

        TransferState.scanningPeers = true
        TransferState.notifyChanged()
        try {
            // Build ordered /24 blocks based on real CIDR mask + corporate VLAN concentric expansion:
            // 1) Always scan own /24 first (~0.7s)
            // 2) If CIDR is wider (/23, /22, /21), cover all /24 blocks in the real subnet
            // 3) For enterprise 172.16-31.x.x or 10.x.x.x on /24, expand outward c±1..c±4 (up to 9 /24 blocks)
            val orderedC = LinkedHashSet<Int>()
            orderedC.add(c)
            if (prefix in 20..23) {
                val blockCount = 1 shl (24 - prefix)
                val baseC = c and (blockCount - 1).inv()
                for (delta in 1 until blockCount) {
                    if (c + delta < baseC + blockCount) orderedC.add(c + delta)
                    if (c - delta >= baseC) orderedC.add(c - delta)
                }
            }
            val isEnterpriseNet = (a == 10) || (a == 172 && b in 16..31)
            val maxRing = if (isEnterpriseNet) 4 else 1
            for (delta in 1..maxRing) {
                if (c + delta <= 254) orderedC.add(c + delta)
                if (c - delta >= 0) orderedC.add(c - delta)
            }

            val selfSet = (nics.map { it.ip } + TransferState.localIps + listOf("127.0.0.1")).toSet()
            val startMs = System.currentTimeMillis()
            var foundCount = 0

            for (sub in orderedC) {
                if (!running) return
                val targets = (1..254).map { "$a.$b.$sub.$it" }.filter { it !in selfSet }
                val nextIdx = AtomicInteger(0)
                coroutineScope {
                    val workers = (0 until 96).map {
                        async(Dispatchers.IO) {
                            while (running) {
                                val idx = nextIdx.getAndIncrement()
                                if (idx >= targets.size) break
                                val ip = targets[idx]
                                val open = try {
                                    Socket().use { sock ->
                                        sock.connect(InetSocketAddress(ip, port), 180)
                                        true
                                    }
                                } catch (_: Exception) {
                                    false
                                }
                                if (open) {
                                    val peer = LanTransferClient.probePeer(ip, port)
                                    val latestSelfIps = (TransferState.localIps + selfSet).toSet()
                                    if (peer != null && peer.id != TransferState.deviceId && peer.ip !in latestSelfIps) {
                                        val existing = TransferState.peers[peer.id]
                                        TransferState.peers[peer.id] = peer.copy(
                                            source = PeerSource.UDP,
                                            connected = existing?.connected == true,
                                            pin = existing?.pin ?: ""
                                        )
                                        TransferState.notifyChanged()
                                        foundCount++
                                        Log.i("LanPerf", "Subnet scan found peer=${peer.name} at $ip:$port")
                                    }
                                }
                            }
                        }
                    }
                    workers.awaitAll()
                }
                if (foundCount > 0 && sub != c) break
            }
            Log.i("LanPerf", "Subnet scan (/$prefix, ${orderedC.size} blocks) finished in ${System.currentTimeMillis() - startMs}ms, found=$foundCount")
        } finally {
            TransferState.scanningPeers = false
            TransferState.notifyChanged()
        }
    }

    private fun checkPeersLiveness() {
        val now = System.currentTimeMillis()
        val hasActiveTransfers = TransferState.activeTransfers.values.any { !it.finished }
        var changed = false
        for (peer in TransferState.peers.values.toList()) {
            // Connected peers with an active control WebSocket use WS 5s ping/pong + instant TCP FIN detection
            if (peer.connected && LanTransferClient.hasActivePeerWs(peer.id)) {
                heartbeatFailCount.remove(peer.id)
                continue
            }
            val interval = if (peer.connected) 3_000L else 6_000L
            if (now - peer.lastSeenMs < interval) continue
            var refused = false
            val alive = try {
                val conn = java.net.URL("http://${peer.ip}:${peer.port}/api/info")
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                code == 200
            } catch (e: java.net.ConnectException) {
                // Explicit TCP ECONNREFUSED means peer's server is closed — definitive offline!
                refused = true
                false
            } catch (_: Exception) {
                false
            }
            if (alive) {
                heartbeatFailCount.remove(peer.id)
                TransferState.peers[peer.id] = peer.copy(lastSeenMs = System.currentTimeMillis())
            } else if (refused) {
                heartbeatFailCount.remove(peer.id)
                TransferState.peers.remove(peer.id)
                LanTransferService.onPeerDisconnected(peer.id, peer.name)
                changed = true
                Log.i("LanPerf", "Peer ${peer.name} offline immediately (connection refused)")
            } else {
                // Timeout / transient error: tolerate longer when Wi-Fi is saturated by active transfer
                val threshold = if (hasActiveTransfers) 4 else 2
                val fails = (heartbeatFailCount[peer.id] ?: 0) + 1
                heartbeatFailCount[peer.id] = fails
                if (fails >= threshold) {
                    heartbeatFailCount.remove(peer.id)
                    TransferState.peers.remove(peer.id)
                    LanTransferService.onPeerDisconnected(peer.id, peer.name)
                    changed = true
                    Log.i("LanPerf", "Peer ${peer.name} offline after $fails failed heartbeats")
                }
            }
        }
        if (changed) TransferState.notifyChanged()
    }

    private fun sendUdpBeacon(httpPort: Int) {
        try {
            val payload = JSONObject().apply {
                put("app", "vpnhelper")
                put("id", TransferState.deviceId)
                put("name", TransferState.deviceName)
                put("port", httpPort)
                put("os", "Android")
            }.toString().toByteArray(StandardCharsets.UTF_8)

            DatagramSocket().use { sock ->
                sock.broadcast = true
                // Global broadcast
                try {
                    val pkt = DatagramPacket(payload, payload.size, InetAddress.getByName("255.255.255.255"), UDP_PORT)
                    sock.send(pkt)
                } catch (_: Exception) {
                }
                // Subnet broadcasts for each active LAN IP
                for (nic in NetworkUtils.getLanIpv4Addresses()) {
                    try {
                        val parts = nic.ip.split(".")
                        if (parts.size == 4) {
                            val bcast = "${parts[0]}.${parts[1]}.${parts[2]}.255"
                            val pkt = DatagramPacket(payload, payload.size, InetAddress.getByName(bcast), UDP_PORT)
                            sock.send(pkt)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun listenUdpLoop() {
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(UDP_PORT))
            }
            udpSocket = sock
            val buf = ByteArray(2048)
            while (running && !sock.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val senderIp = packet.address?.hostAddress ?: continue
                if (senderIp in TransferState.localIps) continue
                val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                val obj = try { JSONObject(text) } catch (_: Exception) { continue }
                if (obj.optString("app") != "vpnhelper") continue
                val id = obj.optString("id", "")
                if (id.isEmpty() || id == TransferState.deviceId) continue
                val name = obj.optString("name", senderIp)
                val port = obj.optInt("port", 18080)
                val os = obj.optString("os", "Android")
                val existed = TransferState.peers[id]
                val peer = PeerDevice(
                    id = id,
                    name = name,
                    ip = senderIp,
                    port = port,
                    os = os,
                    lastSeenMs = System.currentTimeMillis(),
                    source = PeerSource.UDP,
                    connected = existed?.connected == true,
                    pin = existed?.pin ?: ""
                )
                TransferState.peers[id] = peer
                if (existed == null || existed.ip != peer.ip || existed.port != peer.port) {
                    TransferState.notifyChanged()
                }
            }
        } catch (_: Exception) {
        }
    }
}
