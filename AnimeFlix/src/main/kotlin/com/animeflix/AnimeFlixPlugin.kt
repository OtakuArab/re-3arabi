package com.animeflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeFlix())
    }
}
