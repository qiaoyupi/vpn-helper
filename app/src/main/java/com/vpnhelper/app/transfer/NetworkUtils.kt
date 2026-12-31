package com.vpnhelper.app.transfer

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.vpnhelper.app.CertHelper
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class NicAddress(val iface: String, val ip: String, val priority: Int, val prefixLength: Int = 24)

object NetworkUtils {

    fun getLanIpv4Addresses(): List<NicAddress> {
        val list = mutableListOf<NicAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
                val name = nif.name.lowercase(Locale.ROOT)
                if (name.startsWith("tun") ||
                    name.startsWith("ppp") ||
                    name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("dummy") ||
                    name.startsWith("v4-rmnet")
                ) {
                    continue
                }
                val priority = when {
                    name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("eth") -> 1
                    name.startsWith("ap") || name.startsWith("softap") || name.startsWith("swlan") -> 2
                    name.startsWith("wlan") -> 3
                    name.startsWith("p2p") -> 4
                    else -> 5
                }
                for (ifAddr in nif.interfaceAddresses) {
                    val addr = ifAddr.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val prefix = ifAddr.networkPrefixLength.toInt().coerceIn(8, 30)
                        list.add(NicAddress(nif.name, ip, priority, prefix))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list.sortedBy { it.priority }
    }

    @Suppress("DEPRECATION")
    fun resolveCurrentWifiLabel(
        context: Context,
        capabilities: android.net.NetworkCapabilities? = null
    ): Pair<String, Boolean> {
        val appCtx = context.applicationContext
        val hasFineLoc = androidx.core.content.ContextCompat.checkSelfPermission(
            appCtx,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        var isWifiTransport = false
        var rawSsid: String? = null
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val caps = capabilities ?: cm?.getNetworkCapabilities(cm.activeNetwork)
            if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                isWifiTransport = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val wi = caps.transportInfo as? android.net.wifi.WifiInfo
                    rawSsid = wi?.ssid
                }
            }
            if (rawSsid.isNullOrBlank() || rawSsid == "<unknown ssid>") {
                val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                val wi = wm?.connectionInfo
                if (wi != null && wi.networkId != -1) {
                    isWifiTransport = true
                    rawSsid = wi.ssid
                }
            }
        } catch (_: Exception) {
        }

        val cleaned = rawSsid?.trim()?.removeSurrounding("\"")?.trim() ?: ""
        if (cleaned.isNotEmpty() && cleaned != "<unknown ssid>" && cleaned != "0x") {
            return "Wi-Fi · $cleaned" to false
        }
        if (isWifiTransport) {
            return "已连接 Wi-Fi" to !hasFineLoc
        }

        val primary = getLanIpv4Addresses().firstOrNull()
        if (primary != null) {
            val iface = primary.iface.lowercase(Locale.ROOT)
            return when {
                iface.startsWith("ap") || iface.startsWith("softap") || iface.startsWith("swlan") -> "个人热点" to false
                iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("eth") -> "USB / 有线网络" to false
                iface.startsWith("wlan") -> "已连接 Wi-Fi" to !hasFineLoc
                else -> "局域网 (${primary.iface})" to false
            }
        }
        return "未连接 Wi-Fi" to false
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    fun chooseTransferConcurrency(context: Context): Int {
        val rt = Runtime.getRuntime()
        val heapMax = rt.maxMemory().coerceAtLeast(1L)
        val heapAvail = (heapMax - (rt.totalMemory() - rt.freeMemory())).coerceAtLeast(0L)
        val heapFreeRatio = heapAvail.toDouble() / heapMax.toDouble()

        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val hasSysMem = if (am != null) { am.getMemoryInfo(memInfo); true } else false
        val sysTotal = if (hasSysMem) memInfo.totalMem.coerceAtLeast(1L) else 1L
        val sysHeadroom = if (hasSysMem) (memInfo.availMem - memInfo.threshold).coerceAtLeast(0L) else Long.MAX_VALUE
        val sysFreeRatio = if (hasSysMem) sysHeadroom.toDouble() / sysTotal.toDouble() else 1.0

        // Only throttle to 2 channels when system or JVM heap headroom is genuinely under pressure
        if ((hasSysMem && (memInfo.lowMemory || sysFreeRatio < 0.08)) || heapFreeRatio < 0.15) {
            return 2
        }
        return 4
    }

