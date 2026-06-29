package com.v2ray.ang

import android.content.Context
import androidx.multidex.MultiDexApplication
import androidx.work.Configuration
import androidx.work.WorkManager
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager

class AngApplication : MultiDexApplication() {
    companion object {
        lateinit var application: AngApplication
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        MMKV.initialize(this)

        // Free-VPN: make sure the built-in remote server source exists and is kept
        // in sync with the constant in AppConfig. The existing subscription engine
        // (SubscriptionUpdater, already triggered by MainActivity/BootReceiver) then
        // fetches the server list from this URL and fully syncs it (adds new ones,
        // removes ones deleted from the file).
        seedRemoteConfigSource()

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)
        SettingsManager.setNightMode()

        es.dmoral.toasty.Toasty.Config.getInstance()
            .setGravity(android.view.Gravity.BOTTOM, 0, 300)
            .apply()
    }

    /**
     * Ensures a single built-in subscription (the free-VPN server source) is present
     * and points at AppConfig.REMOTE_CONFIG_URL. Uses only existing storage APIs, so
     * the rest of the app (fetch, parse, full add/remove sync) keeps working unchanged.
     */
    private fun seedRemoteConfigSource() {
        runCatching {
            val existing = MmkvManager.decodeSubscription(AppConfig.DEFAULT_SUBSCRIPTION_ID)
            if (existing == null) {
                val sub = SubscriptionItem(
                    remarks = "Servers",
                    url = AppConfig.REMOTE_CONFIG_URL,
                    enabled = true,
                    autoUpdate = true,
                )
                MmkvManager.encodeSubscription(AppConfig.DEFAULT_SUBSCRIPTION_ID, sub)
            } else if (existing.url != AppConfig.REMOTE_CONFIG_URL || !existing.enabled || !existing.autoUpdate) {
                existing.url = AppConfig.REMOTE_CONFIG_URL
                existing.enabled = true
                existing.autoUpdate = true
                MmkvManager.encodeSubscription(AppConfig.DEFAULT_SUBSCRIPTION_ID, existing)
            }
        }
    }
}
