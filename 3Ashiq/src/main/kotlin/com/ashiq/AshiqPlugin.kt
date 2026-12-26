package com.ashiq

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AshiqPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Ashiq())
    }
}