    /**
     * Dynamically compute per-channel buffer size from real-time free memory headroom
     * (system RAM above LMK threshold + JVM heap headroom), rather than fixed 1G/2G tiers.
     */
    fun chooseStreamBufferSize(
        context: Context,
        channels: Int = 4,
        forDirectBuffer: Boolean = false
    ): Int {
        val rt = Runtime.getRuntime()
        val heapMax = rt.maxMemory().coerceAtLeast(1L)
        val heapAvail = (heapMax - (rt.totalMemory() - rt.freeMemory())).coerceAtLeast(0L)
        val activeStreams = (TransferState.activeTransfers.size.coerceAtLeast(1) * channels.coerceAtLeast(1))

        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val hasSysMem = if (am != null) {
            am.getMemoryInfo(memInfo)
            true
        } else {
            false
        }

        val minBuf = 256 * 1024L
        if (hasSysMem && memInfo.lowMemory) {
            return minBuf.toInt()
        }

        val sysHeadroom = if (hasSysMem) (memInfo.availMem - memInfo.threshold).coerceAtLeast(0L) else 2048L * 1024 * 1024
        // DirectByteBuffer lives in native RAM (not Java heap), so budget scales with 0.5% of free system RAM headroom (cap 8MB/channel)
        val sysBudgetPerChannel = (sysHeadroom / 200L) / activeStreams
        val rawBytes = if (forDirectBuffer) {
            sysBudgetPerChannel.coerceIn(minBuf, 8L * 1024 * 1024)
        } else {
            // Heap ByteArray must respect both JVM heap headroom (6% budget) and system RAM headroom (0.5% budget), cap 4MB/channel
            val heapBudgetPerChannel = (heapAvail * 6L / 100L) / activeStreams
            minOf(sysBudgetPerChannel, heapBudgetPerChannel).coerceIn(minBuf, 4L * 1024 * 1024)
        }
        // Align down to 256KB step
        val step = 256 * 1024L
        return ((rawBytes / step) * step).coerceAtLeast(minBuf).toInt()
    }

    /**
     * Deterministic chunk size scaled by device total RAM so resumable chunk boundaries
     * stay consistent across reconnects while reducing HTTP request overhead on high-RAM phones.
     */
    fun chooseChunkSizeBytes(context: Context): Long {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val totalMem = if (am != null) { am.getMemoryInfo(memInfo); memInfo.totalMem } else 0L
        val gb = 1024L * 1024L * 1024L
        return when {
            totalMem >= 7 * gb -> 16L * 1024L * 1024L
            totalMem >= 4 * gb -> 8L * 1024L * 1024L
            else -> 4L * 1024L * 1024L
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 B/s"
        return "${formatBytes(bytesPerSec)}/s"
    }

    fun formatEta(remainingBytes: Long, bytesPerSec: Long): String {
        if (remainingBytes <= 0L || bytesPerSec <= 0L) return ""
        val sec = (remainingBytes / bytesPerSec).coerceAtLeast(1L)
        return when {
            sec < 60L -> "剩余 ${sec}s"
            sec < 3600L -> "剩余 ${sec / 60L}m${sec % 60L}s"
            else -> "剩余 ${sec / 3600L}h${(sec % 3600L) / 60L}m"
        }
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "apk") return "application/vnd.android.package-archive"
        if (ext == "cer" || ext == "crt" || ext == "pem") return "application/x-x509-ca-cert"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun resolveUriMeta(context: Context, uri: Uri): Triple<String, Long, String> {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        val mime = context.contentResolver.getType(uri) ?: guessMimeType(name)
        return Triple(name, size, mime)
    }

    fun saveFileToDownloads(context: Context, sourceFile: File, fileName: String, mimeType: String): Pair<Uri, String?> {
        val safeName = sanitizeFileName(fileName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/VPNHelper")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(sourceFile).use { input ->
                            input.copyTo(out, 256 * 1024)
                        }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return uri to "Download/VPNHelper/$safeName"
                } catch (_: Exception) {
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                }
            }
        }

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "VPNHelper")
        if (!dir.exists()) dir.mkdirs()
        var target = File(dir, safeName)
        if (target.exists()) {
            val base = safeName.substringBeforeLast('.', safeName)
            val ext = safeName.substringAfterLast('.', "")
            val suffix = System.currentTimeMillis().toString().takeLast(4)
            target = File(dir, if (ext.isNotEmpty()) "${base}_$suffix.$ext" else "${base}_$suffix")
        }
        FileInputStream(sourceFile).use { input ->
            target.outputStream().use { out ->
                input.copyTo(out, 256 * 1024)
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        return uri to target.absolutePath
    }

    fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "file_${System.currentTimeMillis()}" }
    }

    fun openReceivedFile(context: Context, item: SharedFileItem) {
        val uri = Uri.parse(item.uriString)
        val lower = item.name.lowercase(Locale.ROOT)
        if (lower.endsWith(".cer") || lower.endsWith(".pem") || lower.endsWith(".crt")) {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes != null && bytes.isNotEmpty()) {
                val intent = CertHelper.buildInstallIntent(bytes, item.name.substringBeforeLast('.'))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            }
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "打开 ${item.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun shareViaSystem(context: Context, items: List<SharedFileItem>) {
        if (items.isEmpty()) return
        val uris = ArrayList<Uri>(items.map { Uri.parse(it.uriString) })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = items.first().mimeType
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        context.startActivity(Intent.createChooser(intent, "系统快速分享 / 发送给附近设备").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
