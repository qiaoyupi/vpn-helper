package com.qiaoyujoe.vpnhelper

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class VpnQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        if (AppState.vpnRunning) {
            ProxyVpnService.stop(this)
        } else {
            if (VpnService.prepare(this) == null) {
                ProxyVpnService.start(this)
            } else {
                val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = PendingIntent.getActivity(
                        this, 200, intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            }
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val prof = AppState.settings.activeProfile()
        tile.state = if (AppState.vpnRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (AppState.vpnRunning) "${prof.host}:${prof.port}" else "已关闭"
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, VpnQuickTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
    }
}
