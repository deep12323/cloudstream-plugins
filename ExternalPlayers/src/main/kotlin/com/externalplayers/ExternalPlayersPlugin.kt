package com.externalplayers

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ExternalPlayersPlugin : Plugin() {

    override fun load(context: Context) {
        // Initialize CloudStream menu hooks and synchronize external players & built-in toggles
        ExternalPlayersManager.init(context)
        ExternalPlayersManager.reloadActions(this, context)

        // Settings dialog to manage external players and built-in CloudStream menu options
        openSettings = { ctx ->
            ExternalPlayersSettingsDialog.show(this, ctx)
        }
    }

    override fun beforeUnload() {
        ExternalPlayersManager.cleanup(this)
    }
}
