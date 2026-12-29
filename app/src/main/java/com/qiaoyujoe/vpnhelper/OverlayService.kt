package com.qiaoyujoe.vpnhelper

import android.app.AppOpsManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings

class OverlayService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var hud: FloatingHud? = null
    private var appOps: AppOpsManager? = null
    private val listener = Runnable { checkPermission() }
    private val opListener = AppOpsManager.OnOpChangedListener { _, _ -> main.post { checkPermission() } }

    override fun onCreate() {
        super.onCreate()
        AppState.listen(listener)
        appOps = getSystemService(AppOpsManager::class.java)
        appOps?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, opListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || "STOP" == intent.action) {
            if (intent != null) {
                AppState.settings.overlayEnabled = false
                AppState.notifyChanged()
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!AppState.settings.overlayEnabled || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (hud == null) {
            startForeground(
                13,
                Notifications.ongoing(
                    this,
                    OverlayService::class.java,
                    "VPN 助手悬浮窗",
                    "随时启停抓包与测连通；停止仅关闭悬浮窗",
                    13
                )
            )
            hud = FloatingHud(this)
        }
        return START_NOT_STICKY
    }

    private fun checkPermission() {
        if (!AppState.settings.overlayEnabled || !Settings.canDrawOverlays(this)) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        appOps?.stopWatchingMode(opListener)
        main.removeCallbacksAndMessages(null)
        AppState.unlisten(listener)
        hud?.close()
        hud = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        fun sync(context: Context) {
            val wanted = AppState.settings.overlayEnabled && Settings.canDrawOverlays(context)
            val intent = Intent(context.applicationContext, OverlayService::class.java).setAction("START")
            try {
                if (wanted) context.applicationContext.startForegroundService(intent)
                else context.applicationContext.stopService(intent)
            } catch (_: RuntimeException) {
            }
        }
    }
}
