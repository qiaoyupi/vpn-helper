package com.vpnhelper.app.transfer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure address-exchange BLE discovery:
 * Advertises only 10 bytes (IPv4 + Port + 4-byte deviceId prefix) via BLE Service Data.
 * Once a peer's IP:Port is heard over BLE, verification and all data transfers run 100% over Wi-Fi/LAN.
 */
class BleAddressDiscovery(private val context: Context) {

    companion object {
        // Custom 16-bit Service UUID 0xF8A1 for compact legacy BLE advertising (<= 31 bytes)
        private val SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("0000F8A1-0000-1000-8000-00805F9B34FB"))

        fun requiredPermissions(): Array<String> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        fun hasPermissions(context: Context): Boolean {
            return requiredPermissions().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun isBluetoothEnabled(context: Context): Boolean {
            val bm = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            return bm?.adapter?.isEnabled == true
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.w("LanPerf", "BleAddressDiscovery error: ${e.message}")
    })

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertising = false
    private var advertisePending = false
    private var scanning = false
    private var scanTimeoutJob: Job? = null
    private var lastAdvIp: String = ""
    private var lastAdvPort: Int = 0
    private val probedCache = ConcurrentHashMap<String, Long>()
    @Volatile private var running = false

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertisePending = false
            advertising = true
            Log.i("LanPerf", "BLE advertise started: $lastAdvIp:$lastAdvPort")
        }

        override fun onStartFailure(errorCode: Int) {
            advertisePending = false
            advertising = false
            Log.w("LanPerf", "BLE advertise failed: code=$errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            handleScanResult(result ?: return)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { handleScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            Log.w("LanPerf", "BLE scan failed: code=$errorCode")
        }
    }

    fun start(httpPort: Int) {
        running = true
        updateAdvertisement(httpPort)
        startTimedScan(durationMs = 12_000L)
    }

    fun refreshAddress(httpPort: Int) {
        if (!running) return
        updateAdvertisement(httpPort)
    }

    fun triggerScan(httpPort: Int, durationMs: Long = 10_000L) {
        if (!running) return
        if (!advertising) updateAdvertisement(httpPort)
        startTimedScan(durationMs)
    }

    fun stop() {
        running = false
        stopScan()
        stopAdvertise()
        probedCache.clear()
    }

    @SuppressLint("MissingPermission")
    private fun updateAdvertisement(httpPort: Int) {
        if (!hasPermissions(context)) return
        val adapter = getAdapter() ?: return
        if (!adapter.isEnabled) return
        val ip = TransferState.selectedIp ?: NetworkUtils.getLanIpv4Addresses().firstOrNull()?.ip ?: return
        if ((advertising || advertisePending) && ip == lastAdvIp && httpPort == lastAdvPort) return

        val payload = encodePayload(ip, httpPort, TransferState.deviceId) ?: return
        stopAdvertise()

        val adv = adapter.bluetoothLeAdvertiser ?: return
        advertiser = adv
        lastAdvIp = ip
        lastAdvPort = httpPort
        advertisePending = true

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(false)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(SERVICE_UUID)
            .addServiceData(SERVICE_UUID, payload)
            .build()

        try {
            adv.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Throwable) {
            Log.w("LanPerf", "BLE startAdvertising exception: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertise() {
        if (advertising || advertisePending) {
            try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        }
        advertisePending = false
        advertising = false
    }

    @SuppressLint("MissingPermission")
    private fun startTimedScan(durationMs: Long) {
        if (!hasPermissions(context)) return
        val adapter = getAdapter() ?: return
        if (!adapter.isEnabled) return
        val sc = adapter.bluetoothLeScanner ?: return

        stopScan()
        scanner = sc
        val filter = ScanFilter.Builder().setServiceUuid(SERVICE_UUID).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            sc.startScan(listOf(filter), settings, scanCallback)
            scanning = true
            Log.i("LanPerf", "BLE scan started (${durationMs}ms)")
            scanTimeoutJob = scope.launch {
                delay(durationMs)
                stopScan()
            }
        } catch (e: Throwable) {
            scanning = false
            Log.w("LanPerf", "BLE startScan exception: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        if (scanning) {
            try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        }
        scanning = false
    }

    private fun handleScanResult(result: ScanResult) {
        if (!running) return
        val record = result.scanRecord ?: return
        val data = record.getServiceData(SERVICE_UUID) ?: return
        if (data.size < 10) return

        val ip = "${data[0].toInt() and 0xFF}.${data[1].toInt() and 0xFF}.${data[2].toInt() and 0xFF}.${data[3].toInt() and 0xFF}"
        val port = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        if (port !in 1024..65535) return

        val idPrefix = String(data, 6, 4, Charsets.US_ASCII)
        val selfPrefix = TransferState.deviceId.padEnd(4, '0').take(4)
        if (idPrefix == selfPrefix) return
        if (ip in TransferState.localIps || ip == TransferState.selectedIp || ip == "127.0.0.1") return

        val key = "$ip:$port"
        val now = System.currentTimeMillis()
        val prev = probedCache[key] ?: 0L
        if (now - prev < 15_000L) return
        probedCache[key] = now

        Log.i("LanPerf", "BLE heard peer address=$key (idPrefix=$idPrefix), probing over LAN...")
        scope.launch {
            val peer = LanTransferClient.probePeer(ip, port)
            if (peer != null && peer.id != TransferState.deviceId && peer.ip !in TransferState.localIps) {
                val existing = TransferState.peers[peer.id]
                TransferState.peers[peer.id] = peer.copy(
                    source = if (existing?.connected == true) existing.source else PeerSource.BLE,
                    connected = existing?.connected == true,
                    pin = existing?.pin ?: ""
                )
                TransferState.notifyChanged()
                Log.i("LanPerf", "BLE discovered & verified LAN peer=${peer.name} at $key")
            }
        }
    }

    private fun encodePayload(ip: String, port: Int, deviceId: String): ByteArray? {
        val addr = try { InetAddress.getByName(ip) } catch (_: Exception) { null }
        if (addr !is Inet4Address) return null
        val ipBytes = addr.address
        if (ipBytes.size != 4) return null
        val out = ByteArray(10)
        System.arraycopy(ipBytes, 0, out, 0, 4)
        out[4] = ((port shr 8) and 0xFF).toByte()
        out[5] = (port and 0xFF).toByte()
        val idBytes = deviceId.padEnd(4, '0').take(4).toByteArray(Charsets.US_ASCII)
        System.arraycopy(idBytes, 0, out, 6, 4)
        return out
    }

    private fun getAdapter(): BluetoothAdapter? {
        val bm = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter
    }
}
