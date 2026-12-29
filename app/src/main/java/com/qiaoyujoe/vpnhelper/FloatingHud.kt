package com.qiaoyujoe.vpnhelper

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * V3 Floating HUD:
 * - Collapsed: 52dp edge-docked translucent bubble with active/fail count badge
 * - Expanded: compact V3 card with Power, Probe, Profile cycle, QUIC/Scope toggles, and health summary
 * - Drag onto bottom target to close completely; tap outside or chevron to collapse
 */
class FloatingHud(private val service: Service) {

    private val context: Context = run {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    return@run service.createDisplayContext(display)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                }
            } catch (_: RuntimeException) {
            }
        }
        service
    }

    private val windows = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val probePool = Executors.newSingleThreadExecutor()
    private val listener = Runnable { refresh() }

    private var root: FrameLayout? = null
    private var bubbleView: FrameLayout? = null
    private var bubbleCore: TextView? = null
    private var bubbleBadge: TextView? = null
    private var panelView: LinearLayout? = null
    private var layout: WindowManager.LayoutParams? = null

    private var dropTarget: FrameLayout? = null
    private var dropCircle: TextView? = null
    private var dropLayout: WindowManager.LayoutParams? = null
    private var overDrop = false
    private var docking: ValueAnimator? = null

    private var collapsed = true
    private var closed = false
    private var attached = false
    private var isDragging = false
    private var dockRight = true
    private var bubbleY = -1

    private val tick = object : Runnable {
        override fun run() {
            if (!closed) {
                refresh()
                main.postDelayed(this, 1000)
            }
        }
    }

    init {
        AppState.listen(listener)
        main.post(tick)
    }

    fun refresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { refresh() }
            return
        }
        if (closed) return
        if (!AppState.settings.overlayEnabled || !Settings.canDrawOverlays(context) || AppState.appVisible) {
            removeWindow()
            return
        }
        if (root == null) createWindow()
        val t = UiTheme(context, AppState.settings.darkTheme)
        if (!isDragging && (docking == null || !docking!!.isRunning)) {
            constrain(t)
        }

        val lp = layout ?: return
        lp.alpha = if (collapsed) 0.88f else 0.96f
        updateWindow()

        if (collapsed) {
            bubbleView?.visibility = View.VISIBLE
            panelView?.visibility = View.GONE
            val run = AppState.vpnRunning
            val fails = AppState.failCount.get()
            bubbleCore?.background = t.oval(if (run) t.green else t.surface, if (run) t.green else t.line, 1)
            bubbleCore?.setTextColor(if (run) t.onAccent else t.ink1)
            bubbleCore?.text = if (run) "ON" else "VPN"
            if (fails > 0 || (run && AppState.activeConnections.get() > 0)) {
                bubbleBadge?.visibility = View.VISIBLE
                bubbleBadge?.text = if (fails > 0) "!$fails" else AppState.activeConnections.get().toString()
                bubbleBadge?.background = t.oval(if (fails > 0) t.red else t.blue)
            } else {
                bubbleBadge?.visibility = View.GONE
            }
        } else {
            bubbleView?.visibility = View.GONE
            panelView?.visibility = View.VISIBLE
            rebuildPanel(t)
        }
    }

    private fun createWindow() {
        val t = UiTheme(context, AppState.settings.darkTheme)
        root = FrameLayout(context)

        // Bubble
        bubbleView = FrameLayout(context)
        bubbleCore = TextView(context).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
        }
        bubbleBadge = TextView(context).apply {
            textSize = 9.5f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(t.dp(4), 0, t.dp(4), 0)
            visibility = View.GONE
        }
        bubbleView!!.addView(bubbleCore, FrameLayout.LayoutParams(t.dp(48), t.dp(48), Gravity.CENTER))
        bubbleView!!.addView(bubbleBadge, FrameLayout.LayoutParams(-2, t.dp(16), Gravity.TOP or Gravity.END))
        attachDrag(bubbleView!!)

        // Panel
        panelView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10))
            visibility = View.GONE
        }

        root!!.addView(bubbleView, FrameLayout.LayoutParams(-2, -2))
        root!!.addView(panelView, FrameLayout.LayoutParams(-1, -2))

        layout = WindowManager.LayoutParams(
            t.dp(56),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        root!!.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE && !collapsed) {
                collapsed = true
                refresh()
                true
            } else false
        }

        try {
            windows.addView(root, layout)
            attached = true
        } catch (_: Exception) {
            root = null
        }
    }

    private fun rebuildPanel(t: UiTheme) {
        val panel = panelView ?: return
        panel.removeAllViews()
        panel.background = t.box(t.surface, 16, t.line, 1)

        val settings = AppState.settings
        val prof = settings.activeProfile()
        val run = AppState.vpnRunning

        // Header
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(View(context).apply {
            background = t.oval(if (run) t.green else t.ink3)
        }, LinearLayout.LayoutParams(t.dp(8), t.dp(8)))
        head.addView(TextView(context).apply {
            text = " ${prof.name} · ${prof.mode.shortLabel}"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(context).apply {
            text = "收起"
            textSize = 11f
            setTextColor(t.ink2)
            setPadding(t.dp(6), t.dp(2), t.dp(2), t.dp(2))
            setOnClickListener { collapsed = true; refresh() }
        })
        panel.addView(head)

        // Address + switch profile
        val addrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.box(t.card, 10)
            setPadding(t.dp(9), t.dp(7), t.dp(9), t.dp(7))
            setOnClickListener {
                val list = settings.profiles
                if (list.size > 1) {
                    val idx = list.indexOfFirst { it.id == prof.id }.coerceAtLeast(0)
                    settings.activeProfileId = list[(idx + 1) % list.size].id
                    ProxyVpnService.restartIfRunning(context)
                    refresh()
                }
            }
        }
        addrRow.addView(TextView(context).apply {
            text = "${prof.host}:${prof.port}"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink2)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (settings.profiles.size > 1) {
            addrRow.addView(TextView(context).apply {
                text = "切换 ↻"
                textSize = 10.5f
                setTextColor(t.blue)
            })
        }
        panel.addView(addrRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(7) })

        // Power + Probe
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val power = TextView(context).apply {
            text = if (run) "停止转发" else "一键启动"
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (run) t.red else t.onAccent)
            background = t.box(if (run) t.redBg else t.green, 10, if (run) t.red else t.green, 1)
            setPadding(0, t.dp(8), 0, t.dp(8))
            setOnClickListener {
                if (run) {
                    ProxyVpnService.stop(context)
                } else {
                    if (VpnService.prepare(context) == null) {
                        ProxyVpnService.start(context)
                    } else {
                        openMainApp()
                    }
                }
            }
        }
        val probe = TextView(context).apply {
            text = "测连"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(t.ink1)
            background = t.box(t.card, 10, t.line, 1)
            setPadding(t.dp(12), t.dp(8), t.dp(12), t.dp(8))
            setOnClickListener {
                Toast.makeText(context, "正在测试 ${prof.host}:${prof.port}…", Toast.LENGTH_SHORT).show()
                probePool.execute {
                    val res = ProxyProbe.test(context, prof)
                    main.post {
                        settings.upsertProfile(prof.copy(latencyText = res.latencyText, healthy = res.ok))
                        Toast.makeText(context, res.summary, Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
            }
        }
        btnRow.addView(power, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(probe, LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(6) })
        panel.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(8) })

        // Quick Toggles: QUIC + Scope + Home
        val quickRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        quickRow.addView(TextView(context).apply {
            text = if (settings.blockQuic) "QUIC✕" else "UDP通"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(if (settings.blockQuic) t.amber else t.ink2)
            background = t.box(if (settings.blockQuic) t.amberBg else t.card, 8)
            setPadding(0, t.dp(6), 0, t.dp(6))
            setOnClickListener { settings.blockQuic = !settings.blockQuic; refresh() }
        }, LinearLayout.LayoutParams(0, -2, 1f))

        quickRow.addView(TextView(context).apply {
            text = if (settings.scope == ProxyScope.GLOBAL) "全局" else "分应用(${settings.selectedPackages.size})"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(if (settings.scope == ProxyScope.SELECTED) t.blue else t.ink2)
            background = t.box(if (settings.scope == ProxyScope.SELECTED) t.blueBg else t.card, 8)
            setPadding(0, t.dp(6), 0, t.dp(6))
            setOnClickListener {
                if (settings.selectedPackages.isNotEmpty()) {
                    settings.scope = if (settings.scope == ProxyScope.GLOBAL) ProxyScope.SELECTED else ProxyScope.GLOBAL
                    ProxyVpnService.restartIfRunning(context)
                    refresh()
                } else {
                    openMainApp()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(5); marginEnd = t.dp(5) })

        quickRow.addView(TextView(context).apply {
            text = "主界面"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(t.ink1)
            background = t.box(t.card, 8)
            setPadding(0, t.dp(6), 0, t.dp(6))
            setOnClickListener { openMainApp() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(7) })

        // V3 lightweight status line
        panel.addView(TextView(context).apply {
            text = "V3 轻量化 · 活跃 ${AppState.activeConnections.get()} · 异常 ${AppState.failCount.get()}"
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(7) })
    }

    private fun attachDrag(target: View) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        target.setOnTouchListener { _, ev ->
            val lp = layout ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    docking?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (!dragging && (dx * dx + dy * dy) > slop * slop) {
                        dragging = true
                        isDragging = true
                        showDropTarget()
                    }
                    if (dragging) {
                        lp.x = (startX + dx).coerceIn(0, screenWidth() - lp.width)
                        lp.y = (startY + dy).coerceIn(dp(36), (screenHeight() - dp(96)).coerceAtLeast(dp(36)))
                        bubbleY = lp.y
                        updateWindow()
                        updateDropHighlight(ev.rawX, ev.rawY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    if (!dragging) {
                        collapsed = false
                        refresh()
                    } else {
                        val dropped = overDrop
                        hideDropTarget()
                        if (dropped) {
                            AppState.settings.overlayEnabled = false
                            AppState.notifyChanged()
                            service.stopSelf()
                        } else {
                            dockToEdge()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dockToEdge() {
        val lp = layout ?: return
        val sw = screenWidth()
        dockRight = (lp.x + lp.width / 2) >= sw / 2
        bubbleY = lp.y.coerceIn(dp(36), (screenHeight() - dp(96)).coerceAtLeast(dp(36)))
        val targetX = if (dockRight) sw - lp.width - dp(6) else dp(6)
        docking = ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                lp.x = it.animatedValue as Int
                updateWindow()
            }
            start()
        }
    }

    private fun showDropTarget() {
        if (dropTarget != null) return
        val t = UiTheme(context, AppState.settings.darkTheme)
        dropTarget = FrameLayout(context)
        dropCircle = TextView(context).apply {
            text = "拖到此处关闭"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(t.red)
            background = t.box(t.surface, 24, t.red, 1)
            setPadding(t.dp(18), t.dp(10), t.dp(18), t.dp(10))
        }
        dropTarget!!.addView(dropCircle, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        dropLayout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = t.dp(32)
        }
        try { windows.addView(dropTarget, dropLayout) } catch (_: Exception) {}
    }

    private fun updateDropHighlight(rawX: Float, rawY: Float) {
        val sw = screenWidth()
        val sh = screenHeight()
        val inside = rawY > sh - dp(110) && kotlin.math.abs(rawX - sw / 2f) < dp(95)
        if (inside != overDrop) {
            overDrop = inside
            val t = UiTheme(context, AppState.settings.darkTheme)
            dropCircle?.background = t.box(if (inside) t.redBg else t.surface, 24, t.red, if (inside) 2 else 1)
        }
    }

    private fun hideDropTarget() {
        overDrop = false
        dropTarget?.let {
            try { windows.removeView(it) } catch (_: Exception) {}
        }
        dropTarget = null
        dropCircle = null
    }

    private fun constrain(t: UiTheme) {
        val lp = layout ?: return
        val sw = screenWidth()
        val sh = screenHeight()
        if (bubbleY < 0) bubbleY = sh / 3
        val clampedBubbleY = bubbleY.coerceIn(t.dp(36), (sh - t.dp(96)).coerceAtLeast(t.dp(36)))
        bubbleY = clampedBubbleY

        if (collapsed) {
            val w = t.dp(56)
            lp.width = w
            lp.x = if (dockRight) (sw - w - t.dp(6)).coerceAtLeast(0) else t.dp(6)
            lp.y = clampedBubbleY
        } else {
            val w = minOf(t.dp(256), sw - t.dp(24))
            lp.width = w
            lp.x = if (dockRight) (sw - w - t.dp(12)).coerceAtLeast(0) else t.dp(12)
            lp.y = clampedBubbleY.coerceIn(t.dp(48), (sh - t.dp(280)).coerceAtLeast(t.dp(48)))
        }
    }

    private fun updateWindow() {
        if (attached && root != null && layout != null) {
            try { windows.updateViewLayout(root, layout) } catch (_: Exception) {}
        }
    }

    private fun removeWindow() {
        hideDropTarget()
        if (attached && root != null) {
            try { windows.removeView(root) } catch (_: Exception) {}
        }
        attached = false
        root = null
    }

    private fun openMainApp() {
        collapsed = true
        refresh()
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun screenWidth() = context.resources.displayMetrics.widthPixels
    private fun screenHeight() = context.resources.displayMetrics.heightPixels
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        AppState.unlisten(listener)
        docking?.cancel()
        probePool.shutdownNow()
        removeWindow()
    }
}
