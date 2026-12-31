package com.stardima

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.json.JSONArray
import java.net.URLEncoder

/**
 * ستارديما — إضافة CloudStream عبر الـAPI الرسمي (api.stardima.app)
 * الـAPI لا يحتاج Cloudflare، يعمل بترويسات موقعة بسيطة.
 */
class StardimaProvider : MainAPI() {
    override var mainUrl = API_BASE
    override var name = "ستارديما"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon)

    companion object {
        const val API_BASE = "https://f5f-efgeg59852-zfz2d-mmltizwwcvb5567r2r63e-zd46.stardima.app"
        const val USER_AGENT = "jcartoonApp/1.0.9 (Android)"
        const val API_KEY = "vGIu8q9aap55zyANSD3jvmbttClhuRmykbQjzsIQxoWloFmp29W2qqdTSrwR"
        const val API_SECRET = "Anass_king_Secret_aghyol_Key"
        const val APP_VERSION = "1.0.9"

        fun signedHeaders(): Map<String, String> {
            val ts = (System.currentTimeMillis() / 1000).toString()
            return mapOf(
                "User-Agent" to USER_AGENT,
                "X-API-KEY" to API_KEY,
                "X-Timestamp" to ts,
                "X-Secure-Token" to "${ts}_${APP_VERSION}_${API_SECRET}",
                "X-App-Version" to APP_VERSION,
                "X-App-Name" to "stardima",
                "X-Platform" to "Android 13",
                "X-Device" to "Xiaomi Mi TV Stick",
                "Accept" to "application/json",
                "Accept-Language" to "ar",
                "Accept-Country" to "SA",
                "Referer" to "$API_BASE/"
            )
        }

        fun apiUrl(path: String, params: Map<String, String> = emptyMap()): String {
            val sb = StringBuilder("$API_BASE$path")
            if (params.isNotEmpty()) {
                sb.append("?")
                sb.append(params.entries.joinToString("&") {
                    "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
                })
            }
            return sb.toString()
        }
    }

    private suspend fun getJson(path: String, params: Map<String, String> = emptyMap()): JSONObject {
        val res = app.get(apiUrl(path, params), headers = signedHeaders())
        return JSONObject(res.text)
    }

    private fun obj(o: Any?): JSONObject? = (o as? JSONObject)
    private fun arr(o: Any?): JSONArray? = (o as? JSONArray)

    // ------------------------------------------------------------------
    // الصفحة الرئيسية
    // ------------------------------------------------------------------
    override val mainPage = mainPageOf(
        "$API_BASE/api/series" to "مسلسلات وكرتون",
        "$API_BASE/api/movies" to "أفلام",
    )

    private fun parseVideo(m: JSONObject): SearchResponse? {
        val id = m.optInt("id", -1)
        if (id == -1) return null
        val title = m.optString("title", "").trim()
        if (title.isEmpty()) return null
        val poster = m.optString("poster_url", "").ifBlank { m.optString("poster", "") }
        val url = "$API_BASE/api/video/$id"
        val isSeries = m.has("seasons") ||
                m.optString("type", "").equals("series", ignoreCase = true)
        return if (isSeries)
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        else
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
    }

    private fun videosFrom(root: JSONObject): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val candidates = listOf(root.optJSONArray("videos"), root.optJSONArray("data"),
            root.optJSONArray("results"))
        for (c in candidates) {
            if (c == null) continue
            for (i in 0 until c.length()) {
                obj(c.opt(i))?.let { parseVideo(it)?.let { sr -> out.add(sr) } }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val path = request.data.removePrefix(API_BASE)
        val root = getJson(path, mapOf("page" to page.toString(), "per_page" to "24"))
        val items = videosFrom(root)
        return newHomePageResponse(request.name, items)
    }

    // ------------------------------------------------------------------
    // البحث
    // ------------------------------------------------------------------
    override suspend fun search(query: String): List<SearchResponse> {
        val root = getJson("/api/search", mapOf("q" to query, "page" to "1"))
        return videosFrom(root)
    }

    // ------------------------------------------------------------------
    // تفاصيل العمل
    // ------------------------------------------------------------------
    override suspend fun load(url: String): LoadResponse {
        val videoId = url.substringAfterLast("/api/video/").substringBefore("/").trim()
        val root = getJson("/api/video/$videoId")
        val data = root.optJSONObject("data") ?: root
        val video = data.optJSONObject("video") ?: data

        val title = video.optString("title", "Unknown")
        val poster = video.optString("poster_url", "").ifBlank { video.optString("poster", "") }
        val plot = video.optString("description", "").ifBlank { video.optString("overview", "") }
        val year = video.optInt("year", 0).takeIf { it > 0 }
        val rating = video.optDouble("rating", 0.0).takeIf { it > 0 }
        val isSeries = video.has("seasons") ||
                video.optString("type", "").equals("series", ignoreCase = true)

        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, "movie:$videoId") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = rating?.let { Score.from(it.toFloat(), 10) }
            }
        }

        val seasons = video.optJSONArray("seasons") ?: JSONArray()
        val episodes = ArrayList<Episode>()

        for (si in 0 until seasons.length()) {
            val s = seasons.optJSONObject(si) ?: continue
            val seasonId = s.optInt("id", -1)
            if (seasonId == -1) continue
            val seasonNumber = s.optInt("season_number", si + 1)
            val epRoot = getJson("/api/episodes/$seasonId")
            val epList = epRoot.optJSONArray("data")
                ?: epRoot.optJSONArray("episodes")
                ?: JSONArray()
            for (i in 0 until epList.length()) {
                val e = epList.optJSONObject(i) ?: continue
                val epId = e.optInt("id", -1)
                if (epId == -1) continue
                val epNum = e.optInt("episode_number", i + 1)
                val epTitle = e.optString("title", "").takeIf { it.isNotBlank() }
                    ?: "الحلقة $epNum"
                episodes.add(
                    newEpisode(epId.toString()) {
                        this.name = epTitle
                        this.season = seasonNumber
                        this.episode = epNum
                        this.posterUrl = e.optString("thumbnail_url", "").ifBlank { poster }
                    }
                )
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = rating?.let { Score.from(it.toFloat(), 10) }
        }
    }

    // ------------------------------------------------------------------
    // الروابط
    // ------------------------------------------------------------------
    /** يوزع الرابط: مباشر → للمشغل، وإلا للاستخراج */
    private suspend fun handleLink(
        link: String,
        label: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (Regex("\\.(mp4|mkv|webm|m3u8)(\\?|$)").containsMatchIn(link)) {
            callback.invoke(newExtractorLink(label, label, link) {
                this.type = if (link.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                this.referer = referer ?: "$mainUrl/"
            })
        } else {
            loadExtractor(link, referer ?: "$mainUrl/", subtitleCallback, callback)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false

        if (data.startsWith("movie:")) {
            // الأفلام: السيرفرات تجي مع تفاصيل الفيلم نفسه
            val videoId = data.removePrefix("movie:")
            val root = getJson("/api/video/$videoId")
            val d = root.optJSONObject("data") ?: root
            val servers = d.optJSONArray("servers")
                ?: d.optJSONObject("video")?.optJSONArray("servers")
                ?: JSONArray()
            for (i in 0 until servers.length()) {
                val s = servers.optJSONObject(i) ?: continue
                val label = s.optString("label", "Server")
                val link = s.optString("url", "").trim()
                if (link.isEmpty() || s.optString("status", "") == "processing") continue
                if (link.contains("hyperwatching.com")) {
                    resolveHyperwatching(link, label, subtitleCallback, callback)?.let { found = found || it }
                } else {
                    handleLink(link, label, null, subtitleCallback, callback)
                    found = true
                }
            }
            return found
        }

        // الحلقات: /api/episodes/{id}/servers
        val serversRoot = getJson("/api/episodes/$data/servers")
        val servers = serversRoot.optJSONArray("servers") ?: JSONArray()

        // رابط المشاهدة الرئيسي
        val watch = serversRoot.optString("watch_url", "")
        if (watch.isNotBlank()) {
            if (watch.contains("hyperwatching.com")) {
                resolveHyperwatching(watch, "Hyperwatching", subtitleCallback, callback)?.let { found = found || it }
            } else {
                handleLink(watch, "Main", null, subtitleCallback, callback)
                found = true
            }
        }

        // سيرفرات إضافية
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val label = s.optString("label", "Server")
            val link = s.optString("url", "").trim()
            if (link.isEmpty()) continue

            if (link.contains("hyperwatching.com")) {
                resolveHyperwatching(link, label, subtitleCallback, callback)?.let { found = found || it }
            } else {
                handleLink(link, label, null, subtitleCallback, callback)
                found = true
            }
        }

        return found
    }

    /**
     * hyperwatching: صفحة watch تحتوي data-page (Inertia JSON) فيها servers[] بمعرفات.
     * ثم /embed/{hashid}/server/{linkId}/url يعطي watch_url (embed خارجي أو ملف مباشر).
     */
    private suspend fun resolveHyperwatching(
        watchUrl: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val origin = Regex("https?://[^/]+").find(watchUrl)?.value
                ?: "https://v2.hyperwatching.com"
            val hashId = watchUrl.substringAfterLast("/watch/").substringBefore("?").trim()

            val page = app.get(watchUrl, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13)",
                "Referer" to "$origin/"
            )).text

            // استخرج data-page وفك ترميز HTML
            val decoded = org.jsoup.parser.Parser.unescapeEntities(page, false)

            // ملفات مباشرة إن وجدت
            Regex("https?://[^\"'\\\\\\s]+\\.(?:m3u8|mp4)[^\"'\\\\\\s]*").findAll(decoded)
                .forEach { m ->
                    val u = m.groupValues[1]
                    callback.invoke(newExtractorLink("Hyperwatching", label, u) {
                        this.type = if (u.endsWith(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        this.referer = "$origin/"
                    })
                }

            // معرفات السيرفرات: "servers":[{"id":2057656,...}] مع hashid
            val ids = Regex("\"servers\":\\[.*?\\]").find(decoded)?.let {
                Regex("\"id\":(\\d+)").findAll(it.value).mapNotNull { g ->
                    g.groupValues[1].toIntOrNull()?.takeIf { n -> n > 0 }
                }.toList()
            } ?: emptyList()

            for (lid in ids) {
                try {
                    val urlJson = app.get(
                        "$origin/embed/$hashId/server/$lid/url",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Linux; Android 13)",
                            "Referer" to "$origin/",
                            "Accept" to "application/json"
                        )
                    ).text
                    val jo = JSONObject(urlJson)
                    val watch = jo.optString("watch_url", "").trim()
                    if (watch.isBlank()) continue

                    if (Regex("\\.(m3u8|mp4|mkv|webm)(\\?|$)").containsMatchIn(watch)) {
                        callback.invoke(newExtractorLink("Hyperwatching", label, watch) {
                            this.type = if (watch.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            this.referer = "$origin/"
                        })
                    } else {
                        // صفحة embed خارجية (uqload/mixdrop/vibuxer...) — CloudStream يفكها
                        loadExtractor(watch, "$origin/", subtitleCallback, callback)
                    }
                } catch (_: Exception) { }
            }
            true
        } catch (e: Exception) {
            false
        }
    }
}
