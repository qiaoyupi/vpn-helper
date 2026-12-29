package com.qiaoyujoe.vpnhelper

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Obsidian Floating Puck & Compact V3 Command HUD matching ui-design.html:
 * - Collapsed: 52dp obsidian glass puck (#E00C0F14) with 2dp emerald/slate ring, pulse waveform icon, amber counter badge
 * - Dragging: bottom 56dp obsidian drop ring with X icon (scales & turns red on hover) + pill caption
 * - Expanded: 280dp sleek card with Power, Probe, Profile switch, QUIC/Scope toggles, and live V3 status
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
    private var bubbleRing: FrameLayout? = null
    private var bubbleIcon: ImageView? = null
    private var bubbleBadge: TextView? = null
    private var panelView: LinearLayout? = null
    private var layout: WindowManager.LayoutParams? = null

    private var dropTarget: LinearLayout? = null
    private var dropRing: FrameLayout? = null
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
        lp.alpha = if (collapsed) 1f else 0.97f
        updateWindow()

        if (collapsed) {
            bubbleView?.visibility = View.VISIBLE
            panelView?.visibility = View.GONE
            val run = AppState.vpnRunning
            val activeCnt = AppState.activeConnections.get()
            val fails = AppState.failCount.get()

            // Obsidian puck (#E00C0F14) with 2dp emerald (#10B981) or slate (#64748B) border
            val borderCol = Color.parseColor(if (run) "#10B981" else "#64748B")
            val iconCol = Color.parseColor(if (run) "#34D399" else "#94A3B8")
            bubbleRing?.background = t.oval(0xE00C0F14.toInt(), borderCol, 2)
            bubbleIcon?.setColorFilter(iconCol)

            val badgeVal = if (fails > 0) fails else activeCnt
            if (badgeVal > 0) {
                bubbleBadge?.visibility = View.VISIBLE
                bubbleBadge?.text = badgeVal.toString()
                bubbleBadge?.background = t.box(Color.parseColor(if (fails > 0) "#EF4444" else "#F59E0B"), 10)
                bubbleBadge?.setTextColor(if (fails > 0) Color.WHITE else Color.parseColor("#0C0F14"))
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

        // Obsidian Puck (52dp + 4dp room for top-right counter badge)
        bubbleView = FrameLayout(context)
        bubbleRing = FrameLayout(context).apply {
            elevation = t.dp(6).toFloat()
        }
        bubbleIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_pulse)
        }
        bubbleRing!!.addView(bubbleIcon, FrameLayout.LayoutParams(t.dp(22), t.dp(22), Gravity.CENTER))

        bubbleBadge = TextView(context).apply {
            textSize = 10f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            minWidth = t.dp(19)
            setPadding(t.dp(5), 0, t.dp(5), 0)
            visibility = View.GONE
            elevation = t.dp(7).toFloat()
        }
        bubbleView!!.addView(bubbleRing, FrameLayout.LayoutParams(t.dp(52), t.dp(52), Gravity.BOTTOM or Gravity.START).apply {
            topMargin = t.dp(4)
            marginEnd = t.dp(4)
        })
        bubbleView!!.addView(bubbleBadge, FrameLayout.LayoutParams(-2, t.dp(19), Gravity.TOP or Gravity.END))
        attachDrag(bubbleView!!)

        // Panel
        panelView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(t.dp(13), t.dp(11), t.dp(13), t.dp(12))
            visibility = View.GONE
        }

        root!!.addView(bubbleView, FrameLayout.LayoutParams(-2, -2))
        root!!.addView(panelView, FrameLayout.LayoutParams(-1, -2))

        layout = WindowManager.LayoutParams(
            t.dp(58),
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
        panel.elevation = t.dp(10).toFloat()

        val settings = AppState.settings
        val prof = settings.activeProfile()
        val run = AppState.vpnRunning

        // Header: dot + VPN 助手 HUD + mode pill + fold button
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(View(context).apply {
            background = t.oval(if (run) t.green else t.ink3)
        }, LinearLayout.LayoutParams(t.dp(8), t.dp(8)))
        head.addView(TextView(context).apply {
            text = " VPN 助手 HUD"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
        })
        head.addView(TextView(context).apply {
            text = prof.mode.shortLabel
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.blue)
            background = t.box(t.blueBg, 6)
            setPadding(t.dp(6), t.dp(2), t.dp(6), t.dp(2))
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(6) })
        head.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(TextView(context).apply {
            text = "⌃"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(t.ink2)
            background = t.rippleBox(t.card, 8)
            setOnClickListener { collapsed = true; refresh() }
        }, LinearLayout.LayoutParams(t.dp(28), t.dp(28)))
        panel.addView(head)

        // Profile selector bar
        val addrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = t.rippleBox(t.card, 10)
            setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8))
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
            text = "${prof.name} (${prof.host}:${prof.port})"
            textSize = 11.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            setTextColor(t.ink1)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (settings.profiles.size > 1) {
            addrRow.addView(TextView(context).apply {
                text = "切换 ↻"
                textSize = 10.5f
                setTextColor(t.blue)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = t.dp(6) })
        }
        panel.addView(addrRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(8) })

        // 2-col Primary Actions: Power | Probe
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val power = TextView(context).apply {
            text = if (run) "停止转发" else "一键启动"
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (run) t.red else t.onAccent)
            background = t.rippleBox(if (run) t.redBg else t.green, 10)
            setPadding(0, t.dp(9), 0, t.dp(9))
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
            text = "测连通性"
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.ink1)
            background = t.rippleBox(t.card, 10)
            setPadding(0, t.dp(9), 0, t.dp(9))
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
        btnRow.addView(probe, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(6) })
        panel.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(8) })

        // 2-col Quick Chips: QUIC | Scope
        val quickRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        quickRow.addView(TextView(context).apply {
            text = if (settings.blockQuic) "屏蔽 UDP 443" else "UDP 放行"
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(null, if (settings.blockQuic) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (settings.blockQuic) t.amber else t.ink2)
            background = t.rippleBox(if (settings.blockQuic) t.amberBg else t.card, 9)
            setPadding(0, t.dp(7), 0, t.dp(7))
            setOnClickListener { settings.blockQuic = !settings.blockQuic; refresh() }
        }, LinearLayout.LayoutParams(0, -2, 1f))

        quickRow.addView(TextView(context).apply {
            text = if (settings.scope == ProxyScope.GLOBAL) "全局代理" else "分应用 (${settings.selectedPackages.size})"
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(null, if (settings.scope == ProxyScope.SELECTED) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (settings.scope == ProxyScope.SELECTED) t.blue else t.ink2)
            background = t.rippleBox(if (settings.scope == ProxyScope.SELECTED) t.blueBg else t.card, 9)
            setPadding(0, t.dp(7), 0, t.dp(7))
            setOnClickListener {
                if (settings.selectedPackages.isNotEmpty()) {
                    settings.scope = if (settings.scope == ProxyScope.GLOBAL) ProxyScope.SELECTED else ProxyScope.GLOBAL
                    ProxyVpnService.restartIfRunning(context)
                    refresh()
                } else {
                    openMainApp()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = t.dp(6) })
        panel.addView(quickRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(7) })

        // Footer: V3 compact status + Home link
        val foot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        foot.addView(TextView(context).apply {
            text = "活跃 ${AppState.activeConnections.get()} · 异常 ${AppState.failCount.get()}"
            textSize = 10.5f
            setTextColor(t.ink3)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        foot.addView(TextView(context).apply {
            text = "打开主界面 ▸"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(t.blue)
            setPadding(t.dp(6), t.dp(2), 0, t.dp(2))
            setOnClickListener { openMainApp() }
        })
        panel.addView(foot, LinearLayout.LayoutParams(-1, -2).apply { topMargin = t.dp(9) })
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
            duration = 200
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
        dropTarget = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        dropRing = FrameLayout(context).apply {
            background = t.oval(0xD90F172A.toInt())
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(Color.WHITE)
            }, FrameLayout.LayoutParams(t.dp(22), t.dp(22), Gravity.CENTER))
        }
        val caption = TextView(context).apply {
            text = "拖到这里关闭悬浮球"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = t.box(0xBF0F172A.toInt(), 99)
            setPadding(t.dp(10), t.dp(3), t.dp(10), t.dp(3))
        }
        dropTarget!!.addView(dropRing, LinearLayout.LayoutParams(t.dp(56), t.dp(56)))
        dropTarget!!.addView(caption, LinearLayout.LayoutParams(-2, -2).apply { topMargin = t.dp(6) })

        dropLayout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = t.dp(30)
        }
        try { windows.addView(dropTarget, dropLayout) } catch (_: Exception) {}
    }

    private fun updateDropHighlight(rawX: Float, rawY: Float) {
        val sw = screenWidth()
        val sh = screenHeight()
        val inside = rawY > sh - dp(125) && kotlin.math.abs(rawX - sw / 2f) < dp(95)
        if (inside != overDrop) {
            overDrop = inside
            val t = UiTheme(context, AppState.settings.darkTheme)
            dropRing?.background = t.oval(if (inside) Color.parseColor("#EF4444") else 0xD90F172A.toInt())
            dropRing?.animate()?.scaleX(if (inside) 1.15f else 1f)?.scaleY(if (inside) 1.15f else 1f)?.setDuration(140)?.start()
        }
    }

    private fun hideDropTarget() {
        overDrop = false
        dropTarget?.let {
            try { windows.removeView(it) } catch (_: Exception) {}
        }
        dropTarget = null
        dropRing = null
    }

    private fun constrain(t: UiTheme) {
        val lp = layout ?: return
        val sw = screenWidth()
        val sh = screenHeight()
        if (bubbleY < 0) bubbleY = sh / 3
        val clampedBubbleY = bubbleY.coerceIn(t.dp(36), (sh - t.dp(96)).coerceAtLeast(t.dp(36)))
        bubbleY = clampedBubbleY

        if (collapsed) {
            val w = t.dp(58)
            lp.width = w
            lp.x = if (dockRight) (sw - w - t.dp(6)).coerceAtLeast(0) else t.dp(6)
            lp.y = clampedBubbleY
        } else {
            val w = minOf(t.dp(280), sw - t.dp(24))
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
