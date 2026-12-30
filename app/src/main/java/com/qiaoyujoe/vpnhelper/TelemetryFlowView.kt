package com.qiaoyujoe.vpnhelper

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin
import kotlin.random.Random

/**
 * V6 Final "Packet Sorting Gate" (抓包分拣闸机) 60fps Canvas animation:
 * - Left: Phone node (leftLabel underneath, e.g. 全局 / 2 App) with TX pulse
 * - Center: TUN / SNI optical inspection gate with luminous scanning laser, decode flash & QUIC baffle spark
 * - Right: PC proxy node (rightLabel underneath, e.g. HTTP :8888) with RX receive pulse
 * - Active (running): encrypted packets fade in from phone -> smoothly morph into readable
 *   emerald domain pills at the SNI gate -> flow along animated dashed telemetry rails and dissolve into PC;
 *   amber UDP packets deflect upward at the QUIC baffle with a spark and fade.
 * - Idle (stopped): parked gate, completely static, zero animator overhead.
 */
class TelemetryFlowView(
    context: Context,
    private val dark: Boolean,
    private val active: Boolean,
    private val sniOn: Boolean,
    private val blockQuic: Boolean,
    private val leftLabel: String,
    private val rightLabel: String,
    initialDuration: String = ""
) : View(context) {

    private data class Packet(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val isQuic: Boolean,
        var deflected: Boolean = false,
        var decoded: Boolean = false,
        var decodeProgress: Float = 0f,
        val label: String,
        var alpha: Float = 0f
    )

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val domains = arrayOf("api.qq.com", "wx.qq.com", "pay.app", "cdn.io", "auth.cn")
    private val packets = mutableListOf<Packet>()
    private var lastSpawnMs = 0L
    private var lastFrameMs = 0L
    private var animTimeMs = 0L
    private var railPhase = 0f
    private var gateFlash = 0f
    private var quicSpark = 0f
    private var phonePulse = 0f
    private var pcPulse = 0f
    private var durationText = initialDuration
    private var animator: ValueAnimator? = null

    private val cBg = Color.parseColor(if (dark) "#0F141B" else "#F4F6F9")
    private val cGrid = Color.parseColor(if (dark) "#1C2430" else "#E5E9F0")
    private val cLine = Color.parseColor(if (dark) "#2E3846" else "#CBD5E1")
    private val cSlate = Color.parseColor(if (dark) "#5A6577" else "#94A3B8")
    private val cMuted = Color.parseColor(if (dark) "#8B949E" else "#526071")
    private val cInk = Color.parseColor(if (dark) "#F0F6FC" else "#111827")
    private val cGreen = Color.parseColor(if (dark) "#2ED49F" else "#10B981")
    private val cGreenSoft = Color.parseColor(if (dark) "#262ED49F" else "#1F10B981")
    private val cBlue = Color.parseColor(if (dark) "#58A6FF" else "#2563EB")
    private val cBlueSoft = Color.parseColor(if (dark) "#2458A6FF" else "#1A2563EB")
    private val cAmber = Color.parseColor(if (dark) "#F6AD55" else "#D97706")
    private val cAmberSoft = Color.parseColor(if (dark) "#26F6AD55" else "#1FD97706")

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val dashIntervals = floatArrayOf(dp(4f), dp(5f))

    fun updateDuration(text: String) {
        if (durationText != text) {
            durationText = text
            if (!active) invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) startAnim()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        packets.clear()
        super.onDetachedFromWindow()
    }

    private fun startAnim() {
        animator?.cancel()
        lastFrameMs = System.currentTimeMillis()
        lastSpawnMs = 0L
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val now = System.currentTimeMillis()
                val dt = ((now - lastFrameMs).coerceIn(8L, 40L)) / 16.67f
                lastFrameMs = now
                animTimeMs = now
                stepPackets(now, dt)
                invalidate()
            }
            start()
        }
    }

    private fun stepPackets(now: Long, dt: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h * 0.50f
        val lx = dp(34f)
        val rx = w - dp(36f)
        val mx = w * 0.48f

        // Advance flowing dashed rail & decay micro-pulses
        railPhase = (railPhase - dp(0.65f) * dt) % dp(9f)
        if (gateFlash > 0f) gateFlash = (gateFlash - 0.055f * dt).coerceAtLeast(0f)
        if (quicSpark > 0f) quicSpark = (quicSpark - 0.065f * dt).coerceAtLeast(0f)
        if (phonePulse > 0f) phonePulse = (phonePulse - 0.06f * dt).coerceAtLeast(0f)
        if (pcPulse > 0f) pcPulse = (pcPulse - 0.055f * dt).coerceAtLeast(0f)

        if (now - lastSpawnMs > 620L && packets.size < 14) {
            lastSpawnMs = now
            val isQuic = blockQuic && Random.nextFloat() < 0.34f
            phonePulse = 1f
            packets.add(
                Packet(
                    x = lx + dp(17f),
                    y = cy + dp(if (isQuic) -11f else if (Random.nextBoolean()) -3.5f else 6.5f),
                    vx = dp(1.38f + Random.nextFloat() * 0.32f),
                    vy = 0f,
                    isQuic = isQuic,
                    label = domains[Random.nextInt(domains.size)],
                    alpha = 0.05f
                )
            )
        }

        var i = packets.size - 1
        while (i >= 0) {
            val pk = packets[i]
            if (!pk.deflected) {
                pk.x += pk.vx * dt
                // Smooth fade-in near phone, smooth fade-out near PC
                val distFromPhone = pk.x - (lx + dp(17f))
                val distToPc = (rx - dp(21f)) - pk.x
                val targetAlpha = when {
                    distFromPhone < dp(16f) -> (distFromPhone / dp(16f)).coerceIn(0.05f, 1f)
                    distToPc < dp(18f) -> (distToPc / dp(18f)).coerceIn(0f, 1f)
                    else -> 1f
                }
                pk.alpha = targetAlpha

                if (pk.isQuic && pk.x >= mx - dp(21f)) {
                    pk.deflected = true
                    pk.vx = -dp(0.92f)
                    pk.vy = -dp(1.42f)
                    quicSpark = 1f
                } else if (!pk.isQuic && pk.x >= mx - dp(2f)) {
                    if (!pk.decoded) {
                        pk.decoded = true
                        gateFlash = 1f
                    }
                    if (pk.decodeProgress < 1f) {
                        pk.decodeProgress = (pk.decodeProgress + 0.11f * dt).coerceAtMost(1f)
                    }
                }
            } else {
                pk.x += pk.vx * dt
                pk.y += pk.vy * dt
                pk.vy *= (1f - 0.015f * dt) // gentle aerodynamic deceleration
                pk.alpha -= 0.030f * dt
            }

            if (pk.x >= rx - dp(21f) && !pk.deflected) {
                pcPulse = 1f
                packets.removeAt(i)
            } else if (pk.alpha <= 0.01f || pk.y < dp(3f)) {
                packets.removeAt(i)
            }
            i--
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, dp(98f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Rounded canvas well
        rect.set(0f, 0f, w, h)
        fillPaint.color = cBg
        canvas.drawRoundRect(rect, dp(12f), dp(12f), fillPaint)

        val cy = h * 0.50f
        val lx = dp(34f)
        val rx = w - dp(36f)
        val mx = w * 0.48f

        // Base guide rail + subtle secondary lanes
        strokePaint.pathEffect = null
        strokePaint.color = cGrid
        strokePaint.strokeWidth = dp(1.1f)
        canvas.drawLine(lx + dp(18f), cy, rx - dp(20f), cy, strokePaint)

        // Flowing telemetry dashed rails when active
        if (active) {
            railPaint.strokeWidth = dp(1.1f)
            railPaint.pathEffect = DashPathEffect(dashIntervals, railPhase)
            // Left segment (phone -> gate): subtle slate flow
            railPaint.color = withAlpha(cSlate, 95)
            canvas.drawLine(lx + dp(20f), cy, mx - dp(21f), cy, railPaint)
            // Right segment (gate -> PC): subtle emerald flow
            railPaint.color = withAlpha(cGreen, 110)
            canvas.drawLine(mx + dp(21f), cy, rx - dp(22f), cy, railPaint)
        }

        drawPhoneNode(canvas, lx, cy)
        drawPcNode(canvas, rx, cy)

        // Center TUN / SNI Inspection Gate
        rect.set(mx - dp(19f), dp(12f), mx + dp(19f), h - dp(12f))
        fillPaint.color = if (active) cGreenSoft else cGrid
        canvas.drawRoundRect(rect, dp(8f), dp(8f), fillPaint)

        // Decode optical pulse overlay inside gate
        if (active && gateFlash > 0.01f) {
            fillPaint.color = withAlpha(cGreen, (gateFlash * 68f).toInt())
            canvas.drawRoundRect(rect, dp(8f), dp(8f), fillPaint)
        }

        strokePaint.color = if (active) {
            if (gateFlash > 0.01f) withAlpha(cGreen, (215 + gateFlash * 40f).toInt().coerceAtMost(255))
            else cGreen
        } else cLine
        strokePaint.strokeWidth = dp(if (active && gateFlash > 0.2f) 1.6f else 1.3f)
        canvas.drawRoundRect(rect, dp(8f), dp(8f), strokePaint)

        // QUIC baffle impact spark on left edge of gate
        if (active && quicSpark > 0.01f) {
            val sparkA = (quicSpark * 220f).toInt()
            strokePaint.color = withAlpha(cAmber, sparkA)
            strokePaint.strokeWidth = dp(1.8f)
            canvas.drawLine(mx - dp(19f), cy - dp(18f), mx - dp(19f), cy - dp(4f), strokePaint)
        }

        // Luminous vertical optical scanner slit inside gate when running
        if (active) {
            val scanY = dp(20f) + ((sin(animTimeMs * 0.0042) + 1.0) * 0.5).toFloat() * (h - dp(40f))
            // Soft vertical glow halo around laser line
            val haloHalf = dp(7f)
            fillPaint.shader = LinearGradient(
                mx, scanY - haloHalf, mx, scanY + haloHalf,
                intArrayOf(Color.TRANSPARENT, withAlpha(cGreen, 75), Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(mx - dp(15f), scanY - haloHalf, mx + dp(15f), scanY + haloHalf, fillPaint)
            fillPaint.shader = null
            // Crisp laser core
            fillPaint.color = withAlpha(cGreen, 210)
            canvas.drawRoundRect(
                mx - dp(13f), scanY - dp(0.75f), mx + dp(13f), scanY + dp(0.75f),
                dp(1f), dp(1f), fillPaint
            )
        }

        // Gate labels
        textPaint.textSize = dp(8.5f)
        textPaint.isFakeBoldText = true
        textPaint.color = if (active) cGreen else cMuted
        canvas.drawText(if (sniOn) "SNI" else "TUN", mx, dp(23f), textPaint)
        if (blockQuic) {
            textPaint.color = if (active) cAmber else cMuted
            canvas.drawText("QUIC✕", mx, h - dp(16f), textPaint)
        }

        // Draw live packets when running
        if (active) {
            for (pk in packets) {
                val a = (pk.alpha.coerceIn(0f, 1f) * 255).toInt()
                if (pk.isQuic) {
                    rect.set(pk.x - dp(14f), pk.y - dp(6.5f), pk.x + dp(14f), pk.y + dp(6.5f))
                    fillPaint.color = withAlpha(cAmberSoft, a)
                    canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)
                    strokePaint.color = withAlpha(cAmber, a)
                    strokePaint.strokeWidth = dp(1f)
                    canvas.drawRoundRect(rect, dp(4f), dp(4f), strokePaint)
                    textPaint.textSize = dp(8f)
                    textPaint.color = withAlpha(cAmber, a)
                    canvas.drawText("UDP", pk.x, pk.y + dp(2.8f), textPaint)
                } else if (!pk.decoded) {
                    // Subtle motion tail behind encrypted packet
                    fillPaint.color = withAlpha(cSlate, (a * 0.28f).toInt())
                    rect.set(pk.x - dp(15f), pk.y - dp(2.2f), pk.x - dp(7f), pk.y + dp(2.2f))
                    canvas.drawRoundRect(rect, dp(2f), dp(2f), fillPaint)

                    rect.set(pk.x - dp(8.5f), pk.y - dp(5f), pk.x + dp(8.5f), pk.y + dp(5f))
                    fillPaint.color = withAlpha(cSlate, a)
                    canvas.drawRoundRect(rect, dp(3f), dp(3f), fillPaint)
                } else {
                    // Smooth ease-out morph from compact encrypted block to emerald domain pill
                    val p = 1f - (1f - pk.decodeProgress) * (1f - pk.decodeProgress)
                    val txt = if (sniOn) pk.label else "TCP"
                    textPaint.textSize = dp(8.5f)
                    val targetW = maxOf(dp(28f), textPaint.measureText(txt) + dp(12f))
                    val curW = dp(17f) + (targetW - dp(17f)) * p
                    val curH = dp(10f) + dp(5f) * p
                    val curR = dp(3f) + dp(2f) * p

                    // Faint emerald motion tail
                    fillPaint.color = withAlpha(cGreen, (a * 0.20f * p).toInt())
                    rect.set(pk.x - curW / 2f - dp(8f), pk.y - dp(2f), pk.x - curW / 2f, pk.y + dp(2f))
                    canvas.drawRoundRect(rect, dp(2f), dp(2f), fillPaint)

                    rect.set(pk.x - curW / 2f, pk.y - curH / 2f, pk.x + curW / 2f, pk.y + curH / 2f)
                    fillPaint.color = withAlpha(cGreenSoft, a)
                    canvas.drawRoundRect(rect, curR, curR, fillPaint)
                    strokePaint.color = withAlpha(cGreen, a)
                    strokePaint.strokeWidth = dp(1f)
                    canvas.drawRoundRect(rect, curR, curR, strokePaint)

                    if (p > 0.35f) {
                        val txtAlpha = (((p - 0.35f) / 0.65f).coerceIn(0f, 1f) * a).toInt()
                        textPaint.color = withAlpha(cInk, txtAlpha)
                        canvas.drawText(txt, pk.x, pk.y + dp(3f), textPaint)
                    }
                }
            }
        }
    }

    private fun drawPhoneNode(canvas: Canvas, x: Float, y: Float) {
        rect.set(x - dp(13f), y - dp(18f), x + dp(13f), y + dp(18f))
        fillPaint.color = if (active) cGreenSoft else cGrid
        canvas.drawRoundRect(rect, dp(5f), dp(5f), fillPaint)

        // Subtle TX pulse fill inside phone screen on packet emit
        if (active && phonePulse > 0.01f) {
            fillPaint.color = withAlpha(cGreen, (phonePulse * 55f).toInt())
            canvas.drawRoundRect(rect, dp(5f), dp(5f), fillPaint)
        }

        strokePaint.color = if (active) cGreen else cLine
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawRoundRect(rect, dp(5f), dp(5f), strokePaint)

        // Top speaker notch & bottom home indicator
        fillPaint.color = if (active) withAlpha(cGreen, 160) else withAlpha(cMuted, 130)
        canvas.drawRoundRect(x - dp(3.5f), y - dp(14.5f), x + dp(3.5f), y - dp(13f), dp(1f), dp(1f), fillPaint)
        fillPaint.color = if (active) cGreen else cMuted
        canvas.drawRoundRect(x - dp(4.5f), y + dp(12f), x + dp(4.5f), y + dp(13.8f), dp(1f), dp(1f), fillPaint)

        textPaint.textSize = dp(9f)
        textPaint.isFakeBoldText = true
        textPaint.color = cMuted
        canvas.drawText(leftLabel, x, y + dp(30f), textPaint)
    }

    private fun drawPcNode(canvas: Canvas, x: Float, y: Float) {
        rect.set(x - dp(16f), y - dp(14f), x + dp(16f), y + dp(8f))
        fillPaint.color = if (active) cBlueSoft else cGrid
        canvas.drawRoundRect(rect, dp(4.5f), dp(4.5f), fillPaint)

        // Subtle RX receive glow on PC monitor when a decoded packet arrives
        if (active && pcPulse > 0.01f) {
            fillPaint.color = withAlpha(cBlue, (pcPulse * 72f).toInt())
            canvas.drawRoundRect(rect, dp(4.5f), dp(4.5f), fillPaint)
        }

        strokePaint.color = if (active) cBlue else cLine
        strokePaint.strokeWidth = dp(if (active && pcPulse > 0.3f) 1.7f else 1.4f)
        canvas.drawRoundRect(rect, dp(4.5f), dp(4.5f), strokePaint)

        // Monitor neck & base stand
        fillPaint.color = if (active) cBlue else cLine
        canvas.drawRect(x - dp(2.2f), y + dp(8f), x + dp(2.2f), y + dp(11.5f), fillPaint)
        canvas.drawRoundRect(x - dp(9.5f), y + dp(11f), x + dp(9.5f), y + dp(13f), dp(1f), dp(1f), fillPaint)

        textPaint.textSize = dp(9f)
        textPaint.isFakeBoldText = true
        textPaint.color = cMuted
        canvas.drawText(rightLabel, x, y + dp(30f), textPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        val scaled = ((Color.alpha(color) * alpha) / 255).coerceIn(0, 255)
        return Color.argb(scaled, Color.red(color), Color.green(color), Color.blue(color))
    }
}
