package com.simklautosync

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SimklAutoSyncPlugin : Plugin() {

    override fun load(context: Context) {
        SimklAutoSyncManager.init(context)

        openSettings = { ctx ->
            SimklAutoSyncSettingsDialog.show(ctx)
        }
    }

    override fun beforeUnload() {
        SimklAutoSyncManager.cleanup()
    }
}
