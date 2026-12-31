package com.vpnhelper.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.widget.SwitchCompat

class UiTheme(private val context: Context, val dark: Boolean = false) {
    // Light-only precision palette (aligned to V9 light theme)
    val bg = Color.parseColor("#F3F5F8")
    val surface = Color.parseColor("#FFFFFF")
    val well = Color.parseColor("#E9EDF3")
    val card = Color.parseColor("#EDF1F6")
    val card2 = Color.parseColor("#FFFFFF")
    val line = Color.parseColor("#120F172A")
    val lineStrong = Color.parseColor("#220F172A")

    val ink1 = Color.parseColor("#0F172A")
    val ink2 = Color.parseColor("#334155")
    // WCAG AA >= 4.5:1 on #FFFFFF surface
    val ink3 = Color.parseColor("#526071")

    val green = Color.parseColor("#0D9488")
    val greenInk = Color.parseColor("#0F766E")
    val greenBg = Color.parseColor("#180D9488")
    val greenTint = Color.parseColor("#0E0D9488")
    val blue = Color.parseColor("#2563EB")
    val blueBg = Color.parseColor("#162563EB")
    val amber = Color.parseColor("#D97706")
    val amberBg = Color.parseColor("#18D97706")
    val red = Color.parseColor("#DC2626")
    val redInk = Color.parseColor("#B91C1C")
    val redBg = Color.parseColor("#16DC2626")
    val onAccent = Color.parseColor("#FFFFFF")

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    fun dpf(v: Float): Float = v * context.resources.displayMetrics.density

    fun box(fill: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT && strokeDp > 0) {
                setStroke(dp(strokeDp), strokeColor)
            }
        }
    }

    fun oval(fill: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeColor != Color.TRANSPARENT && strokeDp > 0) {
                setStroke(dp(strokeDp), strokeColor)
            }
        }
    }

    fun rippleBox(fill: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): RippleDrawable {
        val rippleColor = ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1F000000)
        return RippleDrawable(rippleColor, box(fill, radiusDp, strokeColor, strokeDp), box(Color.WHITE, radiusDp))
    }

    fun rippleOval(fill: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): RippleDrawable {
        val rippleColor = ColorStateList.valueOf(if (dark) 0x33FFFFFF else 0x1F000000)
        return RippleDrawable(rippleColor, oval(fill, strokeColor, strokeDp), oval(Color.WHITE))
    }

    fun rippleTransparent(radiusDp: Int = 10): RippleDrawable {
        val rippleColor = ColorStateList.valueOf(if (dark) 0x26FFFFFF else 0x18000000)
        return RippleDrawable(rippleColor, null, box(Color.WHITE, radiusDp))
    }

    fun tintSwitch(sw: SwitchCompat) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.thumbTintList = ColorStateList(states, intArrayOf(green, if (dark) Color.parseColor("#8B949E") else Color.WHITE))
        sw.trackTintList = ColorStateList(states, intArrayOf(greenBg, card))
    }

    fun attachPressFeedback(v: View, scale: Float = 0.97f, haptic: Boolean = false) {
        v.setOnTouchListener { target, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    target.animate().scaleX(scale).scaleY(scale).setDuration(90).start()
                    if (haptic) target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    target.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                }
            }
            false
        }
    }
}
