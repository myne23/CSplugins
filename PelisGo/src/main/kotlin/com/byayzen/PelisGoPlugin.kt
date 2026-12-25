package com.byayzen

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class PelisGoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PelisGoProvider())
    }
}
