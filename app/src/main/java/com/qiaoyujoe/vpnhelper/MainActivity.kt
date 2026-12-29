package com.qiaoyujoe.vpnhelper

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private var activeTab = 0 // 0 = 隧道转发, 1 = 节点与分流
    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    private lateinit var rootFrame: FrameLayout
    private lateinit var scrollHost: ScrollView
    private lateinit var contentCol: LinearLayout
    private lateinit var dockDivider: View
    private lateinit var dockBar: LinearLayout
    private var liveBadgeTv: TextView? = null
    private var liveActiveTv: TextView? = null
    private var liveQuicTv: TextView? = null
    private var liveFailTv: TextView? = null
    private var lastRenderSignature: String = ""
    private val ioPool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val activeAnimators = mutableListOf<ObjectAnimator>()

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

    private val qrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val raw = res.data?.getStringExtra("qr").orEmpty()
            val parsed = SettingsStore.parseProxyUri(raw)
            if (parsed != null) {
                AppState.settings.upsertProfile(parsed)
                AppState.notifyChanged()
                toast("已导入扫码配置：${parsed.host}:${parsed.port}")
            } else {
                toast("未识别到有效的代理地址：$raw")
            }
        }
    }

    private var pendingExportCertBytes: ByteArray? = null
    private var pendingExportCertAlias: String = "Charles-CA"

    private val certExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pkix-cert")) { uri: Uri? ->
        val bytes = pendingExportCertBytes
        pendingExportCertBytes = null
        if (uri == null || bytes == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法写入目标文件")
            AlertDialog.Builder(this)
                .setTitle("证书已导出")
                .setMessage("已保存 $pendingExportCertAlias 证书文件。\n\n请在系统“安全 › 加密与凭据 › 安装证书 › CA 证书”中选择刚刚导出的文件完成安装。")
                .setPositiveButton("打开系统安全设置") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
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

    private var pendingOpenAppPicker = false

    private val appListPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            openAppPickerDialogInternal()
        } else {
            AlertDialog.Builder(this)
                .setTitle("需要“获取应用列表”权限")
                .setMessage("小米/HyperOS 系统默认限制读取手机已安装应用。请在应用权限管理中开启“获取应用列表”后再选择分应用抓包。")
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
        AppCompatDelegate.setDefaultNightMode(
            if (AppState.settings.darkTheme) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 201)
        }

        rootFrame = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollHost = ScrollView(this).apply { isFillViewport = true }
        contentCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollHost.addView(contentCol, ViewGroup.LayoutParams(-1, -2))

        dockDivider = View(this)
        dockBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(scrollHost, LinearLayout.LayoutParams(-1, 0, 1f))
        col.addView(dockDivider, LinearLayout.LayoutParams(-1, 1))
        col.addView(dockBar, LinearLayout.LayoutParams(-1, -2))
        rootFrame.addView(col, FrameLayout.LayoutParams(-1, -1))
        setContentView(rootFrame)

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            insetTop = bars.top
            insetBottom = bars.bottom
            insetLeft = bars.left
            insetRight = bars.right
            render()
            insets
        }

        AppState.listen(listener)
        OverlayService.sync(this)
        render()
        runProbe(AppState.settings.activeProfile(), showDialog = false)
    }

    override fun onResume() {
        super.onResume()
        main.post(ticker)
        render()
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        AppState.unlisten(listener)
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
        val sig = currentSignature()
        if (sig == lastRenderSignature && activeTab == 0 && liveBadgeTv != null) {
            updateLiveStats()
        } else {
            render()
        }
    }

    private fun updateLiveStats() {
        val run = AppState.vpnRunning
        liveBadgeTv?.text = if (run) "正在转发 · ${formatDuration(System.currentTimeMillis() - AppState.vpnStartMs)}" else "未连接"
        liveActiveTv?.text = AppState.activeConnections.get().toString()
        liveQuicTv?.text = AppState.blockedQuicCount.get().toString()
        val fails = AppState.failCount.get()
        liveFailTv?.text = "$fails ▸"
    }

    private fun render() {
        lastRenderSignature = currentSignature()
        activeAnimators.forEach { it.cancel() }
        activeAnimators.clear()
        liveBadgeTv = null
        liveActiveTv = null
        liveQuicTv = null
        liveFailTv = null
        val prevScrollY = scrollHost.scrollY
        val t = UiTheme(this, AppState.settings.darkTheme)
        WindowInsetsControllerCompat(window, rootFrame).apply {
            isAppearanceLightStatusBars = !t.dark
            isAppearanceLightNavigationBars = !t.dark
        }
        rootFrame.setBackgroundColor(t.bg)

        contentCol.removeAllViews()
        val pad = t.dp(14)
        contentCol.setPadding(
            pad + insetLeft,
            insetTop + t.dp(10),
            pad + insetRight,
            t.dp(18)
        )

        if (activeTab == 0) renderTunnelTab(t) else renderRoutesTab(t)
        renderDock(t)
        scrollHost.post { scrollHost.scrollTo(0, prevScrollY) }
    }

    // -------------------------------------------------------------------------
    // Tab 1: 首页转发（极简无边框卡片 + 开关分组风格）
    // -------------------------------------------------------------------------
    private fun renderTunnelTab(t: UiTheme) {
        val settings = AppState.settings
        val profiles = settings.profiles
        val active = settings.activeProfile()
        val running = AppState.vpnRunning

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(2), t.dp(4), t.dp(2), t.dp(4))
        }
        topBar.addView(TextView(this).apply {
            text = "VPN 助手"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(vectorIconBtn(t, R.drawable.ic_qr) {
            qrLauncher.launch(Intent(this, QrScanActivity::class.java))
        }, LinearLayout.LayoutParams(t.dp(38), t.dp(38)))
        topBar.addView(vectorIconBtn(t, R.drawable.ic_settings) {
            openToolsDialog()
        }, LinearLayout.LayoutParams(t.dp(38), t.dp(38)).apply { marginStart = t.dp(8) })
        contentCol.addView(topBar, marginBottom(t, 12))

        // Unhealthy probe notice (only when idle & last probe failed; cleared on reconnect)
        if (!active.healthy && !running) {
            val notice = TextView(this).apply {
                text = "目标 ${active.host}:${active.port} 最近检测异常，请先测连通或检查防火墙 / Access Control。"
                textSize = 12f
                setTextColor(t.red)
                background = t.box(t.redBg, 14)
                setPadding(t.dp(14), t.dp(11), t.dp(14), t.dp(11))
            }
            contentCol.addView(notice, marginBottom(t, 12))
        }

        // 1) Hero Connection Card (borderless modern surface; subtle luminous rim when active)
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (running) t.box(t.surface, 20, t.green, 1) else t.box(t.surface, 20)
            if (!t.dark) elevation = t.dp(2).toFloat()
            setPadding(t.dp(16), t.dp(16), t.dp(16), t.dp(16))
        }

        // Status + Connectivity Pill Row (with live radar pulse beacon when running)
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val beaconWrap = FrameLayout(this)
        val dot = View(this).apply {
            background = t.oval(if (running) t.green else t.ink3)
        }
        if (running) {
            val ring = View(this).apply {
                background = t.oval(Color.TRANSPARENT, t.green, 1)
            }
            beaconWrap.addView(ring, FrameLayout.LayoutParams(t.dp(10), t.dp(10), Gravity.CENTER))
            val sx = ObjectAnimator.ofFloat(ring, "scaleX", 1f, 2.3f).apply {
                duration = 1400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); start()
            }
            val sy = ObjectAnimator.ofFloat(ring, "scaleY", 1f, 2.3f).apply {
                duration = 1400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); start()
            }
            val al = ObjectAnimator.ofFloat(ring, "alpha", 0.85f, 0f).apply {
                duration = 1400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); start()
            }
            activeAnimators.addAll(listOf(sx, sy, al))
        }
        beaconWrap.addView(dot, FrameLayout.LayoutParams(t.dp(8), t.dp(8), Gravity.CENTER))

        val badge = TextView(this).apply {
            text = if (running) "正在转发 · ${formatDuration(System.currentTimeMillis() - AppState.vpnStartMs)}" else "未连接"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (running) t.green else t.ink2)
        }
        liveBadgeTv = badge
        val statusLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(beaconWrap, LinearLayout.LayoutParams(t.dp(20), t.dp(20)))
            addView(badge, marginStart(t, 4))
        }

        val isProbing = AppState.probingProfileId == active.id
        val isTestedOk = active.healthy && active.latencyText != "未检测"
        val connText = when {
            isProbing -> "测通中…"
            !active.healthy -> "✕ ${active.latencyText}"
            isTestedOk -> "● ${active.latencyText}"
            else -> "未测通"
        }
        val connFg = when {
            isProbing -> t.blue
            !active.healthy -> t.red
            isTestedOk -> t.green
            else -> t.ink3
        }
        val connBg = when {
            isProbing -> t.blueBg
            !active.healthy -> t.redBg
            isTestedOk -> t.greenBg
            else -> t.card
        }
        val connPill = TextView(this).apply {
            text = connText
            textSize = 11f
            isSingleLine = true
            setTypeface(null, Typeface.BOLD)
            setTextColor(connFg)
            background = t.rippleBox(connBg, 10)
            setPadding(t.dp(9), t.dp(4), t.dp(9), t.dp(4))
            setOnClickListener { runProbe(active) }
        }
        statusRow.addView(statusLeft, LinearLayout.LayoutParams(0, -2, 1f))
        statusRow.addView(connPill)
        hero.addView(statusRow, marginBottom(t, 14))

        // Target Endpoint Area (tap to edit, swipe to switch if multiple profiles)
        val targetBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.card, 14)
            isClickable = true
            setPadding(t.dp(14), t.dp(13), t.dp(14), t.dp(13))
            val detector = GestureDetector(this@MainActivity, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    openProfileEditor(active)
                    return true
                }
                override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                    if (profiles.size > 1 && e1 != null && kotlin.math.abs(e2.x - e1.x) > kotlin.math.abs(e2.y - e1.y) && kotlin.math.abs(e2.x - e1.x) > t.dp(40)) {
                        stepProfile(if (e2.x < e1.x) 1 else -1)
                        return true
                    }
                    return false
                }
            })
            setOnTouchListener { _, ev ->
                detector.onTouchEvent(ev)
                true
            }
        }
        val targetInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nameLine.addView(TextView(this).apply {
            text = active.name
            textSize = 16f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        if (active.hasAuth) {
            nameLine.addView(TextView(this).apply {
                text = "AUTH"
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.blue)
                background = t.box(t.blueBg, 6)
                setPadding(t.dp(5), t.dp(1), t.dp(5), t.dp(1))
            }, marginStart(t, 6))
        }
        targetInfo.addView(nameLine)
        targetInfo.addView(TextView(this).apply {
            text = "${active.host}:${active.port}"
            textSize = 13.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            setTextColor(t.blue)
        }, marginTop(t, 3))
        targetBox.addView(targetInfo, LinearLayout.LayoutParams(0, -2, 1f))
        targetBox.addView(TextView(this).apply {
            text = "编辑 ▸"
            textSize = 12f
            setTextColor(t.ink3)
        }, marginStart(t, 8))
        hero.addView(targetBox, marginBottom(t, 12))

        // Futuristic 60fps Canvas Telemetry Flow Bar (standby radar sweep + active glowing data stream)
        val scopeTag = if (settings.scope == ProxyScope.GLOBAL) "全局流量" else "${settings.selectedPackages.size} 个 App"
        val flowView = TelemetryFlowView(
            context = this,
            dark = t.dark,
            active = running,
            sniOn = settings.sniSniff,
            leftLabel = scopeTag,
            midLabel = if (settings.sniSniff) "SNI 引擎" else "直通",
            rightLabel = "${active.mode.shortLabel} :${active.port}"
        )
        hero.addView(flowView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(10) })

        // 3-way Protocol Segmented Bar
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = t.box(t.card, 12)
            setPadding(t.dp(3), t.dp(3), t.dp(3), t.dp(3))
        }
        ProxyMode.entries.forEach { m ->
            val selected = active.mode == m
            modeBar.addView(TextView(this).apply {
                text = m.label
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) t.ink1 else t.ink2)
                background = if (selected) t.rippleBox(t.card2, 10) else t.rippleTransparent(10)
                if (selected && !t.dark) elevation = t.dp(1).toFloat()
                setPadding(0, t.dp(9), 0, t.dp(9))
                setOnClickListener {
                    settings.upsertProfile(active.copy(mode = m))
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        hero.addView(modeBar)
        contentCol.addView(hero, marginBottom(t, 14))

        // 2) Standalone Primary Action Row (separated cleanly from telemetry card)
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val powerBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = t.rippleBox(if (running) t.redBg else t.green, 16)
            if (!t.dark && !running) elevation = t.dp(2).toFloat()
            setPadding(0, t.dp(15), 0, t.dp(15))
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                }
                false
            }
            setOnClickListener { toggleVpn() }
        }
        powerBtn.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_power)
            setColorFilter(if (running) t.red else t.onAccent)
        }, LinearLayout.LayoutParams(t.dp(18), t.dp(18)).apply { marginEnd = t.dp(8) })
        powerBtn.addView(TextView(this).apply {
            text = if (running) "停止转发" else "启动转发"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (running) t.red else t.onAccent)
        })
        val probeBtn = TextView(this).apply {
            text = "测连通"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
            background = t.rippleBox(t.surface, 16)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(t.dp(20), t.dp(15), t.dp(20), t.dp(15))
            setOnClickListener { runProbe(active) }
        }
        actionRow.addView(powerBtn, LinearLayout.LayoutParams(0, -2, 1f))
        actionRow.addView(probeBtn, marginStart(t, 10))
        contentCol.addView(actionRow, marginBottom(t, 14))

        // 3) Clean 3-Column Metrics Card
        val health = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.surface, 18)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setPadding(0, t.dp(14), 0, t.dp(14))
            setOnClickListener { openDiagDialog() }
        }
        val activeCell = healthCell(t, AppState.activeConnections.get().toString(), "活跃连接", t.ink1)
        val quicCell = healthCell(t, AppState.blockedQuicCount.get().toString(), "拦截 QUIC", t.ink1)
        val fails = AppState.failCount.get()
        val failCell = healthCell(t, "$fails ▸", "异常诊断", if (fails > 0) t.red else t.ink1)
        liveActiveTv = activeCell.getChildAt(0) as? TextView
        liveQuicTv = quicCell.getChildAt(0) as? TextView
        liveFailTv = failCell.getChildAt(0) as? TextView

        health.addView(activeCell, LinearLayout.LayoutParams(0, -2, 1f))
        health.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(1, t.dp(28)))
        health.addView(quicCell, LinearLayout.LayoutParams(0, -2, 1f))
        health.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(1, t.dp(28)))
        health.addView(failCell, LinearLayout.LayoutParams(0, -2, 1f))
        contentCol.addView(health, marginBottom(t, 10))

        contentCol.addView(TextView(this).apply {
            text = "请求明细请在电脑端抓包工具查看 · 手机端仅保留内存诊断缓冲"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
            setPadding(0, t.dp(4), 0, t.dp(8))
        })
    }

    // -------------------------------------------------------------------------
    // V3 Tab 2: 节点与分流
    // -------------------------------------------------------------------------
    private fun renderRoutesTab(t: UiTheme) {
        val settings = AppState.settings
        val active = settings.activeProfile()

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(t.dp(2), t.dp(4), t.dp(2), t.dp(4))
        }
        topBar.addView(TextView(this).apply {
            text = "节点与分流"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(vectorIconBtn(t, R.drawable.ic_plus) { openProfileEditor(null) })
        contentCol.addView(topBar, marginBottom(t, 12))

        // Profiles List
        val profCard = sectionCard(t, "代理节点 (${settings.profiles.size})")
        settings.profiles.forEach { p ->
            val isSel = p.id == active.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = t.rippleBox(if (isSel) t.greenBg else t.card, 12)
                setPadding(t.dp(12), t.dp(11), t.dp(12), t.dp(11))
                setOnClickListener {
                    settings.activeProfileId = p.id
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }
            row.addView(View(this).apply {
                background = t.oval(if (isSel) t.green else t.ink3)
            }, LinearLayout.LayoutParams(t.dp(8), t.dp(8)).apply { marginEnd = t.dp(10) })
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = p.name + if (p.hasAuth) " · AUTH" else ""
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
            info.addView(TextView(this).apply {
                text = "${p.mode.shortLabel} · ${p.host}:${p.port}"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(t.ink2)
            })
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(iconPill(t, "编辑") { openProfileEditor(p) })
            if (settings.profiles.size > 1) {
                row.addView(iconPill(t, "删") {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("删除代理配置")
                        .setMessage("确认删除「${p.name}」(${p.host}:${p.port})？")
                        .setPositiveButton("删除") { _, _ ->
                            settings.deleteProfile(p.id)
                            ProxyVpnService.restartIfRunning(this@MainActivity)
                            render()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }, marginStart(t, 6))
            }
            profCard.addView(row, marginTopFull(t, 8))
        }
        contentCol.addView(profCard, marginBottom(t, 12))

        // Scope Card: clean mode switch + inline selected app list when in per-app mode
        val scopeCard = sectionCard(t, "代理范围")
        val scopeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = t.box(t.card, 11, t.line, 1)
            setPadding(t.dp(3), t.dp(3), t.dp(3), t.dp(3))
        }
        val isGlobal = settings.scope == ProxyScope.GLOBAL
        val globalBtn = TextView(this).apply {
            text = "全局接管"
            textSize = 12.5f
            isSingleLine = true
            gravity = Gravity.CENTER
            setTypeface(null, if (isGlobal) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (isGlobal) t.ink1 else t.ink2)
            background = if (isGlobal) t.rippleBox(t.card2, 9, t.line, 1) else t.rippleTransparent(9)
            setPadding(0, t.dp(10), 0, t.dp(10))
            setOnClickListener {
                if (!isGlobal) {
                    settings.scope = ProxyScope.GLOBAL
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }
        }
        val selBtn = TextView(this).apply {
            text = if (settings.selectedPackages.isEmpty()) "分应用代理" else "分应用 (${settings.selectedPackages.size})"
            textSize = 12.5f
            isSingleLine = true
            gravity = Gravity.CENTER
            setTypeface(null, if (!isGlobal) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (!isGlobal) t.blue else t.ink2)
            background = if (!isGlobal) t.rippleBox(t.blueBg, 9, t.blue, 1) else t.rippleTransparent(9)
            setPadding(0, t.dp(10), 0, t.dp(10))
            setOnClickListener {
                if (settings.selectedPackages.isEmpty()) {
                    openAppPickerDialog()
                } else if (isGlobal) {
                    settings.scope = ProxyScope.SELECTED
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }
        }
        scopeBar.addView(globalBtn, LinearLayout.LayoutParams(0, -1, 1f))
        scopeBar.addView(selBtn, LinearLayout.LayoutParams(0, -1, 1f))
        scopeCard.addView(scopeBar, marginTopFull(t, 10))

        if (isGlobal) {
            scopeCard.addView(TextView(this).apply {
                text = "当前接管手机全部应用流量（已自动排除 VPN 助手防回环）；切换到“分应用代理”可仅抓指定 App。"
                textSize = 11.5f
                setTextColor(t.ink3)
            }, marginTopFull(t, 10))
        } else {
            val pm = packageManager
            val iconSz = t.dp(26)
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
                        background = t.box(t.card, 10)
                        setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8))
                    }
                    val iv = android.widget.ImageView(this).apply {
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
                    val removeBtn = TextView(this).apply {
                        text = "移除"
                        textSize = 11.5f
                        setTextColor(t.red)
                        setPadding(t.dp(8), t.dp(4), t.dp(4), t.dp(4))
                        setOnClickListener {
                            val next = settings.selectedPackages.toMutableSet().apply { remove(pkg) }
                            settings.selectedPackages = next
                            if (next.isEmpty()) settings.scope = ProxyScope.GLOBAL
                            ProxyVpnService.restartIfRunning(this@MainActivity)
                            render()
                        }
                    }
                    appRow.addView(iv, LinearLayout.LayoutParams(iconSz, iconSz).apply { marginEnd = t.dp(9) })
                    appRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
                    appRow.addView(removeBtn)
                    scopeCard.addView(appRow, marginTopFull(t, 7))
                }
            }
            val manageBtn = TextView(this).apply {
                text = "+ 添加 / 管理抓包应用"
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.blue)
                background = t.rippleBox(t.blueBg, 10, t.blue, 1)
                setPadding(0, t.dp(10), 0, t.dp(10))
                setOnClickListener { openAppPickerDialog() }
            }
            scopeCard.addView(manageBtn, marginTopFull(t, 10))
        }
        contentCol.addView(scopeCard, marginBottom(t, 12))

        // Bypass Rules Card
        val bypassCard = sectionCard(t, "直连绕过名单（跳过代理）")
        bypassCard.addView(TextView(this).apply {
            text = settings.bypassRules.joinToString(" , ")
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink2)
            background = t.box(t.card, 10)
            setPadding(t.dp(10), t.dp(10), t.dp(10), t.dp(10))
        }, marginTopFull(t, 8))
        bypassCard.addView(TextView(this).apply {
            text = "编辑绕过规则 ▸"
            textSize = 12.5f
            setTextColor(t.blue)
            setPadding(0, t.dp(8), 0, t.dp(2))
            setOnClickListener { openBypassEditor() }
        })
        contentCol.addView(bypassCard)
    }

    // -------------------------------------------------------------------------
    // Bottom 2-Tab Navigation Bar with crisp vector icons
    // -------------------------------------------------------------------------
    private fun renderDock(t: UiTheme) {
        dockDivider.setBackgroundColor(t.line)
        dockBar.removeAllViews()
        dockBar.setBackgroundColor(t.surface)
        dockBar.setPadding(t.dp(16) + insetLeft, t.dp(6), t.dp(16) + insetRight, t.dp(6) + insetBottom)

        listOf(
            Triple(0, "转发", R.drawable.ic_tunnel),
            Triple(1, "节点与分流", R.drawable.ic_nodes)
        ).forEach { (idx, label, iconRes) ->
            val active = activeTab == idx
            val tabCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = t.rippleTransparent(12)
                setPadding(0, t.dp(4), 0, t.dp(4))
                setOnClickListener {
                    activeTab = idx
                    render()
                }
            }
            tabCol.addView(android.widget.ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(if (active) t.green else t.ink3)
            }, LinearLayout.LayoutParams(t.dp(21), t.dp(21)))
            tabCol.addView(TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) t.green else t.ink3)
            }, marginTop(t, 3))
            dockBar.addView(tabCol, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    // -------------------------------------------------------------------------
    // Actions & Dialogs
    // -------------------------------------------------------------------------
    private fun toggleVpn() {
        if (AppState.vpnRunning) {
            ProxyVpnService.stop(this)
            return
        }
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnLauncher.launch(prep)
        } else {
            startVpnAndProbe()
        }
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
                } else if (!res.ok) {
                    toast(res.summary)
                }
            }
        }
    }

    private fun stepProfile(delta: Int) {
        val list = AppState.settings.profiles
        if (list.isEmpty()) return
        val cur = list.indexOfFirst { it.id == AppState.settings.activeProfileId }.coerceAtLeast(0)
        val next = (cur + delta + list.size) % list.size
        AppState.settings.activeProfileId = list[next].id
        ProxyVpnService.restartIfRunning(this)
        render()
    }

    private fun openProfileEditor(existing: ProxyProfile?) {
        val pad = (18 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameEt = EditText(this).apply { hint = "配置名称（如 公司 Charles）"; setText(existing?.name ?: "") }
        val hostEt = EditText(this).apply { hint = "代理 IP / 域名（如 192.168.1.100）"; setText(existing?.host ?: "") }
        val portEt = EditText(this).apply {
            hint = "端口（如 8888）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(existing?.port?.toString() ?: "8888")
        }
        val userEt = EditText(this).apply { hint = "用户名（可选，留空免鉴权）"; setText(existing?.username ?: "") }
        val passEt = EditText(this).apply {
            hint = "密码（可选）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(existing?.password ?: "")
        }
        col.addView(nameEt); col.addView(hostEt); col.addView(portEt); col.addView(userEt); col.addView(passEt)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "新增代理配置" else "编辑代理配置")
            .setView(col)
            .setPositiveButton("保存") { _, _ ->
                val host = hostEt.text.toString().trim()
                val port = portEt.text.toString().trim().toIntOrNull() ?: 0
                if (host.isEmpty() || port !in 1..65535) {
                    toast("请填写有效的 IP 与端口 (1-65535)")
                    return@setPositiveButton
                }
                val prof = ProxyProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameEt.text.toString().trim().ifBlank { "$host:$port" },
                    host = host,
                    port = port,
                    mode = existing?.mode ?: ProxyMode.HTTP,
                    username = userEt.text.toString().trim(),
                    password = passEt.text.toString()
                )
                AppState.settings.upsertProfile(prof)
                ProxyVpnService.restartIfRunning(this)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openAppPickerDialog() {
        val miuiPerm = "com.android.permission.GET_INSTALLED_APPS"
        val hasMiuiPermDef = try {
            packageManager.getPermissionInfo(miuiPerm, 0) != null
        } catch (_: Exception) {
            false
        }
        if (hasMiuiPermDef && ContextCompat.checkSelfPermission(this, miuiPerm) != PackageManager.PERMISSION_GRANTED) {
            appListPermLauncher.launch(miuiPerm)
            return
        }
        openAppPickerDialogInternal()
    }

    private fun openAppPickerDialogInternal() {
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

        // Ensure launcher-discovered apps are also included even if getInstalledApplications filtered them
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
        val pad = (14 * resources.displayMetrics.density).toInt()
        val iconSize = (34 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        var showAllSystem = false
        val sysToggle = CheckBox(this).apply {
            text = "显示无桌面图标的系统/后台组件"
            textSize = 12f
            isChecked = false
        }
        var currentItems = installed.filter { it.launchable || chosen.contains(it.pkg) }

        val listView = android.widget.ListView(this)
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount(): Int = currentItems.size
            override fun getItem(position: Int): Any = currentItems[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = currentItems[position]
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (7 * resources.displayMetrics.density).toInt(), 0, (7 * resources.displayMetrics.density).toInt())
                    addView(android.widget.ImageView(this@MainActivity), LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = (10 * resources.displayMetrics.density).toInt()
                    })
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(this@MainActivity).apply { textSize = 13.5f; setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        addView(TextView(this@MainActivity).apply { textSize = 11f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(CheckBox(this@MainActivity).apply { isFocusable = false; isClickable = false })
                }
                val iconView = row.getChildAt(0) as android.widget.ImageView
                val textCol = row.getChildAt(1) as LinearLayout
                val titleTv = textCol.getChildAt(0) as TextView
                val pkgTv = textCol.getChildAt(1) as TextView
                val cb = row.getChildAt(2) as CheckBox

                try { iconView.setImageDrawable(pm.getApplicationIcon(item.pkg)) } catch (_: Exception) { iconView.setImageDrawable(null) }
                titleTv.text = if (item.isSystem) "${item.label} [系统]" else item.label
                pkgTv.text = item.pkg
                cb.isChecked = chosen.contains(item.pkg)
                return row
            }
        }
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, pos, _ ->
            val pkg = currentItems[pos].pkg
            if (chosen.contains(pkg)) chosen.remove(pkg) else chosen.add(pkg)
            adapter.notifyDataSetChanged()
        }
        sysToggle.setOnCheckedChangeListener { _, checked ->
            showAllSystem = checked
            currentItems = installed.filter { showAllSystem || it.launchable || chosen.contains(it.pkg) }
            adapter.notifyDataSetChanged()
        }

        container.addView(sysToggle)
        container.addView(listView, LinearLayout.LayoutParams(-1, (400 * resources.displayMetrics.density).toInt()))

        AlertDialog.Builder(this)
            .setTitle("直接勾选要抓包的 App（共 ${currentItems.size} 个）")
            .setView(container)
            .setPositiveButton("应用分流") { _, _ ->
                AppState.settings.selectedPackages = chosen
                AppState.settings.scope = if (chosen.isEmpty()) ProxyScope.GLOBAL else ProxyScope.SELECTED
                ProxyVpnService.restartIfRunning(this)
                render()
            }
            .setNeutralButton("清空重选") { _, _ ->
                AppState.settings.selectedPackages = emptySet()
                AppState.settings.scope = ProxyScope.GLOBAL
                ProxyVpnService.restartIfRunning(this)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openBypassEditor() {
        val et = EditText(this).apply {
            setText(AppState.settings.bypassRules.joinToString("\n"))
            minLines = 5
            hint = "每行一条规则，例如：\n192.168.*\n*.apple.com"
        }
        AlertDialog.Builder(this)
            .setTitle("直连绕过规则（支持 * 通配）")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                AppState.settings.bypassRules = et.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openDiagDialog() {
        val entries = AppState.snapshotDiags()
        val msg = if (entries.isEmpty()) {
            "当前内存环形缓冲暂无异常记录。\n抓包请求明细请直接在电脑端 Charles / Fiddler 查看。"
        } else {
            entries.take(40).joinToString("\n\n") { e ->
                "[${e.time}] ${e.host}\n${e.tag}: ${e.detail}"
            }
        }
        AlertDialog.Builder(this)
            .setTitle("内存连接诊断 (${entries.size}/150)")
            .setMessage(msg)
            .setPositiveButton("关闭", null)
            .setNeutralButton("清空计数") { _, _ ->
                AppState.clearDiags()
                render()
            }
            .show()
    }

    private fun openToolsDialog() {
        val t = UiTheme(this, AppState.settings.darkTheme)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(16), t.dp(14), t.dp(16), t.dp(16))
        }
        val dialog = AlertDialog.Builder(this)
            .setView(body)
            .create()
        dialog.window?.setBackgroundDrawable(t.box(t.bg, 22))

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
        head.addView(iconPill(t, "关闭") { dialog.dismiss() })
        body.addView(head, marginBottom(t, 12))

        // Highlighted Cert Install Card at top (front & center)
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
        certCard.addView(TextView(this).apply {
            text = "▸"
            textSize = 14f
            setTextColor(t.ink3)
        })
        body.addView(certCard, marginBottom(t, 12))

        // Switch Card: Floating Overlay + SNI + QUIC + Dark Theme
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
        switchCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        switchCard.addView(switchRow(
            "域名还原 (SNI / Host)",
            "自动识别 HTTPS 域名，确保抓包工具显示完整域名",
            AppState.settings.sniSniff
        ) { on ->
            AppState.settings.sniSniff = on
            render()
        })
        switchCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        switchCard.addView(switchRow(
            "防漏抓 (屏蔽 UDP 443)",
            "禁用 HTTP/3 QUIC，强制降级回 TCP 抓包",
            AppState.settings.blockQuic
        ) { on ->
            AppState.settings.blockQuic = on
            render()
        })
        switchCard.addView(View(this).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, 1))
        switchCard.addView(switchRow(
            "深色主题",
            "切换暗色 / 浅色界面风格",
            AppState.settings.darkTheme
        ) { wantDark ->
            AppState.settings.darkTheme = wantDark
            AppCompatDelegate.setDefaultNightMode(
                if (wantDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
            dialog.dismiss()
            render()
        })
        body.addView(switchCard, marginBottom(t, 12))

        // Action Card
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
                setPadding(0, t.dp(11), 0, t.dp(11))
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
            row.addView(TextView(this).apply {
                text = "▸"
                textSize = 14f
                setTextColor(t.ink3)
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
            text = "VPN 助手 v${BuildConfig.VERSION_NAME}"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
        }, marginTopFull(t, 12))

        dialog.show()
    }

    private fun toggleOverlay() {
        if (AppState.settings.overlayEnabled) {
            AppState.settings.overlayEnabled = false
            OverlayService.sync(this)
            render()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            overlayPermLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } else {
            AppState.settings.overlayEnabled = true
            OverlayService.sync(this)
            render()
        }
    }

    private fun openCertHelperDialog() {
        val t = UiTheme(this, AppState.settings.darkTheme)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            setPadding(t.dp(18), t.dp(16), t.dp(18), t.dp(18))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(t.bg)
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this)
            .setView(scroll)
            .create()
        dialog.window?.setBackgroundDrawable(t.box(t.bg, 22))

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

        fun renderSheet() {
            ioPool.execute {
                val installedCas = CertHelper.listInstalledUserCas()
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
                    head.addView(TextView(this).apply {
                        text = "关闭"
                        textSize = 12.5f
                        setTextColor(t.ink2)
                        background = t.rippleBox(t.card, 10)
                        setPadding(t.dp(11), t.dp(6), t.dp(11), t.dp(6))
                        setOnClickListener { dialog.dismiss() }
                    }, marginStart(t, 6))
                    body.addView(head, marginBottom(t, 14))

                    // Borderless Status Card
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
                        addView(android.widget.ImageView(this@MainActivity).apply {
                            setImageResource(R.drawable.ic_tunnel)
                            setColorFilter(if (hasCa) t.green else t.amber)
                        }, FrameLayout.LayoutParams(t.dp(18), t.dp(18), Gravity.CENTER))
                    }
                    val statusInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    statusInfo.addView(TextView(this).apply {
                        text = if (hasCa) "系统已安装用户 CA (${installedCas.size})" else "尚未检测到用户 CA 证书"
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(if (hasCa) t.green else t.ink1)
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
                                background = t.box(t.card, 10)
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
                    body.addView(statusCard, marginBottom(t, 16))

                    // Step 1: 2x3 Clean Tool Preset Grid
                    val prof = AppState.settings.activeProfile()
                    body.addView(
                        stepHeader("1", "选择抓包工具并导出证书", "将通过当前代理 ${prof.host}:${prof.port} 下载"),
                        marginBottom(t, 10)
                    )

                    val presets = CertPresets.ALL
                    var i = 0
                    while (i < presets.size) {
                        val gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                        for (colIdx in 0..1) {
                            val idx = i + colIdx
                            if (idx < presets.size) {
                                val p = presets[idx]
                                val card = LinearLayout(this).apply {
                                    orientation = LinearLayout.VERTICAL
                                    background = t.rippleBox(t.surface, 14)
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
                                    text = "导出"
                                    textSize = 10.5f
                                    setTypeface(null, Typeface.BOLD)
                                    setTextColor(t.blue)
                                    background = t.box(t.blueBg, 6)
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
                        body.addView(gridRow, marginBottom(t, 9))
                        i += 2
                    }

                    // Step 2: System Install Actions
                    body.addView(
                        stepHeader("2", "在系统安全设置中安装证书", "路径：安全 › 加密与凭据 › 安装证书 › CA 证书"),
                        marginTopFull(t, 8)
                    )

                    val openSysBtn = TextView(this).apply {
                        text = "打开系统安全设置"
                        textSize = 14.5f
                        gravity = Gravity.CENTER
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.onAccent)
                        background = t.rippleBox(t.green, 14)
                        setPadding(0, t.dp(13), 0, t.dp(13))
                        setOnClickListener {
                            try {
                                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                            } catch (_: Exception) {
                                startActivity(Intent(Settings.ACTION_SETTINGS))
                            }
                        }
                    }
                    body.addView(openSysBtn, marginTopFull(t, 10))

                    val customBtn = TextView(this).apply {
                        text = "自定义证书 URL 下载"
                        textSize = 13f
                        gravity = Gravity.CENTER
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(t.ink2)
                        background = t.rippleBox(t.surface, 14)
                        if (!t.dark) elevation = t.dp(1).toFloat()
                        setPadding(0, t.dp(11), 0, t.dp(11))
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
                    body.addView(customBtn, marginTopFull(t, 8))

                    body.addView(TextView(this).apply {
                        text = "装完后回到本页点右上角“刷新”即可确认证书生效"
                        textSize = 11f
                        gravity = Gravity.CENTER
                        setTextColor(t.ink3)
                    }, marginTopFull(t, 10))
                }
            }
        }

        dialog.show()
        renderSheet()
    }

    private fun downloadAndInstallCert(url: String, alias: String, fileName: String) {
        val prof = AppState.settings.activeProfile()
        toast("正在通过 ${prof.host}:${prof.port} 下载 $alias 证书…")
        ioPool.execute {
            try {
                val bytes = CertHelper.downloadViaProxy(this, url, prof)
                main.post {
                    pendingExportCertBytes = bytes
                    pendingExportCertAlias = alias
                    certExporter.launch(fileName)
                }
            } catch (e: Exception) {
                main.post {
                    AlertDialog.Builder(this)
                        .setTitle("下载证书失败")
                        .setMessage("无法通过 ${prof.host}:${prof.port} 下载 $url\n\n原因：${e.message}\n\n请先点首页“测连通”确认电脑端代理已开启并放行本机。")
                        .setPositiveButton("确定", null)
                        .show()
                }
            }
        }
    }

    private fun openImportJsonDialog() {
        val et = EditText(this).apply {
            hint = "粘贴之前导出的 JSON 配置"
            minLines = 5
        }
        AlertDialog.Builder(this)
            .setTitle("导入配置 JSON")
            .setView(et)
            .setPositiveButton("导入") { _, _ ->
                try {
                    val count = AppState.settings.importConfigJson(et.text.toString())
                    ProxyVpnService.restartIfRunning(this)
                    render()
                    toast("成功导入 $count 个代理配置")
                } catch (e: Exception) {
                    toast("JSON 格式错误：${e.message}")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Small UI Builders
    // -------------------------------------------------------------------------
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

    private fun vectorIconBtn(t: UiTheme, iconRes: Int, onClick: () -> Unit): FrameLayout {
        return FrameLayout(this).apply {
            background = t.rippleOval(t.surface)
            if (!t.dark) elevation = t.dp(1).toFloat()
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(t.dp(38), t.dp(38))
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(t.ink1)
            }, FrameLayout.LayoutParams(t.dp(19), t.dp(19), Gravity.CENTER))
        }
    }

    private fun pipeNode(
        t: UiTheme,
        titleText: String,
        subText: String,
        fgColor: Int,
        bgColor: Int,
        borderColor: Int
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(TextView(this@MainActivity).apply {
                text = titleText
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(fgColor)
                background = t.box(bgColor, 7, borderColor, 1)
                setPadding(t.dp(7), t.dp(4), t.dp(7), t.dp(4))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(this@MainActivity).apply {
                text = subText
                textSize = 9.5f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(t.ink3)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(3) })
        }
    }

    private fun pipeWire(t: UiTheme, flowing: Boolean, phaseDelayMs: Long): FrameLayout {
        val box = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val track = View(this).apply {
            background = t.box(t.line, 2)
        }
        box.addView(track, FrameLayout.LayoutParams(-1, t.dp(2), Gravity.CENTER_VERTICAL).apply {
            bottomMargin = t.dp(6)
        })
        if (flowing) {
            val pulse = View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.TRANSPARENT, t.green, Color.TRANSPARENT)
                ).apply { cornerRadius = t.dp(2).toFloat() }
                translationX = -t.dp(18).toFloat()
            }
            box.addView(pulse, FrameLayout.LayoutParams(t.dp(18), t.dp(2), Gravity.CENTER_VERTICAL).apply {
                bottomMargin = t.dp(6)
            })
            val anim = ObjectAnimator.ofFloat(pulse, "translationX", -t.dp(18).toFloat(), t.dp(32).toFloat()).apply {
                duration = 1200
                startDelay = phaseDelayMs
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                start()
            }
            activeAnimators.add(anim)
        }
        return box
    }

    private fun guardTile(
        t: UiTheme,
        topLabel: String,
        stateLabel: String,
        valueLabel: String,
        enabled: Boolean,
        accent: Int,
        accentBg: Int,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(if (enabled) accentBg else t.surface, 13, if (enabled) accent else t.line, 1)
            setPadding(t.dp(10), t.dp(10), t.dp(10), t.dp(10))
            setOnClickListener { onClick() }
            val top = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            top.addView(TextView(this@MainActivity).apply {
                text = topLabel
                textSize = 10.5f
                setTextColor(t.ink2)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            top.addView(TextView(this@MainActivity).apply {
                text = stateLabel
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (enabled) accent else t.ink3)
            })
            addView(top)
            addView(TextView(this@MainActivity).apply {
                text = valueLabel
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            }, marginTop(t, 4))
        }
    }

    private fun healthCell(t: UiTheme, num: String, lbl: String, numColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(TextView(this@MainActivity).apply {
                text = num
                textSize = 16f
                gravity = Gravity.CENTER
                maxLines = 1
                setTypeface(null, Typeface.BOLD)
                setTextColor(numColor)
            }, LinearLayout.LayoutParams(-1, -2))
            addView(TextView(this@MainActivity).apply {
                text = lbl
                textSize = 10.5f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(t.ink3)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(2) })
        }
    }

    private fun iconPill(t: UiTheme, label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        maxLines = 1
        gravity = Gravity.CENTER
        minWidth = t.dp(34)
        minHeight = t.dp(32)
        setTextColor(t.ink1)
        background = t.rippleBox(t.card, 9, t.line, 1)
        setPadding(t.dp(10), t.dp(6), t.dp(10), t.dp(6))
        setOnClickListener { onClick() }
    }

    private fun marginStart(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(dp) }
    private fun marginTop(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(dp) }
    private fun marginTopFull(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(dp) }
    private fun marginBottom(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(dp) }

    private fun formatDuration(ms: Long): String {
        val sec = (ms / 1000).coerceAtLeast(0)
        val m = sec / 60
        val s = sec % 60
        return "%02d:%02d".format(m, s)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
