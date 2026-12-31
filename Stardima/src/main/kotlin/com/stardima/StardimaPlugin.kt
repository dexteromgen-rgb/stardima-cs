package com.stardima

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class StardimaPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(StardimaProvider())
        registerExtractorAPI(UqloadExtractor())
        registerExtractorAPI(StreamhgExtractor())
        registerExtractorAPI(HgcloudExtractor())
        registerExtractorAPI(MixdropExtractor())
        registerMainAPI(CinejoyProvider())
    }
}
