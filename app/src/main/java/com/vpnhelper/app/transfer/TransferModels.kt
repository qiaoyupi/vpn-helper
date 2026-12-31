package com.vpnhelper.app.transfer

import android.net.wifi.p2p.WifiP2pDevice
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

data class SharedFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val uriString: String,
    val localPath: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
    val fromDevice: String = "本机",
    val isReceived: Boolean = false,
    val downloadCount: Int = 0
)

data class TextMessageItem(
    val id: String,
    val sender: String,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val isSelf: Boolean = false,
    val fromPeerApp: Boolean = false
)

enum class PeerSource(val label: String) {
    UDP("局域网"),
    BLE("蓝牙发现"),
    WIFI_DIRECT("直连"),
    MANUAL("手动")
}

data class PeerDevice(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    val os: String = "Android",
    val lastSeenMs: Long = System.currentTimeMillis(),
    val source: PeerSource = PeerSource.UDP,
    val pinRequired: Boolean = false,
    val pin: String = "",
    val connected: Boolean = false
)

data class IncomingConnectRequest(
    val peerId: String,
    val peerName: String,
    val peerIp: String,
    val peerPort: Int,
    val deferred: CompletableDeferred<Boolean>
)

data class TransferProgress(
    val id: String,
    val fileName: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val isUpload: Boolean,
    val finished: Boolean = false,
    val error: String? = null,
    val broadcastWs: Boolean = false,
    val targetPeerId: String = "",
    val targetLabel: String = "",
    val rttMs: Int = -1,
    val activeLanes: Int = 0,
    val chunkSizeMb: Int = 0,
    val splitCount: Int = 0
)

object TransferState {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Runnable>()
    private val notifyPending = AtomicBoolean(false)
    private val notifyRunnable = Runnable {
        notifyPending.set(false)
        listeners.forEach { it.run() }
    }

    val deviceId: String = java.util.UUID.randomUUID().toString().take(8)
    @Volatile var deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    @Volatile var serverRunning: Boolean = false
    @Volatile var serverPort: Int = 18080
    @Volatile var localIps: List<String> = emptyList()
    @Volatile var selectedIp: String? = null
    @Volatile var currentWifiLabel: String = ""
    @Volatile var wifiNeedsLocationPerm: Boolean = false
    @Volatile var pinEnabled: Boolean = false
    @Volatile var pinCode: String = ""
    @Volatile var statusText: String = "未启动"
    @Volatile var connectedClientsCount: Int = 0
    @Volatile var scanningPeers: Boolean = false
    @Volatile var activeTransferSubTab: Int = 0
    @Volatile var unreadReceivedCount: Int = 0
    @Volatile var unreadTextCount: Int = 0

    @Volatile var wifiDirectStatus: String = "未开启"
    @Volatile var wifiDirectGroupOwnerIp: String? = null
    @Volatile var wifiDirectIsGroupOwner: Boolean = false
    @Volatile var wifiDirectPeers: List<WifiP2pDevice> = emptyList()
    @Volatile var pendingConnectRequest: IncomingConnectRequest? = null

    val sharedFiles = CopyOnWriteArrayList<SharedFileItem>()
    val messages = CopyOnWriteArrayList<TextMessageItem>()
    val peers = ConcurrentHashMap<String, PeerDevice>()
    val activeTransfers = ConcurrentHashMap<String, TransferProgress>()
    val remoteFilesByPeer = ConcurrentHashMap<String, List<SharedFileItem>>()
    val stalePeerFiles = CopyOnWriteArraySet<String>()
    @Volatile var onTransferProgressHook: ((TransferProgress) -> Unit)? = null

    fun listen(listener: Runnable) {
        listeners.add(listener)
    }

    fun unlisten(listener: Runnable) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        // Coalesce bursty updates into at most one UI pass per 16ms frame to prevent main-thread storms
        if (notifyPending.compareAndSet(false, true)) {
            main.postDelayed(notifyRunnable, 16L)
        }
    }

    fun activeUrl(): String? {
        if (!serverRunning) return null
        val ip = selectedIp ?: localIps.firstOrNull() ?: return null
        return "http://$ip:$serverPort"
    }

    fun generateRandomPin(): String {
        val code = (1000..9999).random().toString()
        pinCode = code
        return code
    }

    fun addSharedFile(item: SharedFileItem) {
        val existed = sharedFiles.any { it.id == item.id }
        sharedFiles.removeAll { it.id == item.id }
        sharedFiles.add(0, item)
        if (!existed && item.isReceived && activeTransferSubTab != 0) {
            unreadReceivedCount++
        }
        notifyChanged()
    }

    fun removeSharedFile(id: String) {
        sharedFiles.removeAll { it.id == id }
        notifyChanged()
    }

    fun markFileDownloaded(id: String) {
        val idx = sharedFiles.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val cur = sharedFiles[idx]
            sharedFiles[idx] = cur.copy(downloadCount = cur.downloadCount + 1)
            notifyChanged()
        }
    }

    fun addMessage(msg: TextMessageItem) {
        if (messages.any { it.id == msg.id }) return
        messages.add(0, msg)
        if (!msg.isSelf && activeTransferSubTab != 2) {
            unreadTextCount++
        }
        if (messages.size > 100) {
            while (messages.size > 100) messages.removeAt(messages.size - 1)
        }
        notifyChanged()
    }

    fun updateTransfer(progress: TransferProgress) {
        activeTransfers[progress.id] = progress
        if (progress.broadcastWs) {
            onTransferProgressHook?.invoke(progress)
        }
        if (progress.finished) {
            val delayMs = if (progress.error != null) 6000L else 500L
            main.postDelayed({
                if (activeTransfers[progress.id] === progress) {
                    activeTransfers.remove(progress.id)
                    notifyChanged()
                }
            }, delayMs)
        }
        notifyChanged()
    }

    fun pruneStalePeers(maxAgeMs: Long = 10_000L) {
        val now = System.currentTimeMillis()
        var removed = false
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.source != PeerSource.MANUAL &&
                entry.value.source != PeerSource.WIFI_DIRECT &&
                now - entry.value.lastSeenMs > maxAgeMs
            ) {
                it.remove()
                removed = true
            }
        }
        if (removed) notifyChanged()
    }
}
