package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

class UiTheme(private val context: Context, val dark: Boolean) {
    val bg = Color.parseColor(if (dark) "#0C0F14" else "#F1F4F8")
    val surface = Color.parseColor(if (dark) "#141922" else "#FFFFFF")
    val card = Color.parseColor(if (dark) "#1C222E" else "#F4F7FA")
    val card2 = Color.parseColor(if (dark) "#232B3A" else "#E9EEF5")
    val line = Color.parseColor(if (dark) "#28FFFFFF" else "#1E0F172A")
    val ink1 = Color.parseColor(if (dark) "#F3F6FA" else "#111827")
    val ink2 = Color.parseColor(if (dark) "#A0ABC0" else "#475569")
    val ink3 = Color.parseColor(if (dark) "#647087" else "#94A3B8")

    val green = Color.parseColor(if (dark) "#2ED49F" else "#12A87A")
    val greenBg = Color.parseColor(if (dark) "#242ED49F" else "#1E12A87A")
    val blue = Color.parseColor(if (dark) "#4DA6FF" else "#2563EB")
    val blueBg = Color.parseColor(if (dark) "#244DA6FF" else "#1A2563EB")
    val amber = Color.parseColor(if (dark) "#F6AD55" else "#D97706")
    val amberBg = Color.parseColor(if (dark) "#24F6AD55" else "#1CD97706")
    val red = Color.parseColor(if (dark) "#FF6478" else "#DC2626")
    val redBg = Color.parseColor(if (dark) "#24FF6478" else "#1ADC2626")
    val onAccent = Color.parseColor(if (dark) "#061E15" else "#FFFFFF")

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
}
