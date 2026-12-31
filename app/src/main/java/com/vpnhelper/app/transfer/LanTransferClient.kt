package com.vpnhelper.app.transfer

import android.content.Context
import android.net.Uri
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.utils.io.readAvailable
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

object LanTransferClient {

    private const val CHUNK_SIZE = 4 * 1024 * 1024 // 4 MB (4 concurrent = 16 MB peak, OOM-safe)
    private val peerJobs = ConcurrentHashMap<String, CopyOnWriteArrayList<Job>>()
    private val peerTransferIds = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val transferJobs = ConcurrentHashMap<String, Job>()
    private val transferNames = ConcurrentHashMap<String, String>()
    private val transferConns = ConcurrentHashMap<String, CopyOnWriteArrayList<java.net.HttpURLConnection>>()
    private val userCancelledIds = ConcurrentHashMap.newKeySet<String>()

    private fun trackJob(peerId: String, job: Job?) {
        if (job == null) return
        peerJobs.computeIfAbsent(peerId) { CopyOnWriteArrayList() }.add(job)
    }

    private fun untrackJob(peerId: String, job: Job?) {
        if (job == null) return
        peerJobs[peerId]?.remove(job)
    }

    private fun trackTransfer(peerId: String, transferId: String, fileName: String, job: Job?) {
        if (job != null) transferJobs[transferId] = job
        if (fileName.isNotEmpty()) transferNames[transferId] = fileName
        peerTransferIds.computeIfAbsent(peerId) { CopyOnWriteArrayList() }.add(transferId)
    }

    private fun untrackTransfer(peerId: String, transferId: String) {
        transferJobs.remove(transferId)
        transferNames.remove(transferId)
        transferConns.remove(transferId)
        peerTransferIds[peerId]?.remove(transferId)
    }

    private fun trackConn(transferId: String, conn: java.net.HttpURLConnection) {
        transferConns.computeIfAbsent(transferId) { CopyOnWriteArrayList() }.add(conn)
    }

    private fun untrackConn(transferId: String, conn: java.net.HttpURLConnection) {
        transferConns[transferId]?.remove(conn)
    }

    fun cancelTransfer(transferId: String, fileName: String = "") {
        val matchedIds = mutableSetOf<String>()
        if (transferId.isNotEmpty() && (transferJobs.containsKey(transferId) || transferConns.containsKey(transferId))) {
            matchedIds.add(transferId)
        } else if (fileName.isNotEmpty()) {
            transferNames.entries.forEach { (id, name) ->
                if (name == fileName) matchedIds.add(id)
            }
        }
        if (matchedIds.isEmpty() && transferId.isNotEmpty()) {
            matchedIds.add(transferId)
        }
        val connsToClose = mutableListOf<java.net.HttpURLConnection>()
        matchedIds.forEach { id ->
            userCancelledIds.add(id)
            transferJobs.remove(id)?.let {
                try { it.cancel(CancellationException("已取消传输")) } catch (_: Exception) {}
            }
            transferConns.remove(id)?.let { connsToClose.addAll(it) }
            TransferState.activeTransfers.remove(id)
        }
        // Always disconnect sockets off the Main UI Thread to prevent UI deadlock/ANR
        if (connsToClose.isNotEmpty()) {
            peerWsScope.launch {
                connsToClose.forEach { c -> try { c.disconnect() } catch (_: Exception) {} }
            }
        }
        TransferState.notifyChanged()
    }

    private val peerWsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val peerWsJobs = ConcurrentHashMap<String, Job>()
    private val peerWsSessions = ConcurrentHashMap<String, DefaultClientWebSocketSession>()
    private val wsClient by lazy {
        HttpClient(CIO) {
            install(WebSockets) {
                pingInterval = 5_000L
            }
        }
    }

