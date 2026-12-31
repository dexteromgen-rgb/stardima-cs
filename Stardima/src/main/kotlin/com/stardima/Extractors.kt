package com.stardima

import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * مستخرج عام للسيرفرات اللي تستخدم eval(p,a,c,k,e,d) packed JS
 * وتطلع منها روابط m3u8 مباشرة (Uqload, StreamHG/Vibuxer, ...)
 */
open class PackedM3u8Extractor(
    private val srcName: String,
    override val mainUrl: String,
    private val refUrl: String
) : ExtractorApi() {

    override val name = srcName
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean? {
        return try {
            val html = app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36",
                "Referer" to refUrl
            )).text

            // فك التشفير eval(p,a,c,k,e,d)
            val unpacked = getAndUnpack(html)

            // أول رابط m3u8 بالصفحة
            val m = Regex("(https?://[^\"'\\s]+\\.m3u8[^\"'\\s]*)").find(unpacked)
                ?: Regex("(https?://[^\"'\\s]+\\.mp4[^\"'\\s]*)").find(unpacked)
                ?: return null

            val u = m.groupValues[1]
            callback.invoke(newExtractorLink(srcName, srcName, u) {
                this.type = if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                this.referer = refUrl
            })
            true
        } catch (e: Exception) {
            null
        }
    }
}

class UqloadExtractor : PackedM3u8Extractor(
    "Uqload",
    "https://uqload.vc",
    "https://uqload.vc/"
)

class StreamhgExtractor : PackedM3u8Extractor(
    "StreamHG",
    "https://vibuxer.com",
    "https://vibuxer.com/"
)

class HgcloudExtractor : PackedM3u8Extractor(
    "HGCloud",
    "https://hgcloud.to",
    "https://hgcloud.to/"
)
