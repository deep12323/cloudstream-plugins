package com.documentaryarea

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DocumentaryAreaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DocumentaryAreaProvider())
    }
}
