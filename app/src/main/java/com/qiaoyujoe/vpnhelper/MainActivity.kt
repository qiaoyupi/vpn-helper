package com.qiaoyujoe.vpnhelper

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private var activeTab = 0 // 0 = 隧道转发, 1 = 节点与分流
    private lateinit var rootFrame: FrameLayout
    private lateinit var scrollHost: ScrollView
    private lateinit var contentCol: LinearLayout
    private lateinit var dockBar: LinearLayout
    private val ioPool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    private val listener = Runnable { render() }
    private val ticker = object : Runnable {
        override fun run() {
            if (AppState.vpnRunning && activeTab == 0) render()
            main.postDelayed(this, 1000)
        }
    }

    private val vpnLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            ProxyVpnService.start(this)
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

        dockBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(scrollHost, LinearLayout.LayoutParams(-1, 0, 1f))
        col.addView(dockBar, LinearLayout.LayoutParams(-1, -2))
        rootFrame.addView(col, FrameLayout.LayoutParams(-1, -1))
        setContentView(rootFrame)

        AppState.listen(listener)
        OverlayService.sync(this)
        render()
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

    private fun render() {
        val prevScrollY = scrollHost.scrollY
        val t = UiTheme(this, AppState.settings.darkTheme)
        window.statusBarColor = t.bg
        window.navigationBarColor = t.surface
        rootFrame.setBackgroundColor(t.bg)

        contentCol.removeAllViews()
        val pad = t.dp(14)
        contentCol.setPadding(pad, t.dp(12), pad, t.dp(18))

        if (activeTab == 0) renderTunnelTab(t) else renderRoutesTab(t)
        renderDock(t)
        scrollHost.post { scrollHost.scrollTo(0, prevScrollY) }
    }

    // -------------------------------------------------------------------------
    // V3 Tab 1: 隧道转发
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
        }
        val title = TextView(this).apply {
            text = "VPN 助手"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }
        val badge = TextView(this).apply {
            text = if (running) "TUN · ${formatDuration(System.currentTimeMillis() - AppState.vpnStartMs)}" else "待机"
            textSize = 11f
            setTextColor(if (running) t.green else t.ink2)
            background = t.box(if (running) t.greenBg else t.card, 12)
            setPadding(t.dp(9), t.dp(4), t.dp(9), t.dp(4))
        }
        val leftGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(badge, marginStart(t, 8))
        }
        val qrBtn = iconPill(t, "扫码") { qrLauncher.launch(Intent(this, QrScanActivity::class.java)) }
        val gearBtn = iconPill(t, "工具 ⚙") { openToolsDialog() }
        topBar.addView(leftGroup, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(qrBtn, marginStart(t, 6))
        topBar.addView(gearBtn, marginStart(t, 6))
        contentCol.addView(topBar, marginBottom(t, 12))

        // Unhealthy probe notice
        if (!active.healthy) {
            val notice = TextView(this).apply {
                text = "目标 ${active.host}:${active.port} 最近检测异常，请先测连通或检查防火墙 / Access Control。"
                textSize = 12f
                setTextColor(t.red)
                background = t.box(t.redBg, 12, t.red, 1)
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
            }
            contentCol.addView(notice, marginBottom(t, 10))
        }

        // Tunnel Deck Card
        val deck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = t.box(t.surface, 16, t.line, 1)
            setPadding(t.dp(14), t.dp(14), t.dp(14), t.dp(14))
        }

        // Pipeline Chain
        val pipeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scopeSub = if (settings.scope == ProxyScope.GLOBAL) "全局" else "${settings.selectedPackages.size} App"
        pipeRow.addView(pipeNode(t, "TUN 网卡", scopeSub, running), LinearLayout.LayoutParams(0, -2, 1f))
        pipeRow.addView(pipeArrow(t, running))
        pipeRow.addView(
            pipeNode(t, if (settings.sniSniff) "SNI 嗅探" else "直通", if (settings.blockQuic) "QUIC✕" else "UDP 通", false),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        pipeRow.addView(pipeArrow(t, running))
        pipeRow.addView(pipeNode(t, active.mode.shortLabel, ":${active.port}", running && active.healthy), LinearLayout.LayoutParams(0, -2, 1f))
        deck.addView(pipeRow, marginBottom(t, 12))

        // Profile Deck Card (swipe / step arrows)
        val profCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.box(t.card, 13, if (running) t.green else t.line, 1)
            setPadding(t.dp(12), t.dp(11), t.dp(12), t.dp(11))
            setOnClickListener { openProfileEditor(active) }
        }
        val profLeft = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nameRow.addView(TextView(this).apply {
            text = active.name
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        if (active.hasAuth) {
            nameRow.addView(TextView(this).apply {
                text = "AUTH"
                textSize = 10f
                setTextColor(t.blue)
                background = t.box(t.blueBg, 6)
                setPadding(t.dp(5), t.dp(1), t.dp(5), t.dp(1))
            }, marginStart(t, 6))
        }
        profLeft.addView(nameRow)
        profLeft.addView(TextView(this).apply {
            text = "${active.host}:${active.port}"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink2)
        })

        val profRight = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val isProbing = AppState.probingProfileId == active.id
        profRight.addView(TextView(this).apply {
            text = if (isProbing) "测通中…" else active.latencyText
            textSize = 11f
            setTextColor(if (active.healthy) t.green else t.red)
            background = t.box(if (active.healthy) t.greenBg else t.redBg, 8)
            setPadding(t.dp(8), t.dp(3), t.dp(8), t.dp(3))
        })
        profRight.addView(TextView(this).apply {
            text = "点击编辑"
            textSize = 10f
            setTextColor(t.ink3)
        }, marginTop(t, 4))

        profCard.addView(profLeft, LinearLayout.LayoutParams(0, -2, 1f))
        profCard.addView(profRight)
        deck.addView(profCard, marginBottom(t, 8))

        // Deck Dots + Step Arrows
        val deckFoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val idx = profiles.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        val dotRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        profiles.forEachIndexed { i, p ->
            dotRow.addView(View(this).apply {
                background = t.box(if (i == idx) t.green else t.ink3, 4)
                setOnClickListener {
                    settings.activeProfileId = p.id
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }, LinearLayout.LayoutParams(t.dp(if (i == idx) 16 else 6), t.dp(6)).apply {
                marginEnd = t.dp(5)
            })
        }
        val prevBtn = iconPill(t, "‹") { stepProfile(-1) }
        val nextBtn = iconPill(t, "›") { stepProfile(1) }
        deckFoot.addView(dotRow, LinearLayout.LayoutParams(0, -2, 1f))
        deckFoot.addView(prevBtn)
        deckFoot.addView(nextBtn, marginStart(t, 6))
        deck.addView(deckFoot, marginBottom(t, 10))

        // 3-way Mode Bar
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = t.box(t.card, 11)
            setPadding(t.dp(3), t.dp(3), t.dp(3), t.dp(3))
        }
        ProxyMode.entries.forEach { m ->
            val selected = active.mode == m
            modeBar.addView(TextView(this).apply {
                text = m.label
                textSize = 12f
                gravity = Gravity.CENTER
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) t.ink1 else t.ink2)
                background = if (selected) t.box(t.card2, 9, t.line, 1) else null
                setPadding(0, t.dp(8), 0, t.dp(8))
                setOnClickListener {
                    settings.upsertProfile(active.copy(mode = m))
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        deck.addView(modeBar, marginBottom(t, 10))

        // Primary Actions: Power + Probe
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val powerBtn = TextView(this).apply {
            text = if (running) "停止流量转发" else "启动 VPN 转发"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (running) t.red else t.onAccent)
            background = t.box(if (running) t.redBg else t.green, 12, if (running) t.red else t.green, 1)
            setPadding(0, t.dp(13), 0, t.dp(13))
            setOnClickListener { toggleVpn() }
        }
        val probeBtn = TextView(this).apply {
            text = "测连通"
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
            background = t.box(t.card, 12, t.line, 1)
            setPadding(t.dp(16), t.dp(13), t.dp(16), t.dp(13))
            setOnClickListener { runProbe(active) }
        }
        actionRow.addView(powerBtn, LinearLayout.LayoutParams(0, -2, 1f))
        actionRow.addView(probeBtn, marginStart(t, 8))
        deck.addView(actionRow)
        contentCol.addView(deck, marginBottom(t, 10))

        // 3-Column Guard Strip
        val guardRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        guardRow.addView(
            guardTile(t, "域名还原", if (settings.sniSniff) "ON" else "OFF", "SNI / Host", settings.sniSniff, t.green, t.greenBg) {
                settings.sniSniff = !settings.sniSniff
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        guardRow.addView(
            guardTile(t, "防漏抓", if (settings.blockQuic) "ON" else "OFF", "屏蔽 UDP 443", settings.blockQuic, t.amber, t.amberBg) {
                settings.blockQuic = !settings.blockQuic
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(7); marginEnd = t.dp(7) }
        )
        val scopeLabel = if (settings.scope == ProxyScope.GLOBAL) "全局代理" else "分应用 (${settings.selectedPackages.size})"
        guardRow.addView(
            guardTile(t, "代理范围", "▸", scopeLabel, true, t.blue, t.blueBg) {
                openAppPickerDialog()
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        contentCol.addView(guardRow, marginBottom(t, 10))

        // V3 Compact Health Strip (replaces heavy live stream)
        val health = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = t.box(t.surface, 14, t.line, 1)
            setPadding(t.dp(10), t.dp(11), t.dp(10), t.dp(11))
            setOnClickListener { openDiagDialog() }
        }
        health.addView(healthCell(t, AppState.activeConnections.get().toString(), "活跃连接", t.ink1), LinearLayout.LayoutParams(0, -2, 1f))
        health.addView(healthCell(t, AppState.blockedQuicCount.get().toString(), "拦截 QUIC", t.ink1), LinearLayout.LayoutParams(0, -2, 1f))
        val fails = AppState.failCount.get()
        health.addView(
            healthCell(t, "$fails ▸", "异常诊断", if (fails > 0) t.amber else t.ink1),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        contentCol.addView(health, marginBottom(t, 8))

        contentCol.addView(TextView(this).apply {
            text = "抓包明细请在电脑端 Charles / Fiddler 查看\n手机端仅保留内存环形缓冲（零落盘 · 排障按需查看）"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
            setPadding(0, t.dp(4), 0, t.dp(4))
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
        }
        topBar.addView(TextView(this).apply {
            text = "节点与分流"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(iconPill(t, "+ 新增") { openProfileEditor(null) })
        contentCol.addView(topBar, marginBottom(t, 12))

        // Profiles List
        val profCard = sectionCard(t, "代理配置方案 (${settings.profiles.size})")
        settings.profiles.forEach { p ->
            val isSel = p.id == active.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = t.box(if (isSel) t.greenBg else t.card, 11, if (isSel) t.green else t.line, 1)
                setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
                setOnClickListener {
                    settings.activeProfileId = p.id
                    ProxyVpnService.restartIfRunning(this@MainActivity)
                    render()
                }
            }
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
                    settings.deleteProfile(p.id)
                    render()
                }, marginStart(t, 6))
            }
            profCard.addView(row, marginTop(t, 8))
        }
        contentCol.addView(profCard, marginBottom(t, 12))

        // Scope Card
        val scopeCard = sectionCard(t, "分应用代理范围")
        val scopeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val globalBtn = TextView(this).apply {
            text = "全局代理"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (settings.scope == ProxyScope.GLOBAL) t.green else t.ink2)
            background = t.box(if (settings.scope == ProxyScope.GLOBAL) t.greenBg else t.card, 10, if (settings.scope == ProxyScope.GLOBAL) t.green else t.line, 1)
            setPadding(0, t.dp(10), 0, t.dp(10))
            setOnClickListener {
                settings.scope = ProxyScope.GLOBAL
                ProxyVpnService.restartIfRunning(this@MainActivity)
                render()
            }
        }
        val selBtn = TextView(this).apply {
            text = "仅选中 App (${settings.selectedPackages.size})"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (settings.scope == ProxyScope.SELECTED) t.blue else t.ink2)
            background = t.box(if (settings.scope == ProxyScope.SELECTED) t.blueBg else t.card, 10, if (settings.scope == ProxyScope.SELECTED) t.blue else t.line, 1)
            setPadding(0, t.dp(10), 0, t.dp(10))
            setOnClickListener { openAppPickerDialog() }
        }
        scopeRow.addView(globalBtn, LinearLayout.LayoutParams(0, -2, 1f))
        scopeRow.addView(selBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(8) })
        scopeCard.addView(scopeRow, marginTop(t, 8))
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
        }, marginTop(t, 8))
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
    // Bottom 2-Tab Dock
    // -------------------------------------------------------------------------
    private fun renderDock(t: UiTheme) {
        dockBar.removeAllViews()
        dockBar.setBackgroundColor(t.surface)
        dockBar.setPadding(t.dp(12), t.dp(6), t.dp(12), t.dp(8))

        listOf(0 to "隧道转发", 1 to "节点与分流").forEach { (idx, label) ->
            val active = activeTab == idx
            dockBar.addView(TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) t.green else t.ink2)
                background = if (active) t.box(t.greenBg, 10) else null
                setPadding(0, t.dp(10), 0, t.dp(10))
                setOnClickListener {
                    activeTab = idx
                    render()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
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
            ProxyVpnService.start(this)
        }
    }

    private fun runProbe(profile: ProxyProfile) {
        AppState.probingProfileId = profile.id
        render()
        ioPool.execute {
            val res = ProxyProbe.test(this, profile)
            main.post {
                AppState.probingProfileId = null
                AppState.settings.upsertProfile(
                    profile.copy(latencyText = res.latencyText, healthy = res.ok)
                )
                render()
                AlertDialog.Builder(this)
                    .setTitle(res.summary)
                    .setMessage(res.detail)
                    .setPositiveButton("确定", null)
                    .show()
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
        val pm = packageManager
        val installed = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName != packageName }
            .map {
                val label = pm.getApplicationLabel(it).toString()
                val isSystem = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                Triple(it.packageName, label, isSystem)
            }
            .sortedWith(compareBy<Triple<String, String, Boolean>> { it.third }.thenBy { it.second.lowercase() })

        val chosen = AppState.settings.selectedPackages.toMutableSet()
        val pad = (14 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val searchEt = EditText(this).apply { hint = "搜索应用名或包名…" }
        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(listCol) }

        fun rebuild(q: String) {
            listCol.removeAllViews()
            val query = q.trim().lowercase()
            installed.filter {
                query.isEmpty() || it.second.lowercase().contains(query) || it.first.lowercase().contains(query)
            }.take(120).forEach { (pkg, label, isSys) ->
                val cb = CheckBox(this).apply {
                    text = if (isSys) "$label [系统]\n$pkg" else "$label\n$pkg"
                    textSize = 12.5f
                    isChecked = chosen.contains(pkg)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) chosen.add(pkg) else chosen.remove(pkg)
                    }
                }
                listCol.addView(cb)
            }
        }
        rebuild("")
        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { rebuild(s?.toString().orEmpty()) }
            override fun afterTextChanged(s: Editable?) {}
        })

        container.addView(searchEt)
        container.addView(scroll, LinearLayout.LayoutParams(-1, (340 * resources.displayMetrics.density).toInt()))

        AlertDialog.Builder(this)
            .setTitle("勾选需要抓包的 App")
            .setView(container)
            .setPositiveButton("应用并启用分应用模式") { _, _ ->
                AppState.settings.selectedPackages = chosen
                AppState.settings.scope = if (chosen.isEmpty()) ProxyScope.GLOBAL else ProxyScope.SELECTED
                ProxyVpnService.restartIfRunning(this)
                render()
            }
            .setNeutralButton("切回全局") { _, _ ->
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
        val items = arrayOf(
            if (AppState.settings.overlayEnabled) "关闭悬浮球控制台" else "开启悬浮球控制台",
            if (AppState.settings.darkTheme) "切换浅色主题" else "切换深色主题",
            "抓包证书助手（Charles / Fiddler / mitmproxy…）",
            "导出配置 JSON（复制）",
            "导入配置 JSON（粘贴）",
            "查看内存连接诊断"
        )
        AlertDialog.Builder(this)
            .setTitle("工具与设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleOverlay()
                    1 -> {
                        AppState.settings.darkTheme = !AppState.settings.darkTheme
                        render()
                    }
                    2 -> openCertHelperDialog()
                    3 -> {
                        val json = AppState.settings.exportConfigJson()
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("vpn-helper-config", json))
                        toast("配置 JSON 已复制到剪贴板")
                    }
                    4 -> openImportJsonDialog()
                    5 -> openDiagDialog()
                }
            }
            .show()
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
        val labels = CertPresets.ALL.map { "${it.name} (${it.note})" } +
            listOf("自定义证书 URL 下载", "从本地文件导入 (.cer / .pem / .crt)")
        AlertDialog.Builder(this)
            .setTitle("多工具证书助手 · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < CertPresets.ALL.size -> downloadAndInstallCert(CertPresets.ALL[which].url, CertPresets.ALL[which].name)
                    which == CertPresets.ALL.size -> {
                        val et = EditText(this).apply { hint = "http://..." }
                        AlertDialog.Builder(this)
                            .setTitle("输入证书下载 URL（走当前代理）")
                            .setView(et)
                            .setPositiveButton("下载并安装") { _, _ ->
                                val u = et.text.toString().trim()
                                if (u.isNotEmpty()) downloadAndInstallCert(u, "Custom-CA")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    else -> certPicker.launch(arrayOf("application/x-x509-ca-cert", "application/pkix-cert", "*/*"))
                }
            }
            .setMessage("提示：Android 7.0+ 默认仅信任系统区证书；抓取第三方正式包需 App 允许用户证书或系统级证书。")
            .show()
    }

    private fun downloadAndInstallCert(url: String, alias: String) {
        val prof = AppState.settings.activeProfile()
        toast("正在通过 ${prof.host}:${prof.port} 下载 $alias 证书…")
        ioPool.execute {
            try {
                val bytes = CertHelper.downloadViaProxy(this, url, prof)
                main.post {
                    startActivity(CertHelper.buildInstallIntent(bytes, "$alias-CA"))
                }
            } catch (e: Exception) {
                main.post {
                    AlertDialog.Builder(this)
                        .setTitle("下载证书失败")
                        .setMessage("无法通过 ${prof.host}:${prof.port} 下载 $url\n\n原因：${e.message}")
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
            background = t.box(t.surface, 15, t.line, 1)
            setPadding(t.dp(14), t.dp(12), t.dp(14), t.dp(14))
            addView(TextView(this@MainActivity).apply {
                text = titleText
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(t.ink1)
            })
        }
    }

    private fun pipeNode(t: UiTheme, titleText: String, subText: String, active: Boolean): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(TextView(this@MainActivity).apply {
                text = titleText
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (active) t.green else t.ink2)
                background = t.box(if (active) t.greenBg else t.card, 8, if (active) t.green else t.line, 1)
                setPadding(t.dp(8), t.dp(4), t.dp(8), t.dp(4))
            })
            addView(TextView(this@MainActivity).apply {
                text = subText
                textSize = 10f
                setTextColor(t.ink3)
            }, marginTop(t, 3))
        }
    }

    private fun pipeArrow(t: UiTheme, active: Boolean): TextView = TextView(this).apply {
        text = "→"
        textSize = 12f
        setTextColor(if (active) t.green else t.ink3)
        setPadding(t.dp(4), 0, t.dp(4), t.dp(12))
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
                textSize = 12f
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
                setTypeface(null, Typeface.BOLD)
                setTextColor(numColor)
            })
            addView(TextView(this@MainActivity).apply {
                text = lbl
                textSize = 10.5f
                setTextColor(t.ink3)
            }, marginTop(t, 2))
        }
    }

    private fun iconPill(t: UiTheme, label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(t.ink1)
        background = t.box(t.card, 9, t.line, 1)
        setPadding(t.dp(10), t.dp(6), t.dp(10), t.dp(6))
        setOnClickListener { onClick() }
    }

    private fun marginStart(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(dp) }
    private fun marginTop(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(dp) }
    private fun marginBottom(t: UiTheme, dp: Int) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = t.dp(dp) }

    private fun formatDuration(ms: Long): String {
        val sec = (ms / 1000).coerceAtLeast(0)
        val m = sec / 60
        val s = sec % 60
        return "%02d:%02d".format(m, s)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