    fun ensurePeerWs(peer: PeerDevice, forceReconnect: Boolean = false) {
        if (peer.id.isEmpty() || peer.id == TransferState.deviceId) return
        val existing = peerWsJobs[peer.id]
        if (!forceReconnect && existing != null && existing.isActive) return
        if (forceReconnect && existing != null) {
            closePeerWs(peer.id)
        }
        lateinit var myJob: Job
        myJob = peerWsScope.launch {
            var intentionalClose = false
            var everConnected = false
            var mySession: DefaultClientWebSocketSession? = null
            try {
                val encId = URLEncoder.encode(TransferState.deviceId, "UTF-8")
                val encName = URLEncoder.encode(TransferState.deviceName, "UTF-8")
                var attempt = 0
                while (true) {
                    try {
                        wsClient.webSocket("ws://${peer.ip}:${peer.port}/ws?peerId=$encId&peerName=$encName") {
                            everConnected = true
                            mySession = this
                            peerWsSessions[peer.id] = this
                            Log.i("LanPerf", "Control WS connected to peer=${peer.name} (${peer.ip}:${peer.port})")
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    val obj = try { JSONObject(frame.readText()) } catch (_: Exception) { continue }
                                    when (obj.optString("type")) {
                                        "init", "files_updated" -> {
                                            if (TransferState.peers[peer.id]?.connected != true) continue
                                            val arr = obj.optJSONArray("files")
                                            if (arr != null) {
                                                val prevIds = (TransferState.remoteFilesByPeer[peer.id] ?: emptyList())
                                                    .filter { !it.isReceived }.map { it.id }.toSet()
                                                val list = parseSharedFilesJson(arr, peer.name)
                                                if (obj.optString("type") == "files_updated" && TransferState.activeTransferSubTab != 0) {
                                                    val added = list.count { !it.isReceived && it.id !in prevIds }
                                                    if (added > 0) TransferState.unreadReceivedCount += added
                                                }
                                                TransferState.remoteFilesByPeer[peer.id] = list
                                                TransferState.notifyChanged()
                                            }
                                            if (obj.optString("type") == "init") {
                                                val msgArr = obj.optJSONArray("messages")
                                                if (msgArr != null && msgArr.length() > 0) {
                                                    for (i in msgArr.length() - 1 downTo 0) {
                                                        val m = msgArr.optJSONObject(i) ?: continue
                                                        if (!m.optBoolean("isSelf", false)) continue
                                                        val msgText = m.optString("text", "").trim()
                                                        if (msgText.isEmpty()) continue
                                                        TransferState.addMessage(
                                                            TextMessageItem(
                                                                id = m.optString("id", UUID.randomUUID().toString()),
                                                                sender = m.optString("sender", peer.name),
                                                                text = msgText,
                                                                timestamp = m.optLong("timestamp", System.currentTimeMillis()),
                                                                isSelf = false,
                                                                fromPeerApp = true
                                                            )
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        "text" -> {
                                            if (TransferState.peers[peer.id]?.connected != true) continue
                                            val m = obj.optJSONObject("message")
                                            if (m != null) {
                                                val msgText = m.optString("text", "").trim()
                                                if (msgText.isNotEmpty()) {
                                                    TransferState.addMessage(
                                                        TextMessageItem(
                                                            id = m.optString("id", UUID.randomUUID().toString()),
                                                            sender = m.optString("sender", peer.name),
                                                            text = msgText,
                                                            timestamp = m.optLong("timestamp", System.currentTimeMillis()),
                                                            isSelf = false,
                                                            fromPeerApp = true
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                        "transfer_cancelled" -> {
                                            val tid = obj.optString("id", "")
                                            val fname = obj.optString("fileName", "")
                                            Log.i("LanPerf", "Control WS received transfer_cancelled id=$tid file=$fname")
                                            LanTransferService.handleRemoteTransferCancel(tid, fname)
                                        }
                                        "peer_offline" -> {
                                            Log.i("LanPerf", "Control WS received peer_offline from ${peer.name}")
                                            intentionalClose = true
                                            TransferState.peers.remove(peer.id)
                                            TransferState.remoteFilesByPeer.remove(peer.id)
                                            LanTransferService.onPeerDisconnected(peer.id, peer.name)
                                            TransferState.notifyChanged()
                                            break
                                        }
                                    }
                                }
                            }
                        }
                        break
                    } catch (ce: CancellationException) {
                        intentionalClose = true
                        throw ce
                    } catch (e: Throwable) {
                        // Retry up to 2 times if the initial WS handshake fails right after QR scan / accept
                        if (!everConnected && attempt < 2 && peerWsJobs[peer.id] === myJob && TransferState.peers[peer.id]?.connected == true) {
                            attempt++
                            Log.w("LanPerf", "Control WS initial connect retry #$attempt for peer=${peer.name}: ${e.message}")
                            kotlinx.coroutines.delay(500L * attempt)
                            continue
                        }
                        throw e
                    }
                }
            } catch (ce: CancellationException) {
                intentionalClose = true
                throw ce
            } catch (e: Throwable) {
                Log.w("LanPerf", "Control WS closed for peer=${peer.name}: ${e.message}")
            } finally {
                val isStillCurrent = peerWsJobs[peer.id] === myJob
                if (mySession != null && peerWsSessions[peer.id] === mySession) {
                    peerWsSessions.remove(peer.id)
                }
                if (isStillCurrent) {
                    peerWsJobs.remove(peer.id)
                }
                // Only mark peer offline if THIS job was the active one AND was NOT replaced/closed locally
                if (isStillCurrent && !intentionalClose && everConnected && TransferState.peers[peer.id]?.connected == true) {
                    Log.i("LanPerf", "Control WS dropped unexpectedly for peer=${peer.name} -> marking offline")
                    TransferState.peers.remove(peer.id)
                    TransferState.remoteFilesByPeer.remove(peer.id)
                    LanTransferService.onPeerDisconnected(peer.id, peer.name)
                    TransferState.notifyChanged()
                }
            }
        }
        peerWsJobs[peer.id] = myJob
    }

    fun hasActivePeerWs(peerId: String): Boolean = peerWsSessions.containsKey(peerId)

    fun closePeerWs(peerId: String) {
        val job = peerWsJobs.remove(peerId)
        val session = peerWsSessions.remove(peerId)
        if (session != null) {
            peerWsScope.launch { try { session.close() } catch (_: Exception) {} }
        }
        job?.cancel(CancellationException("本地断开"))
    }

    fun closeAllPeerWs() {
        val keys = (peerWsJobs.keys + peerWsSessions.keys).toSet()
        keys.forEach { closePeerWs(it) }
    }

    private fun parseSharedFilesJson(arr: JSONArray, fallbackDevice: String): List<SharedFileItem> {
        val result = ArrayList<SharedFileItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            result.add(
                SharedFileItem(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    size = o.optLong("size", 0L),
                    mimeType = o.optString("mimeType", "application/octet-stream"),
                    uriString = "",
                    fromDevice = o.optString("fromDevice", fallbackDevice),
                    addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                    isReceived = o.optBoolean("isReceived", false),
                    downloadCount = o.optInt("downloadCount", 0)
                )
            )
        }
        return result
    }

    fun notifyPeersEvent(type: String, transferId: String = "", fileName: String = "", targetPeerId: String = "") {
        val peers = TransferState.peers.values.filter {
            it.connected && (targetPeerId.isEmpty() || it.id == targetPeerId)
        }.toList()
        if (peers.isEmpty()) return
        val jsonStr = JSONObject().apply {
            put("type", type)
            put("transferId", transferId)
            put("fileName", fileName)
            put("deviceId", TransferState.deviceId)
            put("name", TransferState.deviceName)
        }.toString()
        val payload = jsonStr.toByteArray(Charsets.UTF_8)
        peerWsScope.launch {
            peers.forEach { peer ->
                val wsSession = peerWsSessions[peer.id]
                if (wsSession != null) {
                    val sentViaWs = try {
                        wsSession.send(Frame.Text(jsonStr))
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (sentViaWs) return@forEach
                }
                // Fallback to direct HTTP if control WS is not yet established
                try {
                    val url = java.net.URL("http://${peer.ip}:${peer.port}/api/peer-event")
                    val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 1500
                        readTimeout = 1500
                        setRequestProperty("Content-Type", "application/json")
                        if (peer.pin.isNotEmpty()) setRequestProperty("X-Pin", peer.pin)
                    }
                    conn.outputStream.use { it.write(payload) }
                    conn.responseCode
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun cancelPeerTransfers(peerId: String) {
        val jobs = peerJobs.remove(peerId)
        jobs?.forEach { try { it.cancel(CancellationException("已断开设备连接")) } catch (_: Exception) {} }
        val tids = peerTransferIds.remove(peerId)
        val connsToClose = mutableListOf<java.net.HttpURLConnection>()
        tids?.forEach { tid ->
            transferJobs.remove(tid)?.let {
                try { it.cancel(CancellationException("已断开设备连接")) } catch (_: Exception) {}
            }
            transferConns.remove(tid)?.let { connsToClose.addAll(it) }
        }
        if (connsToClose.isNotEmpty()) {
            peerWsScope.launch {
                connsToClose.forEach { c -> try { c.disconnect() } catch (_: Exception) {} }
            }
        }
    }

    fun cancelAllTransfers() {
        val allKeys = peerJobs.keys.toList()
        allKeys.forEach { cancelPeerTransfers(it) }
        val connsToClose = transferConns.values.flatten()
        transferConns.clear()
        if (connsToClose.isNotEmpty()) {
            peerWsScope.launch {
                connsToClose.forEach { c -> try { c.disconnect() } catch (_: Exception) {} }
            }
        }
    }

    private val client by lazy {
        HttpClient(CIO) {
            engine {
                maxConnectionsCount = 32
                endpoint {
                    maxConnectionsPerRoute = 8
                    keepAliveTime = 30_000
                    connectTimeout = 15_000
                    connectAttempts = 2
                }
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 600_000
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 120_000
            }
        }
    }

    suspend fun registerSelfToPeer(ip: String, port: Int, selfIp: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("deviceId", TransferState.deviceId)
                put("deviceName", TransferState.deviceName)
                put("port", TransferState.serverPort)
                if (selfIp.isNotEmpty()) put("ip", selfIp)
                val hasPin = TransferState.pinEnabled && TransferState.pinCode.isNotEmpty()
                put("pinRequired", hasPin)
                if (hasPin) put("pin", TransferState.pinCode)
            }.toString()
            val resp = client.post("http://$ip:$port/api/register-peer") {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            if (resp.status == HttpStatusCode.OK) {
                true to "已同意连接"
            } else {
                val err = try { JSONObject(resp.bodyAsText()).optString("error", "") } catch (_: Exception) { "" }
                false to (err.ifBlank { if (resp.status == HttpStatusCode.Forbidden) "对方拒绝了连接请求" else "连接被拒绝 (${resp.status.value})" })
            }
        } catch (e: Exception) {
            Log.e("LanPerf", "registerSelfToPeer($ip:$port) failed: ${e.message}", e)
            false to "等待对方确认超时或无法连接"
        }
    }

    suspend fun unregisterSelfFromPeer(peer: PeerDevice) = withContext(Dispatchers.IO) {
        val wsSession = peerWsSessions[peer.id]
        if (wsSession != null) {
            val sent = try {
                val msg = JSONObject().apply {
                    put("type", "PEER_OFFLINE")
                    put("deviceId", TransferState.deviceId)
                    put("name", TransferState.deviceName)
                }.toString()
                wsSession.send(Frame.Text(msg))
                true
            } catch (_: Exception) {
                false
            }
            if (sent) return@withContext
        }
        try {
            val payload = JSONObject().apply {
                put("deviceId", TransferState.deviceId)
                put("name", TransferState.deviceName)
            }.toString()
            client.post("http://${peer.ip}:${peer.port}/api/unregister-peer") {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun verifyPeerPin(ip: String, port: Int, pin: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply { put("pin", pin) }.toString()
            val resp = client.post("http://$ip:$port/api/auth") {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            resp.status == HttpStatusCode.OK
        } catch (_: Exception) {
            false
        }
    }

    suspend fun markRemoteFileDownloaded(peer: PeerDevice, fileId: String, pin: String = peer.pin) = withContext(Dispatchers.IO) {
        val wsSession = peerWsSessions[peer.id]
        if (wsSession != null) {
            val sent = try {
                val msg = JSONObject().apply {
                    put("type", "MARK_DOWNLOADED")
                    put("fileId", fileId)
                }.toString()
                wsSession.send(Frame.Text(msg))
                true
            } catch (_: Exception) {
                false
            }
            if (sent) return@withContext
        }
        try {
            client.post("http://${peer.ip}:${peer.port}/api/mark-downloaded/$fileId") {
                if (pin.isNotEmpty()) header("X-Pin", pin)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun probePeer(ip: String, port: Int): PeerDevice? = withContext(Dispatchers.IO) {
        try {
            val resp = client.get("http://$ip:$port/api/info")
            if (resp.status != HttpStatusCode.OK) return@withContext null
            val obj = JSONObject(resp.bodyAsText())
            PeerDevice(
                id = obj.optString("deviceId", "${ip}_$port"),
                name = obj.optString("deviceName", ip),
                ip = ip,
                port = port,
                os = "Android",
                lastSeenMs = System.currentTimeMillis(),
                source = PeerSource.MANUAL,
                pinRequired = obj.optBoolean("pinRequired", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun sendTextToPeer(
        peer: PeerDevice,
        text: String,
        pin: String = peer.pin,
        msgId: String = UUID.randomUUID().toString()
    ): Boolean = withContext(Dispatchers.IO) {
        val wsSession = peerWsSessions[peer.id]
        if (wsSession != null) {
            val sent = try {
                val frame = JSONObject().apply {
                    put("type", "text")
                    put("id", msgId)
                    put("sender", TransferState.deviceName)
                    put("text", text)
                    put("fromPeerApp", true)
                }.toString()
                wsSession.send(Frame.Text(frame))
                true
            } catch (_: Exception) {
                false
            }
            if (sent) return@withContext true
        }
        try {
            val payload = JSONObject().apply {
                put("id", msgId)
                put("sender", TransferState.deviceName)
                put("text", text)
                put("fromPeerApp", true)
            }.toString()
            val resp = client.post("http://${peer.ip}:${peer.port}/api/text") {
                contentType(ContentType.Application.Json)
                header("X-Peer-App", "1")
                if (pin.isNotEmpty()) header("X-Pin", pin)
                setBody(payload)
            }
            resp.status == HttpStatusCode.OK
        } catch (_: Exception) {
            false
        }
    }

    suspend fun fetchPeerFiles(peer: PeerDevice, pin: String = peer.pin): List<SharedFileItem>? = withContext(Dispatchers.IO) {
        try {
            val resp = client.get("http://${peer.ip}:${peer.port}/api/files") {
                if (pin.isNotEmpty()) header("X-Pin", pin)
            }
            if (resp.status != HttpStatusCode.OK) {
                Log.w("LanPerf", "fetchPeerFiles peer=${peer.name} status=${resp.status}")
                return@withContext null
            }
            val arr = JSONArray(resp.bodyAsText())
            val list = mutableListOf<SharedFileItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    SharedFileItem(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        size = o.optLong("size", 0L),
                        mimeType = o.optString("mimeType", "application/octet-stream"),
                        uriString = "http://${peer.ip}:${peer.port}/api/download/${o.getString("id")}",
                        addedAt = o.optLong("addedAt", System.currentTimeMillis()),
                        fromDevice = peer.name,
                        isReceived = o.optBoolean("isReceived", false),
                        downloadCount = o.optInt("downloadCount", 0)
                    )
                )
            }
            Log.i("LanPerf", "fetchPeerFiles peer=${peer.name} count=${list.size}")
            list
        } catch (e: Exception) {
            Log.w("LanPerf", "fetchPeerFiles peer=${peer.name} failed: ${e.message}")
            null
        }
    }

    private suspend fun postChunkWithRetry(
        peer: PeerDevice,
        pin: String,
        fileId: String,
        encodedName: String,
        encodedSender: String,
        chunkIndex: Int,
        totalChunks: Int,
        totalSize: Long,
        offset: Long,
        payload: ByteArray
    ) {
        var lastErr: Throwable? = null
        for (attempt in 0 until 3) {
            try {
                val resp = client.post("http://${peer.ip}:${peer.port}/api/upload") {
                    if (pin.isNotEmpty()) header("X-Pin", pin)
                    header("X-File-Id", fileId)
                    header("X-File-Name", encodedName)
                    header("X-Chunk-Index", chunkIndex.toString())
                    header("X-Total-Chunks", totalChunks.toString())
                    header("X-Total-Size", totalSize.toString())
                    header("X-Chunk-Offset", offset.toString())
                    header("X-Sender-Name", encodedSender)
                    setBody(payload)
                }
                if (resp.status == HttpStatusCode.OK) return
                lastErr = IllegalStateException("上传失败 (HTTP ${resp.status.value})")
            } catch (e: Throwable) {
                lastErr = e
                Log.w("LanPerf", "App->App chunk=$chunkIndex retry=${attempt + 1}/3 err=${e.javaClass.simpleName}: ${e.message}")
            }
            kotlinx.coroutines.delay(600L * (attempt + 1))
        }
        throw lastErr ?: IllegalStateException("上传失败")
    }

    data class LinkProbeResult(
        val rttMs: Int,
        val bandwidthBps: Double,
        val initialLanes: Int,
        val initialChunkBytes: Long
    )

    suspend fun probeLink(peer: PeerDevice, pin: String = peer.pin, maxChannels: Int = 6, maxChunkBytes: Long = 16L * 1024 * 1024): LinkProbeResult = withContext(Dispatchers.IO) {
        val defaultRes = LinkProbeResult(-1, 0.0, minOf(4, maxChannels), minOf(4L * 1024 * 1024, maxChunkBytes))
        val probeBytes = 256 * 1024
        val conn = try {
            (java.net.URL("http://${peer.ip}:${peer.port}/api/probe?bytes=$probeBytes").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1200
                readTimeout = 1500
                if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
            }
        } catch (_: Exception) {
            return@withContext defaultRes
        }
        try {
            val t0 = System.nanoTime()
            val code = conn.responseCode
            val tHeaders = System.nanoTime()
            if (code != 200) return@withContext defaultRes
            val rttMs = ((tHeaders - t0) / 1_000_000L).toInt().coerceAtLeast(1)
            val buf = ByteArray(32 * 1024)
            var totalRead = 0L
            conn.inputStream.use { inp ->
                while (true) {
                    val r = inp.read(buf)
                    if (r <= 0) break
                    totalRead += r
                }
            }
            val totalSec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.005)
            val bps = totalRead / totalSec
            val mbps = bps / (1024.0 * 1024.0)
            val (lanes, chunkMb) = when {
                rttMs < 8 && mbps >= 15.0 -> 6 to 16L
                rttMs < 20 && mbps >= 5.0 -> 5 to 8L
                rttMs < 60 && mbps >= 1.5 -> 4 to 4L
                else -> 3 to 2L
            }
            Log.i("LanPerf", "App->App link probe peer=${peer.name}: rtt=${rttMs}ms rate=${String.format("%.1f", mbps)}MB/s -> init=${minOf(lanes, maxChannels)}ch x ${minOf(chunkMb * 1024 * 1024, maxChunkBytes) / (1024 * 1024)}MB")
            LinkProbeResult(
                rttMs = rttMs,
                bandwidthBps = bps,
                initialLanes = minOf(lanes, maxChannels).coerceAtLeast(2),
                initialChunkBytes = minOf(chunkMb * 1024 * 1024, maxChunkBytes).coerceAtLeast(1024 * 1024L)
            )
        } catch (e: Exception) {
            Log.w("LanPerf", "App->App link probe failed: ${e.message}")
            defaultRes
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    suspend fun sendUriToPeer(
        context: Context,
        peer: PeerDevice,
        uri: Uri,
        pin: String = peer.pin
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val myJob = coroutineContext[Job]
        trackJob(peer.id, myJob)
        val (fileName, knownSize, _) = NetworkUtils.resolveUriMeta(context, uri)
        val startMs = System.currentTimeMillis()
        val fileId = UUID.randomUUID().toString().take(12)
        try {
            val totalSize = if (knownSize > 0) knownSize else {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }
            val effectiveTotal = totalSize.coerceAtLeast(1L)
            val chunkSize = NetworkUtils.chooseChunkSizeBytes(context)
            val totalChunks = if (totalSize > 0L) ((totalSize + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1) else 1
            userCancelledIds.remove(fileId)
            trackTransfer(peer.id, fileId, fileName, myJob)

            val encodedName = URLEncoder.encode(fileName, "UTF-8")
            val encodedSender = URLEncoder.encode(TransferState.deviceName, "UTF-8")
            TransferState.updateTransfer(
                TransferProgress(fileId, fileName, 0L, effectiveTotal, 0L, isUpload = true, finished = false, targetPeerId = peer.id, targetLabel = peer.name)
            )

            val pfd = try { context.contentResolver.openFileDescriptor(uri, "r") } catch (_: Exception) { null }
            val baseChannels = NetworkUtils.chooseTransferConcurrency(context)
            val maxChannels = if (baseChannels <= 2) 2 else 6
            val bufSize = NetworkUtils.chooseStreamBufferSize(context, channels = maxChannels, forDirectBuffer = false)
            val minChunk = 1L * 1024 * 1024
            val maxChunk = chunkSize.coerceIn(4L * 1024 * 1024, 16L * 1024 * 1024)
            val probe = if (totalSize > minChunk * 2) probeLink(peer, pin, maxChannels, maxChunk) else LinkProbeResult(-1, 0.0, minOf(4, maxChannels), minOf(4L * 1024 * 1024, maxChunk))
            Log.i("LanPerf", "App->App dynamic upload: probeRtt=${probe.rttMs}ms initCh=${probe.initialLanes}/$maxChannels initChunk=${probe.initialChunkBytes / (1024 * 1024)}MB buf=${bufSize / 1024}KB size=$totalSize")
            if (pfd != null && totalSize > minChunk) {
                pfd.use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { fis ->
                        val fc = fis.channel
                        data class RangeTask(val start: Long, val end: Long, val attempts: Int = 0)
                        val queueLock = Any()
                        val retryQueue = java.util.ArrayDeque<RangeTask>()
                        var nextOffset = 0L
                        var curChunkSize = probe.initialChunkBytes
                        var targetConc = probe.initialLanes
                        var healthyStreak = 0
                        val splitCounter = AtomicInteger(0)
                        val ewmaLaneBps = AtomicLong(probe.bandwidthBps.toLong())
                        val seqCounter = AtomicInteger(0)
                        val doneBytes = AtomicLong(0L)
                        val lastUiMs = AtomicLong(startMs)
                        val lastUiBytes = AtomicLong(0L)

                        fun pickChunkSize(bps: Double): Long {
                            val target = bps * 2.0
                            val chosen = when {
                                target >= 12.0 * 1024 * 1024 -> 16L * 1024 * 1024
                                target >= 7.0 * 1024 * 1024 -> 8L * 1024 * 1024
                                target >= 3.0 * 1024 * 1024 -> 4L * 1024 * 1024
                                target >= 1.5 * 1024 * 1024 -> 2L * 1024 * 1024
                                else -> minChunk
                            }
                            return chosen.coerceIn(minChunk, maxChunk)
                        }

                        fun pollTask(): RangeTask? = synchronized(queueLock) {
                            if (retryQueue.isNotEmpty()) return@synchronized retryQueue.removeFirst()
                            if (nextOffset >= totalSize) return@synchronized null
                            val start = nextOffset
                            val end = minOf(totalSize, start + curChunkSize)
                            nextOffset = end
                            RangeTask(start, end, 0)
                        }

                        coroutineScope {
                            val workers = (0 until maxChannels).map { workerIdx ->
                                async(Dispatchers.IO) {
                                    // Explicit DirectByteBuffer prevents ART ThreadLocal DirectByteBuffer cache bloat
                                    val directBuf = ByteBuffer.allocateDirect(bufSize)
                                    val sliceBuf = ByteArray(bufSize)
                                    while (true) {
                                        if (myJob?.isActive == false) throw CancellationException("已断开连接")
                                        val shouldPause = synchronized(queueLock) {
                                            workerIdx >= targetConc && retryQueue.isEmpty() && nextOffset < totalSize
                                        }
                                        if (shouldPause) {
                                            kotlinx.coroutines.delay(250L)
                                            continue
                                        }
                                        val task = pollTask() ?: break
                                        val taskSeq = seqCounter.getAndIncrement()
                                        val len = task.end - task.start
                                        var chunkSent = 0L
                                        val chunkStartMs = System.currentTimeMillis()
                                        val conn = (java.net.URL("http://${peer.ip}:${peer.port}/api/upload").openConnection() as java.net.HttpURLConnection).apply {
                                            requestMethod = "POST"
                                            doOutput = true
                                            doInput = true
                                            connectTimeout = 10_000
                                            readTimeout = 30_000
                                            setRequestProperty("Content-Type", "application/octet-stream")
                                            if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                                            setRequestProperty("X-File-Id", fileId)
                                            setRequestProperty("X-File-Name", encodedName)
                                            setRequestProperty("X-Chunk-Index", taskSeq.toString())
                                            setRequestProperty("X-Total-Chunks", "1")
                                            setRequestProperty("X-Total-Size", effectiveTotal.toString())
                                            setRequestProperty("X-Chunk-Offset", task.start.toString())
                                            setRequestProperty("X-Dynamic-Range", "1")
                                            if (probe.rttMs >= 0) setRequestProperty("X-Probe-Rtt", probe.rttMs.toString())
                                            val snapLanes = synchronized(queueLock) { targetConc }
                                            val snapChunkMb = (synchronized(queueLock) { curChunkSize } / (1024 * 1024)).toInt().coerceAtLeast(1)
                                            setRequestProperty("X-Active-Lanes", snapLanes.toString())
                                            setRequestProperty("X-Chunk-Mb", snapChunkMb.toString())
                                            setRequestProperty("X-Split-Count", splitCounter.get().toString())
                                            setRequestProperty("X-Sender-Name", encodedSender)
                                            setFixedLengthStreamingMode(len)
                                        }
                                        trackConn(fileId, conn)
                                        var stalledSplit = false
                                        try {
                                            conn.outputStream.use { out ->
                                                var pos = task.start
                                                var rem = len
                                                while (rem > 0L) {
                                                    if (myJob?.isActive == false) throw CancellationException("已断开连接")
                                                    val step = minOf(sliceBuf.size.toLong(), rem).toInt()
                                                    directBuf.clear()
                                                    directBuf.limit(step)
                                                    val r = fc.read(directBuf, pos)
                                                    if (r <= 0) break
                                                    directBuf.flip()
                                                    directBuf.get(sliceBuf, 0, r)
                                                    out.write(sliceBuf, 0, r)
                                                    pos += r
                                                    rem -= r
                                                    chunkSent += r
                                                    val totalDone = doneBytes.addAndGet(r.toLong())
                                                    val now = System.currentTimeMillis()
                                                    // Stall detection: >5s elapsed & speed < 30% of healthy lane & remaining > 1MB -> split!
                                                    val chunkElapsedMs = now - chunkStartMs
                                                    val refBps = ewmaLaneBps.get()
                                                    if (chunkElapsedMs > 5000L && refBps > 400_000L && rem > minChunk) {
                                                        val curBps = chunkSent / (chunkElapsedMs / 1000.0)
                                                        if (curBps < refBps * 0.30) {
                                                            stalledSplit = true
                                                            throw IllegalStateException("STALL_SPLIT")
                                                        }
                                                    }
                                                    val prev = lastUiMs.get()
                                                    if (now - prev >= 300L && lastUiMs.compareAndSet(prev, now)) {
                                                        val prevB = lastUiBytes.getAndSet(totalDone)
                                                        val dt = ((now - prev) / 1000.0).coerceAtLeast(0.1)
                                                        val inst = ((totalDone - prevB).coerceAtLeast(0L) / dt).toLong()
                                                        val avg = (totalDone / (((now - startMs) / 1000.0).coerceAtLeast(0.1))).toLong()
                                                        val snapLanes = synchronized(queueLock) { targetConc }
                                                        val snapChunkMb = (synchronized(queueLock) { curChunkSize } / (1024 * 1024)).toInt().coerceAtLeast(1)
                                                        TransferState.updateTransfer(
                                                            TransferProgress(
                                                                id = fileId,
                                                                fileName = fileName,
                                                                bytesDone = totalDone.coerceAtMost(effectiveTotal),
                                                                totalBytes = effectiveTotal,
                                                                speedBytesPerSec = if (inst > 0) inst else avg,
                                                                isUpload = true,
                                                                finished = false,
                                                                targetPeerId = peer.id,
                                                                targetLabel = peer.name,
                                                                rttMs = probe.rttMs,
                                                                activeLanes = snapLanes,
                                                                chunkSizeMb = snapChunkMb,
                                                                splitCount = splitCounter.get()
                                                            )
                                                        )
                                                    }
                                                }
                                                out.flush()
                                            }
                                            val code = conn.responseCode
                                            if (code == 200) {
                                                val ms = (System.currentTimeMillis() - chunkStartMs).coerceAtLeast(50L)
                                                val laneBps = len / (ms / 1000.0)
                                                val prevEwma = ewmaLaneBps.get()
                                                val nextEwma = if (prevEwma > 0L) (prevEwma * 0.65 + laneBps * 0.35).toLong() else laneBps.toLong()
                                                ewmaLaneBps.set(nextEwma)
                                                synchronized(queueLock) {
                                                    curChunkSize = pickChunkSize(nextEwma.toDouble())
                                                    healthyStreak++
                                                    if (healthyStreak >= 3 && targetConc < maxChannels && nextOffset < totalSize) {
                                                        healthyStreak = 0
                                                        targetConc = minOf(maxChannels, targetConc + 1)
                                                    }
                                                }
                                            } else if (code == 409) {
                                                throw CancellationException("对方已取消接收")
                                            } else {
                                                throw IllegalStateException("HTTP $code")
                                            }
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (e: Throwable) {
                                            if (chunkSent > 0L) doneBytes.addAndGet(-chunkSent)
                                            if (stalledSplit && len >= minChunk * 2) {
                                                val mid = task.start + (len / 2)
                                                splitCounter.incrementAndGet()
                                                synchronized(queueLock) {
                                                    retryQueue.addFirst(RangeTask(mid, task.end, task.attempts))
                                                    retryQueue.addFirst(RangeTask(task.start, mid, task.attempts))
                                                    curChunkSize = (curChunkSize / 2).coerceAtLeast(minChunk)
                                                    targetConc = (targetConc - 1).coerceAtLeast(2)
                                                    healthyStreak = 0
                                                }
                                                Log.i("LanPerf", "App->App split stalled range [${task.start}..${task.end}] into 2x${(len / 2) / 1024}KB")
                                            } else if (task.attempts < 4) {
                                                synchronized(queueLock) {
                                                    if (len >= minChunk * 2) {
                                                        val mid = task.start + (len / 2)
                                                        retryQueue.addFirst(RangeTask(mid, task.end, task.attempts + 1))
                                                        retryQueue.addFirst(RangeTask(task.start, mid, task.attempts + 1))
                                                    } else {
                                                        retryQueue.addLast(RangeTask(task.start, task.end, task.attempts + 1))
                                                    }
                                                    curChunkSize = (curChunkSize / 2).coerceAtLeast(minChunk)
                                                    targetConc = (targetConc - 1).coerceAtLeast(2)
                                                    healthyStreak = 0
                                                }
                                                Log.w("LanPerf", "App->App range [${task.start}..${task.end}] retry=${task.attempts + 1}/4 err=${e.message}")
                                                kotlinx.coroutines.delay(400L * (task.attempts + 1))
                                            } else {
                                                throw e
                                            }
                                        } finally {
                                            untrackConn(fileId, conn)
                                            conn.disconnect()
                                        }
                                    }
                                }
                            }
                            workers.awaitAll()
                        }
                    }
                }
            } else {
                try { pfd?.close() } catch (_: Exception) {}
                val conn = (java.net.URL("http://${peer.ip}:${peer.port}/api/upload").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    doInput = true
                    connectTimeout = 15_000
                    readTimeout = 120_000
                    setRequestProperty("Content-Type", "application/octet-stream")
                    if (pin.isNotEmpty()) setRequestProperty("X-Pin", pin)
                    setRequestProperty("X-File-Id", fileId)
                    setRequestProperty("X-File-Name", encodedName)
                    setRequestProperty("X-Chunk-Index", "0")
                    setRequestProperty("X-Total-Chunks", "1")
                    setRequestProperty("X-Total-Size", effectiveTotal.toString())
                    setRequestProperty("X-Chunk-Offset", "0")
                    setRequestProperty("X-Sender-Name", encodedSender)
                    if (totalSize > 0L) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(bufSize)
                }
                try {
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        conn.outputStream.use { out ->
                            val buf = ByteArray(bufSize)
                            var r: Int
                            while (inp.read(buf).also { r = it } != -1) {
                                if (myJob?.isActive == false) throw CancellationException("已断开连接")
                                out.write(buf, 0, r)
                            }
                            out.flush()
                        }
                    } ?: throw IllegalStateException("无法读取源文件")
                    val code = conn.responseCode
                    if (code != 200) throw IllegalStateException("上传失败 (HTTP $code)")
                } finally {
                    conn.disconnect()
                }
            }

            val totalMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val finalSpeed = (effectiveTotal / (totalMs / 1000.0)).toLong()
            TransferState.updateTransfer(
                TransferProgress(fileId, fileName, effectiveTotal, effectiveTotal, finalSpeed, isUpload = true, finished = true, targetPeerId = peer.id, targetLabel = peer.name)
            )
            Log.i("LanPerf", "App->App 4ch send OK file=$fileName size=$effectiveTotal ms=$totalMs rate=${String.format("%.1f", (effectiveTotal / 1048576.0) / (totalMs / 1000.0))}MB/s to ${peer.ip}:${peer.port}")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            if (userCancelledIds.remove(fileId)) {
                TransferState.activeTransfers.remove(fileId)
                TransferState.notifyChanged()
            } else {
                val msg = if (ce.message?.contains("对方") == true) "对方已取消接收" else "发送失败（设备已断开）"
                TransferState.updateTransfer(
                    TransferProgress(fileId, fileName, 0L, 1L, 0L, isUpload = true, finished = true, error = msg)
                )
            }
            Log.i("LanPerf", "App->App sendUriToPeer cancelled file=$fileName reason=${ce.message}")
            throw ce
        } catch (e: Exception) {
            if (userCancelledIds.remove(fileId)) {
                TransferState.activeTransfers.remove(fileId)
                TransferState.notifyChanged()
                return@withContext Result.failure(CancellationException("已取消传输"))
            }
            Log.e("LanPerf", "App->App sendUriToPeer failed: ${e.javaClass.simpleName}: ${e.message}", e)
            TransferState.updateTransfer(
                TransferProgress(fileId, fileName, 0L, 1L, 0L, true, finished = true, error = "发送失败：${e.message}")
            )
            Result.failure(e)
        } finally {
            untrackTransfer(peer.id, fileId)
            untrackJob(peer.id, myJob)
        }
    }

    suspend fun downloadFileFromPeer(
        context: Context,
        peer: PeerDevice,
        remoteFile: SharedFileItem,
        pin: String = peer.pin
    ): Result<SharedFileItem> = withContext(Dispatchers.IO) {
        val myJob = coroutineContext[Job]
        trackJob(peer.id, myJob)
        val transferId = "dl_${remoteFile.id}"
        userCancelledIds.remove(transferId)
        trackTransfer(peer.id, transferId, remoteFile.name, myJob)
        val startMs = System.currentTimeMillis()
        val tempFile = File(context.cacheDir, "dl_${remoteFile.id}.tmp")
        val total = remoteFile.size
        TransferState.updateTransfer(
            TransferProgress(transferId, remoteFile.name, 0L, total.coerceAtLeast(1L), 0L, isUpload = false, finished = false, targetPeerId = peer.id, targetLabel = peer.name)
        )
        try {
            var copied = 0L
            if (total > 8 * 1024 * 1024) {
                val chunkSize = NetworkUtils.chooseChunkSizeBytes(context)
                val totalChunks = ((total + chunkSize - 1) / chunkSize).toInt()
                val raf = RandomAccessFile(tempFile, "rw")
                try {
                    try { raf.setLength(total) } catch (_: Exception) {}
                    val fileChannel = raf.channel
                    val nextIdx = AtomicInteger(0)
                    val doneBytes = AtomicLong(0L)
                    val lastUiMs = AtomicLong(0L)
                    val dlChannels = NetworkUtils.chooseTransferConcurrency(context)
                    val dlBufSize = NetworkUtils.chooseStreamBufferSize(context, channels = dlChannels, forDirectBuffer = true)
                    Log.i("LanPerf", "App->App download tuning: channels=$dlChannels directBuf=${dlBufSize / 1024}KB chunk=${chunkSize / (1024 * 1024)}MB")
                    coroutineScope {
                        val workers = (0 until minOf(dlChannels, totalChunks)).map {
                            async(Dispatchers.IO) {
                                val buf = ByteBuffer.allocateDirect(dlBufSize)
                                while (true) {
                                    val idx = nextIdx.getAndIncrement()
                                    if (idx >= totalChunks) break
                                    val start = idx * chunkSize
                                    val end = minOf(total - 1, start + chunkSize - 1)
                                    var chunkOk = false
                                    var lastErr: Throwable? = null
                                    for (attempt in 0 until 3) {
                                        var chunkWritten = 0L
                                        try {
                                            val resp = client.get("http://${peer.ip}:${peer.port}/api/download/${remoteFile.id}") {
                                                if (pin.isNotEmpty()) header("X-Pin", pin)
                                                header("Range", "bytes=$start-$end")
                                                header("X-Silent-Progress", "1")
                                            }
                                            if (resp.status != HttpStatusCode.PartialContent && resp.status != HttpStatusCode.OK) {
                                                throw IllegalStateException("下载失败 HTTP ${resp.status.value}")
                                            }
                                            val ch = resp.bodyAsChannel()
                                            var pos = start
                                            while (!ch.isClosedForRead) {
                                                buf.clear()
                                                val r = ch.readAvailable(buf)
                                                if (r <= 0) break
                                                buf.flip()
                                                while (buf.hasRemaining()) {
                                                    pos += fileChannel.write(buf, pos)
                                                }
                                                chunkWritten += r.toLong()
                                                val done = doneBytes.addAndGet(r.toLong())
                                                val now = System.currentTimeMillis()
                                                val prev = lastUiMs.get()
                                                if (now - prev >= 300L && lastUiMs.compareAndSet(prev, now)) {
                                                    val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                                                    TransferState.updateTransfer(
                                                        TransferProgress(transferId, remoteFile.name, done, total, (done / sec).toLong(), isUpload = false, finished = false)
                                                    )
                                                }
                                            }
                                            chunkOk = true
                                            break
                                        } catch (e: Throwable) {
                                            if (chunkWritten > 0L) doneBytes.addAndGet(-chunkWritten)
                                            lastErr = e
                                            Log.w("LanPerf", "App->App dl chunk=$idx retry=${attempt + 1}/3 err=${e.message}")
                                            kotlinx.coroutines.delay(600L * (attempt + 1))
                                        }
                                    }
                                    if (!chunkOk) throw lastErr ?: IllegalStateException("分片下载失败")
                                }
                            }
                        }
                        workers.awaitAll()
                    }
                    copied = doneBytes.get()
                } finally {
                    try { raf.close() } catch (_: Exception) {}
                }
            } else {
                val resp = client.get("http://${peer.ip}:${peer.port}/api/download/${remoteFile.id}") {
                    if (pin.isNotEmpty()) header("X-Pin", pin)
                }
                if (resp.status != HttpStatusCode.OK && resp.status != HttpStatusCode.PartialContent) {
                    return@withContext Result.failure(IllegalStateException("下载失败 HTTP ${resp.status.value}"))
                }
                val channel = resp.bodyAsChannel()
                tempFile.outputStream().use { out ->
                    copied = channel.copyTo(out)
                }
            }
            markRemoteFileDownloaded(peer, remoteFile.id, pin)
            val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.1)
            val speed = (copied / elapsedSec).toLong()

            val (savedUri, savedPath) = NetworkUtils.saveFileToDownloads(
                context,
                tempFile,
                remoteFile.name,
                remoteFile.mimeType
            )
            tempFile.delete()

            val localItem = SharedFileItem(
                id = UUID.randomUUID().toString().take(10),
                name = remoteFile.name,
                size = copied,
                mimeType = remoteFile.mimeType,
                uriString = savedUri.toString(),
                localPath = savedPath,
                fromDevice = peer.name,
                isReceived = true
            )
            TransferState.addSharedFile(localItem)
            TransferState.updateTransfer(
                TransferProgress(
                    id = transferId,
                    fileName = remoteFile.name,
                    bytesDone = copied,
                    totalBytes = remoteFile.size.coerceAtLeast(copied),
                    speedBytesPerSec = speed,
                    isUpload = false,
                    finished = true
                )
            )
            Log.i("LanPerf", "App->App downloadFileFromPeer OK file=${remoteFile.name} size=$copied from ${peer.ip}:${peer.port}")
            Result.success(localItem)
        } catch (ce: CancellationException) {
            tempFile.delete()
            if (userCancelledIds.remove(transferId)) {
                TransferState.activeTransfers.remove(transferId)
                TransferState.notifyChanged()
            } else {
                TransferState.updateTransfer(
                    TransferProgress(transferId, remoteFile.name, 0L, 1L, 0L, false, finished = true, error = "接收已中断（设备已断开）")
                )
            }
            Log.i("LanPerf", "App->App downloadFileFromPeer cancelled file=${remoteFile.name}")
            throw ce
        } catch (e: Exception) {
            Log.e("LanPerf", "App->App downloadFileFromPeer failed: ${e.javaClass.simpleName}: ${e.message}", e)
            tempFile.delete()
            if (userCancelledIds.remove(transferId)) {
                TransferState.activeTransfers.remove(transferId)
                TransferState.notifyChanged()
                return@withContext Result.failure(CancellationException("已取消传输"))
            }
            TransferState.updateTransfer(
                TransferProgress(transferId, remoteFile.name, 0L, 1L, 0L, false, finished = true, error = e.message)
            )
            Result.failure(e)
        } finally {
            untrackTransfer(peer.id, transferId)
            untrackJob(peer.id, myJob)
        }
    }
}
