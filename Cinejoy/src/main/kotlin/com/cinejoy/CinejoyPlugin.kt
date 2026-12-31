package com.cinejoy

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class CinejoyPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CinejoyProvider())
    }
}
