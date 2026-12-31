package com.vpnhelper.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.vpnhelper.app.transfer.LanTransferClient
import com.vpnhelper.app.transfer.LanTransferService
import com.vpnhelper.app.transfer.LanTransferTab
import com.vpnhelper.app.transfer.NetworkUtils
import com.vpnhelper.app.transfer.PeerDevice
import com.vpnhelper.app.transfer.SharedFileItem
import com.vpnhelper.app.transfer.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private var activeTab = 0 // 0 = 转发, 1 = 节点与分流
    private var preflightChecking = false
    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0

    private lateinit var rootFrame: FrameLayout
    private lateinit var scrollHost: ScrollView
    private lateinit var contentCol: LinearLayout
    private lateinit var dockBar: LinearLayout

    private var liveFlowView: TelemetryFlowView? = null
    private var liveDurationTv: TextView? = null
    private var liveActiveTv: TextView? = null
    private var liveQuicTv: TextView? = null
    private var liveFailTv: TextView? = null
    private var liveFailDot: View? = null
    private var lastRenderSignature: String = ""

    private val ioPool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("LanPerf", "MainActivity uiScope error", e)
    })
    private var pendingPeerSend: PeerDevice? = null
    private var pendingWifiDirectAction: (() -> Unit)? = null

    private val transferFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val peer = pendingPeerSend
        pendingPeerSend = null
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        if (peer != null) {
            uiScope.launch {
                for (uri in uris) {
                    LanTransferClient.sendUriToPeer(this@MainActivity, peer, uri)
                }
            }
        } else {
            val newUris = mutableListOf<Uri>()
            var skippedDup = 0
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                val (name, size, mime) = NetworkUtils.resolveUriMeta(this, uri)
                val safeSize = size.coerceAtLeast(0L)
                val uriStr = uri.toString()
                val alreadyShared = TransferState.sharedFiles.any {
                    !it.isReceived && (it.uriString == uriStr || (it.name == name && it.size == safeSize))
                }
                if (alreadyShared) {
                    skippedDup++
                    continue
                }
                newUris.add(uri)
                TransferState.addSharedFile(
                    SharedFileItem(
                        id = UUID.randomUUID().toString().take(10),
                        name = name,
                        size = safeSize,
                        mimeType = mime,
                        uriString = uriStr,
                        fromDevice = TransferState.deviceName,
                        isReceived = false
                    )
                )
            }
            if (skippedDup > 0) {
                toast(if (newUris.isEmpty()) "所选文件已在共享列表中" else "已跳过 $skippedDup 个重复共享的文件")
            }
            if (newUris.isNotEmpty()) {
                LanTransferService.broadcastFiles(this)
                val connectedPeers = TransferState.peers.values.filter { it.connected }
                if (connectedPeers.isNotEmpty()) {
                    uiScope.launch {
                        for (p in connectedPeers) {
                            for (uri in newUris) {
                                LanTransferClient.sendUriToPeer(this@MainActivity, p, uri)
                            }
                        }
                    }
                }
            }
        }
    }

    private val systemShareFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val items = uris.map { uri ->
            val (name, size, mime) = NetworkUtils.resolveUriMeta(this, uri)
            SharedFileItem(
                id = UUID.randomUUID().toString().take(10),
                name = name,
                size = size.coerceAtLeast(0L),
                mimeType = mime,
                uriString = uri.toString()
            )
        }
        NetworkUtils.shareViaSystem(this, items)
    }

    private var pendingPermCallback: (() -> Unit)? = null
    private var pendingPermHint: String = "请在应用权限设置中开启所需权限"
    private var permReqStartMs: Long = 0L

    private val unifiedPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val callback = pendingPermCallback
        val hint = pendingPermHint
        val elapsed = System.currentTimeMillis() - permReqStartMs
        pendingPermCallback = null
        val allGranted = result.isNotEmpty() && result.values.all { it }
        if (allGranted) {
            callback?.invoke()
            return@registerForActivityResult
        }
        val deniedPerms = result.filterValues { !it }.keys
        val blockedBySystem = elapsed < 350L || deniedPerms.any { !shouldShowRequestPermissionRationale(it) }
        toast(hint)
        if (blockedBySystem) {
            openAppPermissionSettings()
        }
    }

    private var blePermPrompted = false
    private val bleEnableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && TransferState.serverRunning) {
            LanTransferService.triggerScan(this)
        }
    }
    private val blePermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        val (wl, nl) = com.vpnhelper.app.transfer.NetworkUtils.resolveCurrentWifiLabel(this)
        TransferState.currentWifiLabel = wl
        TransferState.wifiNeedsLocationPerm = nl
        TransferState.notifyChanged()
        if (com.vpnhelper.app.transfer.BleAddressDiscovery.hasPermissions(this)) {
            if (!com.vpnhelper.app.transfer.BleAddressDiscovery.isBluetoothEnabled(this)) {
                try {
                    bleEnableLauncher.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: Exception) {
                }
            } else if (TransferState.serverRunning) {
                LanTransferService.triggerScan(this)
            }
        }
    }

    private fun requestBlePermsSoft() {
        val needed = LinkedHashSet<String>()
        com.vpnhelper.app.transfer.BleAddressDiscovery.requiredPermissions().forEach { perm ->
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                needed.add(perm)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            if (blePermPrompted) return
            blePermPrompted = true
            blePermLauncher.launch(needed.toTypedArray())
            return
        }
        if (!com.vpnhelper.app.transfer.BleAddressDiscovery.isBluetoothEnabled(this)) {
            if (blePermPrompted) return
            blePermPrompted = true
            try {
                bleEnableLauncher.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
            }
        }
    }

    private val wifiLocLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        val (wl, nl) = com.vpnhelper.app.transfer.NetworkUtils.resolveCurrentWifiLabel(this)
        TransferState.currentWifiLabel = wl
        TransferState.wifiNeedsLocationPerm = nl
        TransferState.notifyChanged()
    }

    private fun requestWifiLocationPerm() {
        wifiLocLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun openAppPermissionSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
        }
    }

    private fun ensureRuntimePermissions(perms: Array<String>, hint: String, onGranted: () -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            onGranted()
            return
        }
        pendingPermCallback = onGranted
        pendingPermHint = hint
        permReqStartMs = System.currentTimeMillis()
        unifiedPermLauncher.launch(missing.toTypedArray())
    }

    private val transferTab by lazy {
        LanTransferTab(
            activity = this,
            onPickFilesForShare = {
                pendingPeerSend = null
                transferFilePicker.launch(arrayOf("*/*"))
            },
            onPickFilesForPeer = { peer ->
                pendingPeerSend = peer
                transferFilePicker.launch(arrayOf("*/*"))
            },
            onPickFilesForSystemShare = {
                systemShareFilePicker.launch(arrayOf("*/*"))
            },
            onRequestWifiDirectPerms = { action ->
                val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                } else {
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                }
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "请在权限设置中开启“附近设备”权限"
                } else {
                    "请在权限设置中开启“位置信息”权限"
                }
                ensureRuntimePermissions(perms, hint, action)
            },
            onRequestCameraPerm = { action ->
                ensureRuntimePermissions(
                    arrayOf(Manifest.permission.CAMERA),
                    "请在权限设置中开启“相机”权限以扫描快传二维码",
                    action
                )
            },
            onRequestBlePermsSoft = {
                requestBlePermsSoft()
            },
            onRequestWifiLocationPerm = {
                requestWifiLocationPerm()
            }
        )
    }

    private val listener = Runnable { renderIfNeeded() }
    private val ticker = object : Runnable {
        override fun run() {
            if (AppState.vpnRunning && activeTab == 0) updateLiveStats()
            main.postDelayed(this, 1000)
        }
    }

    private val vpnLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            startVpnAndProbe()
        } else {
            toast("未授予 VPN 权限")
        }
    }

    private var pendingExportCertBytes: ByteArray? = null
    private var pendingExportCertAlias: String = "Charles-CA"
    private var pendingExportCertFileName: String = "charles-ca.pem"

    private val certExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val bytes = pendingExportCertBytes
        val fileName = pendingExportCertFileName
        pendingExportCertBytes = null
        if (uri == null || bytes == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法写入目标文件")
            CertHelper.recordExportedCertUri(this, fileName, uri)
            AlertDialog.Builder(this)
                .setTitle("证书已导出")
                .setMessage("已保存 $pendingExportCertAlias 证书文件（$fileName）。\n\n请在系统“安全 › 加密与凭据 › 安装证书 › CA 证书”中选择刚刚导出的文件完成安装。")
                .setPositiveButton("打开系统安全设置") { _, _ -> openSecuritySettings() }
                .setNegativeButton("关闭", null)
                .show()
        } catch (e: Exception) {
            toast("导出证书失败：${e.message}")
        }
    }

    private val certPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                toast("读取证书文件失败")
                return@registerForActivityResult
            }
            startActivity(CertHelper.buildInstallIntent(bytes, "VPNHelper-CA"))
        } catch (e: Exception) {
            toast("安装证书失败：${e.message}")
        }
    }

    private val appListPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            openAppPickerDialogInternal()
        } else {
            AlertDialog.Builder(this)
                .setTitle("需要“获取应用列表”权限")
                .setMessage("系统默认限制读取已安装应用。请在应用权限管理中开启“获取应用列表”后再选择分应用抓包。")
                .setPositiveButton("去开启权限") { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private val overlayPermLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(this)) {
            AppState.settings.overlayEnabled = true
            OverlayService.sync(this)
            toast("已开启悬浮球")
        }
        render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.settings.darkTheme = false
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 201)
        }

        rootFrame = FrameLayout(this)
        scrollHost = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        contentCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollHost.addView(contentCol, ViewGroup.LayoutParams(-1, -2))

        dockBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rootFrame.addView(scrollHost, FrameLayout.LayoutParams(-1, -1))
        rootFrame.addView(
            dockBar,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        setContentView(rootFrame)

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val changed = bars.top != insetTop || bars.bottom != insetBottom || bars.left != insetLeft || bars.right != insetRight
            insetTop = bars.top
            insetBottom = bars.bottom
            insetLeft = bars.left
            insetRight = bars.right
            scrollHost.setPadding(0, 0, 0, ime.bottom)
            if (changed) render()
            insets
        }

        AppState.listen(listener)
        TransferState.listen(listener)
        OverlayService.sync(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        val (wl, nl) = com.vpnhelper.app.transfer.NetworkUtils.resolveCurrentWifiLabel(this)
        TransferState.currentWifiLabel = wl
        TransferState.wifiNeedsLocationPerm = nl
        main.post(ticker)
        render()
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        AppState.unlisten(listener)
        TransferState.unlisten(listener)
        transferTab.release()
        main.removeCallbacksAndMessages(null)
        ioPool.shutdownNow()
        super.onDestroy()
    }

    private fun currentSignature(): String {
        val s = AppState.settings
        val p = s.activeProfile()
        return listOf(
            activeTab, insetTop, insetBottom, insetLeft, insetRight,
            s.darkTheme, AppState.vpnRunning, AppState.probingProfileId,
            p.id, p.name, p.host, p.port, p.mode, p.healthy, p.latencyText, p.hasAuth,
            s.profiles.size, s.sniSniff, s.blockQuic, s.scope, s.selectedPackages.size, s.bypassRules.size
        ).joinToString("|")
    }

    private fun renderIfNeeded() {
        transferTab.checkPendingConnectDialog()
        if (activeTab == 1 && currentFocus is EditText) {
            return
        }
        val sig = currentSignature()
        if (sig == lastRenderSignature && activeTab == 0 && liveFlowView != null) {
            updateLiveStats()
        } else {
            render()
        }
    }

    private fun updateLiveStats() {
        if (AppState.vpnRunning) {
            liveDurationTv?.text = formatDuration(System.currentTimeMillis() - AppState.vpnStartMs)
        }
        liveActiveTv?.text = AppState.activeConnections.get().toString()
        liveQuicTv?.text = AppState.blockedQuicCount.get().toString()
        val fails = AppState.failCount.get()
        liveFailTv?.text = fails.toString()
        liveFailDot?.visibility = if (fails > 0) View.VISIBLE else View.GONE
    }

    private fun render() {
        lastRenderSignature = currentSignature()
        liveFlowView = null
        liveDurationTv = null
        liveActiveTv = null
        liveQuicTv = null
        liveFailTv = null
        liveFailDot = null

        val prevScrollY = scrollHost.scrollY
        val t = UiTheme(this, false)
        WindowInsetsControllerCompat(window, rootFrame).apply {
            isAppearanceLightStatusBars = !t.dark
            isAppearanceLightNavigationBars = !t.dark
        }
        rootFrame.setBackgroundColor(t.bg)

        contentCol.removeAllViews()
        if (activeTab == 1) {
            // V9 Scheme A: frameless edge-to-edge layout
            contentCol.setPadding(
                insetLeft,
                insetTop + t.dp(4),
                insetRight,
                insetBottom + t.dp(88)
            )
        } else {
            val pad = t.dp(14)
            contentCol.setPadding(
                pad + insetLeft,
                insetTop + t.dp(10),
                pad + insetRight,
                insetBottom + t.dp(88)
            )
        }

        when (activeTab) {
            0 -> renderTunnelTab(t)
            1 -> transferTab.render(t, contentCol)
            else -> renderRoutesTab(t)
        }
        if (activeTab == 1 && TransferState.serverRunning) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        renderDock(t)
        scrollHost.post { scrollHost.scrollTo(0, prevScrollY) }
    }

    // -------------------------------------------------------------------------
    // Tab 1: 转发（V5 真正状态融合：无"转发中/未连接"字样，分拣闸机动态即状态）
    // -------------------------------------------------------------------------
    private fun renderTunnelTab(t: UiTheme) {
        val settings = AppState.settings
        val active = settings.activeProfile()
        val running = AppState.vpnRunning

        // 1) Topbar: 抓包助手 + QR + Settings (44dp hit targets)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(2), t.dp(2), t.dp(2), t.dp(4))
        }
        topBar.addView(TextView(this).apply {
            text = "抓包助手"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(vectorIconBtn(t, R.drawable.ic_settings, "工具与设置") {
            openToolsDialog()
        }, LinearLayout.LayoutParams(t.dp(44), t.dp(44)))
        contentCol.addView(topBar, marginBottom(t, 12))

        // 2) Unified Node Slab (static subtle emerald border tint when active, zero top-edge sweep)
        val activeStroke = Color.argb(
            if (t.dark) 62 else 74,
            Color.red(t.green),
            Color.green(t.green),
            Color.blue(t.green)
        )
        val nodeSlab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (running) t.box(t.surface, 20, activeStroke, 1) else t.box(t.surface, 20)
            if (!t.dark) elevation = t.dp(2).toFloat()
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(14))
        }

        // Row 1: Node name (+ optional 鉴权 tag) | duration | 切换 (vector chevron)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { openProfilePickerDialog() }
        }
        nameWrap.addView(TextView(this).apply {
            text = active.name
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        if (active.hasAuth) {
            nameWrap.addView(TextView(this).apply {
                text = "鉴权"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.blue)
                background = t.box(t.blueBg, 6)
                setPadding(t.dp(6), t.dp(2), t.dp(6), t.dp(2))
            }, marginStart(t, 6))
        }
        val switchBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = t.rippleTransparent(8)
            setPadding(t.dp(8), t.dp(4), t.dp(4), t.dp(4))
            setOnClickListener { openProfilePickerDialog() }
            addView(TextView(this@MainActivity).apply {
                text = "切换"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink3)
            })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(t.ink3)
            }, LinearLayout.LayoutParams(t.dp(13), t.dp(13)).apply {
                marginStart = t.dp(2)
            })
        }
        row1.addView(nameWrap, LinearLayout.LayoutParams(0, -2, 1f))
        if (running) {
            val durTv = TextView(this).apply {
                text = formatDuration(System.currentTimeMillis() - AppState.vpnStartMs)
                textSize = 11.5f
                isSingleLine = true
                gravity = Gravity.CENTER
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(t.greenInk)
            }
            liveDurationTv = durTv
            row1.addView(durTv, marginStart(t, 8))
        }
        row1.addView(switchBtn, marginStart(t, 8))
        nodeSlab.addView(row1, marginBottom(t, 6))

        // Row 2: Bold 20sp monospace host:port + tappable latency chip on same baseline
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val endpointTv = TextView(this).apply {
            text = "${active.host}:${active.port}"
            textSize = 20f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(t.ink1)
            setOnClickListener { openProfilePickerDialog() }
        }

        val isProbing = AppState.probingProfileId == active.id
        val hasProbeError = !active.healthy && !AppState.probeErrors[active.id].isNullOrBlank()
        val isTestedOk = active.healthy && active.latencyText != "未检测" && (running || AppState.probeErrors.isEmpty() && active.latencyText.endsWith("ms"))
        val chipText = when {
            isProbing -> "测通中…"
            hasProbeError -> "异常"
            isTestedOk -> active.latencyText
            else -> "测连通"
        }
        val chipFg = when {
            isProbing -> t.blue
            hasProbeError -> t.red
            isTestedOk -> t.greenInk
            else -> t.ink2
        }
        val chipBg = when {
            isProbing -> t.blueBg
            hasProbeError -> t.redBg
            isTestedOk -> t.greenBg
            else -> t.well
        }
        val latencyChip = TextView(this).apply {
            text = chipText
            textSize = 12f
            isSingleLine = true
            gravity = Gravity.CENTER
            minHeight = t.dp(30)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(chipFg)
            background = t.rippleBox(chipBg, 10)
            setPadding(t.dp(10), t.dp(4), t.dp(10), t.dp(4))
            setOnClickListener { runProbe(active, showDialog = false) }
        }
        t.attachPressFeedback(latencyChip, 0.95f)

        row2.addView(endpointTv, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(latencyChip, marginStart(t, 10))
        nodeSlab.addView(row2, marginBottom(t, 12))

        // Row 3: Embedded TelemetryFlowView (Locked Concept B · 抓包分拣闸机)
        val scopeLabel = if (settings.scope == ProxyScope.GLOBAL) "全局" else "${settings.selectedPackages.size} App"
        val flowView = TelemetryFlowView(
            context = this,
            dark = t.dark,
            active = running,
            sniOn = settings.sniSniff,
            blockQuic = settings.blockQuic,
            leftLabel = scopeLabel,
            rightLabel = "${active.mode.shortLabel} :${active.port}"
        )
        liveFlowView = flowView
        nodeSlab.addView(flowView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(12) })

        // Hairline divider
        nodeSlab.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1).apply {
            bottomMargin = t.dp(11)
        })

        // Row 4: HTTP | SOCKS5 | TCP sliding segmented control + right-aligned 编辑 button
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeEntries = ProxyMode.entries
        val currentModeIdx = modeEntries.indexOf(active.mode).coerceAtLeast(0)
        val modeSeg = buildSlidingSegment(
            t = t,
            labels = modeEntries.map { it.shortLabel },
            selectedIdx = currentModeIdx,
            activeColor = t.ink1
        ) { idx ->
            val targetMode = modeEntries[idx]
            if (active.mode != targetMode) {
                settings.upsertProfile(active.copy(mode = targetMode))
                ProxyVpnService.restartIfRunning(this)
                render()
            }
        }

        val editBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = t.rippleTransparent(10)
            setPadding(t.dp(10), t.dp(8), t.dp(8), t.dp(8))
            setOnClickListener { openProfileEditor(active) }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_edit)
                setColorFilter(t.ink2)
            }, LinearLayout.LayoutParams(t.dp(14), t.dp(14)).apply { marginEnd = t.dp(4) })
            addView(TextView(this@MainActivity).apply {
                text = "编辑"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink2)
            })
        }
        t.attachPressFeedback(editBtn, 0.96f)

        row4.addView(modeSeg, LinearLayout.LayoutParams(0, -2, 1f))
        row4.addView(editBtn, marginStart(t, 8))
        nodeSlab.addView(row4)

        contentCol.addView(nodeSlab, marginBottom(t, 14))

        // 3) Full-Width Primary Relay Switch (52dp, 16dp radius)
        val powerBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = t.rippleBox(if (running) t.redBg else t.ink1, 16)
            if (!t.dark && !running) elevation = t.dp(2).toFloat()
            setOnClickListener { toggleVpn() }
        }
        t.attachPressFeedback(powerBtn, 0.97f, haptic = true)
        powerBtn.addView(ImageView(this).apply {
            setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
            setColorFilter(if (running) t.red else t.bg)
        }, LinearLayout.LayoutParams(t.dp(18), t.dp(18)).apply { marginEnd = t.dp(8) })
        powerBtn.addView(TextView(this).apply {
            text = when {
                running -> "停止流量转发"
                preflightChecking -> "启动前检查中…"
                else -> "启动流量转发"
            }
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (running) t.red else t.bg)
        })
        contentCol.addView(powerBtn, LinearLayout.LayoutParams(-1, t.dp(52)).apply { bottomMargin = t.dp(14) })

        // 4) Borderless 3-Column Metrics Card (活跃连接 | 拦截 QUIC | 异常诊断)
        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.surface, 16)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(0, t.dp(14), 0, t.dp(14))
            setOnClickListener { openDiagDialog() }
        }
        val activeCell = metricCell(t, AppState.activeConnections.get().toString(), "活跃连接", t.ink1, showDot = false)
        val quicCell = metricCell(t, AppState.blockedQuicCount.get().toString(), "拦截 QUIC", t.ink1, showDot = false)
        val fails = AppState.failCount.get()
        val failCell = metricCell(t, fails.toString(), "异常诊断", if (fails > 0) t.red else t.ink1, showDot = true, dotVisible = fails > 0)

        liveActiveTv = activeCell.first
        liveQuicTv = quicCell.first
        liveFailTv = failCell.first
        liveFailDot = failCell.second

        metrics.addView(activeCell.third, LinearLayout.LayoutParams(0, -2, 1f))
        metrics.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(1, t.dp(28)))
        metrics.addView(quicCell.third, LinearLayout.LayoutParams(0, -2, 1f))
        metrics.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(1, t.dp(28)))
        metrics.addView(failCell.third, LinearLayout.LayoutParams(0, -2, 1f))
        contentCol.addView(metrics, marginBottom(t, if (hasProbeError) 12 else 10))

        // V6 In-page persistent error notice-bar (only shown after Start/Probe fails in this session)
        if (hasProbeError) {
            val hostPort = "${active.host}:${active.port}"
            val reason = AppState.probeErrors[active.id]
            val fullMsg = if (!reason.isNullOrBlank()) {
                "无法连通 $hostPort · $reason"
            } else {
                "无法连通 $hostPort，请检查电脑端代理与防火墙。"
            }
            val sp = android.text.SpannableStringBuilder(fullMsg).apply {
                val start = fullMsg.indexOf(hostPort)
                if (start >= 0) {
                    setSpan(
                        android.text.style.StyleSpan(Typeface.BOLD),
                        start,
                        start + hostPort.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            val noticeBorder = Color.parseColor(if (t.dark) "#47EF4444" else "#47DC2626")
            val noticeBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = t.rippleBox(t.redBg, 12, noticeBorder, 1)
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
                setOnClickListener { runProbe(active, showDialog = false) }
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_alert)
                    setColorFilter(t.red)
                }, LinearLayout.LayoutParams(t.dp(16), t.dp(16)).apply {
                    marginEnd = t.dp(8)
                })
                addView(TextView(this@MainActivity).apply {
                    text = sp
                    textSize = 12f
                    setLineSpacing(t.dp(3).toFloat(), 1f)
                    setTextColor(t.redInk)
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            t.attachPressFeedback(noticeBar, 0.985f)
            contentCol.addView(noticeBar, marginBottom(t, 10))
        }

        contentCol.addView(TextView(this).apply {
            text = "请求明细请在电脑端抓包工具查看 · 手机端仅保留内存诊断缓冲"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
            setPadding(0, t.dp(4), 0, t.dp(8))
        })
    }

    // -------------------------------------------------------------------------
    // Tab 2: 节点与分流（保留 V4 结构，精修 V5 细节）
    // -------------------------------------------------------------------------
    private fun renderRoutesTab(t: UiTheme) {
        val settings = AppState.settings
        val active = settings.activeProfile()

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(2), t.dp(2), t.dp(2), t.dp(4))
        }
        topBar.addView(TextView(this).apply {
            text = "节点与分流"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(vectorIconBtn(t, R.drawable.ic_plus, "新增代理节点") { openProfileEditor(null) })
        contentCol.addView(topBar, marginBottom(t, 12))

        // Section 1: 代理节点 · N (no helper text, single ic_edit button, no red Delete button on rows)
        val profCard = sectionCard(t, "代理节点 · ${settings.profiles.size}")
        val selStroke = Color.argb(if (t.dark) 62 else 74, Color.red(t.green), Color.green(t.green), Color.blue(t.green))
        settings.profiles.forEach { p ->
            val isSel = p.id == active.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (isSel) t.rippleBox(t.greenTint, 12, selStroke, 1) else t.rippleBox(t.well, 12)
                setPadding(t.dp(12), t.dp(11), t.dp(8), t.dp(11))
                setOnClickListener {
                    if (!isSel) {
                        settings.activeProfileId = p.id
                        ProxyVpnService.restartIfRunning(this@MainActivity)
                        render()
                    }
                }
            }
            row.addView(View(this).apply {
                background = t.oval(if (isSel) t.green else t.ink3)
            }, LinearLayout.LayoutParams(t.dp(8), t.dp(8)).apply { marginEnd = t.dp(10) })

            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(this).apply {
                text = p.name
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            if (p.hasAuth) {
                titleRow.addView(TextView(this).apply {
                    text = "鉴权"
                    textSize = 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.blue)
                    background = t.box(t.blueBg, 5)
                    setPadding(t.dp(5), t.dp(1), t.dp(5), t.dp(1))
                }, marginStart(t, 6))
            }
            info.addView(titleRow)
            info.addView(TextView(this).apply {
                text = "${p.mode.shortLabel} · ${p.host}:${p.port}"
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.MONOSPACE
                setTextColor(t.ink3)
            }, marginTop(t, 2))
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

            // Monospace latency indicator
            val latText = if (p.latencyText == "未检测") "—" else p.latencyText
            val latColor = when {
                !p.healthy -> t.red
                p.latencyText != "未检测" -> t.greenInk
                else -> t.ink3
            }
            row.addView(TextView(this).apply {
                text = latText
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(latColor)
            }, marginStart(t, 6))

            // Single edit icon button
            val editIcon = FrameLayout(this).apply {
                contentDescription = "编辑节点 ${p.name}"
                background = t.rippleOval(Color.TRANSPARENT)
                setOnClickListener { openProfileEditor(p) }
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_edit)
                    setColorFilter(t.ink2)
                }, FrameLayout.LayoutParams(t.dp(17), t.dp(17), Gravity.CENTER))
            }
            row.addView(editIcon, LinearLayout.LayoutParams(t.dp(36), t.dp(36)).apply { marginStart = t.dp(4) })

            profCard.addView(row, marginTopFull(t, 8))
        }
        contentCol.addView(profCard, marginBottom(t, 12))

        // Section 2: 代理范围 (sliding segmented control + inline selected apps with quiet × remove)
        val scopeCard = sectionCard(t, "代理范围")
        val isGlobal = settings.scope == ProxyScope.GLOBAL
        val scopeLabels = listOf(
            "全局接管",
            if (settings.selectedPackages.isEmpty()) "分应用代理" else "分应用 (${settings.selectedPackages.size})"
        )
        val scopeSeg = buildSlidingSegment(
            t = t,
            labels = scopeLabels,
            selectedIdx = if (isGlobal) 0 else 1,
            activeColor = if (isGlobal) t.ink1 else t.blue
        ) { idx ->
            if (idx == 0) {
                if (!isGlobal) {
                    settings.scope = ProxyScope.GLOBAL
                    ProxyVpnService.restartIfRunning(this)
                    render()
                }
            } else {
                if (settings.selectedPackages.isEmpty()) {
                    openAppPickerDialog()
                } else if (isGlobal) {
                    settings.scope = ProxyScope.SELECTED
                    ProxyVpnService.restartIfRunning(this)
                    render()
                }
            }
        }
        scopeCard.addView(scopeSeg, marginTopFull(t, 10))

        if (isGlobal) {
            scopeCard.addView(TextView(this).apply {
                text = "当前接管手机全部应用流量（已自动排除抓包助手防回环）；切换到“分应用代理”可仅抓指定 App。"
                textSize = 12f
                setTextColor(t.ink3)
            }, marginTopFull(t, 10))
        } else {
            val pm = packageManager
            val iconSz = t.dp(28)
            val pkgs = settings.selectedPackages.sorted()
            if (pkgs.isEmpty()) {
                scopeCard.addView(TextView(this).apply {
                    text = "暂未勾选任何应用，点击下方按钮从列表选择"
                    textSize = 12f
                    setTextColor(t.ink3)
                }, marginTopFull(t, 10))
            } else {
                pkgs.forEach { pkg ->
                    val label = try {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    } catch (_: Exception) { pkg }
                    val appRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = t.box(t.well, 10)
                        setPadding(t.dp(10), t.dp(8), t.dp(6), t.dp(8))
                    }
                    val iv = ImageView(this).apply {
                        try { setImageDrawable(pm.getApplicationIcon(pkg)) } catch (_: Exception) {}
                    }
                    val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    textCol.addView(TextView(this).apply {
                        text = label
                        textSize = 13f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.ink1)
                    })
                    textCol.addView(TextView(this).apply {
                        text = pkg
                        textSize = 10.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(t.ink3)
                    })
                    val removeBtn = FrameLayout(this).apply {
                        contentDescription = "移除 $label"
                        background = t.rippleOval(Color.TRANSPARENT)
                        setOnClickListener {
                            val next = settings.selectedPackages.toMutableSet().apply { remove(pkg) }
                            settings.selectedPackages = next
                            if (next.isEmpty()) settings.scope = ProxyScope.GLOBAL
                            ProxyVpnService.restartIfRunning(this@MainActivity)
                            render()
                        }
                        addView(ImageView(this@MainActivity).apply {
                            setImageResource(R.drawable.ic_close)
                            setColorFilter(t.ink3)
                        }, FrameLayout.LayoutParams(t.dp(15), t.dp(15), Gravity.CENTER))
                    }
                    appRow.addView(iv, LinearLayout.LayoutParams(iconSz, iconSz).apply { marginEnd = t.dp(10) })
                    appRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                    appRow.addView(removeBtn, LinearLayout.LayoutParams(t.dp(34), t.dp(34)))
                    scopeCard.addView(appRow, marginTopFull(t, 7))
                }
            }
            val manageBtn = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = t.rippleBox(t.blueBg, 10)
                setPadding(0, t.dp(11), 0, t.dp(11))
                setOnClickListener { openAppPickerDialog() }
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_plus)
                    setColorFilter(t.blue)
                }, LinearLayout.LayoutParams(t.dp(14), t.dp(14)).apply {
                    marginEnd = t.dp(5)
                })
                addView(TextView(this@MainActivity).apply {
                    text = "添加 / 管理抓包应用"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.blue)
                })
            }
            scopeCard.addView(manageBtn, marginTopFull(t, 10))
        }
        contentCol.addView(scopeCard, marginBottom(t, 12))

        // Section 3: 直连绕过名单 · N 条 + top-right 编辑 › + wrapped monospace chips
        val bypassCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 18)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16))
        }
        val bypassHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bypassHead.addView(TextView(this).apply {
            text = "直连绕过名单 · ${settings.bypassRules.size} 条"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        bypassHead.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleTransparent(8)
            setPadding(t.dp(8), t.dp(4), t.dp(4), t.dp(4))
            setOnClickListener { openBypassEditor() }
            addView(TextView(this@MainActivity).apply {
                text = "编辑"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.blue)
            })
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_chevron_right)
                setColorFilter(t.blue)
            }, LinearLayout.LayoutParams(t.dp(14), t.dp(14)).apply {
                marginStart = t.dp(2)
            })
        })
        bypassCard.addView(bypassHead)

        if (settings.bypassRules.isEmpty()) {
            bypassCard.addView(TextView(this).apply {
                text = "暂无绕过规则，点击右上角“编辑”添加"
                textSize = 12f
                setTextColor(t.ink3)
            }, marginTopFull(t, 10))
        } else {
            val flow = FlowChipLayout(this, t.dp(6), t.dp(6))
            settings.bypassRules.forEach { rule ->
                flow.addView(TextView(this).apply {
                    text = rule
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(t.ink2)
                    background = t.box(t.well, 8)
                    setPadding(t.dp(9), t.dp(5), t.dp(9), t.dp(5))
                })
            }
            bypassCard.addView(flow, marginTopFull(t, 10))
        }
        contentCol.addView(bypassCard)
    }

    // -------------------------------------------------------------------------
    // Floating Capsule 2-Tab Navigation Dock
    // -------------------------------------------------------------------------
    private fun renderDock(t: UiTheme) {
        dockBar.removeAllViews()
        dockBar.background = t.box(t.surface, 28, t.lineStrong, 1)
        dockBar.elevation = t.dp(if (t.dark) 8 else 10).toFloat()
        dockBar.setPadding(t.dp(5), t.dp(5), t.dp(5), t.dp(5))
        (dockBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = insetBottom + t.dp(12)
            dockBar.layoutParams = lp
        }

        listOf(
            Triple(0, "隧道", R.drawable.ic_pulse),
            Triple(2, "节点分流", R.drawable.ic_nodes),
            Triple(1, "快传", R.drawable.ic_swap)
        ).forEachIndexed { i, (idx, label, iconRes) ->
            val active = activeTab == idx
            val tabPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumWidth = t.dp(92)
                background = if (active) t.rippleBox(t.greenBg, 22) else t.rippleTransparent(22)
                setPadding(t.dp(14), t.dp(10), t.dp(14), t.dp(10))
                setOnClickListener {
                    if (activeTab != idx) {
                        activeTab = idx
                        render()
                        contentCol.alpha = 0f
                        contentCol.translationY = t.dp(6).toFloat()
                        contentCol.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(160)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                }
            }
            t.attachPressFeedback(tabPill, 0.95f)
            tabPill.addView(ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(if (active) t.greenInk else t.ink3)
            }, LinearLayout.LayoutParams(t.dp(18), t.dp(18)).apply {
                marginEnd = t.dp(6)
            })
            tabPill.addView(TextView(this).apply {
                text = label
                textSize = 13f
                isSingleLine = true
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) t.greenInk else t.ink3)
            })
            dockBar.addView(tabPill, LinearLayout.LayoutParams(-2, -2).apply {
                if (i > 0) marginStart = t.dp(4)
            })
        }
    }

    // -------------------------------------------------------------------------
    // Actions & Unified UiTheme Dialogs
    // -------------------------------------------------------------------------
    private fun toggleVpn() {
        if (AppState.vpnRunning) {
            ProxyVpnService.stop(this)
            return
        }
        if (preflightChecking) return
        runPreflightAndStart()
    }

    private data class PreflightItem(
        val title: String,
        val detail: String,
        val ok: Boolean,
        val critical: Boolean = false,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null
    )

    private fun runPreflightAndStart() {
        val settings = AppState.settings
        val active = settings.activeProfile()
        preflightChecking = true
        AppState.probingProfileId = active.id
        render()

        ioPool.execute {
            val configOk = active.host.isNotBlank() && active.port in 1..65535
            val probeRes = if (configOk) ProxyProbe.test(this, active) else null
            val installedCas = CertHelper.listInstalledUserCas()
            val certVerify = if (probeRes?.ok == true && active.mode == ProxyMode.HTTP) {
                CertHelper.verifyProxyHttpsCert(this, active, installedCas)
            } else {
                CertHelper.CertVerifyResult(CertHelper.CertVerifyState.UNAVAILABLE)
            }
            val vpnPrepared = VpnService.prepare(this) == null

            main.post {
                preflightChecking = false
                AppState.probingProfileId = null
                if (probeRes != null) {
                    if (probeRes.ok) {
                        AppState.probeErrors.remove(active.id)
                    } else {
                        AppState.probeErrors[active.id] = probeRes.summary
                    }
                    val latest = AppState.settings.profiles.firstOrNull { it.id == active.id } ?: active
                    AppState.settings.upsertProfile(
                        latest.copy(latencyText = probeRes.latencyText, healthy = probeRes.ok)
                    )
                }
                render()

                val curSettings = AppState.settings
                val curProfile = curSettings.activeProfile()
                val scopeOk = curSettings.scope == ProxyScope.GLOBAL || curSettings.selectedPackages.isNotEmpty()
                val probeOk = probeRes?.ok == true

                val certOk: Boolean
                val certDetail: String
                when (certVerify.state) {
                    CertHelper.CertVerifyState.MATCHED -> {
                        certOk = true
                        certDetail = "证书匹配且已生效（${certVerify.matchedCaName}）"
                    }
                    CertHelper.CertVerifyState.MISMATCH -> {
                        certOk = false
                        val issuerHint = certVerify.detectedIssuerCn
                        certDetail = when {
                            !issuerHint.isNullOrBlank() ->
                                "检测到代理证书「$issuerHint」不受信任，请安装对应证书"
                            installedCas.isEmpty() ->
                                "当前代理正在解密 HTTPS，但手机尚未安装其 CA 证书"
                            else ->
                                "已装 CA（${installedCas.first().name}）与当前代理不匹配，HTTPS 将握手失败"
                        }
                    }
                    CertHelper.CertVerifyState.PASSTHROUGH -> {
                        certOk = installedCas.isNotEmpty()
                        certDetail = if (certOk) {
                            "已安装用户 CA（${installedCas.first().name}）· 代理未对测试域开启 SSL 解密"
                        } else {
                            "未检测到用户 CA 证书，HTTPS 请求将无法解密"
                        }
                    }
                    CertHelper.CertVerifyState.UNAVAILABLE -> {
                        certOk = installedCas.isNotEmpty()
                        certDetail = if (certOk) {
                            "已安装 ${installedCas.size} 个用户 CA（${installedCas.first().name}）"
                        } else {
                            "未检测到用户 CA 证书，HTTPS 请求将无法解密"
                        }
                    }
                }

                val items = listOf(
                    PreflightItem(
                        title = "代理节点配置",
                        detail = if (configOk) "${curProfile.name} (${curProfile.host}:${curProfile.port})"
                        else "尚未填写有效的代理 IP 或端口",
                        ok = configOk,
                        critical = !configOk,
                        actionLabel = if (!configOk) "去配置" else null,
                        onAction = { openProfileEditor(curProfile) }
                    ),
                    PreflightItem(
                        title = "目标代理连通性",
                        detail = when {
                            !configOk -> "请先完成代理节点配置"
                            probeOk -> probeRes!!.summary
                            else -> probeRes?.summary ?: "无法连接到 ${curProfile.host}:${curProfile.port}"
                        },
                        ok = probeOk,
                        critical = !probeOk,
                        actionLabel = if (!probeOk) "编辑节点" else null,
                        onAction = { openProfileEditor(curProfile) }
                    ),
                    PreflightItem(
                        title = "抓包代理范围",
                        detail = if (curSettings.scope == ProxyScope.GLOBAL) {
                            "全局接管模式"
                        } else if (scopeOk) {
                            "分应用模式 · 已选 ${curSettings.selectedPackages.size} 个应用"
                        } else {
                            "当前为分应用模式，但尚未选择任何应用"
                        },
                        ok = scopeOk,
                        critical = !scopeOk,
                        actionLabel = if (!scopeOk) "选择应用" else null,
                        onAction = { openAppPickerDialog() }
                    ),
                    PreflightItem(
                        title = "HTTPS 抓包证书",
                        detail = certDetail,
                        ok = certOk,
                        critical = certVerify.state == CertHelper.CertVerifyState.MISMATCH,
                        actionLabel = if (!certOk) "安装证书" else null,
                        onAction = {
                            openCertHelperDialog(
                                suggestedPresetId = certVerify.suggestedPresetId,
                                detectedIssuerCn = certVerify.detectedIssuerCn
                            )
                        }
                    ),
                    PreflightItem(
                        title = "系统 VPN 转发授权",
                        detail = if (vpnPrepared) "已授予系统 VPN 权限" else "启动时将弹出系统授权框，点击允许即可",
                        ok = vpnPrepared,
                        critical = false
                    )
                )

                val coreAllDone = configOk && probeOk && scopeOk && certOk
                if (coreAllDone) {
                    launchVpnNow()
                } else {
                    openPreflightDialog(items, canForceStart = configOk)
                }
            }
        }
    }

    private fun launchVpnNow() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnLauncher.launch(prep)
        } else {
            ProxyVpnService.start(this)
        }
    }

    private fun openPreflightDialog(items: List<PreflightItem>, canForceStart: Boolean) {
        val t = UiTheme(this, false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(t.bg)
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        val dialog = createBottomSheetDialog(t, scroll)

        val pendingCount = items.count { !it.ok }
        val hasCritical = items.any { !it.ok && it.critical }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "启动前检查"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        titleCol.addView(TextView(this).apply {
            text = "还有 $pendingCount 项未完成，建议先处理后再开始抓包"
            textSize = 12f
            setTextColor(t.ink3)
        }, marginTop(t, 2))
        head.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 12))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 16)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(14), t.dp(6), t.dp(14), t.dp(6))
        }

        items.forEachIndexed { idx, item ->
            if (idx > 0) {
                card.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, t.dp(11), 0, t.dp(11))
            }
            val iconBg = when {
                item.ok -> t.greenBg
                item.critical -> t.redBg
                else -> t.amberBg
            }
            val iconTint = when {
                item.ok -> t.greenInk
                item.critical -> t.red
                else -> t.amber
            }
            val iconBox = FrameLayout(this).apply {
                background = t.oval(iconBg)
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(if (item.ok) R.drawable.ic_check else R.drawable.ic_alert)
                    setColorFilter(iconTint)
                }, FrameLayout.LayoutParams(t.dp(14), t.dp(14), Gravity.CENTER))
            }
            row.addView(iconBox, LinearLayout.LayoutParams(t.dp(26), t.dp(26)).apply {
                marginEnd = t.dp(11)
            })

            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            info.addView(TextView(this).apply {
                text = item.detail
                textSize = 11.5f
                setLineSpacing(t.dp(2).toFloat(), 1f)
                setTextColor(if (item.ok) t.ink3 else iconTint)
            }, marginTop(t, 2))
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

            if (!item.ok && item.actionLabel != null && item.onAction != null) {
                row.addView(TextView(this).apply {
                    text = item.actionLabel
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(t.blue)
                    background = t.rippleBox(t.blueBg, 8)
                    setPadding(t.dp(10), t.dp(6), t.dp(10), t.dp(6))
                    setOnClickListener {
                        dialog.dismiss()
                        item.onAction.invoke()
                    }
                }, marginStart(t, 8))
            }
            card.addView(row)
        }
        body.addView(card, marginBottom(t, 14))

        // Primary CTA: Re-check if critical issues exist, else Start anyway
        val primaryBtn = TextView(this).apply {
            text = if (hasCritical) "重新检查" else "仍然启动转发"
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.bg)
            background = t.rippleBox(t.ink1, 14)
            setPadding(0, t.dp(13), 0, t.dp(13))
            setOnClickListener {
                dialog.dismiss()
                if (hasCritical) runPreflightAndStart() else launchVpnNow()
            }
        }
        t.attachPressFeedback(primaryBtn, 0.97f)
        body.addView(primaryBtn)

        if (hasCritical && canForceStart) {
            body.addView(TextView(this).apply {
                text = "忽略提示，仍然启动"
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink3)
                background = t.rippleTransparent(10)
                setPadding(0, t.dp(11), 0, t.dp(6))
                setOnClickListener {
                    dialog.dismiss()
                    launchVpnNow()
                }
            }, marginTopFull(t, 4))
        }

        dialog.show()
    }

    private fun startVpnAndProbe() {
        val active = AppState.settings.activeProfile()
        ProxyVpnService.start(this)
        runProbe(active, showDialog = false)
    }

    private fun runProbe(profile: ProxyProfile, showDialog: Boolean = true) {
        AppState.probingProfileId = profile.id
        render()
        ioPool.execute {
            val res = ProxyProbe.test(this, profile)
            main.post {
                AppState.probingProfileId = null
                if (res.ok) {
                    AppState.probeErrors.remove(profile.id)
                } else {
                    AppState.probeErrors[profile.id] = res.summary
                }
                val latest = AppState.settings.profiles.firstOrNull { it.id == profile.id } ?: profile
                AppState.settings.upsertProfile(
                    latest.copy(latencyText = res.latencyText, healthy = res.ok)
                )
                render()
                if (showDialog) {
                    AlertDialog.Builder(this)
                        .setTitle(res.summary)
                        .setMessage(res.detail)
                        .setPositiveButton("确定", null)
                        .show()
                }
            }
        }
    }

    private fun openProfilePickerDialog() {
        val t = UiTheme(this, false)
        val settings = AppState.settings
        val active = settings.activeProfile()

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(16))
        }
        val dialog = createBottomSheetDialog(t, body)

        // Header
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "切换代理节点"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 10))

        if (AppState.vpnRunning) {
            body.addView(TextView(this).apply {
                text = "当前正在转发，切换节点后将自动重连并生效。"
                textSize = 11.5f
                setTextColor(t.amber)
                background = t.box(t.amberBg, 10)
                setPadding(t.dp(11), t.dp(8), t.dp(11), t.dp(8))
            }, marginBottom(t, 10))
        }

        val selStroke = Color.argb(if (t.dark) 62 else 74, Color.red(t.green), Color.green(t.green), Color.blue(t.green))
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settings.profiles.forEach { p ->
            val isSel = p.id == active.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (isSel) t.rippleBox(t.greenTint, 12, selStroke, 1) else t.rippleBox(t.surface, 12)
                setPadding(t.dp(12), t.dp(11), t.dp(12), t.dp(11))
                setOnClickListener {
                    if (!isSel) {
                        settings.activeProfileId = p.id
                        ProxyVpnService.restartIfRunning(this@MainActivity)
                        render()
                    }
                    dialog.dismiss()
                }
            }
            row.addView(View(this).apply {
                background = t.oval(if (isSel) t.green else t.ink3)
            }, LinearLayout.LayoutParams(t.dp(8), t.dp(8)).apply { marginEnd = t.dp(10) })

            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = p.name + if (p.hasAuth) " · 鉴权" else ""
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            info.addView(TextView(this).apply {
                text = "${p.mode.shortLabel} · ${p.host}:${p.port}"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(t.ink3)
            }, marginTop(t, 2))
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

            val latText = if (p.latencyText == "未检测") "—" else p.latencyText
            row.addView(TextView(this).apply {
                text = latText
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(if (!p.healthy) t.red else if (p.latencyText != "未检测") t.greenInk else t.ink3)
            }, marginStart(t, 8))

            listCol.addView(row, marginBottom(t, 8))
        }
        val scroll = ScrollView(this).apply {
            addView(listCol, ViewGroup.LayoutParams(-1, -2))
        }
        val maxListH = (resources.displayMetrics.heightPixels * 0.42f).toInt()
        body.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply {
            if (settings.profiles.size > 5) height = maxListH
        })

        val addBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = t.rippleBox(t.blueBg, 12)
            setPadding(0, t.dp(12), 0, t.dp(12))
            setOnClickListener {
                dialog.dismiss()
                openProfileEditor(null)
            }
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_plus)
                setColorFilter(t.blue)
            }, LinearLayout.LayoutParams(t.dp(15), t.dp(15)).apply {
                marginEnd = t.dp(5)
            })
            addView(TextView(this@MainActivity).apply {
                text = "新建代理节点"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.blue)
            })
        }
        body.addView(addBtn, marginTopFull(t, 6))
        dialog.show()
    }

    private fun openProfileEditor(existing: ProxyProfile?) {
        val t = UiTheme(this, false)
        val settings = AppState.settings
        var chosenMode = existing?.mode ?: ProxyMode.HTTP

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(16))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(t.bg)
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        val dialog = createBottomSheetDialog(t, scroll)

        // Header
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = if (existing == null) "新建代理节点" else "编辑代理节点"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 12))

        fun fieldLabel(text: String) = TextView(this).apply {
            this.text = text
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink3)
        }

        fun styledInput(hintText: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT, mono: Boolean = false): EditText {
            return EditText(this).apply {
                hint = hintText
                setText(value)
                inputType = type
                textSize = 14f
                if (mono) typeface = Typeface.MONOSPACE
                setTextColor(t.ink1)
                setHintTextColor(t.ink3)
                background = t.box(t.surface, 11, t.lineStrong, 1)
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
            }
        }

        body.addView(fieldLabel("节点名称"), marginBottom(t, 5))
        val nameEt = styledInput("例如：Mac Charles / 公司代理", existing?.name ?: "")
        body.addView(nameEt, marginBottom(t, 10))

        body.addView(fieldLabel("代理协议"), marginBottom(t, 5))
        val modeEntries = ProxyMode.entries
        val modeSeg = buildSlidingSegment(
            t = t,
            labels = modeEntries.map { it.shortLabel },
            selectedIdx = modeEntries.indexOf(chosenMode).coerceAtLeast(0),
            activeColor = t.ink1
        ) { idx -> chosenMode = modeEntries[idx] }
        body.addView(modeSeg, marginBottom(t, 10))

        val hostPortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val hostCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hostCol.addView(fieldLabel("代理主机 IP / 域名"), marginBottom(t, 5))
        val hostEt = styledInput("192.168.1.100", existing?.host ?: "", mono = true)
        hostCol.addView(hostEt)

        val portCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        portCol.addView(fieldLabel("端口"), marginBottom(t, 5))
        val portEt = styledInput("8888", existing?.port?.toString() ?: "8888", InputType.TYPE_CLASS_NUMBER, mono = true)
        portCol.addView(portEt)

        hostPortRow.addView(hostCol, LinearLayout.LayoutParams(0, -2, 2.2f))
        hostPortRow.addView(portCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(8) })
        body.addView(hostPortRow, marginBottom(t, 10))

        body.addView(fieldLabel("鉴权账号（可选，留空免鉴权）"), marginBottom(t, 5))
        val userEt = styledInput("用户名", existing?.username ?: "")
        body.addView(userEt, marginBottom(t, 8))
        val passEt = styledInput(
            "密码",
            existing?.password ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        body.addView(passEt, marginBottom(t, 14))

        val saveBtn = TextView(this).apply {
            text = "保存节点"
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.bg)
            background = t.rippleBox(t.ink1, 13)
            setPadding(0, t.dp(13), 0, t.dp(13))
            setOnClickListener {
                val host = hostEt.text.toString().trim()
                val port = portEt.text.toString().trim().toIntOrNull() ?: 0
                if (host.isEmpty() || port !in 1..65535) {
                    toast("请填写有效的 IP 与端口 (1-65535)")
                    return@setOnClickListener
                }
                val prof = ProxyProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameEt.text.toString().trim().ifBlank { "$host:$port" },
                    host = host,
                    port = port,
                    mode = chosenMode,
                    username = userEt.text.toString().trim(),
                    password = passEt.text.toString()
                )
                settings.upsertProfile(prof)
                AppState.probeErrors.remove(prof.id)
                ProxyVpnService.restartIfRunning(this@MainActivity)
                dialog.dismiss()
                render()
                if (settings.activeProfileId == prof.id) {
                    runProbe(prof, showDialog = false)
                }
            }
        }
        body.addView(saveBtn)

        // Safe Delete button inside editor (when > 1 profile)
        if (existing != null && settings.profiles.size > 1) {
            val delBtn = TextView(this).apply {
                text = "删除此节点"
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.red)
                background = t.rippleBox(t.redBg, 13)
                setPadding(0, t.dp(11), 0, t.dp(11))
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("删除代理节点")
                        .setMessage("确认删除「${existing.name}」(${existing.host}:${existing.port})？")
                        .setPositiveButton("删除") { _, _ ->
                            settings.deleteProfile(existing.id)
                            ProxyVpnService.restartIfRunning(this@MainActivity)
                            dialog.dismiss()
                            render()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            body.addView(delBtn, marginTopFull(t, 8))
        }

        dialog.show()
    }

    private fun openAppPickerDialog() {
        val miuiPerm = "com.android.permission.GET_INSTALLED_APPS"
        val hasMiuiPermDef = try {
            packageManager.getPermissionInfo(miuiPerm, 0) != null
        } catch (_: Exception) {
            false
        }
        if (hasMiuiPermDef && ContextCompat.checkSelfPermission(this, miuiPerm) != PackageManager.PERMISSION_GRANTED) {
            ensureRuntimePermissions(arrayOf(miuiPerm), "请在权限管理中开启“获取应用列表”权限") {
                openAppPickerDialogInternal()
            }
            return
        }
        openAppPickerDialogInternal()
    }

    private fun openAppPickerDialogInternal() {
        val t = UiTheme(this, false)
        val pm = packageManager
        data class AppItem(val pkg: String, val label: String, val launchable: Boolean, val isSystem: Boolean)

        val launchIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchablePkgs = pm.queryIntentActivities(launchIntent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()

        val allApps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName }
            .associateBy { it.packageName }
            .toMutableMap()

        launchablePkgs.filter { it != packageName && !allApps.containsKey(it) }.forEach { pkg ->
            try { allApps[pkg] = pm.getApplicationInfo(pkg, 0) } catch (_: Exception) {}
        }

        val installed = allApps.values
            .map {
                val label = pm.getApplicationLabel(it).toString()
                val isSystem = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val launchable = launchablePkgs.contains(it.packageName) || pm.getLaunchIntentForPackage(it.packageName) != null
                AppItem(it.packageName, label, launchable, isSystem)
            }
            .sortedWith(
                compareByDescending<AppItem> { AppState.settings.selectedPackages.contains(it.pkg) }
                    .thenByDescending { it.launchable }
                    .thenBy { it.isSystem }
                    .thenBy { it.label.lowercase() }
            )

        if (installed.none { it.launchable }) {
            AlertDialog.Builder(this)
                .setTitle("未读取到手机应用列表")
                .setMessage("系统拦截了读取已安装应用列表。请在系统“应用信息 → 权限管理”中开启“获取应用列表”后重试。")
                .setPositiveButton("去开启权限") { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                }
                .setNegativeButton("关闭", null)
                .show()
            return
        }

        val chosen = AppState.settings.selectedPackages.toMutableSet()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(14))
        }
        val dialog = createBottomSheetDialog(t, body)

        // Header with live selected count
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "选择抓包应用 · 已选 ${chosen.size} 个"
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }
        head.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 10))

        // Real-time search box
        val searchEt = EditText(this).apply {
            hint = "搜索应用名称或包名…"
            textSize = 13.5f
            isSingleLine = true
            setTextColor(t.ink1)
            setHintTextColor(t.ink3)
            background = t.box(t.surface, 11, t.lineStrong, 1)
            setPadding(t.dp(12), t.dp(9), t.dp(12), t.dp(9))
        }
        body.addView(searchEt, marginBottom(t, 6))

        var showAllSystem = false
        var query = ""
        val sysToggle = CheckBox(this).apply {
            text = "显示无桌面图标的系统/后台组件"
            textSize = 12f
            setTextColor(t.ink2)
            isChecked = false
        }
        body.addView(sysToggle, marginBottom(t, 4))

        var currentItems = installed.filter { it.launchable || chosen.contains(it.pkg) }

        val iconSize = t.dp(32)
        val listView = ListView(this).apply {
            divider = null
            dividerHeight = t.dp(6)
        }
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = currentItems.size
            override fun getItem(position: Int): Any = currentItems[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = currentItems[position]
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(t.dp(10), t.dp(8), t.dp(8), t.dp(8))
                    addView(ImageView(this@MainActivity), LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = t.dp(10)
                    })
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(this@MainActivity).apply {
                            textSize = 13.5f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(t.ink1)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(TextView(this@MainActivity).apply {
                            textSize = 11f
                            setTextColor(t.ink3)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(CheckBox(this@MainActivity).apply {
                        isFocusable = false
                        isClickable = false
                    })
                }
                val isChecked = chosen.contains(item.pkg)
                row.background = t.box(if (isChecked) t.greenTint else t.surface, 11)
                val iconView = row.getChildAt(0) as ImageView
                val textCol = row.getChildAt(1) as LinearLayout
                val labelTv = textCol.getChildAt(0) as TextView
                val pkgTv = textCol.getChildAt(1) as TextView
                val cb = row.getChildAt(2) as CheckBox

                try { iconView.setImageDrawable(pm.getApplicationIcon(item.pkg)) } catch (_: Exception) { iconView.setImageDrawable(null) }
                labelTv.text = if (item.isSystem) "${item.label} [系统]" else item.label
                pkgTv.text = item.pkg
                cb.isChecked = isChecked
                return row
            }
        }

        fun applyFilter() {
            val q = query.trim().lowercase()
            currentItems = installed.filter { item ->
                val vis = showAllSystem || item.launchable || chosen.contains(item.pkg)
                val match = q.isEmpty() || item.label.lowercase().contains(q) || item.pkg.lowercase().contains(q)
                vis && match
            }
            adapter.notifyDataSetChanged()
        }

        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, pos, _ ->
            val pkg = currentItems[pos].pkg
            if (chosen.contains(pkg)) chosen.remove(pkg) else chosen.add(pkg)
            titleTv.text = "选择抓包应用 · 已选 ${chosen.size} 个"
            adapter.notifyDataSetChanged()
        }
        sysToggle.setOnCheckedChangeListener { _, checked ->
            showAllSystem = checked
            applyFilter()
        }
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty()
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val listH = (resources.displayMetrics.heightPixels * 0.46f).toInt().coerceIn(t.dp(240), t.dp(440))
        body.addView(listView, LinearLayout.LayoutParams(-1, listH))

        // Action row: 清空 | 应用分流
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val clearBtn = TextView(this).apply {
            text = "清空"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink2)
            background = t.rippleBox(t.surface, 12)
            setPadding(t.dp(18), t.dp(12), t.dp(18), t.dp(12))
            setOnClickListener {
                AppState.settings.selectedPackages = emptySet()
                AppState.settings.scope = ProxyScope.GLOBAL
                ProxyVpnService.restartIfRunning(this@MainActivity)
                dialog.dismiss()
                render()
            }
        }
        val applyBtn = TextView(this).apply {
            text = "应用分流"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.bg)
            background = t.rippleBox(t.ink1, 12)
            setPadding(0, t.dp(12), 0, t.dp(12))
            setOnClickListener {
                AppState.settings.selectedPackages = chosen
                AppState.settings.scope = if (chosen.isEmpty()) ProxyScope.GLOBAL else ProxyScope.SELECTED
                ProxyVpnService.restartIfRunning(this@MainActivity)
                dialog.dismiss()
                render()
            }
        }
        btnRow.addView(clearBtn)
        btnRow.addView(applyBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(8) })
        body.addView(btnRow, marginTopFull(t, 12))

        dialog.show()
    }

    private fun openBypassEditor() {
        val t = UiTheme(this, false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(16))
        }
        val dialog = createBottomSheetDialog(t, body)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "直连绕过规则"
            textSize = 17.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 8))

        body.addView(TextView(this).apply {
            text = "每行一条规则，支持 * 通配符（匹配到的域名或网段将直连不走代理）"
            textSize = 11.5f
            setTextColor(t.ink3)
        }, marginBottom(t, 10))

        val et = EditText(this).apply {
            setText(AppState.settings.bypassRules.joinToString("\n"))
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink1)
            setHintTextColor(t.ink3)
            hint = "192.168.*\n*.apple.com"
            background = t.box(t.surface, 12, t.lineStrong, 1)
            setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
        }
        body.addView(et, marginBottom(t, 12))

        body.addView(TextView(this).apply {
            text = "保存规则"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.bg)
            background = t.rippleBox(t.ink1, 12)
            setPadding(0, t.dp(12), 0, t.dp(12))
            setOnClickListener {
                AppState.settings.bypassRules = et.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                dialog.dismiss()
                render()
            }
        })
        dialog.show()
    }

    private fun openDiagDialog() {
        val t = UiTheme(this, false)
        val entries = AppState.snapshotDiags()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(16))
        }
        val dialog = createBottomSheetDialog(t, body)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "内存连接诊断 (${entries.size}/150)"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 10))

        val msg = if (entries.isEmpty()) {
            "当前内存环形缓冲暂无异常记录。\n抓包请求明细请直接在电脑端 Charles / Fiddler 查看。"
        } else {
            entries.take(40).joinToString("\n\n") { e ->
                "[${e.time}] ${e.host}\n${e.tag}: ${e.detail}"
            }
        }
        val scroll = ScrollView(this).apply {
            background = t.box(t.surface, 12)
            setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
            addView(TextView(this@MainActivity).apply {
                text = msg
                textSize = 12f
                typeface = if (entries.isEmpty()) Typeface.DEFAULT else Typeface.MONOSPACE
                setTextColor(t.ink2)
            })
        }
        val maxH = (resources.displayMetrics.heightPixels * 0.42f).toInt()
        body.addView(scroll, LinearLayout.LayoutParams(-1, if (entries.isEmpty()) -2 else maxH).apply {
            bottomMargin = t.dp(12)
        })

        if (entries.isNotEmpty()) {
            body.addView(TextView(this).apply {
                text = "清空诊断计数"
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.red)
                background = t.rippleBox(t.redBg, 12)
                setPadding(0, t.dp(11), 0, t.dp(11))
                setOnClickListener {
                    AppState.clearDiags()
                    dialog.dismiss()
                    render()
                }
            })
        }
        dialog.show()
    }

    private fun openToolsDialog() {
        val t = UiTheme(this, false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(t.bg)
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        val dialog = createBottomSheetDialog(t, scroll)

        // Header
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "工具与设置"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 12))

        // Top Card: 安装证书
        val certCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.surface, 14)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(14), t.dp(13), t.dp(14), t.dp(13))
            setOnClickListener {
                dialog.dismiss()
                openCertHelperDialog()
            }
        }
        val certInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        certInfo.addView(TextView(this).apply {
            text = "安装证书"
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        certInfo.addView(TextView(this).apply {
            text = "检测系统 CA 状态 · 导出 Charles / Fiddler / mitmproxy 证书"
            textSize = 11.5f
            setTextColor(t.ink3)
        }, marginTop(t, 2))
        certCard.addView(certInfo, LinearLayout.LayoutParams(0, -2, 1f))
        certCard.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(t.ink3)
            alpha = 0.72f
        }, LinearLayout.LayoutParams(t.dp(16), t.dp(16)).apply {
            marginStart = t.dp(8)
        })
        body.addView(certCard, marginBottom(t, 12))

        // 4-Switch Card: Floating Overlay + SNI + QUIC + Dark Theme (all tinted with UiTheme)
        val switchCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 16)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(14), t.dp(4), t.dp(14), t.dp(4))
        }

        fun switchRow(title: String, sub: String, checked: Boolean, onToggle: (Boolean) -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, t.dp(10), 0, t.dp(10))
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            info.addView(TextView(this).apply {
                text = sub
                textSize = 11.5f
                setTextColor(t.ink3)
            }, marginTop(t, 2))
            val sw = SwitchCompat(this).apply {
                isChecked = checked
                t.tintSwitch(this)
                setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
            }
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(sw)
            row.setOnClickListener { sw.isChecked = !sw.isChecked }
            return row
        }

        switchCard.addView(switchRow(
            "悬浮球控制台",
            "切到其他 App 时随时启停转发与测连通",
            AppState.settings.overlayEnabled
        ) { wantOn ->
            if (wantOn) {
                if (!Settings.canDrawOverlays(this)) {
                    dialog.dismiss()
                    overlayPermLauncher.launch(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    )
                } else {
                    AppState.settings.overlayEnabled = true
                    OverlayService.sync(this)
                    render()
                }
            } else {
                AppState.settings.overlayEnabled = false
                OverlayService.sync(this)
                render()
            }
        })
        body.addView(switchCard, marginBottom(t, 12))

        // 3-Action Card
        val actionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 16)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(14), t.dp(4), t.dp(14), t.dp(4))
        }
        fun actionRow(title: String, sub: String, onClick: () -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = t.rippleTransparent(10)
                setPadding(t.dp(2), t.dp(11), t.dp(2), t.dp(11))
                setOnClickListener { dialog.dismiss(); onClick() }
            }
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            info.addView(TextView(this).apply {
                text = sub
                textSize = 11.5f
                setTextColor(t.ink3)
            }, marginTop(t, 2))
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                setColorFilter(t.ink3)
                alpha = 0.72f
            }, LinearLayout.LayoutParams(t.dp(16), t.dp(16)).apply {
                marginStart = t.dp(8)
            })
            return row
        }

        actionCard.addView(actionRow("导出配置 JSON", "复制全部节点、分应用与绕过规则到剪贴板") {
            val json = AppState.settings.exportConfigJson()
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("vpn-helper-config", json))
            toast("配置 JSON 已复制到剪贴板")
        })
        actionCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        actionCard.addView(actionRow("导入配置 JSON", "粘贴 JSON 文本恢复配置方案") { openImportJsonDialog() })
        actionCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        actionCard.addView(actionRow("内存连接诊断", "查看近期异常连接归类（零落盘）") { openDiagDialog() })
        body.addView(actionCard)

        body.addView(TextView(this).apply {
            text = "抓包助手 v${BuildConfig.VERSION_NAME}"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
        }, marginTopFull(t, 12))

        dialog.show()
    }

    private fun openCertHelperDialog(
        suggestedPresetId: String? = null,
        detectedIssuerCn: String? = null
    ) {
        val t = UiTheme(this, false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(18), t.dp(16), t.dp(18), t.dp(18))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(t.bg)
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        val dialog = createBottomSheetDialog(t, scroll)

        fun stepHeader(stepNum: String, title: String, sub: String? = null): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = stepNum
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.onAccent)
                background = t.oval(t.green)
            }, LinearLayout.LayoutParams(t.dp(20), t.dp(20)).apply { marginEnd = t.dp(8) })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            if (!sub.isNullOrBlank()) {
                col.addView(TextView(this).apply {
                    text = sub
                    textSize = 10.5f
                    setTextColor(t.ink3)
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return row
        }

        var step1Expanded: Boolean? = null
        var step2Expanded: Boolean? = null

        fun collapsibleStepHeader(
            stepNum: String,
            title: String,
            sub: String,
            expanded: Boolean,
            onToggle: (Boolean, ImageView) -> Unit
        ): LinearLayout {
            val row = stepHeader(stepNum, title, sub).apply {
                background = t.rippleBox(t.surface, 13)
                if (!t.dark) elevation = t.dp(1).toFloat()
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
            }
            val arrow = ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(t.ink3)
                rotation = if (expanded) 0f else -90f
            }
            row.addView(arrow, LinearLayout.LayoutParams(t.dp(16), t.dp(16)).apply {
                marginStart = t.dp(8)
            })
            row.setOnClickListener {
                onToggle(!expanded, arrow)
            }
            return row
        }

        fun renderSheet() {
            ioPool.execute {
                val installedCas = CertHelper.listInstalledUserCas()
                val localCerts = CertHelper.findLocalCertFiles(this)
                main.post {
                    if (!dialog.isShowing) return@post
                    body.removeAllViews()

                    // Header
                    val head = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    head.addView(TextView(this).apply {
                        text = "安装证书"
                        textSize = 20f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.ink1)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    head.addView(TextView(this).apply {
                        text = "刷新"
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.blue)
                        background = t.rippleBox(t.blueBg, 10)
                        setPadding(t.dp(11), t.dp(6), t.dp(11), t.dp(6))
                        setOnClickListener { renderSheet() }
                    })
                    body.addView(head, marginBottom(t, 14))

                    // Status Card
                    val hasCa = installedCas.isNotEmpty()
                    val statusCard = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = t.box(t.surface, 16)
                        if (!t.dark) elevation = t.dp(1).toFloat()
                        setPadding(t.dp(14), t.dp(13), t.dp(14), t.dp(13))
                    }
                    val statusHead = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val shieldBadge = FrameLayout(this).apply {
                        background = t.oval(if (hasCa) t.greenBg else t.amberBg)
                        addView(ImageView(this@MainActivity).apply {
                            setImageResource(R.drawable.ic_tunnel)
                            setColorFilter(if (hasCa) t.green else t.amber)
                        }, FrameLayout.LayoutParams(t.dp(18), t.dp(18), Gravity.CENTER))
                    }
                    val statusInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    statusInfo.addView(TextView(this).apply {
                        text = if (hasCa) "系统已安装用户 CA (${installedCas.size})" else "尚未检测到用户 CA 证书"
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(if (hasCa) t.greenInk else t.ink1)
                    })
                    statusInfo.addView(TextView(this).apply {
                        text = if (hasCa) "已就绪，可直接配合对应抓包工具解密 HTTPS" else "完成下方 2 步后，抓包工具即可解密 HTTPS"
                        textSize = 11.5f
                        setTextColor(t.ink3)
                    }, marginTop(t, 2))
                    statusHead.addView(shieldBadge, LinearLayout.LayoutParams(t.dp(36), t.dp(36)).apply { marginEnd = t.dp(10) })
                    statusHead.addView(statusInfo, LinearLayout.LayoutParams(0, -2, 1f))
                    statusCard.addView(statusHead)

                    if (hasCa) {
                        statusCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1).apply { topMargin = t.dp(10); bottomMargin = t.dp(8) })
                        installedCas.take(3).forEach { ca ->
                            val caRow = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                background = t.box(t.well, 10)
                                setPadding(t.dp(10), t.dp(7), t.dp(10), t.dp(7))
                            }
                            caRow.addView(TextView(this).apply {
                                text = ca.name
                                textSize = 12f
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setTypeface(null, Typeface.BOLD)
                                setTextColor(t.ink1)
                            })
                            caRow.addView(TextView(this).apply {
                                text = "SHA-256 · ${ca.sha256.take(24)}…"
                                textSize = 10f
                                typeface = Typeface.MONOSPACE
                                setTextColor(t.ink3)
                            }, marginTop(t, 2))
                            statusCard.addView(caRow, marginTopFull(t, 6))
                        }
                    }
                    body.addView(statusCard, marginBottom(t, if (localCerts.isNotEmpty() && !hasCa) 12 else 16))

                    // Local Cert Already Exists Banner: only show when user CA is NOT yet installed
                    if (!hasCa && localCerts.isNotEmpty()) {
                        val fileList = localCerts.take(3).joinToString("、") { it.name }
                        val localCard = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = t.box(t.blueBg, 14, Color.argb(72, Color.red(t.blue), Color.green(t.blue), Color.blue(t.blue)), 1)
                            setPadding(t.dp(13), t.dp(11), t.dp(12), t.dp(11))
                        }
                        val localInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        localInfo.addView(TextView(this).apply {
                            text = "检测到本地已有证书文件"
                            textSize = 13f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(t.blue)
                        })
                        localInfo.addView(TextView(this).apply {
                            text = "$fileList · 无需重复下载，直接去系统设置安装即可"
                            textSize = 11.5f
                            setLineSpacing(t.dp(2).toFloat(), 1f)
                            setTextColor(t.ink2)
                        }, marginTop(t, 2))
                        localCard.addView(localInfo, LinearLayout.LayoutParams(0, -2, 1f))
                        localCard.addView(TextView(this).apply {
                            text = "去安装"
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(t.bg)
                            background = t.rippleBox(t.blue, 9)
                            setPadding(t.dp(11), t.dp(7), t.dp(11), t.dp(7))
                            setOnClickListener { openSecuritySettings() }
                        }, marginStart(t, 10))
                        body.addView(localCard, marginBottom(t, 14))
                    }

                    // Step 1 (Collapsible): 2x3 Tool Preset Grid
                    val s1Open = step1Expanded ?: !hasCa
                    val prof = AppState.settings.activeProfile()
                    val step1Sub = if (!detectedIssuerCn.isNullOrBlank()) {
                        "已识别到代理证书：$detectedIssuerCn（也可任选下方其他工具）"
                    } else {
                        "将通过当前代理 ${prof.host}:${prof.port} 下载"
                    }
                    val step1Body = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = if (s1Open) View.VISIBLE else View.GONE
                    }
                    val step1Head = collapsibleStepHeader("1", "选择抓包工具并导出证书", step1Sub, s1Open) { _, arrow ->
                        val next = step1Body.visibility != View.VISIBLE
                        step1Expanded = next
                        android.transition.TransitionManager.beginDelayedTransition(body)
                        step1Body.visibility = if (next) View.VISIBLE else View.GONE
                        arrow.animate().rotation(if (next) 0f else -90f).setDuration(180).start()
                    }
                    body.addView(step1Head, marginBottom(t, 10))

                    val presets = CertPresets.ALL
                    var i = 0
                    while (i < presets.size) {
                        val gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        for (colIdx in 0..1) {
                            val idx = i + colIdx
                            if (idx < presets.size) {
                                val p = presets[idx]
                                val isSuggested = suggestedPresetId != null && p.id == suggestedPresetId
                                val card = LinearLayout(this).apply {
                                    orientation = LinearLayout.VERTICAL
                                    background = if (isSuggested) {
                                        t.rippleBox(t.surface, 14, t.blue, 1)
                                    } else {
                                        t.rippleBox(t.surface, 14)
                                    }
                                    if (!t.dark) elevation = t.dp(1).toFloat()
                                    setPadding(t.dp(12), t.dp(11), t.dp(12), t.dp(11))
                                    setOnClickListener {
                                        downloadAndInstallCert(p.url, p.name, p.fileName)
                                    }
                                }
                                val top = LinearLayout(this).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                }
                                top.addView(TextView(this).apply {
                                    text = p.name
                                    textSize = 13.5f
                                    setTypeface(null, Typeface.BOLD)
                                    setTextColor(t.ink1)
                                }, LinearLayout.LayoutParams(0, -2, 1f))
                                top.addView(TextView(this).apply {
                                    text = if (isSuggested) "推荐" else "导出"
                                    textSize = 10.5f
                                    setTypeface(null, Typeface.BOLD)
                                    setTextColor(if (isSuggested) t.greenInk else t.blue)
                                    background = t.box(if (isSuggested) t.greenBg else t.blueBg, 6)
                                    setPadding(t.dp(6), t.dp(2), t.dp(6), t.dp(2))
                                })
                                card.addView(top)
                                card.addView(TextView(this).apply {
                                    text = p.note
                                    textSize = 10.5f
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    setTextColor(t.ink3)
                                }, marginTopFull(t, 4))
                                gridRow.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply {
                                    if (colIdx == 1) marginStart = t.dp(9)
                                })
                            }
                        }
                        step1Body.addView(gridRow, marginBottom(t, 9))
                        i += 2
                    }
                    body.addView(step1Body, marginBottom(t, 4))

                    // Step 2 (Collapsible): System Install Actions + Wired Local Import (.cer / .pem)
                    val s2Open = step2Expanded ?: !hasCa
                    val step2Body = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = if (s2Open) View.VISIBLE else View.GONE
                    }
                    val step2Head = collapsibleStepHeader(
                        "2",
                        "在系统安全设置中安装证书",
                        "路径：安全 › 加密与凭据 › 安装证书 › CA 证书",
                        s2Open
                    ) { _, arrow ->
                        val next = step2Body.visibility != View.VISIBLE
                        step2Expanded = next
                        android.transition.TransitionManager.beginDelayedTransition(body)
                        step2Body.visibility = if (next) View.VISIBLE else View.GONE
                        arrow.animate().rotation(if (next) 0f else -90f).setDuration(180).start()
                    }
                    body.addView(step2Head, marginTopFull(t, 6))

                    step2Body.addView(TextView(this).apply {
                        text = "打开系统安全设置"
                        textSize = 14.5f
                        gravity = Gravity.CENTER
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.bg)
                        background = t.rippleBox(t.ink1, 14)
                        setPadding(0, t.dp(13), 0, t.dp(13))
                        setOnClickListener { openSecuritySettings() }
                    }, marginTopFull(t, 10))

                    val subRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    val localImportBtn = TextView(this).apply {
                        text = "本地导入 .cer/.pem"
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.blue)
                        background = t.rippleBox(t.blueBg, 13)
                        setPadding(t.dp(8), t.dp(11), t.dp(8), t.dp(11))
                        setOnClickListener {
                            certPicker.launch(arrayOf("*/*"))
                        }
                    }
                    val customBtn = TextView(this).apply {
                        text = "自定义 URL 下载"
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.ink2)
                        background = t.rippleBox(t.surface, 13)
                        if (!t.dark) elevation = t.dp(1).toFloat()
                        setPadding(t.dp(8), t.dp(11), t.dp(8), t.dp(11))
                        setOnClickListener {
                            val et = EditText(this@MainActivity).apply { hint = "http://..." }
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("输入证书下载 URL（走当前代理）")
                                .setView(et)
                                .setPositiveButton("下载并导出") { _, _ ->
                                    val u = et.text.toString().trim()
                                    if (u.isNotEmpty()) downloadAndInstallCert(u, "Custom-CA", "custom-ca.cer")
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                    subRow.addView(localImportBtn, LinearLayout.LayoutParams(0, -2, 1f))
                    subRow.addView(customBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(8) })
                    step2Body.addView(subRow, marginTopFull(t, 8))

                    step2Body.addView(TextView(this).apply {
                        text = "注：Android 7.0+ 部分正式版 App 默认仅信任系统 CA，调试包需在 network_security_config 中信任用户凭据。装完后点右上角“刷新”验证。"
                        textSize = 11f
                        setTextColor(t.ink3)
                    }, marginTopFull(t, 10))
                    body.addView(step2Body)
                }
            }
        }

        dialog.show()
        renderSheet()
    }

    private fun openSecuritySettings() {
        try {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun downloadAndInstallCert(url: String, alias: String, fileName: String, forceDownload: Boolean = false) {
        if (!forceDownload) {
            val existing = CertHelper.findLocalCertByName(this, fileName)
            if (existing != null) {
                AlertDialog.Builder(this)
                    .setTitle("本地已有证书文件")
                    .setMessage("检测到本地已存在 ${existing.name}（${existing.sourceHint}），无需重复下载。\n\n请直接前往系统“安全 › 加密与凭据 › 安装证书 › CA 证书”中选择该文件完成安装。")
                    .setPositiveButton("去系统设置安装") { _, _ -> openSecuritySettings() }
                    .setNeutralButton("重新下载") { _, _ ->
                        downloadAndInstallCert(url, alias, fileName, forceDownload = true)
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return
            }
        }
        val prof = AppState.settings.activeProfile()
        toast("正在通过 ${prof.host}:${prof.port} 下载 $alias 证书…")
        ioPool.execute {
            try {
                val bytes = CertHelper.downloadViaProxy(this, url, prof)
                main.post {
                    pendingExportCertBytes = bytes
                    pendingExportCertAlias = alias
                    pendingExportCertFileName = fileName
                    certExporter.launch(fileName)
                }
            } catch (e: Exception) {
                main.post {
                    AlertDialog.Builder(this)
                        .setTitle("下载证书失败")
                        .setMessage("无法通过 ${prof.host}:${prof.port} 下载 $url\n\n原因：${e.message}\n\n请先点首页延迟芯片测试连通性，确认电脑端代理已开启并放行本机。")
                        .setPositiveButton("确定", null)
                        .show()
                }
            }
        }
    }

    private fun openImportJsonDialog() {
        val t = UiTheme(this, false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(15), t.dp(16), t.dp(16))
        }
        val dialog = createBottomSheetDialog(t, body)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "导入配置 JSON"
            textSize = 17.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(head, marginBottom(t, 10))

        val et = EditText(this).apply {
            hint = "粘贴之前导出的 JSON 配置"
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink1)
            setHintTextColor(t.ink3)
            background = t.box(t.surface, 12, t.lineStrong, 1)
            setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
        }
        body.addView(et, marginBottom(t, 12))

        body.addView(TextView(this).apply {
            text = "导入配置"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.bg)
            background = t.rippleBox(t.ink1, 12)
            setPadding(0, t.dp(12), 0, t.dp(12))
            setOnClickListener {
                try {
                    val count = AppState.settings.importConfigJson(et.text.toString())
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    dialog.dismiss()
                    render()
                    toast("成功导入 $count 个代理配置")
                } catch (e: Exception) {
                    toast("JSON 格式错误：${e.message}")
                }
            }
        })
        dialog.show()
    }

    // -------------------------------------------------------------------------
    // Reusable UI Components
    // -------------------------------------------------------------------------
    private fun createBottomSheetDialog(t: UiTheme, contentView: View): android.app.Dialog {
        val dialog = android.app.Dialog(this, R.style.BottomSheetDialogTheme)
        val handleArea = FrameLayout(this).apply {
            setPadding(0, t.dp(10), 0, t.dp(8))
            addView(View(this@MainActivity).apply {
                background = t.box(t.ink3, 4)
                alpha = 0.35f
            }, FrameLayout.LayoutParams(t.dp(38), t.dp(4), Gravity.CENTER))
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(t.bg)
                val r = t.dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(0, 0, 0, insetBottom)
            addView(handleArea, LinearLayout.LayoutParams(-1, -2))
            addView(contentView, LinearLayout.LayoutParams(-1, -2))
        }
        // Interactive drag-down-to-dismiss on the top handle bar
        var dragStartY = 0f
        var dragging = false
        handleArea.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    dragStartY = ev.rawY
                    dragging = true
                    wrapper.animate().cancel()
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dy = ev.rawY - dragStartY
                    wrapper.translationY = if (dy >= 0f) dy else dy * 0.12f
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    dragging = false
                    val dy = wrapper.translationY
                    if (dy > t.dp(72)) {
                        wrapper.animate()
                            .translationY(wrapper.height.toFloat().coerceAtLeast(t.dp(260).toFloat()))
                            .alpha(0.3f)
                            .setDuration(170)
                            .setInterpolator(android.view.animation.AccelerateInterpolator())
                            .withEndAction { dialog.dismiss() }
                            .start()
                    } else {
                        wrapper.animate()
                            .translationY(0f)
                            .setDuration(200)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    true
                }
                else -> false
            }
        }
        dialog.setContentView(wrapper)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.let { w ->
            w.setGravity(Gravity.BOTTOM)
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.decorView.setPadding(0, 0, 0, 0)
        }
        return dialog
    }

    private fun buildSlidingSegment(
        t: UiTheme,
        labels: List<String>,
        selectedIdx: Int,
        activeColor: Int,
        onSelect: (Int) -> Unit
    ): FrameLayout {
        val pad = t.dp(3)
        val totalH = t.dp(40)
        val innerH = totalH - pad * 2
        var currentIdx = selectedIdx.coerceIn(0, (labels.size - 1).coerceAtLeast(0))

        val container = FrameLayout(this).apply {
            background = t.box(t.well, 11)
            setPadding(pad, pad, pad, pad)
            minimumHeight = totalH
        }
        val thumb = View(this).apply {
            background = t.box(t.card2, 8)
        }
        val thumbLp = FrameLayout.LayoutParams(0, innerH, Gravity.START or Gravity.CENTER_VERTICAL)
        container.addView(thumb, thumbLp)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textViews = mutableListOf<TextView>()

        labels.forEachIndexed { idx, lbl ->
            val tv = TextView(this).apply {
                text = lbl
                textSize = 12.5f
                isSingleLine = true
                gravity = Gravity.CENTER
                setTypeface(null, if (idx == currentIdx) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (idx == currentIdx) activeColor else t.ink3)
                background = t.rippleTransparent(8)
                setOnClickListener {
                    if (idx == currentIdx) return@setOnClickListener
                    currentIdx = idx
                    val innerW = (container.width - pad * 2).coerceAtLeast(0)
                    val segW = if (labels.isNotEmpty()) innerW.toFloat() / labels.size else 0f
                    thumb.animate()
                        .translationX(segW * idx)
                        .setDuration(180)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                    textViews.forEachIndexed { j, itemTv ->
                        itemTv.setTypeface(null, if (j == idx) Typeface.BOLD else Typeface.NORMAL)
                        itemTv.setTextColor(if (j == idx) activeColor else t.ink3)
                    }
                    main.postDelayed({ onSelect(idx) }, 165)
                }
            }
            textViews.add(tv)
            row.addView(tv, LinearLayout.LayoutParams(0, innerH, 1f))
        }
        container.addView(row, FrameLayout.LayoutParams(-1, innerH))

        container.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val innerW = (right - left - pad * 2).coerceAtLeast(0)
            if (innerW > 0 && labels.isNotEmpty()) {
                val segW = innerW / labels.size
                if (thumb.layoutParams.width != segW) {
                    thumb.layoutParams = (thumb.layoutParams as FrameLayout.LayoutParams).apply {
                        width = segW
                        height = innerH
                    }
                    thumb.translationX = (segW * currentIdx).toFloat()
                }
            }
        }
        return container
    }

    private fun sectionCard(t: UiTheme, titleText: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 18)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16))
            addView(TextView(this@MainActivity).apply {
                text = titleText
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
        }
    }

    private fun vectorIconBtn(t: UiTheme, iconRes: Int, desc: String, onClick: () -> Unit): FrameLayout {
        return FrameLayout(this).apply {
            contentDescription = desc
            background = t.rippleOval(t.surface)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(t.dp(44), t.dp(44))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(t.ink1)
            }, FrameLayout.LayoutParams(t.dp(20), t.dp(20), Gravity.CENTER))
        }.also { t.attachPressFeedback(it, 0.94f) }
    }

    private fun metricCell(
        t: UiTheme,
        num: String,
        lbl: String,
        numColor: Int,
        showDot: Boolean,
        dotVisible: Boolean = false
    ): Triple<TextView, View?, LinearLayout> {
        val numTv = TextView(this).apply {
            text = num
            textSize = 17f
            gravity = Gravity.CENTER
            maxLines = 1
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(numColor)
        }
        var dotView: View? = null
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(numTv)
            if (showDot) {
                dotView = View(this@MainActivity).apply {
                    background = t.oval(t.red)
                    visibility = if (dotVisible) View.VISIBLE else View.GONE
                }
                addView(dotView, LinearLayout.LayoutParams(t.dp(6), t.dp(6)).apply { marginStart = t.dp(5) })
            }
        }
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(topRow, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(this@MainActivity).apply {
                text = lbl
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(t.ink3)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(3) })
        }
        return Triple(numTv, dotView, cell)
    }

    private fun iconPill(t: UiTheme, label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        maxLines = 1
        gravity = Gravity.CENTER
        minWidth = t.dp(36)
        minHeight = t.dp(34)
        setTextColor(t.ink2)
        background = t.rippleBox(t.well, 9)
        setPadding(t.dp(11), t.dp(6), t.dp(11), t.dp(6))
        setOnClickListener { onClick() }
    }

    private fun marginStart(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(dp) }
    private fun marginTop(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(dp) }
    private fun marginTopFull(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(dp) }
    private fun marginBottom(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(dp) }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Lightweight native horizontal-wrapping chip layout for bypass rules. */
    private class FlowChipLayout(
        context: Context,
        private val hGap: Int,
        private val vGap: Int
    ) : ViewGroup(context) {

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            var lineW = 0
            var lineH = 0
            var totalH = paddingTop + paddingBottom
            val childWSpec = MeasureSpec.makeMeasureSpec(maxW.coerceAtLeast(0), MeasureSpec.AT_MOST)
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                c.measure(childWSpec, childHSpec)
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (lineW > 0 && lineW + hGap + cw > maxW) {
                    totalH += lineH + vGap
                    lineW = cw
                    lineH = ch
                } else {
                    lineW = if (lineW == 0) cw else lineW + hGap + cw
                    lineH = maxOf(lineH, ch)
                }
            }
            if (lineH > 0) totalH += lineH
            setMeasuredDimension(resolveSize(MeasureSpec.getSize(widthMeasureSpec), widthMeasureSpec), resolveSize(totalH, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var lineH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > paddingLeft && x + cw > paddingLeft + maxW) {
                    x = paddingLeft
                    y += lineH + vGap
                    lineH = 0
                }
                c.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                lineH = maxOf(lineH, ch)
            }
        }
    }
}
