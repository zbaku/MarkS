package com.marks.terminal

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.marks.terminal.service.MarksDiagnostics

/**
 * Application entry point initializing process-wide crash/stall/I/O diagnostics
 * and tracking foreground state for main-thread stall monitoring.
 */
class MarksApplication : Application() {
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        MarksDiagnostics.init(this)
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    MarksDiagnostics.setForeground(startedActivities > 0)
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    MarksDiagnostics.setForeground(startedActivities > 0)
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }
}
