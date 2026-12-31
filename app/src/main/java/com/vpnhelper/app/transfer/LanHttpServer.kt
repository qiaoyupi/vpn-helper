package com.vpnhelper.app.transfer

import android.content.Context
import android.net.Uri
import android.util.Log
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.jvm.javaio.copyTo
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LanHttpServer(private val appContext: Context) {

    private var engine: CIOApplicationEngine? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsSessions = CopyOnWriteArraySet<DefaultWebSocketServerSession>()
    private val peerAppWsSessions = CopyOnWriteArraySet<DefaultWebSocketServerSession>()
    private val peerAppWsByPeerId = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    private val peerIdByWsSession = ConcurrentHashMap<DefaultWebSocketServerSession, String>()

    private data class UploadTracker(
        val tempFile: File,
        val raf: RandomAccessFile,
        val fileName: String,
        val totalChunks: Int,
        val totalSize: Long,
        val senderName: String,
        val dynamicRange: Boolean = false,
        val receivedChunks: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
        val receivedRanges: MutableList<Pair<Long, Long>> = mutableListOf(),
        var finalized: Boolean = false,
        val bytesWritten: AtomicLong = AtomicLong(0L),
        val lastUiMs: AtomicLong = AtomicLong(0L),
        val startMs: Long = System.currentTimeMillis()
    ) {
        fun recordRangeAndCheckComplete(start: Long, end: Long): Boolean = synchronized(this) {
            if (finalized) return false
            if (end > start) {
                receivedRanges.add(start to end)
                receivedRanges.sortBy { it.first }
                val merged = ArrayList<Pair<Long, Long>>(receivedRanges.size)
                for (r in receivedRanges) {
                    if (merged.isEmpty() || r.first > merged.last().second) {
                        merged.add(r)
                    } else {
                        val last = merged.removeAt(merged.size - 1)
                        merged.add(last.first to maxOf(last.second, r.second))
                    }
                }
                receivedRanges.clear()
                receivedRanges.addAll(merged)
            }
            val complete = if (totalSize > 0L) {
                receivedRanges.size == 1 && receivedRanges[0].first == 0L && receivedRanges[0].second >= totalSize
            } else {
                receivedChunks.size >= totalChunks
            }
            if (complete) finalized = true
            complete
        }

        fun committedBytes(): Long = synchronized(this) {
            var sum = 0L
            for (r in receivedRanges) sum += (r.second - r.first)
            sum
        }
    }

    private class WebRangeTracker(
        val fileName: String,
        val totalSize: Long,
        val startMs: Long = System.currentTimeMillis(),
        val bytesSent: AtomicLong = AtomicLong(0L),
        val lastUiMs: AtomicLong = AtomicLong(0L)
    )

    private val activeUploads = ConcurrentHashMap<String, UploadTracker>()
    private val activeUploadJobs = ConcurrentHashMap<String, CopyOnWriteArrayList<kotlinx.coroutines.Job>>()
    private val activeDownloadJobs = ConcurrentHashMap<String, Pair<String, CopyOnWriteArrayList<kotlinx.coroutines.Job>>>()
    private val activeWebRanges = ConcurrentHashMap<String, WebRangeTracker>()
    private val cancelledTransfers = ConcurrentHashMap<String, Long>()
    private val disconnectedPeers = ConcurrentHashMap<String, Long>()

    fun closeIncomingPeerWs(peerId: String) {
        if (peerId.isEmpty()) return
        val session = peerAppWsByPeerId.remove(peerId) ?: return
        peerIdByWsSession.remove(session)
        peerAppWsSessions.remove(session)
        wsSessions.remove(session)
        TransferState.connectedClientsCount = wsSessions.size
        scope.launch {
            try { session.close() } catch (_: Exception) {}
        }
    }

    fun onPeerDisconnected(peerName: String) {
        if (peerName.isNotEmpty()) {
            disconnectedPeers[peerName] = System.currentTimeMillis()
        }
        val toInterrupt = activeUploads.entries.filter { (_, tracker) ->
            peerName.isEmpty() || tracker.senderName == peerName
        }
        val trackersToClose = mutableListOf<UploadTracker>()
        toInterrupt.forEach { (fileId, tracker) ->
            activeUploads.remove(fileId)
            activeUploadJobs.remove(fileId)?.forEach { job ->
                try { job.cancel(kotlinx.coroutines.CancellationException("对方已断开连接")) } catch (_: Exception) {}
            }
            trackersToClose.add(tracker)
            val done = tracker.bytesWritten.get()
            TransferState.updateTransfer(
                TransferProgress(
                    id = fileId,
                    fileName = tracker.fileName,
                    bytesDone = done.coerceAtMost(tracker.totalSize.coerceAtLeast(done)),
                    totalBytes = tracker.totalSize.coerceAtLeast(1L),
                    speedBytesPerSec = 0L,
                    isUpload = false,
                    finished = true,
                    error = "接收失败（对方已断开）"
                )
            )
        }
        if (trackersToClose.isNotEmpty()) {
            scope.launch {
                trackersToClose.forEach { tracker ->
                    try { tracker.raf.close() } catch (_: Exception) {}
                    try { tracker.tempFile.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun isPeerRecentlyDisconnected(senderName: String): Boolean {
        val ts = disconnectedPeers[senderName] ?: return false
        if (System.currentTimeMillis() - ts > 3_000L) {
            disconnectedPeers.remove(senderName)
            return false
        }
        return true
    }

    fun cancelTransfer(transferId: String, fileName: String = "", broadcastToWeb: Boolean = true) {
        val now = System.currentTimeMillis()
        // Deduplicate rapid repeated cancels to guarantee zero ping-pong loops
        if (transferId.isNotEmpty()) {
            val prevTs = cancelledTransfers[transferId]
            if (prevTs != null && now - prevTs < 3_000L && !activeUploads.containsKey(transferId) && !activeDownloadJobs.containsKey(transferId)) {
                return
            }
            cancelledTransfers[transferId] = now
        }

        // Prefer exact transferId match first so cancelling one endpoint never kills another endpoint's transfer
        var matchedUploadKeys = activeUploads.keys.filter { it == transferId }
        var matchedDlIds = activeDownloadJobs.keys.filter { it == transferId }
        if (matchedUploadKeys.isEmpty() && matchedDlIds.isEmpty() && fileName.isNotEmpty()) {
            cancelledTransfers["name:$fileName"] = now
            matchedUploadKeys = activeUploads.entries.filter { it.value.fileName == fileName }.map { it.key }
            matchedDlIds = activeDownloadJobs.entries.filter { it.value.first == fileName }.map { it.key }
        }

        val trackersToClose = mutableListOf<UploadTracker>()
        matchedUploadKeys.forEach { key ->
            cancelledTransfers[key] = now
            activeUploadJobs.remove(key)?.forEach { job ->
                try { job.cancel(kotlinx.coroutines.CancellationException("已取消传输")) } catch (_: Exception) {}
            }
            val tracker = activeUploads.remove(key)
            if (tracker != null) trackersToClose.add(tracker)
            TransferState.activeTransfers.remove(key)
        }
        matchedDlIds.forEach { dlId ->
            activeWebRanges.remove(dlId)
            val pair = activeDownloadJobs.remove(dlId)
            pair?.second?.forEach { job ->
                try { job.cancel(kotlinx.coroutines.CancellationException("已取消传输")) } catch (_: Exception) {}
            }
            TransferState.activeTransfers.remove(dlId)
        }
        if (transferId.isNotEmpty()) {
            activeWebRanges.remove(transferId)
            TransferState.activeTransfers.remove(transferId)
        } else if (fileName.isNotEmpty()) {
            activeWebRanges.entries.removeIf { (_, v) -> v.fileName == fileName }
            TransferState.activeTransfers.entries.removeIf { (_, v) -> v.fileName == fileName }
        }
        // Close RandomAccessFile and delete temp file off Main UI thread
        if (trackersToClose.isNotEmpty()) {
            scope.launch {
                trackersToClose.forEach { tracker ->
                    try { tracker.raf.close() } catch (_: Exception) {}
                    try { tracker.tempFile.delete() } catch (_: Exception) {}
                }
            }
        }
        TransferState.notifyChanged()
        if (broadcastToWeb) {
            broadcastTransferCancelledToWebOnly(transferId, fileName)
        }
    }

    private fun isRecentlyCancelled(transferId: String, fileName: String = ""): Boolean {
        val now = System.currentTimeMillis()
        val ts1 = cancelledTransfers[transferId]
        if (ts1 != null) {
            if (now - ts1 <= 8_000L) return true
            cancelledTransfers.remove(transferId)
        }
        if (fileName.isNotEmpty()) {
            val key = "name:$fileName"
            val ts2 = cancelledTransfers[key]
            if (ts2 != null) {
                if (now - ts2 <= 8_000L) return true
                cancelledTransfers.remove(key)
            }
        }
        return false
    }

    private val stagingDir: File by lazy {
        File(appContext.cacheDir, "transfer_staging").apply {
            if (!exists()) mkdirs()
        }
    }

    fun cleanupStagingFiles(forceAll: Boolean, maxAgeMs: Long = 10 * 60 * 1000L) {
        val now = System.currentTimeMillis()
        try {
            stagingDir.listFiles()?.forEach { f ->
                val isActive = activeUploads.values.any { it.tempFile.absolutePath == f.absolutePath }
                if (!isActive && (forceAll || now - f.lastModified() > maxAgeMs)) {
                    f.delete()
                }
            }
            appContext.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("dl_") && f.name.endsWith(".tmp")) {
                    if (forceAll || now - f.lastModified() > maxAgeMs) {
                        f.delete()
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun start(preferredPort: Int = 18080): Int {
        stop()
        cleanupStagingFiles(forceAll = true)
        val port = findAvailablePort(preferredPort)
        val server = embeddedServer(CIO, port = port, host = "0.0.0.0", configure = {
            connectionIdleTimeoutSeconds = 120
        }) {
            install(WebSockets)
            routing {
                get("/") {
                    val html = appContext.assets.open("transfer/index.html")
                        .bufferedReader(StandardCharsets.UTF_8)
                        .use { it.readText() }
                    call.response.header(HttpHeaders.CacheControl, "no-store, no-cache, must-revalidate")
                    call.respondText(html, ContentType.Text.Html)
                }

                get("/api/info") {
                    val json = JSONObject().apply {
                        put("deviceId", TransferState.deviceId)
                        put("deviceName", TransferState.deviceName)
                        put("pinRequired", TransferState.pinEnabled && TransferState.pinCode.isNotEmpty())
                        put("filesCount", TransferState.sharedFiles.size)
                    }
                    call.respondText(json.toString(), ContentType.Application.Json)
                }

                get("/api/probe") {
                    val requested = (call.request.queryParameters["bytes"]?.toIntOrNull() ?: (256 * 1024))
                        .coerceIn(0, 1024 * 1024)
                    call.response.header(HttpHeaders.CacheControl, "no-store, no-cache, must-revalidate")
                    if (requested == 0) {
                        call.respondText("ok", ContentType.Text.Plain)
                        return@get
                    }
                    call.respondBytesWriter(ContentType.Application.OctetStream, HttpStatusCode.OK, requested.toLong()) {
                        var rem = requested
                        while (rem > 0) {
                            val step = minOf(rem, probePayload.size)
                            writeFully(probePayload, 0, step)
                            rem -= step
                        }
                    }
                }

                post("/api/register-peer") {
                    try {
                        val body = call.receiveText()
                        val obj = JSONObject(body)
                        val peerId = obj.optString("deviceId", "")
                        val peerName = obj.optString("deviceName", "Android")
                        val peerPort = obj.optInt("port", 18080)
                        val peerIp = obj.optString("ip", "").ifBlank {
                            call.request.local.remoteHost
                        }.removePrefix("::ffff:")
                        val peerPinRequired = obj.optBoolean("pinRequired", false)
                        val peerPin = obj.optString("pin", "")
                        if (peerId.isEmpty() || peerId == TransferState.deviceId || peerIp.isBlank() || peerIp in TransferState.localIps) {
                            call.respondText("""{"ok":false,"accepted":false,"error":"无效设备"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                            return@post
                        }
                        val existing = TransferState.peers[peerId]
                        if (existing?.connected == true) {
                            LanTransferClient.ensurePeerWs(existing, forceReconnect = true)
                            TransferState.stalePeerFiles.add(peerId)
                            TransferState.notifyChanged()
                            call.respondText("""{"ok":true,"accepted":true}""", ContentType.Application.Json)
                            return@post
                        }
                        val deferred = CompletableDeferred<Boolean>()
                        val req = IncomingConnectRequest(peerId, peerName, peerIp, peerPort, deferred)
                        TransferState.pendingConnectRequest = req
                        TransferState.notifyChanged()
                        val accepted = withTimeoutOrNull(30_000L) { deferred.await() } ?: false
                        if (TransferState.pendingConnectRequest === req) {
                            TransferState.pendingConnectRequest = null
                            TransferState.notifyChanged()
                        }
                        if (accepted) {
                            val acceptedPeer = PeerDevice(
                                id = peerId,
                                name = peerName,
                                ip = peerIp,
                                port = peerPort,
                                os = "Android",
                                lastSeenMs = System.currentTimeMillis(),
                                source = existing?.source ?: PeerSource.MANUAL,
                                pinRequired = if (peerPinRequired) true else (existing?.pinRequired ?: false),
                                pin = peerPin.ifBlank { existing?.pin ?: "" },
                                connected = true
                            )
                            TransferState.peers[peerId] = acceptedPeer
                            TransferState.stalePeerFiles.add(peerId)
                            LanTransferClient.ensurePeerWs(acceptedPeer, forceReconnect = true)
                            TransferState.notifyChanged()
                            Log.i("LanPerf", "Accepted peer $peerName at $peerIp:$peerPort")
                            call.respondText("""{"ok":true,"accepted":true}""", ContentType.Application.Json)
                        } else {
                            Log.i("LanPerf", "Rejected peer $peerName at $peerIp:$peerPort")
                            call.respondText("""{"ok":false,"accepted":false,"error":"对方拒绝了连接请求"}""", ContentType.Application.Json, HttpStatusCode.Forbidden)
                        }
                    } catch (e: Throwable) {
                        Log.e("LanPerf", "register-peer failed: ${e.message}", e)
                        call.respondText("""{"ok":false,"accepted":false,"error":"连接请求失败"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                    }
                }

                post("/api/peer-event") {
                    try {
                        val body = call.receiveText()
                        val obj = JSONObject(body)
                        val type = obj.optString("type", "")
                        when (type) {
                            "TRANSFER_CANCEL" -> {
                                val tid = obj.optString("transferId", "")
                                val fname = obj.optString("fileName", "")
                                Log.i("LanPerf", "Received remote TRANSFER_CANCEL id=$tid file=$fname")
                                LanTransferService.handleRemoteTransferCancel(tid, fname)
                            }
                            "FILES_UPDATED" -> {
                                val peerId = obj.optString("deviceId", "")
                                Log.i("LanPerf", "Received remote FILES_UPDATED from $peerId")
                                LanTransferService.handleRemoteFilesUpdated(peerId)
                            }
                            "PEER_OFFLINE" -> {
                                val peerId = obj.optString("deviceId", "")
                                val peerName = obj.optString("name", "")
                                if (peerId.isNotEmpty()) {
                                    val removed = TransferState.peers.remove(peerId)
                                    LanTransferClient.cancelPeerTransfers(peerId)
                                    onPeerDisconnected(removed?.name ?: peerName)
                                    TransferState.notifyChanged()
                                }
                            }
                        }
                        call.respondText("""{"ok":true}""", ContentType.Application.Json)
                    } catch (_: Throwable) {
                        call.respondText("""{"ok":false}""", ContentType.Application.Json)
                    }
                }

                post("/api/unregister-peer") {
                    try {
                        val body = call.receiveText()
                        val obj = JSONObject(body)
                        val peerId = obj.optString("deviceId", "")
                        val peerName = obj.optString("name", "")
                        if (peerId.isNotEmpty()) {
                            val removed = TransferState.peers.remove(peerId)
                            TransferState.remoteFilesByPeer.remove(peerId)
                            closeIncomingPeerWs(peerId)
                            LanTransferClient.closePeerWs(peerId)
                            LanTransferClient.cancelPeerTransfers(peerId)
                            onPeerDisconnected(removed?.name ?: peerName)
                            TransferState.notifyChanged()
                            Log.i("LanPerf", "Unregistered peer $peerId (${removed?.name ?: peerName})")
                        }
                        call.respondText("""{"ok":true}""", ContentType.Application.Json)
                    } catch (_: Throwable) {
                        call.respondText("""{"ok":false}""", ContentType.Application.Json)
                    }
                }

                post("/api/auth") {
                    if (!TransferState.pinEnabled || TransferState.pinCode.isEmpty()) {
                        call.respondText("""{"ok":true}""", ContentType.Application.Json)
                        return@post
                    }
                    val body = call.receiveText()
                    val pin = try { JSONObject(body).optString("pin", "") } catch (_: Exception) { "" }
                    if (pin == TransferState.pinCode) {
                        call.respondText("""{"ok":true}""", ContentType.Application.Json)
                    } else {
                        call.respondText("""{"ok":false,"error":"PIN 错误"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                    }
                }

                get("/api/files") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@get
                    }
                    call.respondText(buildFilesJson().toString(), ContentType.Application.Json)
                }

                get("/api/messages") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@get
                    }
                    call.respondText(buildMessagesJson().toString(), ContentType.Application.Json)
                }

                post("/api/text") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@post
                    }
                    val body = call.receiveText()
                    val obj = JSONObject(body)
                    val text = obj.optString("text", "").trim()
                    val sender = obj.optString("sender", "网页端").ifBlank { "网页端" }
                    val isPeerApp = call.request.header("X-Peer-App") == "1" || obj.optBoolean("fromPeerApp", false)
                    if (text.isNotEmpty()) {
                        val msg = TextMessageItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            sender = sender,
                            text = text,
                            timestamp = System.currentTimeMillis(),
                            isSelf = false,
                            fromPeerApp = isPeerApp
                        )
                        TransferState.addMessage(msg)
                        if (!isPeerApp) {
                            broadcastMessage(msg)
                        }
                    }
                    call.respondText("""{"ok":true}""", ContentType.Application.Json)
                }

                post("/api/upload") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@post
                    }
                    try {
                        val fileIdHeader = call.request.header("X-File-Id")
                        if (!fileIdHeader.isNullOrBlank()) {
                            handleChunkedUpload(call, fileIdHeader)
                        } else {
                            handleMultipartUpload(call)
                        }
                    } catch (e: Throwable) {
                        Log.e("LanPerf", "POST /api/upload failed: ${e.javaClass.simpleName}: ${e.message}", e)
                        e.printStackTrace()
                        call.respondText(
                            JSONObject().apply { put("ok", false); put("error", e.message ?: e.javaClass.simpleName) }.toString(),
                            ContentType.Application.Json,
                            HttpStatusCode.InternalServerError
                        )
                    }
                }

                get("/api/download/{id}") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@get
                    }
                    val id = call.parameters["id"]
                    val item = TransferState.sharedFiles.firstOrNull { it.id == id }
                    if (item == null) {
                        call.respondText("File not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
                        return@get
                    }
                    streamFileResponse(call, item)
                }

                post("/api/mark-downloaded/{id}") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@post
                    }
                    val id = call.parameters["id"] ?: ""
                    TransferState.markFileDownloaded(id)
                    broadcastFilesUpdated()
                    call.respondText("""{"ok":true}""", ContentType.Application.Json)
                }

                get("/api/download-zip") {
                    if (!checkPinHeader(call)) {
                        call.respondText("""{"error":"PIN required"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@get
                    }
                    val ids = call.request.queryParameters["ids"]
                        ?.split(",")
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.toSet()
                        ?: emptySet()
                    val items = if (ids.isEmpty()) {
                        TransferState.sharedFiles.filter { !it.isReceived }
                    } else {
                        TransferState.sharedFiles.filter { !it.isReceived && it.id in ids }
                    }
                    if (items.isEmpty()) {
                        call.respondText("No files", ContentType.Text.Plain, HttpStatusCode.NotFound)
                        return@get
                    }
                    val zipName = "vpnhelper-files-${System.currentTimeMillis() % 10000}.zip"
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, zipName).toString()
                    )
                    call.respondOutputStream(ContentType.Application.Zip) {
                        val usedNames = mutableSetOf<String>()
                        ZipOutputStream(this).use { zos ->
                            val buf = ByteArray(128 * 1024)
                            for (item in items) {
                                var entryName = item.name
                                var dup = 1
                                while (!usedNames.add(entryName)) {
                                    val base = item.name.substringBeforeLast('.', item.name)
                                    val ext = item.name.substringAfterLast('.', "")
                                    entryName = if (ext.isNotEmpty()) "${base}_$dup.$ext" else "${base}_$dup"
                                    dup++
                                }
                                try {
                                    appContext.contentResolver.openInputStream(Uri.parse(item.uriString))?.use { input ->
                                        zos.putNextEntry(ZipEntry(entryName))
                                        var read: Int
                                        while (input.read(buf).also { read = it } != -1) {
                                            zos.write(buf, 0, read)
                                        }
                                        zos.closeEntry()
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }

                webSocket("/ws") {
                    val wsPeerId = call.request.queryParameters["peerId"] ?: ""
                    val wsPeerName = call.request.queryParameters["peerName"] ?: ""
                    wsSessions.add(this)
                    if (wsPeerId.isNotEmpty()) {
                        peerAppWsSessions.add(this)
                        peerAppWsByPeerId[wsPeerId] = this
                        peerIdByWsSession[this] = wsPeerId
                    }
                    TransferState.connectedClientsCount = wsSessions.size
                    TransferState.notifyChanged()
                    try {
                        val initPayload = JSONObject().apply {
                            put("type", "init")
                            put("deviceName", TransferState.deviceName)
                            put("files", buildFilesJson())
                            put("messages", buildMessagesJson(selfOnly = wsPeerId.isNotEmpty()))
                        }
                        send(Frame.Text(initPayload.toString()))

                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                val txt = frame.readText()
                                val obj = try { JSONObject(txt) } catch (_: Exception) { continue }
                                when (obj.optString("type")) {
                                    "text" -> {
                                        val msgText = obj.optString("text", "").trim()
                                        val isPeerApp = wsPeerId.isNotEmpty() || obj.optBoolean("fromPeerApp", false)
                                        val sender = obj.optString("sender", wsPeerName.ifBlank { "网页端" }).ifBlank { "网页端" }
                                        if (msgText.isNotEmpty()) {
                                            val msg = TextMessageItem(
                                                id = obj.optString("id", UUID.randomUUID().toString()),
                                                sender = sender,
                                                text = msgText,
                                                timestamp = System.currentTimeMillis(),
                                                isSelf = false,
                                                fromPeerApp = isPeerApp
                                            )
                                            TransferState.addMessage(msg)
                                            // Hub never relays text received from another App peer out to PC browser
                                            if (!isPeerApp) {
                                                broadcastMessage(msg)
                                            }
                                        }
                                    }
                                    "TRANSFER_CANCEL" -> {
                                        val tid = obj.optString("transferId", "")
                                        val fname = obj.optString("fileName", "")
                                        Log.i("LanPerf", "WS received TRANSFER_CANCEL id=$tid file=$fname")
                                        LanTransferService.handleRemoteTransferCancel(tid, fname)
                                    }
                                    "FILES_UPDATED" -> {
                                        val pid = obj.optString("deviceId", wsPeerId)
                                        if (pid.isNotEmpty()) {
                                            LanTransferService.handleRemoteFilesUpdated(pid)
                                        }
                                    }
                                    "MARK_DOWNLOADED" -> {
                                        val fid = obj.optString("fileId", "")
                                        if (fid.isNotEmpty()) {
                                            TransferState.markFileDownloaded(fid)
                                            broadcastFilesUpdated()
                                        }
                                    }
                                    "PEER_OFFLINE" -> {
                                        val pid = obj.optString("deviceId", wsPeerId)
                                        val pname = obj.optString("name", wsPeerName)
                                        if (pid.isNotEmpty()) {
                                            val removed = TransferState.peers.remove(pid)
                                            TransferState.remoteFilesByPeer.remove(pid)
                                            closeIncomingPeerWs(pid)
                                            LanTransferClient.closePeerWs(pid)
                                            LanTransferClient.cancelPeerTransfers(pid)
                                            onPeerDisconnected(removed?.name ?: pname)
                                            TransferState.notifyChanged()
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        wsSessions.remove(this)
                        peerAppWsSessions.remove(this)
                        val pid = peerIdByWsSession.remove(this)
                        if (pid != null && peerAppWsByPeerId[pid] === this) {
                            peerAppWsByPeerId.remove(pid)
                        }
                        TransferState.connectedClientsCount = wsSessions.size
                        TransferState.notifyChanged()
                    }
                }
            }
        }
        server.start(wait = false)
        engine = server
        return port
    }

    fun stop() {
        wsSessions.clear()
        peerAppWsSessions.clear()
        peerAppWsByPeerId.clear()
        peerIdByWsSession.clear()
        TransferState.connectedClientsCount = 0
        val eng = engine
        engine = null
        val uploadsToClose = activeUploads.values.toList()
        activeUploads.clear()
        Thread {
            try { eng?.stop(200, 800) } catch (_: Exception) {}
            uploadsToClose.forEach {
                try { it.raf.close() } catch (_: Exception) {}
                try { it.tempFile.delete() } catch (_: Exception) {}
            }
            cleanupStagingFiles(forceAll = true)
        }.start()
    }

    fun broadcastFilesUpdated() {
        val payload = JSONObject().apply {
            put("type", "files_updated")
            put("files", buildFilesJson())
        }.toString()
        scope.launch {
            for (session in wsSessions) {
                if (session in peerAppWsSessions) {
                    val pid = peerIdByWsSession[session]
                    if (pid == null || TransferState.peers[pid]?.connected != true) continue
                }
                try {
                    session.send(Frame.Text(payload))
                } catch (_: Exception) {
                    wsSessions.remove(session)
                }
            }
        }
    }

    fun broadcastMessage(msg: TextMessageItem) {
        val payload = JSONObject().apply {
            put("type", "text")
            put("message", JSONObject().apply {
                put("id", msg.id)
                put("sender", msg.sender)
                put("text", msg.text)
                put("timestamp", msg.timestamp)
                put("isSelf", msg.isSelf)
            })
        }.toString()
        // Only broadcast to web/PC clients; App peers receive text via direct sendTextToPeer
        // This also guarantees PC -> PhoneA text never leaks out to PhoneB.
        broadcastToWebOnly(payload)
    }

    fun broadcastTransferProgress(prog: TransferProgress) {
        val payload = JSONObject().apply {
            put("type", "transfer_progress")
            put("progress", JSONObject().apply {
                put("id", prog.id)
                put("fileName", prog.fileName)
                put("bytesDone", prog.bytesDone)
                put("totalBytes", prog.totalBytes)
                put("speedBytesPerSec", prog.speedBytesPerSec)
                put("isUpload", prog.isUpload)
                put("finished", prog.finished)
            })
        }.toString()
        broadcastToWebOnly(payload)
    }

    fun broadcastTransferCancelledToWebOnly(transferId: String, fileName: String) {
        val payload = JSONObject().apply {
            put("type", "transfer_cancelled")
            put("id", transferId)
            put("fileName", fileName)
        }.toString()
        broadcastToWebOnly(payload)
    }

    private fun broadcastToWebOnly(text: String) {
        scope.launch {
            for (session in wsSessions) {
                if (session in peerAppWsSessions) continue
                try {
                    session.send(Frame.Text(text))
                } catch (_: Exception) {
                    wsSessions.remove(session)
                }
            }
        }
    }

    fun broadcastPeerOffline() {
        val payload = JSONObject().apply {
            put("type", "peer_offline")
            put("deviceId", TransferState.deviceId)
            put("name", TransferState.deviceName)
        }.toString()
        broadcastRaw(payload)
    }

    private fun broadcastRaw(text: String) {
        scope.launch {
            for (session in wsSessions) {
                try {
                    session.send(Frame.Text(text))
                } catch (_: Exception) {
                    wsSessions.remove(session)
                }
            }
        }
    }

    private val probePayload: ByteArray by lazy { ByteArray(256 * 1024) { 0x5A } }

    private fun checkPinHeader(call: ApplicationCall): Boolean {
        if (!TransferState.pinEnabled || TransferState.pinCode.isEmpty()) return true
        val pin = call.request.header("X-Pin") ?: call.request.queryParameters["pin"] ?: ""
        return pin == TransferState.pinCode
    }

    private suspend fun handleChunkedUpload(call: ApplicationCall, fileId: String) {
        val rawName = call.request.header("X-File-Name") ?: "file_${System.currentTimeMillis()}"
        val fileName = NetworkUtils.sanitizeFileName(
            try { URLDecoder.decode(rawName, "UTF-8") } catch (_: Exception) { rawName }
        )
        if (isRecentlyCancelled(fileId)) {
            call.respondText("Cancelled", ContentType.Text.Plain, HttpStatusCode.Conflict)
            return
        }
        val chunkIndex = call.request.header("X-Chunk-Index")?.toIntOrNull() ?: 0
        val totalChunks = (call.request.header("X-Total-Chunks")?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val totalSize = call.request.header("X-Total-Size")?.toLongOrNull() ?: 0L
        val chunkOffset = call.request.header("X-Chunk-Offset")?.toLongOrNull() ?: 0L
        val isDynamicRange = call.request.header("X-Dynamic-Range") == "1"
        val hdrRtt = call.request.header("X-Probe-Rtt")?.toIntOrNull() ?: -1
        val hdrLanes = call.request.header("X-Active-Lanes")?.toIntOrNull() ?: 0
        val hdrChunkMb = call.request.header("X-Chunk-Mb")?.toIntOrNull() ?: 0
        val hdrSplits = call.request.header("X-Split-Count")?.toIntOrNull() ?: 0
        val rawSender = call.request.header("X-Sender-Name") ?: "网页端"
        val senderName = try { URLDecoder.decode(rawSender, "UTF-8") } catch (_: Exception) { rawSender }

        val tracker = activeUploads.computeIfAbsent(fileId) {
            cleanupStagingFiles(forceAll = false)
            val partFile = File(stagingDir, "$fileId.part")
            val raf = RandomAccessFile(partFile, "rw")
            if ((totalChunks > 1 || isDynamicRange) && totalSize > 0) {
                try { raf.setLength(totalSize) } catch (_: Exception) {}
            }
            val initialDone = if (!isDynamicRange && totalChunks == 1 && chunkOffset > 0L) chunkOffset else 0L
            TransferState.updateTransfer(
                TransferProgress(fileId, fileName, initialDone, totalSize.coerceAtLeast(1L), 0L, isUpload = false, finished = false)
            )
            UploadTracker(partFile, raf, fileName, totalChunks, totalSize, senderName, dynamicRange = isDynamicRange, bytesWritten = AtomicLong(initialDone))
        }
        if (!isDynamicRange && totalChunks == 1 && chunkOffset > 0L) {
            tracker.bytesWritten.set(chunkOffset)
        }

        val chunkJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        if (chunkJob != null) {
            activeUploadJobs.computeIfAbsent(fileId) { CopyOnWriteArrayList() }.add(chunkJob)
        }
        val chunkStartMs = System.currentTimeMillis()
        val channel = call.request.receiveChannel()
        val fileChannel = tracker.raf.channel
        val directBufSize = NetworkUtils.chooseStreamBufferSize(appContext, channels = 4, forDirectBuffer = true)
        val buf = ByteBuffer.allocateDirect(directBufSize)
        var pos = chunkOffset
        var chunkBytes = 0L
        var netNs = 0L
        var diskNs = 0L
        try {
            while (!channel.isClosedForRead) {
                if (isRecentlyCancelled(fileId, fileName)) {
                    throw kotlinx.coroutines.CancellationException("已取消传输")
                }
                if (isPeerRecentlyDisconnected(senderName)) {
                    throw IllegalStateException("对方已断开连接")
                }
                buf.clear()
                val t0 = System.nanoTime()
                val read = channel.readAvailable(buf)
                val t1 = System.nanoTime()
                netNs += (t1 - t0)
                if (read <= 0) break
                buf.flip()
                val t2 = System.nanoTime()
                while (buf.hasRemaining()) {
                    val written = fileChannel.write(buf, pos)
                    pos += written
                }
                diskNs += (System.nanoTime() - t2)
                chunkBytes += read
                val totalDoneNow = tracker.bytesWritten.addAndGet(read.toLong())
                val now = System.currentTimeMillis()
                val prevUi = tracker.lastUiMs.get()
                if (now - prevUi >= 300L && tracker.lastUiMs.compareAndSet(prevUi, now)) {
                    val elapsedSec = ((now - tracker.startMs) / 1000.0).coerceAtLeast(0.1)
                    TransferState.updateTransfer(
                        TransferProgress(
                            id = fileId,
                            fileName = tracker.fileName,
                            bytesDone = totalDoneNow.coerceAtMost(tracker.totalSize.coerceAtLeast(totalDoneNow)),
                            totalBytes = tracker.totalSize.coerceAtLeast(totalDoneNow),
                            speedBytesPerSec = (totalDoneNow / elapsedSec).toLong(),
                            isUpload = false,
                            finished = false,
                            rttMs = hdrRtt,
                            activeLanes = hdrLanes,
                            chunkSizeMb = hdrChunkMb,
                            splitCount = hdrSplits
                        )
                    )
                }
            }
        } catch (e: Throwable) {
            if (isRecentlyCancelled(fileId)) {
                activeUploads.remove(fileId)
                try { tracker.raf.close() } catch (_: Exception) {}
                try { tracker.tempFile.delete() } catch (_: Exception) {}
                TransferState.activeTransfers.remove(fileId)
                TransferState.notifyChanged()
                call.respondText("Cancelled by receiver", ContentType.Text.Plain, HttpStatusCode.Conflict)
                return
            }
            // For dynamic-range / multi-chunk uploads, a single stalled chunk being aborted/split must NOT kill the whole file!
            if ((isDynamicRange || totalChunks > 1) && !isPeerRecentlyDisconnected(senderName)) {
                if (chunkBytes > 0L) tracker.bytesWritten.addAndGet(-chunkBytes)
                Log.w("LanPerf", "Chunk aborted/split offset=$chunkOffset bytes=$chunkBytes (keeping upload alive): ${e.message}")
                throw e
            }
            activeUploads.remove(fileId)
            try { tracker.raf.close() } catch (_: Exception) {}
            try { tracker.tempFile.delete() } catch (_: Exception) {}
            TransferState.updateTransfer(
                TransferProgress(
                    id = fileId,
                    fileName = tracker.fileName,
                    bytesDone = pos,
                    totalBytes = tracker.totalSize.coerceAtLeast(pos),
                    speedBytesPerSec = 0L,
                    isUpload = false,
                    finished = true,
                    error = "接收失败（连接已断开）"
                )
            )
            throw e
        } finally {
            if (chunkJob != null) activeUploadJobs[fileId]?.remove(chunkJob)
        }
        val expectedLen = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        val chunkMs = (System.currentTimeMillis() - chunkStartMs).coerceAtLeast(1L)
        Log.i(
            "LanPerf",
            "chunk=$chunkIndex/${if (isDynamicRange) "dyn" else totalChunks} off=$chunkOffset size=${chunkBytes / 1024}KB totalMs=$chunkMs netMs=${netNs / 1_000_000} diskMs=${diskNs / 1_000_000} rate=${String.format("%.1f", (chunkBytes / 1048576.0) / (chunkMs / 1000.0))}MB/s"
        )
        if (expectedLen != null && expectedLen > 0L && chunkBytes < expectedLen) {
            if (!isDynamicRange && totalChunks == 1) {
                activeUploads.remove(fileId)
                try { tracker.raf.close() } catch (_: Exception) {}
                try { tracker.tempFile.delete() } catch (_: Exception) {}
                TransferState.updateTransfer(
                    TransferProgress(
                        id = fileId,
                        fileName = tracker.fileName,
                        bytesDone = pos,
                        totalBytes = tracker.totalSize.coerceAtLeast(pos),
                        speedBytesPerSec = 0L,
                        isUpload = false,
                        finished = true,
                        error = "接收失败（连接已断开）"
                    )
                )
            } else {
                tracker.bytesWritten.addAndGet(-chunkBytes)
            }
            throw IllegalStateException("分片传输中断 ($chunkBytes/$expectedLen)")
        }

        tracker.receivedChunks.add(chunkIndex)
        val isComplete = if (isDynamicRange || tracker.totalSize > 0L) {
            tracker.recordRangeAndCheckComplete(chunkOffset, chunkOffset + chunkBytes)
        } else {
            tracker.receivedChunks.size >= tracker.totalChunks
        }
        val committed = tracker.committedBytes()
        if (committed > tracker.bytesWritten.get()) {
            tracker.bytesWritten.set(committed)
        }
        val totalDone = tracker.bytesWritten.get()
        val elapsedSec = ((System.currentTimeMillis() - tracker.startMs) / 1000.0).coerceAtLeast(0.1)
        val speed = (totalDone / elapsedSec).toLong()

        var completedItem: SharedFileItem? = null
        if (isComplete) {
            activeUploads.remove(fileId)
            try { tracker.raf.close() } catch (_: Exception) {}
            val saveStartMs = System.currentTimeMillis()
            val mime = NetworkUtils.guessMimeType(tracker.fileName)
            val (savedUri, savedPath) = NetworkUtils.saveFileToDownloads(appContext, tracker.tempFile, tracker.fileName, mime)
            val saveMs = System.currentTimeMillis() - saveStartMs
            val finalSize = tracker.tempFile.length()
            tracker.tempFile.delete()
            val totalUploadMs = (System.currentTimeMillis() - tracker.startMs).coerceAtLeast(1L)
            Log.i(
                "LanPerf",
                "DONE file=${tracker.fileName} size=${finalSize / 1048576}MB totalMs=$totalUploadMs mediaStoreCopyMs=$saveMs overallRate=${String.format("%.1f", (finalSize / 1048576.0) / (totalUploadMs / 1000.0))}MB/s"
            )
            val item = SharedFileItem(
                id = fileId,
                name = tracker.fileName,
                size = finalSize,
                mimeType = mime,
                uriString = savedUri.toString(),
                localPath = savedPath,
                fromDevice = tracker.senderName,
                isReceived = true
            )
            TransferState.addSharedFile(item)
            TransferState.updateTransfer(
                TransferProgress(
                    id = fileId,
                    fileName = tracker.fileName,
                    bytesDone = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = speed,
                    isUpload = false,
                    finished = true
                )
            )
            broadcastFilesUpdated()
            completedItem = item
        }

        val resp = JSONObject().apply {
            put("ok", true)
            put("completed", completedItem != null)
            if (completedItem != null) {
                put("fileId", completedItem.id)
            }
        }
        call.respondText(resp.toString(), ContentType.Application.Json)
    }

    private suspend fun handleMultipartUpload(call: ApplicationCall) {
        val multipart = call.receiveMultipart()
        val added = mutableListOf<SharedFileItem>()
        multipart.forEachPart { part ->
            if (part is PartData.FileItem) {
                val fileName = NetworkUtils.sanitizeFileName(part.originalFileName ?: "file_${System.currentTimeMillis()}")
                val fileId = UUID.randomUUID().toString().take(10)
                val temp = File(stagingDir, "$fileId.mp")
                part.streamProvider().use { input ->
                    temp.outputStream().use { out ->
                        input.copyTo(out, 256 * 1024)
                    }
                }
                val mime = NetworkUtils.guessMimeType(fileName)
                val (uri, path) = NetworkUtils.saveFileToDownloads(appContext, temp, fileName, mime)
                val size = temp.length()
                temp.delete()
                val item = SharedFileItem(
                    id = fileId,
                    name = fileName,
                    size = size,
                    mimeType = mime,
                    uriString = uri.toString(),
                    localPath = path,
                    fromDevice = "网页端",
                    isReceived = true
                )
                TransferState.addSharedFile(item)
                added.add(item)
            }
            part.dispose()
        }
        if (added.isNotEmpty()) broadcastFilesUpdated()
        call.respondText("""{"ok":true,"count":${added.size}}""", ContentType.Application.Json)
    }

    private fun openDirectInput(uri: Uri): Pair<java.io.InputStream, android.os.ParcelFileDescriptor?> {
        val pfd = try {
            appContext.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        }
        if (pfd != null) {
            return java.io.FileInputStream(pfd.fileDescriptor) to pfd
        }
        val stream = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("openInputStream returned null for $uri")
        return stream to null
    }

    private suspend fun streamFileResponse(call: ApplicationCall, item: SharedFileItem) {
        val startMs = System.currentTimeMillis()
        val uri = Uri.parse(item.uriString)
        val total = item.size.takeIf { it > 0 } ?: NetworkUtils.resolveUriMeta(appContext, uri).second.coerceAtLeast(0L)
        val rangeHeader = call.request.header(HttpHeaders.Range)
        val silentWs = call.request.header("X-Silent-Progress") == "1"
        Log.i("LanPerf", "DL START file=${item.name} total=$total range=$rangeHeader uri=$uri")
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, item.name).toString()
        )
        val contentType = try { ContentType.parse(item.mimeType) } catch (_: Exception) { ContentType.Application.OctetStream }

        val isAggregatedWebRange = rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0 && silentWs
        val dlId = if (isAggregatedWebRange) "dl_${item.id}" else "dl_${item.id}_${startMs}"
        val dlJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        if (dlJob != null) {
            activeDownloadJobs.computeIfAbsent(dlId) { item.name to CopyOnWriteArrayList() }.second.add(dlJob)
        }
        var sent = 0L
        var completedNormally = false
        try {
            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
                val spec = rangeHeader.removePrefix("bytes=").split("-")
                val start = spec.getOrNull(0)?.toLongOrNull() ?: 0L
                val end = (spec.getOrNull(1)?.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                if (start > end || start >= total) {
                    call.respondText("Range Not Satisfiable", ContentType.Text.Plain, HttpStatusCode.RequestedRangeNotSatisfiable)
                    return
                }
                val length = end - start + 1
                call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$total")
                val rangeTracker = if (isAggregatedWebRange) {
                    // Reset stale tracker if a new download starts from byte 0 after a previous one finished
                    if (start == 0L) {
                        activeWebRanges.entries.removeIf { (k, v) -> k == dlId && System.currentTimeMillis() - v.lastUiMs.get() > 3_000L }
                    }
                    activeWebRanges.computeIfAbsent(dlId) { WebRangeTracker(item.name, total) }
                } else null
                var lastUiMs = 0L
                var readNs = 0L
                var writeNs = 0L
                call.respondBytesWriter(contentType, HttpStatusCode.PartialContent, length) {
                    val (input, pfd) = openDirectInput(uri)
                    try {
                        input.use { inp ->
                            var skipped = 0L
                            while (skipped < start) {
                                val s = inp.skip(start - skipped)
                                if (s <= 0) break
                                skipped += s
                            }
                            val buf = ByteArray(NetworkUtils.chooseStreamBufferSize(appContext, channels = 4, forDirectBuffer = false))
                            var remaining = length
                            while (remaining > 0) {
                                if (isRecentlyCancelled(dlId)) throw kotlinx.coroutines.CancellationException("已取消发送")
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val t0 = System.nanoTime()
                                val read = inp.read(buf, 0, toRead)
                                val t1 = System.nanoTime()
                                readNs += (t1 - t0)
                                if (read == -1) break
                                val t2 = System.nanoTime()
                                writeFully(buf, 0, read)
                                writeNs += (System.nanoTime() - t2)
                                sent += read
                                remaining -= read
                                val now = System.currentTimeMillis()
                                if (rangeTracker != null) {
                                    val totalDone = rangeTracker.bytesSent.addAndGet(read.toLong())
                                    val prevUi = rangeTracker.lastUiMs.get()
                                    if (now - prevUi >= 300L && rangeTracker.lastUiMs.compareAndSet(prevUi, now)) {
                                        val sec = ((now - rangeTracker.startMs) / 1000.0).coerceAtLeast(0.1)
                                        val prog = TransferProgress(
                                            id = dlId,
                                            fileName = item.name,
                                            bytesDone = totalDone.coerceAtMost(total),
                                            totalBytes = total,
                                            speedBytesPerSec = (totalDone / sec).toLong(),
                                            isUpload = true,
                                            finished = false,
                                            targetLabel = "网页端"
                                        )
                                        TransferState.updateTransfer(prog)
                                    }
                                } else if (now - lastUiMs >= 300L) {
                                    lastUiMs = now
                                    val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                                    val prog = TransferProgress(
                                        id = dlId,
                                        fileName = item.name,
                                        bytesDone = start + sent,
                                        totalBytes = total,
                                        speedBytesPerSec = (sent / sec).toLong(),
                                        isUpload = true,
                                        finished = false,
                                        targetLabel = "网页端"
                                    )
                                    TransferState.updateTransfer(prog)
                                    if (!silentWs) broadcastTransferProgress(prog)
                                }
                            }
                        }
                    } finally {
                        try { pfd?.close() } catch (_: Exception) {}
                    }
                }
                completedNormally = true
                val ms = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                if (rangeTracker != null) {
                    val totalDone = rangeTracker.bytesSent.get()
                    if (totalDone >= total) {
                        activeWebRanges.remove(dlId, rangeTracker)
                        val aggSec = ((System.currentTimeMillis() - rangeTracker.startMs) / 1000.0).coerceAtLeast(0.1)
                        val doneProg = TransferProgress(
                            id = dlId,
                            fileName = item.name,
                            bytesDone = total,
                            totalBytes = total,
                            speedBytesPerSec = (totalDone / aggSec).toLong(),
                            isUpload = true,
                            finished = true,
                            targetLabel = "网页端"
                        )
                        TransferState.updateTransfer(doneProg)
                    }
                } else {
                    val speed = (sent / (ms / 1000.0)).toLong()
                    val doneProg = TransferProgress(dlId, item.name, start + sent, total, speed, isUpload = true, finished = true, targetLabel = "网页端")
                    TransferState.updateTransfer(doneProg)
                    if (!silentWs) broadcastTransferProgress(doneProg)
                    if (start + sent >= total) {
                        TransferState.markFileDownloaded(item.id)
                        broadcastFilesUpdated()
                    }
                }
                Log.i("LanPerf", "DL RANGE DONE file=${item.name} sent=$sent/$length ms=$ms readMs=${readNs / 1_000_000} writeMs=${writeNs / 1_000_000} rate=${String.format("%.1f", (sent / 1048576.0) / (ms / 1000.0))}MB/s")
            } else {
                var lastUiMs = 0L
                var readNs = 0L
                var writeNs = 0L
                call.respondBytesWriter(contentType, HttpStatusCode.OK, total.takeIf { it > 0 }) {
                    val (input, pfd) = openDirectInput(uri)
                    try {
                        input.use { inp ->
                            val buf = ByteArray(NetworkUtils.chooseStreamBufferSize(appContext, channels = 4, forDirectBuffer = false))
                            var read: Int
                            while (true) {
                                if (isRecentlyCancelled(dlId)) throw kotlinx.coroutines.CancellationException("已取消发送")
                                val t0 = System.nanoTime()
                                read = inp.read(buf)
                                val t1 = System.nanoTime()
                                readNs += (t1 - t0)
                                if (read == -1) break
                                val t2 = System.nanoTime()
                                writeFully(buf, 0, read)
                                writeNs += (System.nanoTime() - t2)
                                sent += read
                                val now = System.currentTimeMillis()
                                if (now - lastUiMs >= 300L) {
                                    lastUiMs = now
                                    val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                                    val prog = TransferProgress(
                                        id = dlId,
                                        fileName = item.name,
                                        bytesDone = sent,
                                        totalBytes = total.coerceAtLeast(sent),
                                        speedBytesPerSec = (sent / sec).toLong(),
                                        isUpload = true,
                                        finished = false,
                                        targetLabel = "网页端"
                                    )
                                    TransferState.updateTransfer(prog)
                                    broadcastTransferProgress(prog)
                                }
                            }
                        }
                    } finally {
                        try { pfd?.close() } catch (_: Exception) {}
                    }
                }
                completedNormally = true
                val ms = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val speed = (sent / (ms / 1000.0)).toLong()
                val doneProg = TransferProgress(dlId, item.name, sent, total.coerceAtLeast(sent), speed, isUpload = true, finished = true)
                TransferState.updateTransfer(doneProg)
                broadcastTransferProgress(doneProg)
                TransferState.markFileDownloaded(item.id)
                broadcastFilesUpdated()
                Log.i("LanPerf", "DL DONE file=${item.name} sent=$sent/$total ms=$ms readMs=${readNs / 1_000_000} writeMs=${writeNs / 1_000_000} rate=${String.format("%.1f", (sent / 1048576.0) / (ms / 1000.0))}MB/s")
            }
        } catch (e: Throwable) {
            if (!completedNormally) {
                val cancelProg = TransferProgress(dlId, item.name, sent, total.coerceAtLeast(sent), 0L, isUpload = true, finished = true)
                TransferState.updateTransfer(cancelProg)
                if (!silentWs) broadcastTransferProgress(cancelProg)
            }
            val ms = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            Log.e("LanPerf", "DL ERROR file=${item.name} ms=$ms err=${e.javaClass.simpleName}: ${e.message}", e)
            throw e
        } finally {
            if (dlJob != null) {
                val entry = activeDownloadJobs[dlId]
                entry?.second?.remove(dlJob)
                if (entry != null && entry.second.isEmpty()) {
                    activeDownloadJobs.remove(dlId, entry)
                }
            }
        }
    }

    private fun buildFilesJson(): JSONArray {
        val arr = JSONArray()
        for (f in TransferState.sharedFiles) {
            arr.put(JSONObject().apply {
                put("id", f.id)
                put("name", f.name)
                put("size", f.size)
                put("mimeType", f.mimeType)
                put("addedAt", f.addedAt)
                put("fromDevice", f.fromDevice)
                put("isReceived", f.isReceived)
                put("downloadCount", f.downloadCount)
            })
        }
        return arr
    }

    private fun buildMessagesJson(selfOnly: Boolean = false): JSONArray {
        val arr = JSONArray()
        for (m in TransferState.messages) {
            if (selfOnly) {
                if (!m.isSelf) continue
            } else {
                if (m.fromPeerApp) continue
            }
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("sender", m.sender)
                put("text", m.text)
                put("timestamp", m.timestamp)
                put("isSelf", m.isSelf)
            })
        }
        return arr
    }

    private fun findAvailablePort(preferred: Int): Int {
        for (p in preferred..(preferred + 20)) {
            try {
                ServerSocket(p).use { return p }
            } catch (_: Exception) {
            }
        }
        ServerSocket(0).use { return it.localPort }
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
