package com.qiaoyujoe.vpnhelper

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs

/**
 * High-impact 60fps sci-fi telemetry pipeline bar:
 * - Idle (active == false): completely static, zero animator overhead.
 * - Running (active == true): neon aura track, white-hot comet energy packets,
 *   reactive cyber ticks that ignite on sweep, and dual-ring sonar pulses at all 3 nodes.
 */
class TelemetryFlowView(
    context: Context,
    private val dark: Boolean,
    private val active: Boolean,
    private val sniOn: Boolean,
    private val leftLabel: String,
    private val midLabel: String,
    private val rightLabel: String
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
        color = if (dark) 0x28FFFFFF else 0x1A0F172A
    }
    private val auraTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(8f)
        strokeCap = Paint.Cap.ROUND
    }
    private val beamGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(8.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val beamCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(3.2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1.4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val accentGreen = Color.parseColor(if (dark) "#2ED49F" else "#10B981")
    private val accentCyan = Color.parseColor(if (dark) "#38BDF8" else "#0EA5E9")
    private val accentBlue = Color.parseColor(if (dark) "#58A6FF" else "#2563EB")
    private val inkMuted = Color.parseColor(if (dark) "#6E7681" else "#9CA3AF")

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) startAnim()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun startAnim() {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, dp(52f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        if (w <= 0f) return

        val cy = dp(20f)
        val padX = dp(38f)
        val x1 = padX
        val x2 = w / 2f
        val x3 = w - padX

        // Base track
        canvas.drawLine(x1, cy, x3, cy, trackPaint)

        if (active) {
            // Soft neon aura along entire energized channel
            auraTrackPaint.color = Color.argb(if (dark) 42 else 28, Color.red(accentGreen), Color.green(accentGreen), Color.blue(accentGreen))
            canvas.drawLine(x1, cy, x3, cy, auraTrackPaint)

            // Packet head positions for reactive cyber tick ignition
            val p1a = phase
            val p1b = (phase + 0.5f) % 1f
            val p2a = (phase + 0.25f) % 1f
            val p2b = (phase + 0.75f) % 1f

            val heads = floatArrayOf(
                x1 + (x2 - x1) * p1a,
                x1 + (x2 - x1) * p1b,
                x2 + (x3 - x2) * p2a,
                x2 + (x3 - x2) * p2b
            )
            drawCyberTicks(canvas, x1 + dp(14f), x2 - dp(14f), cy, heads)
            drawCyberTicks(canvas, x2 + dp(14f), x3 - dp(14f), cy, heads)

            // High-intensity dual-stage energy comets
            drawComet(canvas, x1, x2, cy, p1a, accentGreen, accentCyan)
            drawComet(canvas, x1, x2, cy, p1b, accentGreen, accentCyan)
            drawComet(canvas, x2, x3, cy, p2a, accentCyan, accentGreen)
            drawComet(canvas, x2, x3, cy, p2b, accentCyan, accentGreen)
        }

        // 3 Nodes (dual concentric sonar rings when active, crisp static dots when stopped)
        drawNode(canvas, x1, cy, if (active) accentGreen else inkMuted, active, phase)
        drawNode(canvas, x2, cy, if (active) (if (sniOn) accentCyan else accentGreen) else inkMuted, active, (phase + 0.33f) % 1f)
        drawNode(canvas, x3, cy, if (active) accentGreen else inkMuted, active, (phase + 0.66f) % 1f)

        // Labels
        val textY = dp(46f)
        labelPaint.color = if (active) accentGreen else inkMuted
        canvas.drawText(leftLabel, x1, textY, labelPaint)
        labelPaint.color = if (active && sniOn) accentBlue else inkMuted
        canvas.drawText(midLabel, x2, textY, labelPaint)
        labelPaint.color = if (active) accentGreen else inkMuted
        canvas.drawText(rightLabel, x3, textY, labelPaint)
    }

    private fun drawCyberTicks(canvas: Canvas, startX: Float, endX: Float, cy: Float, heads: FloatArray) {
        val count = 7
        if (endX <= startX) return
        val step = (endX - startX) / (count - 1)
        for (i in 0 until count) {
            val tx = startX + i * step
            var intensity = 0f
            for (hx in heads) {
                val dist = abs(tx - hx)
                if (dist < dp(24f)) {
                    intensity = maxOf(intensity, 1f - dist / dp(24f))
                }
            }
            val halfH = dp(3f) + dp(4.5f) * intensity
            val alpha = (35 + 190 * intensity).toInt().coerceIn(0, 255)
            tickPaint.color = Color.argb(alpha, Color.red(accentCyan), Color.green(accentCyan), Color.blue(accentCyan))
            canvas.drawLine(tx, cy - halfH, tx, cy + halfH, tickPaint)
        }
    }

    private fun drawComet(
        canvas: Canvas,
        startX: Float,
        endX: Float,
        cy: Float,
        progress: Float,
        tailColor: Int,
        headColor: Int
    ) {
        val span = (endX - startX).coerceAtLeast(1f)
        val tailLen = (span * 0.55f).coerceIn(dp(28f), dp(80f))
        val headX = startX + (span + tailLen) * progress
        val segStart = (headX - tailLen).coerceIn(startX, endX)
        val segEnd = headX.coerceIn(startX, endX)
        if (segEnd - segStart < 1f) return

        val c0 = Color.argb(0, Color.red(tailColor), Color.green(tailColor), Color.blue(tailColor))
        val cGlow = Color.argb(115, Color.red(headColor), Color.green(headColor), Color.blue(headColor))
        beamGlowPaint.shader = LinearGradient(segStart, cy, segEnd, cy, intArrayOf(c0, cGlow), null, Shader.TileMode.CLAMP)
        canvas.drawLine(segStart, cy, segEnd, cy, beamGlowPaint)

        val cCoreMid = Color.argb(235, Color.red(tailColor), Color.green(tailColor), Color.blue(tailColor))
        beamCorePaint.shader = LinearGradient(segStart, cy, segEnd, cy, intArrayOf(c0, cCoreMid, headColor), floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP)
        canvas.drawLine(segStart, cy, segEnd, cy, beamCorePaint)

        if (headX in startX..endX) {
            // Outer neon halo + white-hot core spark
            nodePaint.color = Color.argb(110, Color.red(headColor), Color.green(headColor), Color.blue(headColor))
            canvas.drawCircle(headX, cy, dp(6f), nodePaint)
            nodePaint.color = Color.WHITE
            canvas.drawCircle(headX, cy, dp(2.4f), nodePaint)
        }
    }

    private fun drawNode(canvas: Canvas, cx: Float, cy: Float, color: Int, pulse: Boolean, p: Float) {
        if (pulse) {
            // Dual staggered expanding sonar rings
            for (offset in floatArrayOf(0f, 0.5f)) {
                val rp = (p + offset) % 1f
                val radius = dp(5f) + dp(13f) * rp
                val alpha = ((1f - rp) * 195).toInt().coerceIn(0, 255)
                haloPaint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawCircle(cx, cy, radius, haloPaint)
            }
            // Outer glow + solid ring + bright white core
            nodePaint.color = Color.argb(85, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawCircle(cx, cy, dp(8f), nodePaint)
            nodePaint.color = color
            canvas.drawCircle(cx, cy, dp(5.2f), nodePaint)
            nodePaint.color = Color.WHITE
            canvas.drawCircle(cx, cy, dp(2.2f), nodePaint)
        } else {
            nodePaint.color = color
            canvas.drawCircle(cx, cy, dp(4f), nodePaint)
        }
    }
}
