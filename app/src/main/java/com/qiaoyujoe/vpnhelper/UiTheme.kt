package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable

class UiTheme(private val context: Context, val dark: Boolean) {
    val bg = Color.parseColor(if (dark) "#0D1117" else "#F3F5F8")
    val surface = Color.parseColor(if (dark) "#161B22" else "#FFFFFF")
    val card = Color.parseColor(if (dark) "#21262D" else "#F2F4F7")
    val card2 = Color.parseColor(if (dark) "#2B323C" else "#FFFFFF")
    val line = Color.parseColor(if (dark) "#1CFFFFFF" else "#120F172A")
    val ink1 = Color.parseColor(if (dark) "#F0F6FC" else "#111827")
    val ink2 = Color.parseColor(if (dark) "#8B949E" else "#4B5563")
    val ink3 = Color.parseColor(if (dark) "#6E7681" else "#9CA3AF")

    val green = Color.parseColor(if (dark) "#2ED49F" else "#10B981")
    val greenBg = Color.parseColor(if (dark) "#1F2ED49F" else "#1610B981")
    val blue = Color.parseColor(if (dark) "#58A6FF" else "#2563EB")
    val blueBg = Color.parseColor(if (dark) "#1F58A6FF" else "#142563EB")
    val amber = Color.parseColor(if (dark) "#F6AD55" else "#D97706")
    val amberBg = Color.parseColor(if (dark) "#1FF6AD55" else "#16D97706")
    val red = Color.parseColor(if (dark) "#F87171" else "#EF4444")
    val redBg = Color.parseColor(if (dark) "#1FF87171" else "#14EF4444")
    val onAccent = Color.parseColor(if (dark) "#062016" else "#FFFFFF")

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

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
        val rippleColor = ColorStateList.valueOf(if (dark) 0x38FFFFFF else 0x24000000)
        return RippleDrawable(rippleColor, box(fill, radiusDp, strokeColor, strokeDp), box(Color.WHITE, radiusDp))
    }

    fun rippleOval(fill: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): RippleDrawable {
        val rippleColor = ColorStateList.valueOf(if (dark) 0x38FFFFFF else 0x24000000)
        return RippleDrawable(rippleColor, oval(fill, strokeColor, strokeDp), oval(Color.WHITE))
    }

    fun rippleTransparent(radiusDp: Int = 10): RippleDrawable {
        val rippleColor = ColorStateList.valueOf(if (dark) 0x28FFFFFF else 0x1A000000)
        return RippleDrawable(rippleColor, null, box(Color.WHITE, radiusDp))
    }
}
