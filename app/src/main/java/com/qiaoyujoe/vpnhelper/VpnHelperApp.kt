package com.qiaoyujoe.vpnhelper

import android.app.Activity
import android.app.Application
import android.os.Bundle

class VpnHelperApp : Application() {
    private var startedCount = 0

    override fun onCreate() {
        super.onCreate()
        AppState.init(SettingsStore(this))
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedCount++
                AppState.appVisible = startedCount > 0
                AppState.notifyChanged()
            }

            override fun onActivityStopped(activity: Activity) {
                startedCount = (startedCount - 1).coerceAtLeast(0)
                AppState.appVisible = startedCount > 0
                AppState.notifyChanged()
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
