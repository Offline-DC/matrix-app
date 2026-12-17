package com.offline.dpadmessenger.app

import android.app.Application
import com.offline.dpadmessenger.backend.core.analytics.Analytics

/**
 * Process-wide singleton. Backend initialisation is lazy, triggered by
 * [AppViewModel] when the UI mounts; the only start-up work is analytics, so
 * the backends' sign-in / error events from this build are sent too (when a
 * token is configured — see build.gradle.kts).
 *
 * No IMEI identify here: unlike the launcher this app is a plain /data install
 * with no root shell, so it can't read the IMEI; its events stay on Mixpanel's
 * anonymous id, tagged `client = dpad_messenger` to keep them apart.
 */
class DpadApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Analytics.init(
            this,
            BuildConfig.MIXPANEL_TOKEN,
            superProperties = mapOf("client" to "dpad_messenger", "app_version" to BuildConfig.VERSION_NAME),
        )
    }
}
